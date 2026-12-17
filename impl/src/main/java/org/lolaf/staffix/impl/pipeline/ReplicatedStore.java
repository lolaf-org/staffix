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
package org.lolaf.staffix.impl.pipeline;

import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;

import java.nio.ByteBuffer;
import java.util.Optional;

/**
 * A replicated session's store: each write is applied to the session's store, then replicated. Reads go straight to the
 * store.
 */
public final class ReplicatedStore implements FixSessionMessagesStore {

    private final FixSessionMessagesStore store;
    private final SessionReplication replication;

    /**
     * @param store       the session's store, guarded: it never throws a storage failure, so every write is replicated
     * @param replication what replicates the session
     */
    public ReplicatedStore(FixSessionMessagesStore store, SessionReplication replication) {
        this.store = store;
        this.replication = replication;
    }

    /**
     * {@link #storeMessageSent(long, ByteBuffer)} with the message's type, which the replication needs to tell the
     * messages it may leave unencrypted.
     */
    void storeMessageSent(MessageType messageType, long outgoingSeqNum, ByteBuffer message) {
        storeAndReplicate(messageType, outgoingSeqNum, message);
    }

    @Override
    public void storeMessageSent(long outgoingSeqNum, ByteBuffer message) {
        storeAndReplicate(null, outgoingSeqNum, message);
    }

    /**
     * The store may consume the message; the replication is handed it as it came.
     */
    private void storeAndReplicate(@Nullable MessageType messageType, long outgoingSeqNum, ByteBuffer message) {
        int position = message.position();
        int limit = message.limit();
        store.storeMessageSent(outgoingSeqNum, message);
        message.limit(limit).position(position);
        replication.messageStored(messageType, outgoingSeqNum, message);
    }

    void awaitReplicated() {
        replication.awaitReplicated();
    }

    @Override
    public void storeNextIncomingSeqNum(long nextIncomingSeqNum) {
        store.storeNextIncomingSeqNum(nextIncomingSeqNum);
        replication.nextIncomingSeqNumStored(nextIncomingSeqNum);
    }

    @Override
    public void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) {
        store.storeNextOutgoingSeqNum(nextOutgoingSeqNum);
        replication.nextOutgoingSeqNumStored(nextOutgoingSeqNum);
    }

    @Override
    public void resetSequenceNumbers() {
        store.resetSequenceNumbers();
        replication.resetStored();
    }

    @Override
    public void onSessionMeters(FixSessionsMonitoringContext meters) {
        store.onSessionMeters(meters);
        replication.onSessionMeters(meters);
    }

    @Override
    public FixSessionMessagesStore start() {
        store.start();
        replication.onStarted(this);
        return this;
    }

    @Override
    public FixSessionMessagesStore stop(Deadline stopDeadline) {
        replication.stop();
        store.stop(stopDeadline);
        return this;
    }

    @Override
    public boolean isStarted() {
        return store.isStarted();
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
    public long getPendingWrites() {
        return store.getPendingWrites();
    }

    @Override
    public long getLostWrites() {
        return store.getLostWrites();
    }

    @Override
    public boolean filter(MessageType messageType, ByteBuffer message) {
        return store.filter(messageType, message);
    }

    @Override
    public long getIncomingSeqNum() {
        return store.getIncomingSeqNum();
    }

    @Override
    public long getOutgoingSeqNum() {
        return store.getOutgoingSeqNum();
    }

    @Override
    public long getNextOutgoingSeqNum() {
        return store.getNextOutgoingSeqNum();
    }

    @Override
    public void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) {
        store.find(startSequenceNumber, stopSequenceNumber, consumer);
    }
}
