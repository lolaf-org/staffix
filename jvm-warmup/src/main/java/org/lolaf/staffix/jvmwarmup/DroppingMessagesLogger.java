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
package org.lolaf.staffix.jvmwarmup;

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

/**
 * Asks for every message and event, and drops them. It takes batches, so that any messages pipeline accepts it.
 */
final class DroppingMessagesLogger extends Startable.VoidStartable<FixMessagesLogger> implements FixMessagesLogger {

    static final String INSTANCE_ID = "jvm-warmup-dropping";

    @Override
    public Logger getLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry,
                            Probes probes) {
        return new DroppingLogger();
    }

    @Override
    public String getInstanceId() {
        return INSTANCE_ID;
    }

    static final class Settings implements FixMessagesLoggerSettings {

        @Override
        public String getInstanceId() {
            return INSTANCE_ID;
        }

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
            return new DroppingMessagesLogger();
        }
    }

    private static final class DroppingLogger extends Startable.VoidStartable<Logger> implements BatchingLogger {

        @Override
        public boolean isLoggingIncoming() {
            return true;
        }

        @Override
        public boolean isLoggingOutgoing() {
            return true;
        }

        @Override
        public boolean isLoggingEvents() {
            return true;
        }

        @Override
        public void logIncoming(UTCTime logTime, MessageType messageType, ByteBuffer message) {
            // dropped
        }

        @Override
        public void logOutgoing(UTCTime logTime, MessageType messageType, ByteBuffer message) {
            // dropped
        }

        @Override
        public void logEvent(UTCTime eventTime, String event) {
            // dropped
        }

        @Override
        public void logEvents(LogEvent[] logEvents, int eventsCount) {
            // dropped
        }
    }
}
