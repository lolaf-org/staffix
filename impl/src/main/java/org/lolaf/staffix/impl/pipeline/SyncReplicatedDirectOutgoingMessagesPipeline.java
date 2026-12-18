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

import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.time.Clock;

import java.nio.ByteBuffer;

/**
 * Stores, so replicates, before the message goes out, so that the follower has it before the peer does. The log, which
 * the follower does not need, still comes after the write.
 *
 * <p>A message with no connection is not waited for: the peer cannot get it before a Logon, whose own wait covers it.
 */
class SyncReplicatedDirectOutgoingMessagesPipeline extends ReplicatedDirectOutgoingMessagesPipeline {

    SyncReplicatedDirectOutgoingMessagesPipeline(FixSessionMessagesStore store, SessionReplication replication,
                                                 FixMessagesLogger.Logger logger, Clock clock) {
        super(store, replication, logger, clock);
    }

    @Override
    public void beforeWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        store(messageType, seqNum, message);
    }

    @Override
    public void awaitReplicated() {
        replication.awaitReplicated();
    }

    @Override
    public void afterWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        log(messageType, message);
    }

    @Override
    public void afterFailedWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        // stored before the write
    }

    @Override
    public void beforeTimedWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        store(messageType, seqNum, message);
        awaitReplicated();
        log(messageType, message);
    }
}
