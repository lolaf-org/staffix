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
import org.lolaf.staffix.api.time.Clock;

import java.nio.ByteBuffer;
import java.util.function.BiPredicate;

/**
 * Queues, logs included, and replicates each message before the socket write, which waits for the follower to have
 * it. Logging it then costs nothing, its entry being written for the store anyway; its log time is earlier than its
 * departure by the wait.
 */
final class SyncReplicatedAsyncOutgoingMessagesPipeline extends ReplicatedAsyncOutgoingMessagesPipeline {

    SyncReplicatedAsyncOutgoingMessagesPipeline(AsyncSessionStore store, SessionQueue queue, FixMessagesLogger.Logger logger,
                                                BiPredicate<MessageType, LogEventType> loggerFilter, Clock clock,
                                                SessionReplication replication) {
        super(store, queue, logger, loggerFilter, clock, replication);
    }

    @Override
    public void beforeWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        queueSent(messageType, seqNum, message, logTime(messageType));
    }

    @Override
    public void awaitReplicated() {
        replication.awaitReplicated();
    }

    @Override
    public void afterWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        // queued and logged before the write
    }

    /**
     * The message is in the log already, so the event of the failure follows it.
     */
    @Override
    public void afterFailedWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        // queued before the write
    }

    @Override
    public void beforeTimedWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        beforeWrite(messageType, seqNum, message);
        awaitReplicated();
    }
}
