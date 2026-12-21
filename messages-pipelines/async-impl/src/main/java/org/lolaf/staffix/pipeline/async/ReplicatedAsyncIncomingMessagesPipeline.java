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

import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;
import java.util.function.BiPredicate;

/**
 * Queues the sequence number expected next, then replicates it.
 */
final class ReplicatedAsyncIncomingMessagesPipeline extends AsyncIncomingMessagesPipeline {

    private final SessionReplication replication;

    ReplicatedAsyncIncomingMessagesPipeline(AsyncSessionStore store, SessionQueue queue, FixMessagesLogger.Logger logger,
                                            BiPredicate<MessageType, LogEventType> loggerFilter, SessionReplication replication) {
        super(store, queue, logger, loggerFilter);
        this.replication = replication;
    }

    @Override
    public void onApplicationMessageHandled(MessageType messageType, long nextIncomingSeqNum, UTCTime receivedAt, ByteBuffer message) {
        super.onApplicationMessageHandled(messageType, nextIncomingSeqNum, receivedAt, message);
        replication.nextIncomingSeqNumStored(nextIncomingSeqNum);
    }

    @Override
    public void storeNextIncomingSeqNum(long nextIncomingSeqNum) {
        super.storeNextIncomingSeqNum(nextIncomingSeqNum);
        replication.nextIncomingSeqNumStored(nextIncomingSeqNum);
    }
}
