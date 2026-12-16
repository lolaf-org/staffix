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
import lombok.Getter;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;

/**
 * A replicated session's own store, and how far a snapshot may read it. The store's outgoing seqnum runs ahead: a
 * message has its seqnum before it is stored, and a snapshot reading up to one not stored yet would skip it for good.
 * Written from the session's thread, read by the snapshots.
 */
final class SnapshotStore {

    private static final long UNKNOWN = -1;

    @Getter(AccessLevel.PACKAGE)
    private final FixSessionMessagesStore store;
    private volatile long lastStoredSeqNum;

    SnapshotStore(FixSessionMessagesStore store) {
        this.store = store;
        this.lastStoredSeqNum = UNKNOWN;
    }

    /**
     * False until {@link #onStarted()}: a snapshot taken before would end short of what the store holds.
     */
    boolean isReadable() {
        return store.isStarted() && lastStoredSeqNum != UNKNOWN;
    }

    /**
     * The last outgoing seqnum the store holds, 0 for none, whether it kept the message or only its seqnum.
     */
    long getLastStoredSeqNum() {
        return lastStoredSeqNum;
    }

    /**
     * The store started, before the session numbers a message.
     */
    void onStarted() {
        lastStoredSeqNum = store.getOutgoingSeqNum() - 1;
    }

    /**
     * Called once the store holds the seqnum and before it is replicated, so a snapshot covers whatever it skips in the
     * replication log.
     */
    void onStored(long outgoingSeqNum) {
        lastStoredSeqNum = outgoingSeqNum;
    }

    void onReset() {
        lastStoredSeqNum = 0;
    }
}
