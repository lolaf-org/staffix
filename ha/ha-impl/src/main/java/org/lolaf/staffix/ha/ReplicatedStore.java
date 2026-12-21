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
package org.lolaf.staffix.ha;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Delegate;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;

import java.nio.ByteBuffer;

/**
 * A replicated session's store: each write is replicated once stored, never before, so that a snapshot reading the store
 * covers what it skips in the replication log.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
final class ReplicatedStore implements FixSessionMessagesStore {

    @Delegate(excludes = Replicated.class)
    private final FixSessionMessagesStore store;
    private final FixSessionReplication replication;

    /**
     * The store may consume the message; the replication is handed it as it came.
     */
    @Override
    public void storeMessageSent(long outgoingSeqNum, ByteBuffer message) {
        int position = message.position();
        int limit = message.limit();
        store.storeMessageSent(outgoingSeqNum, message);
        replication.messageStored(null, outgoingSeqNum, message.limit(limit).position(position));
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
        replication.onStoreStarted();
        return this;
    }

    @Override
    public FixSessionMessagesStore stop(Deadline stopDeadline) {
        replication.stop();
        store.stop(stopDeadline);
        return this;
    }

    private interface Replicated {

        void storeMessageSent(long outgoingSeqNum, ByteBuffer message);

        void storeNextIncomingSeqNum(long nextIncomingSeqNum);

        void storeNextOutgoingSeqNum(long nextOutgoingSeqNum);

        void resetSequenceNumbers();

        void onSessionMeters(FixSessionsMonitoringContext meters);

        FixSessionMessagesStore start();

        FixSessionMessagesStore stop(Deadline stopDeadline);
    }
}
