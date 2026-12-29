/*
 * Copyright © 2024-2026 Lolaf.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.lolaf.staffix.api.stores;

import lombok.Getter;
import lombok.Value;
import org.lolaf.staffix.api.InstanceIdSupplier;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Where a session's outbound messages and sequence numbers are kept, so a restart can serve a ResendRequest.
 *
 * <p>One store serves many sessions, which is why {@link #getStore(FixSessionId, Probes)} exists: the per-session view
 * is what the session layer holds, while the store owns the file, connection or map underneath.
 */
public interface FixMessagesStore extends InstanceIdSupplier, Startable<FixMessagesStore> {

    /**
     * Gets a store instance of a given fix session
     *
     * @param fixSessionId the fix session id
     * @param probes       the session's probes, where a store adds what is worth watching, such as a queue depth
     */
    FixSessionMessagesStore getStore(FixSessionId fixSessionId, Probes probes);

    /**
     * Whether this store finds what the one it is to replace has stored. Asked only when both have the same
     * {@link FixSessionMessagesStore#getStorageIdentity() storage identity}, which settles it unless that identity can be
     * set by hand.
     *
     * @param replaced a store of the same type, on the same engine
     */
    default boolean isSameStorageAs(FixMessagesStore replaced) {
        return true;
    }

    /**
     * A kind of write to a store, with the byte the high availability replicates it under.
     */
    @Getter
    enum StoreEventType {

        STORE_MESSAGE(0),
        STORE_INCOMING_SEQ_NUM(1),
        STORE_OUTGOING_SEQ_NUM(2),
        RESET_SEQ_NUM(3);

        private static final StoreEventType[] BY_CODE = values();

        private final byte code;

        StoreEventType(int code) {
            this.code = (byte) code;
        }

        /**
         * @throws IllegalStateException for a byte that is not one of the codes
         */
        public static StoreEventType from(byte code) {
            if (code < 0 || code >= BY_CODE.length) {
                throw new IllegalStateException("Unknown store event type " + code);
            }
            return BY_CODE[code];
        }
    }

    /**
     * Interface to be implemented by your FixSessionMessagesStore to process store messages in batch, as the async messages pipeline does
     */
    interface BatchingFixSessionMessagesStore extends FixSessionMessagesStore {

        /**
         * Save multiple SentFixMessage to enable batch processing and increase throughput, contrary to {@link #storeMessageSent(long, ByteBuffer)}
         * the implementation must NOT increment the stored outgoing sequence number by 1 for each processed message
         *
         * @param sentFixMessages     the collection of SentFixMessage as an array for optimal memory allocation
         * @param sentFixMessageCount the sentFixMessageCount to process, as the array will contain null references
         *                            starting from sentFixMessageCount+1
         *                            WARNING: the sentFixMessages array instance CANNOT be passed to another thread, must be cloned properly in other to do so
         */
        void storeSentFixMessages(SentFixMessage[] sentFixMessages, int sentFixMessageCount) throws StoreException;

        /**
         * Stores a batch of messages, as {@link #storeSentFixMessages}, and then the sequence numbers, in one write a
         * store with transactions should make atomic: one commit instead of three. The default makes the three calls,
         * so a caller must still survive a partial write. A negative sequence number is left unchanged.
         */
        default void storeSentFixMessagesAndSeqNums(SentFixMessage[] sentFixMessages, int sentFixMessageCount,
                                                    long nextIncomingSeqNum, long nextOutgoingSeqNum)
                throws StoreException {
            if (sentFixMessageCount > 0) {
                storeSentFixMessages(sentFixMessages, sentFixMessageCount);
            }
            if (nextIncomingSeqNum >= 0) {
                storeNextIncomingSeqNum(nextIncomingSeqNum);
            }
            if (nextOutgoingSeqNum >= 0) {
                storeNextOutgoingSeqNum(nextOutgoingSeqNum);
            }
        }

        /**
         * One message of a batch, valid only for the duration of the call.
         */
        interface SentFixMessage {

            /**
             * The MsgSeqNum(34) the message was sent with.
             */
            long getSequenceNumber();

            /**
             * The message as it was sent.
             */
            ByteBuffer getMessage();

        }
    }

    /**
     * Fix session messages store, will be started when session is connected and stopped when disconnected
     */
    interface FixSessionMessagesStore extends Startable<FixSessionMessagesStore> {

        /**
         * Called each time the session starts, with the session's meters, which are tagged with the session and only
         * exist from then on: the session's plugins are created after its store. A wrapper passes it on to what it
         * wraps. Not called for a session without monitoring.
         */
        default void onSessionMeters(FixSessionsMonitoringContext meters) {
            // no meters by default
        }

        /**
         * Returns a short name for the kind of store this is, such as {@code JDBC}, to name it in logs and alerts. The class
         * name by default.
         */
        default String getShortName() {
            return getClass().getSimpleName();
        }

        /**
         * Indicates if the underlying resource to store the messages is currently available or not,
         * this method should not throw an exception under any circumstances, can be called even if the store is not started
         */
        default boolean isUnderlyingStorageResourceAvailable() {
            return true;
        }

        /**
         * Returns a description of the store underlying storage resource
         */
        default String getUnderlyingStorageResourceDescription() {
            return "default";
        }

        /**
         * Identifies the storage this store writes to, equal on two engines only when they share it, such as one
         * database. High availability refuses to replicate a session whose store the follower shares, since replaying
         * into it would rewrite the leader's own data, and one whose store answers empty: it cannot be identified.
         */
        default Optional<String> getStorageIdentity() {
            return Optional.empty();
        }

        /**
         * Writes this store accepted that have not reached its underlying storage yet, 0 for a store writing before it
         * returns.
         */
        default long getPendingWrites() {
            return 0;
        }

        /**
         * Messages this store accepted and gave up on since its sequence numbers were last reset: they will not be
         * stored, so a resend gap fills them. 0 for a store that reports a failed write to its caller.
         */
        default long getLostWrites() {
            return 0;
        }

        /**
         * Indicates it the message should be filtered from the store.
         * Admin messages are de facto filtered
         *
         * @return true is the message should be filtered and not inserted into the store
         */
        boolean filter(MessageType messageType, ByteBuffer message) throws StoreException;

        /**
         * Resets the sequence numbers to 1, in memory before persisting, so a failed write still leaves the getters
         * right.
         */
        void resetSequenceNumbers() throws StoreException;

        /**
         * The next expected incoming sequence number. Must be read from memory and never fail: the session relies on
         * it for every message, including while the storage resource is down.
         */
        long getIncomingSeqNum();

        /**
         * The next outgoing sequence number. Must be read from memory and never fail, as {@link #getIncomingSeqNum()}.
         */
        long getOutgoingSeqNum();

        /**
         * Returns {@link #getOutgoingSeqNum()} and increments the in-memory counter, reserving the number for the
         * message being sent. Must never fail, as {@link #getIncomingSeqNum()}.
         */
        long getNextOutgoingSeqNum();

        /**
         * Store the next expected incoming sequence number, in memory before persisting, so a failed write still
         * leaves {@link #getIncomingSeqNum()} right.
         *
         * @param nextIncomingSeqNum the sequence number of the next expected incoming message
         */
        void storeNextIncomingSeqNum(long nextIncomingSeqNum) throws StoreException;

        /**
         * Store the next outgoing sequence number, in memory before persisting, so a failed write still leaves
         * {@link #getOutgoingSeqNum()} right.
         *
         * @param nextOutgoingSeqNum the sequence number of the next outgoing message
         */
        void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) throws StoreException;

        /**
         * Store a sent message into the store context, the implement MUST also increment the stored outgoing sequence number by 1,
         * equivalent of calling {@link #storeNextOutgoingSeqNum(long) storeNextOutgoingSeqNum(outgoingSeqNum + 1)}
         *
         * @param outgoingSeqNum the sequence number of this outgoing message
         * @param message        the message content, reference to this buffer CANNOT be kept in the store
         */
        void storeMessageSent(long outgoingSeqNum, ByteBuffer message) throws StoreException;

        /**
         * Finds messages in the store for a given start and stop sequence number, handing them to {@code consumer} in
         * ascending MsgSeqNum(34) order as they are read. If a message cannot be loaded due to an underlying storage
         * failure the implementation is expected to throw a StoreException, which will result as a FIX session
         * immediate logout.
         * <p>
         * Streaming rather than returning them all: the range comes from a peer's ResendRequest(35=2) and can be
         * arbitrarily wide, so materializing it would let a single request decide how much memory this engine uses.
         * The consumer answering {@code false} stops the read there and then, which is how a bounded resend avoids
         * reading what it has already decided not to send.
         * <p>
         * The {@link ByteBuffer} handed over stays valid for the duration of the whole call, so a caller may keep it
         * beyond its callback - which is what the {@link #find(long, long)} form below relies on.
         */
        void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) throws StoreException;

        /**
         * Finds messages in the store for a given start and stop sequence number, all of them at once. A convenience
         * over {@link #find(long, long, StoreMessagesConsumer)} for callers that know the range is small, tests
         * above all; anything answering a peer's ResendRequest(35=2) should stream instead.
         */
        default List<StoreMessage> find(long startSequenceNumber, long stopSequenceNumber) throws StoreException {
            List<StoreMessage> messages = new ArrayList<>();
            find(startSequenceNumber, stopSequenceNumber, (seqNum, message) -> {
                messages.add(new StoreMessage(seqNum, message));
                return true;
            });
            return messages;
        }

        /**
         * Receives the messages a {@link #find(long, long, StoreMessagesConsumer)} reads, one at a time.
         */
        @FunctionalInterface
        interface StoreMessagesConsumer {

            /**
             * @param seqNum  the MsgSeqNum(34) the message was stored with
             * @param message the message as it was sent
             * @return whether to carry on reading, {@code false} stopping the read after this message
             */
            boolean onMessage(long seqNum, ByteBuffer message);
        }

        /**
         * A message read back by {@link #find(long, long)}, with the MsgSeqNum(34) it was stored under.
         */
        @Value
        class StoreMessage {
            long seqNum;
            ByteBuffer message;
        }

        /**
         * A store operation that failed, such as a write to a store whose storage is down.
         */
        class StoreException extends RuntimeException {

            public StoreException(String message) {
                super(message);
            }

            public StoreException(String message, Throwable cause) {
                super(message, cause);
            }
        }
    }
}