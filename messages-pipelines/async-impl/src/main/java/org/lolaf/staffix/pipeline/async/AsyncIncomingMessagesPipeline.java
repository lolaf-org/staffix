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

import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.pipeline.IncomingMessagesPipeline;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;
import java.util.function.BiPredicate;

/**
 * Queues each application message once, with the sequence number expected next.
 */
class AsyncIncomingMessagesPipeline implements IncomingMessagesPipeline {

    private final AsyncSessionStore store;
    private final SessionQueue queue;
    private final FixMessagesLogger.Logger logger;
    private final BiPredicate<MessageType, LogEventType> loggerFilter;

    AsyncIncomingMessagesPipeline(AsyncSessionStore store, SessionQueue queue, FixMessagesLogger.Logger logger,
                                  BiPredicate<MessageType, LogEventType> loggerFilter) {
        this.store = store;
        this.queue = queue;
        this.logger = logger;
        this.loggerFilter = loggerFilter;
    }

    @Override
    public void onApplicationMessageHandled(MessageType messageType, long nextIncomingSeqNum, UTCTime receivedAt, ByteBuffer message) {
        if (isLogged(messageType)) {
            store.storeReceived(messageType, nextIncomingSeqNum, receivedAt, message);
        } else {
            store.storeNextIncomingSeqNum(nextIncomingSeqNum);
        }
    }

    @Override
    public void log(MessageType messageType, UTCTime receivedAt, ByteBuffer message) {
        if (isLogged(messageType)) {
            queue.logged(QueueEntryType.RECEIVED_MESSAGE, messageType, receivedAt, message);
        }
    }

    @Override
    public void storeNextIncomingSeqNum(long nextIncomingSeqNum) {
        store.storeNextIncomingSeqNum(nextIncomingSeqNum);
    }

    private boolean isLogged(MessageType messageType) {
        return logger.isLoggingIncoming() && !loggerFilter.test(messageType, LogEventType.INCOMING_MSG);
    }
}
