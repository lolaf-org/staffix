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

import org.lolaf.staffix.api.ha.FixEngineHa.ReplicatingStore;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.time.Clock;

import java.nio.ByteBuffer;

/**
 * As {@link DirectOutgoingMessagesPipeline}, the store also replicating the message, which needs its type.
 */
class AsyncReplicatedDirectOutgoingMessagesPipeline extends DirectOutgoingMessagesPipeline {

    final ReplicatingStore replicatingStore;

    AsyncReplicatedDirectOutgoingMessagesPipeline(ReplicatingStore store, FixMessagesLogger.Logger logger, Clock clock) {
        super(store, logger, clock);
        this.replicatingStore = store;
    }

    @Override
    void storeMessage(MessageType messageType, long seqNum, ByteBuffer message) {
        replicatingStore.storeMessageSent(messageType, seqNum, message);
    }
}
