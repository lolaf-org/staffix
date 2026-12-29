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

import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger.LogEvent;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.LogObfuscator;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.mockito.ArgumentCaptor;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestMessagesCoreBatchingLogger {

    private static final FixSessionId SESSION = FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
    private static final MessageType LOGON = MessageType.of("A", true);
    private static final MessageType HEARTBEAT = MessageType.of("0", true);
    private static final String LOGON_MESSAGE = "8=FIX.4.4\u00019=40\u000135=A\u0001554=PASSWORD\u0001553=USERNAME\u000110=249\u0001";
    private static final String MASKED_LOGON_MESSAGE = "8=FIX.4.4\u00019=40\u000135=A\u0001554=********\u0001553=********\u000110=249\u0001";
    private static final String HEARTBEAT_MESSAGE = "8=FIX.4.4\u00019=5\u000135=0\u000110=163\u0001";

    private final List<BatchingLogger> instantiated;
    private boolean loggingOutgoing;

    TestMessagesCoreBatchingLogger() {
        this.instantiated = new ArrayList<>();
        this.loggingOutgoing = true;
    }

    private static FixMessagesLogger.Logger sessionLogger(MessagesCoreBatchingLogger logger) {
        return logger.getLogger("engine", "test", SESSION, mock(MessageTypeRegistry.class), mock(Probes.class));
    }

    private static LogEvent event(MessageType messageType, String message) {
        return new TestingLogEvent(messageType, ByteBuffer.wrap(message.getBytes(StandardCharsets.US_ASCII)), LogEventType.INCOMING_MSG);
    }

    private static String text(ByteBuffer message) {
        return StandardCharsets.US_ASCII.decode(message.duplicate()).toString();
    }

    @Test
    void handsTheSessionABatchingLogger() {
        MessagesCoreBatchingLogger logger = batchingLogger(List.of());
        FixMessagesLogger.Logger first = sessionLogger(logger);

        assertThat(first).isInstanceOf(BatchingLogger.class);
        assertThat(sessionLogger(logger)).isSameAs(first);
        assertThat(instantiated).hasSize(1);
    }

    @Test
    void forwardsABatchToTheSessionsLogger() throws FixMessagesLogger.LoggingException {
        LogEvent[] batch = {event(HEARTBEAT, HEARTBEAT_MESSAGE), event(HEARTBEAT, HEARTBEAT_MESSAGE), null};

        ((BatchingLogger) sessionLogger(batchingLogger(List.of()))).logEvents(batch, 2);

        verify(instantiated.get(0)).logEvents(batch, 2);
    }

    @Test
    void handsASessionStartedAgainANewLogger() {
        MessagesCoreBatchingLogger logger = batchingLogger(List.of());
        FixMessagesLogger.Logger first = sessionLogger(logger);
        first.start();
        first.stop(Deadline.of(Duration.ofSeconds(1)));

        assertThat(sessionLogger(logger)).isNotSameAs(first);
        assertThat(instantiated).hasSize(2);
    }

    @Test
    void masksTheLogonCredentialsOfABatch() throws FixMessagesLogger.LoggingException {
        LogEvent[] batch = {event(LOGON, LOGON_MESSAGE), event(HEARTBEAT, HEARTBEAT_MESSAGE)};
        BatchingLogger sessionLogger = (BatchingLogger) sessionLogger(
                batchingLogger(List.of(PasswordObfuscator.getInstance(), UsernameObfuscator.getInstance())));

        sessionLogger.logEvents(batch, 2);

        verify(instantiated.get(0)).logEvents(batch, 2);
        assertThat(text(batch[0].getMessage())).isEqualTo(MASKED_LOGON_MESSAGE);
        assertThat(text(batch[1].getMessage())).isEqualTo(HEARTBEAT_MESSAGE);
    }

    @Test
    void logsTheBufferAnObfuscatorReturnsInsteadOfTheEventsOwn() throws FixMessagesLogger.LoggingException {
        ByteBuffer masked = ByteBuffer.wrap(MASKED_LOGON_MESSAGE.getBytes(StandardCharsets.US_ASCII));
        LogEvent logon = event(LOGON, LOGON_MESSAGE);
        LogEvent heartbeat = event(HEARTBEAT, HEARTBEAT_MESSAGE);
        LogEvent[] batch = {heartbeat, logon};
        BatchingLogger sessionLogger = (BatchingLogger) sessionLogger(batchingLogger(List.of(new CopyingObfuscator(masked))));

        sessionLogger.logEvents(batch, 2);

        ArgumentCaptor<LogEvent[]> logged = ArgumentCaptor.forClass(LogEvent[].class);
        verify(instantiated.get(0)).logEvents(logged.capture(), eq(2));
        assertThat(logged.getValue()[0]).isSameAs(heartbeat);
        assertThat(logged.getValue()[1].getMessage()).isSameAs(masked);
        assertThat(logged.getValue()[1].getMessageType()).isEqualTo(LOGON);
        assertThat(logged.getValue()[1].getLogEventType()).isEqualTo(LogEventType.INCOMING_MSG);
        assertThat(text(logged.getValue()[1].asImmutable().getMessage())).isEqualTo(MASKED_LOGON_MESSAGE);
        assertThat(batch).containsExactly(heartbeat, logon);
    }

    @Test
    void leavesOutOfABatchWhatTheFilterExcludes() throws FixMessagesLogger.LoggingException {
        LogEvent logon = event(LOGON, LOGON_MESSAGE);
        LogEvent[] batch = {event(HEARTBEAT, HEARTBEAT_MESSAGE), logon, event(HEARTBEAT, HEARTBEAT_MESSAGE)};
        BatchingLogger sessionLogger = (BatchingLogger) sessionLogger(
                batchingLogger(List.of(), (messageType, eventType) -> messageType.equals(HEARTBEAT)));

        sessionLogger.logEvents(batch, 3);
        sessionLogger.logEvents(new LogEvent[]{event(HEARTBEAT, HEARTBEAT_MESSAGE)}, 1);

        assertThat(loggedBatch(1)).containsExactly(logon);
    }

    @Test
    void leavesOutOfABatchTheDirectionThatIsNotLogged() throws FixMessagesLogger.LoggingException {
        loggingOutgoing = false;
        LogEvent received = event(HEARTBEAT, HEARTBEAT_MESSAGE);
        LogEvent sent = new TestingLogEvent(HEARTBEAT, received.getMessage(), LogEventType.OUTGOING_MSG);

        ((BatchingLogger) sessionLogger(batchingLogger(List.of()))).logEvents(new LogEvent[]{sent, received}, 2);

        assertThat(loggedBatch(1)).containsExactly(received);
    }

    private List<LogEvent> loggedBatch(int expectedCount) throws FixMessagesLogger.LoggingException {
        ArgumentCaptor<LogEvent[]> logged = ArgumentCaptor.forClass(LogEvent[].class);
        verify(instantiated.get(0)).logEvents(logged.capture(), eq(expectedCount));
        return Arrays.asList(logged.getValue()).subList(0, expectedCount);
    }

    private MessagesCoreBatchingLogger batchingLogger(List<LogObfuscator> obfuscators) {
        return batchingLogger(obfuscators, LoggedMessageFilter.NONE);
    }

    private MessagesCoreBatchingLogger batchingLogger(List<LogObfuscator> obfuscators, LoggedMessageFilter filter) {
        Map<String, Object> byName = new LinkedHashMap<>();
        obfuscators.forEach(obfuscator -> byName.put("obfuscator-" + byName.size(), obfuscator));
        List<ObjectRef<LogObfuscator>> refs = byName.keySet().stream()
                .map(name -> ObjectRef.of(name, LogObfuscator.class))
                .collect(Collectors.toList());
        byName.put("filter", filter);
        return new MessagesCoreBatchingLogger(new TestingSettings(refs), ObjectRegistry.of(byName)) {
            @Override
            public BatchingLogger instanciateLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId,
                                                    MessageTypeRegistry messageTypeRegistry) {
                BatchingLogger sessionLogger = mock(BatchingLogger.class);
                when(sessionLogger.isLoggingIncoming()).thenReturn(true);
                when(sessionLogger.isLoggingOutgoing()).thenReturn(loggingOutgoing);
                instantiated.add(sessionLogger);
                return sessionLogger;
            }

            @Override
            protected void startMe() {
                // nothing to do
            }

            @Override
            protected void stopMe(Deadline stopDeadline) {
                // nothing to do
            }
        };
    }

    private static class TestingSettings implements FixMessagesLoggerSettings {

        private final List<ObjectRef<LogObfuscator>> obfuscators;

        TestingSettings(List<ObjectRef<LogObfuscator>> obfuscators) {
            this.obfuscators = obfuscators;
        }

        @Override
        public String getInstanceId() {
            return "test";
        }

        @Override
        public List<ObjectRef<LogObfuscator>> getLogObfuscators() {
            return obfuscators;
        }

        @Override
        public ObjectRef<LoggedMessageFilter> getMessageFilter() {
            return ObjectRef.of("filter", LoggedMessageFilter.class);
        }
    }

    private static class CopyingObfuscator implements LogObfuscator {

        private final ByteBuffer masked;

        CopyingObfuscator(ByteBuffer masked) {
            this.masked = masked;
        }

        @Override
        public boolean isForMessageType(MessageType messageType) {
            return messageType.equals(LOGON);
        }

        @Override
        public ByteBuffer obfuscate(ByteBuffer fixMessageToObfuscate) {
            return masked;
        }
    }

    private static class TestingLogEvent implements LogEvent {

        private final MessageType messageType;
        private final ByteBuffer message;
        private final LogEventType logEventType;

        TestingLogEvent(MessageType messageType, ByteBuffer message, LogEventType logEventType) {
            this.logEventType = logEventType;
            this.messageType = messageType;
            this.message = message;
        }

        @Override
        public UTCTime getLogTime() {
            return UTCTime.ImmutableTimeImpl.from(1_000, 0);
        }

        @Override
        public MessageType getMessageType() {
            return messageType;
        }

        @Override
        public ByteBuffer getMessage() {
            return message;
        }

        @Override
        public LogEventType getLogEventType() {
            return logEventType;
        }

        @Override
        public LogEvent asImmutable() {
            return this;
        }
    }
}
