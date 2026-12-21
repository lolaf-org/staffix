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

import lombok.experimental.Delegate;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.ha.FixEngineHa;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;

import java.nio.ByteBuffer;

/**
 * A replicated session's store, with what its pipeline does itself for each message: store it, then tell the
 * replication its type.
 */
final class ReplicatingTestStore implements FixSessionMessagesStore {

    @Delegate
    private final FixSessionMessagesStore replicatedStore;
    private final FixSessionMessagesStore store;
    private final SessionReplication replication;

    private ReplicatingTestStore(FixSessionMessagesStore store, SessionReplication replication) {
        this.replicatedStore = replication.getStore();
        this.store = store;
        this.replication = replication;
    }

    static ReplicatingTestStore of(FixEngineHa ha, FixSessionSettings settings, FixSessionMessagesStore store, Probes probes) {
        return new ReplicatingTestStore(store, ha.newReplication(settings, store, probes));
    }

    void storeMessageSent(MessageType messageType, long outgoingSeqNum, ByteBuffer message) {
        store.storeMessageSent(outgoingSeqNum, message.duplicate());
        replication.messageStored(messageType, outgoingSeqNum, message);
    }

    void awaitReplicated() {
        replication.awaitReplicated();
    }
}
