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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.LogObfuscator;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TestMessagesCoreLogger {

    FixMessagesLogger.Logger testLogger;
    FixMessagesLogger.Logger coreLogger;
    UTCTime time;
    MessageType messageType;
    LoggedMessageFilter testFilter;

    @BeforeEach
    void setup() {
        messageType = MessageType.of("A", true);
        time = new UTCTime() {
            @Override
            public long getEpochSeconds() {
                return 1234;
            }

            @Override
            public int getNanosOfSecond() {
                return 12345;
            }

            @Override
            public boolean isImmutable() {
                return true;
            }

            @Override
            public UTCTime asImmutable() {
                return this;
            }
        };
        testLogger = mock(FixMessagesLogger.Logger.class);
        testFilter = mock(LoggedMessageFilter.class);
        when(testFilter.excludes(messageType, FixMessagesLogger.LogEventType.INCOMING_MSG)).thenReturn(false);
        when(testFilter.excludes(messageType, FixMessagesLogger.LogEventType.OUTGOING_MSG)).thenReturn(false);
        FixMessagesLoggerSettings settings = new FixMessagesLoggerSettings() {

            @Override
            public String getInstanceId() {
                return "test";
            }

            @Override
            public List<ObjectRef<LogObfuscator>> getLogObfuscators() {
                return List.of(ObjectRef.of("password", LogObfuscator.class), ObjectRef.of("username", LogObfuscator.class));
            }

            @Override
            public ObjectRef<LoggedMessageFilter> getMessageFilter() {
                return ObjectRef.of("filter", LoggedMessageFilter.class);
            }
        };
        ObjectRegistry objects = ObjectRegistry.of(Map.of("password", PasswordObfuscator.getInstance(),
                "username", UsernameObfuscator.getInstance(), "filter", testFilter));
        MessagesCoreLogger logger = new MessagesCoreLogger(settings, objects) {
            @Override
            public Logger instanciateLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry) {
                return testLogger;
            }

            @Override
            protected void startMe() throws StartStopException {
                // nothing to do
            }

            @Override
            protected void stopMe(Deadline stopDeadline) throws StartStopException {
                // nothing to do
            }
        };

        FixSessionId sessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
        coreLogger = logger.getLogger("engine", "test", sessionId, mock(MessageTypeRegistry.class), mock(Probes.class));
    }

    /**
     * What the session's fail-safe wrapper and the async pipeline check before skipping or holding log calls: answered
     * by the wrapper's own defaults, a logger whose endpoint is down was always taken as up.
     */
    @Test
    void reportsTheWrappedLoggersResource() {
        when(testLogger.isUnderlyingStorageResourceAvailable()).thenReturn(false);
        when(testLogger.getUnderlyingStorageResourceDescription()).thenReturn("http://collector:4318/v1/logs");
        when(testLogger.getShortName()).thenReturn("OTLP");

        assertThat(coreLogger.isUnderlyingStorageResourceAvailable()).isFalse();
        assertThat(coreLogger.getUnderlyingStorageResourceDescription()).isEqualTo("http://collector:4318/v1/logs");
        assertThat(coreLogger.getShortName()).isEqualTo("OTLP");
    }

    @Test
    void testObfuscation() throws FixMessagesLogger.LoggingException {
        String message = "8=FIX.4.49=8335=A34=198=0108=30141=Y554=PASSWORD553=USERNAME10=249";
        String messageExpected = "8=FIX.4.49=8335=A34=198=0108=30141=Y554=********553=********10=249";

        coreLogger.logIncoming(time, messageType, ByteBuffer.wrap(message.getBytes()));

        verify(testLogger).logIncoming(time, messageType, ByteBuffer.wrap(messageExpected.getBytes()));

        coreLogger.logOutgoing(time, messageType, ByteBuffer.wrap(message.getBytes()));

        verify(testLogger).logOutgoing(time, messageType, ByteBuffer.wrap(messageExpected.getBytes()));
    }

    @Test
    void testFiltering() throws FixMessagesLogger.LoggingException {
        String message = "8=FIX.4.49=8335=A34=198=0108=30141=Y554=PASSWORD553=USERNAME10=249";

        MessageType rejected = MessageType.of("A", true);
        when(testFilter.excludes(rejected, FixMessagesLogger.LogEventType.INCOMING_MSG)).thenReturn(true);
        when(testFilter.excludes(rejected, FixMessagesLogger.LogEventType.OUTGOING_MSG)).thenReturn(true);

        coreLogger.logIncoming(time, rejected, ByteBuffer.wrap(message.getBytes()));

        verify(testLogger, never()).logIncoming(any(), any(), any());

        coreLogger.logOutgoing(time, rejected, ByteBuffer.wrap(message.getBytes()));

        verify(testLogger, never()).logOutgoing(any(), any(), any());

        MessageType nonRejected = MessageType.of("B", true);

        coreLogger.logIncoming(time, nonRejected, ByteBuffer.wrap(message.getBytes()));
        verify(testLogger).logIncoming(any(), any(), any());

        coreLogger.logOutgoing(time, nonRejected, ByteBuffer.wrap(message.getBytes()));
        verify(testLogger).logOutgoing(any(), any(), any());
    }

}