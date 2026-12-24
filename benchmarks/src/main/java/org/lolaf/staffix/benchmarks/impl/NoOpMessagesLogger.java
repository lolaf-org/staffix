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
package org.lolaf.staffix.benchmarks.impl;

import lombok.RequiredArgsConstructor;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.LogObfuscator;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Drops every message, so that only what is in front of it is measured. It counts them, so that a benchmark can check
 * that they were all logged.
 */
public class NoOpMessagesLogger extends Startable.SimpleStartable<FixMessagesLogger> implements FixMessagesLogger {

    private final Queue<SessionLogger> loggers;

    public NoOpMessagesLogger() {
        this.loggers = new ConcurrentLinkedQueue<>();
    }

    /**
     * Builds the logger itself rather than through the SPI, which only knows the loggers shipped as modules.
     */
    public FixMessagesLoggerSettings settings() {
        return new Settings(this);
    }

    /**
     * Exact once the sessions and their pipeline have stopped.
     */
    public long getLoggedMessages() {
        return loggers.stream().mapToLong(logger -> logger.loggedMessages).sum();
    }

    @Override
    public Logger getLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId,
                            MessageTypeRegistry messageTypeRegistry, Probes probes) {
        SessionLogger logger = new SessionLogger();
        loggers.add(logger);
        return logger;
    }

    @Override
    public String getInstanceId() {
        return FixMessagesLoggerSettings.DEFAULT_INSTANCE_ID;
    }

    @Override
    protected void startMe() {
        // nothing to do
    }

    @Override
    protected void stopMe(Deadline stopDeadline) {
        // nothing to do
    }

    @RequiredArgsConstructor
    private static class Settings implements FixMessagesLoggerSettings {

        private final NoOpMessagesLogger logger;

        @Override
        public List<ObjectRef<LogObfuscator>> getLogObfuscators() {
            return List.of();
        }

        @Override
        public ObjectRef<LoggedMessageFilter> getMessageFilter() {
            return null;
        }

        @Override
        public FixMessagesLogger instance(ObjectRegistry objects) {
            return logger;
        }

        @Override
        public String getInstanceId() {
            return logger.getInstanceId();
        }
    }

    private static class SessionLogger extends Startable.VoidStartable<Logger> implements BatchingLogger {

        private long loggedMessages;

        @Override
        public void logIncoming(UTCTime logTime, MessageType messageType, ByteBuffer message) {
            loggedMessages++;
        }

        @Override
        public void logOutgoing(UTCTime logTime, MessageType messageType, ByteBuffer message) {
            loggedMessages++;
        }

        @Override
        public void logEvents(LogEvent[] logEvents, int eventsCount) {
            loggedMessages += eventsCount;
        }

        @Override
        public void logEvent(UTCTime eventTime, String event) {
            // nothing to do
        }

        @Override
        public boolean isLoggingOutgoing() {
            return true;
        }

        @Override
        public boolean isLoggingIncoming() {
            return true;
        }

        @Override
        public boolean isLoggingEvents() {
            return true;
        }
    }
}
