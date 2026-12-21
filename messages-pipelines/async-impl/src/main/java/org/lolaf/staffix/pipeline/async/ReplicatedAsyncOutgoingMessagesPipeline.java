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
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;
import java.util.function.BiPredicate;

/**
 * Queues each message once it is on the socket, then replicates it without waiting for the follower.
 */
class ReplicatedAsyncOutgoingMessagesPipeline extends AsyncOutgoingMessagesPipeline {

    final SessionReplication replication;

    ReplicatedAsyncOutgoingMessagesPipeline(AsyncSessionStore store, SessionQueue queue, FixMessagesLogger.Logger logger,
                                            BiPredicate<MessageType, LogEventType> loggerFilter, Clock clock,
                                            SessionReplication replication) {
        super(store, queue, logger, loggerFilter, clock);
        this.replication = replication;
    }

    /**
     * Queued before it is replicated, so that a snapshot, which waits for the store to have what was queued, covers
     * what the replication skips.
     */
    @Override
    void queueSent(MessageType messageType, long seqNum, ByteBuffer message, @Nullable UTCTime loggedAt) {
        boolean kept = isKept(messageType, message);
        store.storeSent(messageType, seqNum, kept, message, loggedAt);
        if (kept) {
            replication.messageStored(messageType, seqNum, message);
        } else {
            replication.nextOutgoingSeqNumStored(seqNum + 1);
        }
    }
}
