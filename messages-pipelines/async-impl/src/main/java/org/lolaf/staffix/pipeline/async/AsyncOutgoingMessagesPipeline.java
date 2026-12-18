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
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.impl.pipeline.OutgoingMessagesPipeline;

import java.nio.ByteBuffer;
import java.util.function.BiPredicate;

/**
 * Queues each message once, for the store and the logger together, when it is on the socket.
 */
class AsyncOutgoingMessagesPipeline implements OutgoingMessagesPipeline {

    final QueuedStore store;
    private final SessionQueue queue;
    private final FixMessagesLogger.Logger logger;
    private final BiPredicate<MessageType, LogEventType> loggerFilter;
    private final Clock clock;

    AsyncOutgoingMessagesPipeline(QueuedStore store, SessionQueue queue, FixMessagesLogger.Logger logger,
                                  BiPredicate<MessageType, LogEventType> loggerFilter, Clock clock) {
        this.store = store;
        this.queue = queue;
        this.logger = logger;
        this.loggerFilter = loggerFilter;
        this.clock = clock;
    }

    @Override
    public void afterWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        queueSent(messageType, seqNum, message, logTime(messageType));
    }

    @Override
    public void afterFailedWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        queueSent(messageType, seqNum, message, null);
    }

    @Override
    public void withoutConnection(MessageType messageType, long seqNum, ByteBuffer message) {
        queueSent(messageType, seqNum, message, null);
    }

    @Override
    public void beforeTimedWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        afterWrite(messageType, seqNum, message);
    }

    @Override
    public void afterResend(MessageType messageType, ByteBuffer message) {
        if (isLogged(messageType)) {
            queue.logged(QueueEntryType.SENT_MESSAGE, messageType, clock.now(), message);
        }
    }

    @Override
    public boolean isLoggingOutgoing() {
        return logger.isLoggingOutgoing();
    }

    /**
     * @param loggedAt the time to log the message with; null not to log it
     */
    void queueSent(MessageType messageType, long seqNum, ByteBuffer message, @Nullable UTCTime loggedAt) {
        store.storeSent(messageType, seqNum, isKept(messageType, message), message, loggedAt);
    }

    final @Nullable UTCTime logTime(MessageType messageType) {
        return isLogged(messageType) ? clock.now() : null;
    }

    final boolean isKept(MessageType messageType, ByteBuffer message) {
        if (!messageType.isStorable()) {
            return false;
        }
        int position = message.position();
        int limit = message.limit();
        boolean filtered = store.filter(messageType, message);
        message.limit(limit).position(position);
        return !filtered;
    }

    private boolean isLogged(MessageType messageType) {
        return logger.isLoggingOutgoing() && !loggerFilter.test(messageType, LogEventType.OUTGOING_MSG);
    }
}
