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
package org.lolaf.staffix.stores.loggers.core;

import lombok.RequiredArgsConstructor;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger.LogEvent;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.LogObfuscator;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * A message logger that accumulates and writes in batches.
 *
 * <p>A write per message would put a syscall on the message path, so the trade is a bounded delay before a
 * message reaches the log against not paying for it inline.
 */
public abstract class MessagesCoreBatchingLogger extends MessagesCoreLogger {

    protected MessagesCoreBatchingLogger(FixMessagesLoggerSettings settings, ObjectRegistry objects) {
        super(settings, objects);
    }

    @Override
    public Logger getLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry,
                            Probes probes) {
        return getLoggers().computeIfAbsent(fixSessionId, sid -> new BatchingLoggerWrapperImpl(
                fixSessionId, instanciateLogger(fixEngineId, fixInstanceId, fixSessionId, messageTypeRegistry), getMessageTypeFilter(), getObfuscators(), this::cleanupLoggerFromCache));
    }

    @Override
    public abstract BatchingLogger instanciateLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry);

    private static class BatchingLoggerWrapperImpl extends LoggerWrapperImpl implements BatchingLogger {

        private final BatchingLogger wrappedBatchingLogger;

        public BatchingLoggerWrapperImpl(FixSessionId fixSessionId, BatchingLogger wrappedLogger, LoggedMessageFilter messageTypeFilter,
                                         List<LogObfuscator> obfuscators, BiConsumer<FixSessionId, Logger> onStopped) {
            super(fixSessionId, wrappedLogger, messageTypeFilter, obfuscators, onStopped);
            this.wrappedBatchingLogger = wrappedLogger;
        }

        @Override
        public void logEvents(LogEvent[] logEvents, int eventsCount) throws LoggingException {
            wrappedBatchingLogger.logEvents(obfuscate(logEvents, eventsCount), eventsCount);
        }

        private LogEvent[] obfuscate(LogEvent[] logEvents, int eventsCount) {
            LogEvent[] obfuscated = logEvents;
            for (int i = 0; i < eventsCount; i++) {
                ByteBuffer message = logEvents[i].getMessage();
                ByteBuffer obfuscatedMessage = obfuscateLogIfNeeded(message, logEvents[i].getMessageType());
                if (obfuscatedMessage != message) {
                    if (obfuscated == logEvents) {
                        obfuscated = Arrays.copyOf(logEvents, logEvents.length);
                    }
                    obfuscated[i] = new ObfuscatedLogEvent(logEvents[i], obfuscatedMessage);
                }
            }
            return obfuscated;
        }
    }

    /**
     * An event whose obfuscator returned another buffer than the event's own, which the event cannot be given.
     */
    @RequiredArgsConstructor
    private static final class ObfuscatedLogEvent implements LogEvent {

        private final LogEvent event;
        private final ByteBuffer message;

        @Override
        public UTCTime getLogTime() {
            return event.getLogTime();
        }

        @Override
        public MessageType getMessageType() {
            return event.getMessageType();
        }

        @Override
        public ByteBuffer getMessage() {
            return message;
        }

        @Override
        public LogEventType getLogEventType() {
            return event.getLogEventType();
        }

        @Override
        public LogEvent asImmutable() {
            ByteBuffer copy = ByteBuffer.allocate(message.remaining()).put(message.duplicate()).flip();
            return new ObfuscatedLogEvent(event.asImmutable(), copy);
        }
    }
}