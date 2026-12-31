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
package org.lolaf.staffix.stores.loggers.demux;

import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.stores.loggers.core.AbstractLogger;
import org.lolaf.staffix.stores.loggers.core.SessionLoggerWrapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Fans every message out to several loggers, so a session can log to a file and to a collector without either
 * knowing about the other.
 */
public class DemuxMessagesLogger extends Startable.SimpleStartable<FixMessagesLogger> implements FixMessagesLogger {

    private final DemuxMessagesLoggerSettings settings;
    private final SessionLoggerWrapper wrapper;
    private final List<FixMessagesLogger> loggers;

    protected DemuxMessagesLogger(DemuxMessagesLoggerSettings settings, ObjectRegistry objects) {
        this.settings = settings;
        this.wrapper = new SessionLoggerWrapper(settings, objects);
        this.loggers = settings.getDemuxedLoggers().stream().map(logger -> logger.instance(objects)).collect(Collectors.toList());
    }

    @Override
    public String getInstanceId() {
        return settings.getInstanceId();
    }

    @Override
    public Optional<String> test(Deadline deadline) throws Exception {
        List<String> working = new ArrayList<>();
        List<String> failing = new ArrayList<>();
        for (int i = 0; i < loggers.size(); i++) {
            String name = "demuxedLoggers[" + i + "]: ";
            try {
                loggers.get(i).test(deadline.fromRemainingTime(1d / (loggers.size() - i))).ifPresent(tried -> working.add(name + tried));
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                failing.add(name + e);
            }
        }
        if (!failing.isEmpty()) {
            throw new IOException(String.join("; ", failing));
        }
        return working.isEmpty() ? Optional.empty() : Optional.of(String.join("; ", working));
    }

    @Override
    protected void startMe() throws StartStopException {
        loggers.forEach(Startable::start);
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        loggers.forEach(l -> l.stop(stopDeadline));
    }

    @Override
    public Logger getLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry,
                            Probes probes) {
        List<Logger> sessionLoggers = loggers.stream()
                .map(l -> l.getLogger(fixEngineId, fixInstanceId, fixSessionId, messageTypeRegistry, probes))
                .collect(Collectors.toList());
        Logger demuxLogger = sessionLoggers.stream().allMatch(BatchingLogger.class::isInstance)
                ? new BatchingLoggerImpl(settings, fixSessionId, sessionLoggers)
                : new LoggerImpl(settings, fixSessionId, sessionLoggers);
        return wrapper.wrap(fixSessionId, demuxLogger, (sid, stopped) -> { });
    }

    private static class BatchingLoggerImpl extends LoggerImpl implements BatchingLogger {

        private final BatchingLogger[] batchingLoggers;
        private int[] messagePositions;

        BatchingLoggerImpl(DemuxMessagesLoggerSettings settings, FixSessionId fixSessionId, List<Logger> sessionLoggers) {
            super(settings, fixSessionId, sessionLoggers);
            this.batchingLoggers = sessionLoggers.toArray(BatchingLogger[]::new);
            this.messagePositions = new int[0];
        }

        @Override
        public void logEvents(LogEvent[] logEvents, int eventsCount) throws LoggingException {
            if (messagePositions.length < eventsCount) {
                messagePositions = new int[logEvents.length];
            }
            for (int i = 0; i < eventsCount; i++) {
                messagePositions[i] = logEvents[i].getMessage().position();
            }
            for (BatchingLogger l : batchingLoggers) {
                for (int i = 0; i < eventsCount; i++) {
                    logEvents[i].getMessage().position(messagePositions[i]);
                }
                l.logEvents(logEvents, eventsCount);
            }
        }
    }

    /**
     * Gives each logger the message from its start, as the one before may have read it to its end.
     */
    private static class LoggerImpl extends AbstractLogger {
        private final Logger[] loggers;
        private final Logger[] incomingLoggers;
        private final Logger[] outgoingLoggers;
        private final Logger[] eventsLoggers;

        LoggerImpl(DemuxMessagesLoggerSettings settings, FixSessionId fixSessionId, List<Logger> sessionLoggers) {
            super(settings.isLogIncoming() && sessionLoggers.stream().anyMatch(Logger::isLoggingIncoming),
                    settings.isLogOutgoing() && sessionLoggers.stream().anyMatch(Logger::isLoggingOutgoing),
                    settings.isLogEvents() && sessionLoggers.stream().anyMatch(Logger::isLoggingEvents), fixSessionId);
            this.loggers = sessionLoggers.toArray(Logger[]::new);
            this.incomingLoggers = sessionLoggers.stream().filter(Logger::isLoggingIncoming).toArray(Logger[]::new);
            this.outgoingLoggers = sessionLoggers.stream().filter(Logger::isLoggingOutgoing).toArray(Logger[]::new);
            this.eventsLoggers = sessionLoggers.stream().filter(Logger::isLoggingEvents).toArray(Logger[]::new);
        }

        @Override
        public void onSessionMeters(FixSessionsMonitoringContext meters) {
            for (Logger l : loggers) {
                l.onSessionMeters(meters);
            }
        }

        @Override
        public String getShortName() {
            return Arrays.stream(loggers).map(Logger::getShortName).collect(Collectors.joining(", "));
        }

        @Override
        public boolean isUnderlyingStorageResourceAvailable() {
            return Arrays.stream(loggers).allMatch(Logger::isUnderlyingStorageResourceAvailable);
        }

        @Override
        public String getUnderlyingStorageResourceDescription() {
            return Arrays.stream(loggers).map(Logger::getUnderlyingStorageResourceDescription)
                    .collect(Collectors.joining(", "));
        }

        @Override
        public void logIncoming(UTCTime logTime, MessageType messageType, ByteBuffer message) throws LoggingException {
            LoggingException ex = null;
            int position = message.position();
            for (Logger l : incomingLoggers) {
                try {
                    l.logIncoming(logTime, messageType, message.position(position));
                } catch (LoggingException e) {
                    ex = e;
                }
            }
            if (ex != null) {
                throw ex;
            }
        }

        @Override
        public void logOutgoing(UTCTime logTime, MessageType messageType, ByteBuffer message) throws LoggingException {
            LoggingException ex = null;
            int position = message.position();
            for (Logger l : outgoingLoggers) {
                try {
                    l.logOutgoing(logTime, messageType, message.position(position));
                } catch (LoggingException e) {
                    ex = e;
                }
            }
            if (ex != null) {
                throw ex;
            }
        }

        @Override
        public void logEvent(UTCTime eventTime, String event) throws LoggingException {
            LoggingException ex = null;
            for (Logger l : eventsLoggers) {
                try {
                    l.logEvent(eventTime, event);
                } catch (LoggingException e) {
                    ex = e;
                }
            }
            if (ex != null) {
                throw ex;
            }
        }

        @Override
        public void logEvent(UTCTime eventTime, String event, Object... params) throws LoggingException {
            LoggingException ex = null;
            for (Logger l : eventsLoggers) {
                try {
                    l.logEvent(eventTime, event, params);
                } catch (LoggingException e) {
                    ex = e;
                }
            }
            if (ex != null) {
                throw ex;
            }
        }

        @Override
        protected void startMe() throws StartStopException {
            for (Logger l : loggers) {
                l.start();
            }
        }

        @Override
        protected void stopMe(Deadline stopDeadline) throws StartStopException {
            for (Logger l : loggers) {
                l.stop(stopDeadline);
            }
        }
    }

    public static class DemuxMessagesLoggerFactoryImpl implements ComponentFactory<FixMessagesLogger, DemuxMessagesLoggerSettings> {

        @Override
        public FixMessagesLogger newInstance(DemuxMessagesLoggerSettings settings, ObjectRegistry objects) {
            return new DemuxMessagesLogger(settings, objects);
        }

        @Override
        public Class<DemuxMessagesLoggerSettings> getSettingsClass() {
            return DemuxMessagesLoggerSettings.class;
        }
    }
}