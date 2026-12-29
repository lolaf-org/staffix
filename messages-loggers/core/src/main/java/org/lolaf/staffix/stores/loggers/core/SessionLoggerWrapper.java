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
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger.LogEvent;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.logging.FixMessagesLogger.Logger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LoggingException;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.LogObfuscator;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;
import java.util.function.BiConsumer;

/**
 * Applies the message filter and the obfuscators of a message logger's settings to the loggers of its sessions.
 */
public final class SessionLoggerWrapper {

    private final LogObfuscator[] obfuscators;
    private final LoggedMessageFilter messageFilter;

    /**
     * A wrapper for the loggers of every session.
     *
     * @param settings names the filter and the obfuscators
     * @param objects  gives what the settings name
     */
    public SessionLoggerWrapper(FixMessagesLoggerSettings settings, ObjectRegistry objects) {
        this.obfuscators = settings.getLogObfuscators().stream().map(objects::get).toArray(LogObfuscator[]::new);
        this.messageFilter = objects.getOptional(settings.getMessageFilter()).orElse(LoggedMessageFilter.NONE);
    }

    /**
     * Wraps a session's logger, in a {@link BatchingLogger} when it is one.
     *
     * @param fixSessionId the session
     * @param logger       what logs the messages that are left, masked
     * @param onStopped    called with the wrapper once it is stopped
     * @return the logger to hand to the session
     */
    public Logger wrap(FixSessionId fixSessionId, Logger logger, BiConsumer<FixSessionId, Logger> onStopped) {
        return logger instanceof BatchingLogger
                ? new WrappedBatchingLogger(fixSessionId, (BatchingLogger) logger, onStopped)
                : new WrappedLogger(fixSessionId, logger, onStopped);
    }

    private ByteBuffer obfuscate(ByteBuffer message, MessageType messageType) {
        ByteBuffer obfuscated = message;
        for (LogObfuscator obfuscator : obfuscators) {
            if (obfuscator.isForMessageType(messageType)) {
                int position = obfuscated.position();
                obfuscated = obfuscator.obfuscate(obfuscated);
                obfuscated.position(position);
            }
        }
        return obfuscated;
    }

    private class WrappedLogger extends AbstractLogger {

        private final Logger logger;
        private final BiConsumer<FixSessionId, Logger> onStopped;

        WrappedLogger(FixSessionId fixSessionId, Logger logger, BiConsumer<FixSessionId, Logger> onStopped) {
            super(logger.isLoggingIncoming(), logger.isLoggingOutgoing(), logger.isLoggingEvents(), fixSessionId);
            this.logger = logger;
            this.onStopped = onStopped;
        }

        @Override
        public void logIncoming(UTCTime logTime, MessageType messageType, ByteBuffer message) throws LoggingException {
            if (!messageFilter.excludes(messageType, LogEventType.INCOMING_MSG)) {
                logger.logIncoming(logTime, messageType, obfuscate(message, messageType));
            }
        }

        @Override
        public void logOutgoing(UTCTime logTime, MessageType messageType, ByteBuffer message) throws LoggingException {
            if (!messageFilter.excludes(messageType, LogEventType.OUTGOING_MSG)) {
                logger.logOutgoing(logTime, messageType, obfuscate(message, messageType));
            }
        }

        @Override
        public void logEvent(UTCTime eventTime, String event) throws LoggingException {
            logger.logEvent(eventTime, event);
        }

        @Override
        public void logEvent(UTCTime eventTime, String event, Object... params) throws LoggingException {
            logger.logEvent(eventTime, event, params);
        }

        @Override
        protected void stopMe(Deadline stopDeadline) throws StartStopException {
            try {
                logger.stop(stopDeadline);
            } finally {
                onStopped.accept(getFixSessionId(), this);
            }
        }

        @Override
        protected void startMe() throws StartStopException {
            logger.start();
        }

        @Override
        public boolean isStarted() {
            return logger.isStarted();
        }

        @Override
        public void onSessionMeters(FixSessionsMonitoringContext meters) {
            logger.onSessionMeters(meters);
        }

        @Override
        public String getShortName() {
            return logger.getShortName();
        }

        @Override
        public boolean isUnderlyingStorageResourceAvailable() {
            return logger.isUnderlyingStorageResourceAvailable();
        }

        @Override
        public String getUnderlyingStorageResourceDescription() {
            return logger.getUnderlyingStorageResourceDescription();
        }
    }

    private final class WrappedBatchingLogger extends WrappedLogger implements BatchingLogger {

        private final BatchingLogger batchingLogger;
        private LogEvent[] loggedEvents;

        WrappedBatchingLogger(FixSessionId fixSessionId, BatchingLogger logger, BiConsumer<FixSessionId, Logger> onStopped) {
            super(fixSessionId, logger, onStopped);
            this.batchingLogger = logger;
            this.loggedEvents = new LogEvent[0];
        }

        @Override
        public void logEvents(LogEvent[] logEvents, int eventsCount) throws LoggingException {
            if (loggedEvents.length < logEvents.length) {
                loggedEvents = new LogEvent[logEvents.length];
            }
            int loggedCount = 0;
            for (int i = 0; i < eventsCount; i++) {
                if (isLogged(logEvents[i])) {
                    loggedEvents[loggedCount++] = obfuscate(logEvents[i]);
                }
            }
            if (loggedCount > 0) {
                batchingLogger.logEvents(loggedEvents, loggedCount);
            }
        }

        private boolean isLogged(LogEvent event) {
            LogEventType type = event.getLogEventType();
            boolean directionLogged = type == LogEventType.INCOMING_MSG ? isLoggingIncoming() : isLoggingOutgoing();
            return directionLogged && !messageFilter.excludes(event.getMessageType(), type);
        }

        private LogEvent obfuscate(LogEvent event) {
            ByteBuffer message = event.getMessage();
            ByteBuffer obfuscated = SessionLoggerWrapper.this.obfuscate(message, event.getMessageType());
            return obfuscated == message ? event : new ObfuscatedLogEvent(event, obfuscated);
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
