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
package org.lolaf.staffix.pipeline.async;

import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The session's store as the session sees it: writes are queued, the sequence numbers are kept in memory, which the
 * store is behind of, and reads wait for the store to have what was written before them.
 */
final class AsyncSessionStore implements FixSessionMessagesStore {

    private final FixSessionMessagesStore store;
    private final QueueToStoreWriter writer;
    private final SessionQueue queue;
    private final AtomicLong incomingSeqNum;
    private final AtomicLong outgoingSeqNum;

    AsyncSessionStore(FixSessionMessagesStore store, QueueToStoreWriter writer, SessionQueue queue) {
        this.store = store;
        this.writer = writer;
        this.queue = queue;
        this.incomingSeqNum = new AtomicLong(1);
        this.outgoingSeqNum = new AtomicLong(1);
    }

    /**
     * Queues a sent message for the store and, in the same entry, for the logger.
     *
     * @param kept     whether the store keeps the message, or only its sequence number
     * @param loggedAt the time to log it with; null not to log it
     */
    void storeSent(MessageType messageType, long seqNum, boolean kept, ByteBuffer message, @Nullable UTCTime loggedAt) {
        outgoingSeqNum.set(seqNum + 1);
        queue.sent(messageType, seqNum, kept, message, loggedAt);
    }

    /**
     * Queues the sequence number expected next for the store and, in the same entry, the message for the logger.
     */
    void storeReceived(MessageType messageType, long nextIncomingSeqNum, UTCTime receivedAt, ByteBuffer message) {
        incomingSeqNum.set(nextIncomingSeqNum);
        queue.received(messageType, nextIncomingSeqNum, receivedAt, message);
    }

    @Override
    public void storeMessageSent(long seqNum, ByteBuffer message) {
        storeSent(null, seqNum, true, message, null);
    }

    @Override
    public void storeNextIncomingSeqNum(long nextIncomingSeqNum) {
        incomingSeqNum.set(nextIncomingSeqNum);
        queue.nextIncomingSeqNum(nextIncomingSeqNum);
    }

    @Override
    public void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) {
        outgoingSeqNum.set(nextOutgoingSeqNum);
        queue.nextOutgoingSeqNum(nextOutgoingSeqNum);
    }

    @Override
    public void resetSequenceNumbers() {
        incomingSeqNum.set(1);
        outgoingSeqNum.set(1);
        queue.reset();
    }

    @Override
    public long getIncomingSeqNum() {
        return incomingSeqNum.get();
    }

    @Override
    public long getOutgoingSeqNum() {
        return outgoingSeqNum.get();
    }

    @Override
    public long getNextOutgoingSeqNum() {
        return outgoingSeqNum.getAndIncrement();
    }

    @Override
    public void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) {
        writer.find(startSequenceNumber, stopSequenceNumber, consumer);
    }

    @Override
    public boolean filter(MessageType messageType, ByteBuffer message) {
        return store.filter(messageType, message);
    }

    @Override
    public long getPendingWrites() {
        return queue.getStoreBacklog().getPending();
    }

    @Override
    public long getLostWrites() {
        return queue.getLostMessages() + writer.getLostMessages();
    }

    @Override
    public String getShortName() {
        return store.getShortName();
    }

    @Override
    public boolean isUnderlyingStorageResourceAvailable() {
        return store.isUnderlyingStorageResourceAvailable();
    }

    @Override
    public String getUnderlyingStorageResourceDescription() {
        return store.getUnderlyingStorageResourceDescription();
    }

    @Override
    public Optional<String> getStorageIdentity() {
        return store.getStorageIdentity();
    }

    @Override
    public void onSessionMeters(FixSessionsMonitoringContext meters) {
        store.onSessionMeters(meters);
    }

    @Override
    public FixSessionMessagesStore start() {
        writer.start();
        incomingSeqNum.set(store.getIncomingSeqNum());
        outgoingSeqNum.set(store.getOutgoingSeqNum());
        return this;
    }

    @Override
    public FixSessionMessagesStore stop(Deadline stopDeadline) {
        writer.stop(stopDeadline);
        return this;
    }

    @Override
    public boolean isStarted() {
        return writer.isStarted();
    }
}
