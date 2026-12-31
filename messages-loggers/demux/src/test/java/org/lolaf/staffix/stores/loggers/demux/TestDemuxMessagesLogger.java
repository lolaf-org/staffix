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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger.LogEvent;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.logging.FixMessagesLogger.Logger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LoggingException;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.LogObfuscator;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.stores.loggers.core.PasswordObfuscator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class TestDemuxMessagesLogger {

    private final Probes probes = mock(Probes.class);

    private FixSessionId fixSessionId;
    private MessageType messageType;
    private MessageTypeRegistry messageTypeRegistry;
    private UTCTime now;
    private ByteBuffer message;

    @BeforeEach
    void before() {
        fixSessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
        messageType = MessageType.of("A", false);
        messageTypeRegistry = mock(MessageTypeRegistry.class);
        now = UTCTime.of(Instant.now());
        message = ByteBuffer.wrap("body".getBytes());
    }

    /**
     * Wraps each provided per-session {@link Logger} behind a mocked {@link FixMessagesLogger} and builds a
     * {@link DemuxMessagesLogger} that demultiplexes to them.
     */
    private DemuxMessagesLogger demuxWith(Logger... wrapped) {
        return demuxWith(DemuxMessagesLoggerSettings.builder(), wrapped);
    }

    private DemuxMessagesLogger demuxWith(DemuxMessagesLoggerSettings.DemuxMessagesLoggerSettingsBuilder<?, ?> builder, Logger... wrapped) {
        builder.instanceId("demux");
        for (Logger w : wrapped) {
            FixMessagesLogger outer = mock(FixMessagesLogger.class);
            when(outer.getLogger(any(), any(), any(), any(), any())).thenReturn(w);
            builder.demuxedLogger(settingsOf(outer));
        }
        return new DemuxMessagesLogger(builder.build(), ObjectRegistry.of(Map.of(
                "password", PasswordObfuscator.getInstance(),
                "noLogons", (LoggedMessageFilter) (type, eventType) -> type.equals(messageType))));
    }

    private static <T extends Logger> T loggingEverything(Class<T> type) {
        T logger = mock(type);
        when(logger.isLoggingIncoming()).thenReturn(true);
        when(logger.isLoggingOutgoing()).thenReturn(true);
        when(logger.isLoggingEvents()).thenReturn(true);
        return logger;
    }

    private static String readWhole(ByteBuffer message) {
        byte[] bytes = new byte[message.remaining()];
        message.get(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    /**
     * A logger that reads the messages it is given to their end, as the file and SLF4J ones do.
     */
    private static BatchingLogger readingInto(List<String> read) throws LoggingException {
        BatchingLogger logger = loggingEverything(BatchingLogger.class);
        doAnswer(call -> read.add(readWhole(call.getArgument(2)))).when(logger).logIncoming(any(), any(), any());
        doAnswer(call -> read.add(readWhole(call.getArgument(2)))).when(logger).logOutgoing(any(), any(), any());
        doAnswer(call -> {
            LogEvent[] events = call.getArgument(0);
            for (int i = 0; i < call.<Integer>getArgument(1); i++) {
                read.add(readWhole(events[i].getMessage()));
            }
            return null;
        }).when(logger).logEvents(any(), anyInt());
        return logger;
    }

    private static LogEvent receivedEvent(MessageType messageType, String message) {
        ByteBuffer buffer = ByteBuffer.wrap(message.getBytes(StandardCharsets.US_ASCII));
        LogEvent event = mock(LogEvent.class);
        when(event.getMessageType()).thenReturn(messageType);
        when(event.getLogEventType()).thenReturn(LogEventType.INCOMING_MSG);
        when(event.getMessage()).thenReturn(buffer);
        return event;
    }

    private static FixMessagesLoggerSettings settingsOf(FixMessagesLogger logger) {
        FixMessagesLoggerSettings settings = mock(FixMessagesLoggerSettings.class);
        when(settings.instance(any())).thenReturn(logger);
        return settings;
    }

    private Logger getCompositeLogger(DemuxMessagesLogger demux) {
        return demux.getLogger("engine", "fixInstanceId", fixSessionId, messageTypeRegistry, probes);
    }

    @Test
    void testGetInstanceId() {
        DemuxMessagesLogger demux = demuxWith(mock(Logger.class));
        assertThat(demux.getInstanceId()).isEqualTo("demux");
    }

    @Test
    void testStartAndStopDelegateToWrappedLoggers() {
        FixMessagesLogger logger1 = mock(FixMessagesLogger.class);
        FixMessagesLogger logger2 = mock(FixMessagesLogger.class);
        DemuxMessagesLogger demux = new DemuxMessagesLogger(DemuxMessagesLoggerSettings.builder()
                .instanceId("demux")
                .demuxedLogger(settingsOf(logger1))
                .demuxedLogger(settingsOf(logger2))
                .build(), ObjectRegistry.empty());

        demux.start();
        verify(logger1).start();
        verify(logger2).start();

        Deadline deadline = Deadline.immediate();
        demux.stop(deadline);
        verify(logger1).stop(deadline);
        verify(logger2).stop(deadline);
    }

    @Test
    void testGetLoggerReturnsPlainLoggerWhenNotAllBatching() {
        DemuxMessagesLogger demux = demuxWith(mock(Logger.class), mock(BatchingLogger.class));
        Logger composite = getCompositeLogger(demux);
        assertThat(composite).isNotInstanceOf(BatchingLogger.class);
    }

    @Test
    void testGetLoggerReturnsBatchingLoggerWhenAllBatching() {
        DemuxMessagesLogger demux = demuxWith(mock(BatchingLogger.class), mock(BatchingLogger.class));
        Logger composite = getCompositeLogger(demux);
        assertThat(composite).isInstanceOf(BatchingLogger.class);
    }

    @Test
    void everyLoggerGetsTheWholeMessage() throws LoggingException {
        List<String> read = new ArrayList<>();
        Logger composite = getCompositeLogger(demuxWith(readingInto(read), readingInto(read)));

        composite.logIncoming(now, messageType, ByteBuffer.wrap("received".getBytes()));
        composite.logOutgoing(now, messageType, ByteBuffer.wrap("sent".getBytes()));
        ((BatchingLogger) composite).logEvents(new LogEvent[]{receivedEvent(messageType, "first"), receivedEvent(messageType, "second")}, 2);

        assertThat(read).containsExactly("received", "received", "sent", "sent", "first", "second", "first", "second");
    }

    @Test
    void itsOwnObfuscatorsMaskWhatEveryLoggerGets() throws LoggingException {
        MessageType logon = MessageType.of("A", true);
        List<String> read = new ArrayList<>();
        Logger composite = getCompositeLogger(demuxWith(DemuxMessagesLoggerSettings.builder()
                .logObfuscator(ObjectRef.of("password", LogObfuscator.class)), readingInto(read), readingInto(read)));

        composite.logIncoming(now, logon, ByteBuffer.wrap("35=A\u0001554=secret\u0001".getBytes()));
        ((BatchingLogger) composite).logEvents(new LogEvent[]{receivedEvent(logon, "35=A\u0001554=secret\u0001")}, 1);

        assertThat(read).hasSize(4).containsOnly("35=A\u0001554=******\u0001");
    }

    @Test
    void itsOwnFilterLeavesMessagesOutOfEveryLogger() throws LoggingException {
        List<String> read = new ArrayList<>();
        Logger composite = getCompositeLogger(demuxWith(DemuxMessagesLoggerSettings.builder()
                .messageFilter(ObjectRef.of("noLogons", LoggedMessageFilter.class)), readingInto(read), readingInto(read)));

        composite.logIncoming(now, messageType, message);
        composite.logOutgoing(now, messageType, message);
        ((BatchingLogger) composite).logEvents(
                new LogEvent[]{receivedEvent(messageType, "logon"), receivedEvent(MessageType.of("0", false), "heartbeat")}, 2);

        assertThat(read).containsExactly("heartbeat", "heartbeat");
    }

    @Test
    void whatItIsSetNotToLogIsLoggedByNone() {
        Logger composite = getCompositeLogger(demuxWith(DemuxMessagesLoggerSettings.builder()
                .logIncoming(false).logOutgoing(false).logEvents(false), loggingEverything(Logger.class)));

        assertThat(composite.isLoggingIncoming()).isFalse();
        assertThat(composite.isLoggingOutgoing()).isFalse();
        assertThat(composite.isLoggingEvents()).isFalse();
    }

    @Test
    void testLogIncomingRoutedOnlyToIncomingLoggers() throws LoggingException {
        Logger incoming = mock(Logger.class);
        when(incoming.isLoggingIncoming()).thenReturn(true);
        Logger nonIncoming = mock(Logger.class);
        when(nonIncoming.isLoggingIncoming()).thenReturn(false);

        Logger composite = getCompositeLogger(demuxWith(incoming, nonIncoming));
        composite.logIncoming(now, messageType, message);

        verify(incoming).logIncoming(now, messageType, message);
        verify(nonIncoming, never()).logIncoming(any(), any(), any());
    }

    @Test
    void testLogOutgoingRoutedOnlyToOutgoingLoggers() throws LoggingException {
        Logger outgoing = mock(Logger.class);
        when(outgoing.isLoggingOutgoing()).thenReturn(true);
        Logger nonOutgoing = mock(Logger.class);
        when(nonOutgoing.isLoggingOutgoing()).thenReturn(false);

        Logger composite = getCompositeLogger(demuxWith(outgoing, nonOutgoing));
        composite.logOutgoing(now, messageType, message);

        verify(outgoing).logOutgoing(now, messageType, message);
        verify(nonOutgoing, never()).logOutgoing(any(), any(), any());
    }

    @Test
    void testLogEventRoutedOnlyToEventsLoggers() throws LoggingException {
        Logger events = mock(Logger.class);
        when(events.isLoggingEvents()).thenReturn(true);
        Logger nonEvents = mock(Logger.class);
        when(nonEvents.isLoggingEvents()).thenReturn(false);

        Logger composite = getCompositeLogger(demuxWith(events, nonEvents));
        composite.logEvent(now, "an event");

        verify(events).logEvent(now, "an event");
        verify(nonEvents, never()).logEvent(any(), any());
    }

    @Test
    void testLogEventWithParamsRoutedOnlyToEventsLoggers() throws LoggingException {
        Logger events = mock(Logger.class);
        when(events.isLoggingEvents()).thenReturn(true);
        Logger nonEvents = mock(Logger.class);
        when(nonEvents.isLoggingEvents()).thenReturn(false);

        Logger composite = getCompositeLogger(demuxWith(events, nonEvents));
        composite.logEvent(now, "an event %s", "param");

        verify(events).logEvent(now, "an event %s", "param");
        verify(nonEvents, never()).logEvent(any(), any(), any());
    }

    @Test
    void testIsLoggingFlagsAreOredAcrossWrappedLoggers() {
        Logger incomingOnly = mock(Logger.class);
        when(incomingOnly.isLoggingIncoming()).thenReturn(true);
        Logger outgoingOnly = mock(Logger.class);
        when(outgoingOnly.isLoggingOutgoing()).thenReturn(true);

        Logger composite = getCompositeLogger(demuxWith(incomingOnly, outgoingOnly));

        assertThat(composite.isLoggingIncoming()).isTrue();
        assertThat(composite.isLoggingOutgoing()).isTrue();
        assertThat(composite.isLoggingEvents()).isFalse();
    }

    @Test
    void testIsLoggingFlagsAllFalseWhenNoneLog() {
        Logger composite = getCompositeLogger(demuxWith(mock(Logger.class), mock(Logger.class)));

        assertThat(composite.isLoggingIncoming()).isFalse();
        assertThat(composite.isLoggingOutgoing()).isFalse();
        assertThat(composite.isLoggingEvents()).isFalse();
    }

    @Test
    void testLogIncomingCallsAllIncomingLoggersAndRethrowsOnFailure() throws LoggingException {
        Logger failing = mock(Logger.class);
        when(failing.isLoggingIncoming()).thenReturn(true);
        doThrow(new LoggingException()).when(failing).logIncoming(any(), any(), any());
        Logger succeeding = mock(Logger.class);
        when(succeeding.isLoggingIncoming()).thenReturn(true);

        Logger composite = getCompositeLogger(demuxWith(failing, succeeding));

        assertThatThrownBy(() -> composite.logIncoming(now, messageType, message))
                .isInstanceOf(LoggingException.class);

        // even though the first logger failed, the second must still have been invoked
        verify(succeeding).logIncoming(now, messageType, message);
    }

    @Test
    void testIsUnderlyingStorageResourceAvailableRequiresAllAvailable() {
        Logger available = mock(Logger.class);
        when(available.isUnderlyingStorageResourceAvailable()).thenReturn(true);
        Logger unavailable = mock(Logger.class);
        when(unavailable.isUnderlyingStorageResourceAvailable()).thenReturn(false);

        assertThat(getCompositeLogger(demuxWith(available, available)).isUnderlyingStorageResourceAvailable()).isTrue();
        assertThat(getCompositeLogger(demuxWith(available, unavailable)).isUnderlyingStorageResourceAvailable()).isFalse();
    }

    @Test
    void theShortNamesAndResourceDescriptionsAreJoined() {
        Logger first = mock(Logger.class);
        when(first.getUnderlyingStorageResourceDescription()).thenReturn("fileA");
        when(first.getShortName()).thenReturn("file");
        Logger second = mock(Logger.class);
        when(second.getUnderlyingStorageResourceDescription()).thenReturn("fileB");
        when(second.getShortName()).thenReturn("SLF4J");

        Logger composite = getCompositeLogger(demuxWith(first, second));
        assertThat(composite.getUnderlyingStorageResourceDescription()).isEqualTo("fileA, fileB");
        assertThat(composite.getShortName()).isEqualTo("file, SLF4J");
    }

    @Test
    void testCompositeStartStopDelegatesToWrappedLoggers() {
        Logger first = mock(Logger.class);
        Logger second = mock(Logger.class);
        Logger composite = getCompositeLogger(demuxWith(first, second));

        composite.start();
        verify(first).start();
        verify(second).start();

        Deadline deadline = Deadline.immediate();
        composite.stop(deadline);
        verify(first).stop(deadline);
        verify(second).stop(deadline);
    }

    @Test
    void testBatchingLoggerLogEventsDelegatesToAllBatchingLoggers() throws LoggingException {
        BatchingLogger first = loggingEverything(BatchingLogger.class);
        BatchingLogger second = loggingEverything(BatchingLogger.class);
        Logger composite = getCompositeLogger(demuxWith(first, second));
        assertThat(composite).isInstanceOf(BatchingLogger.class);

        LogEvent[] events = new LogEvent[]{receivedEvent(messageType, "body")};
        ((BatchingLogger) composite).logEvents(events, 1);

        verify(first).logEvents(events, 1);
        verify(second).logEvents(events, 1);
    }

    @Test
    void testGetLoggerForwardsArgumentsToWrappedLoggers() {
        Logger wrapped = mock(Logger.class);
        FixMessagesLogger outer = mock(FixMessagesLogger.class, RETURNS_DEEP_STUBS);
        when(outer.getLogger(any(), any(), any(), any(), any())).thenReturn(wrapped);
        DemuxMessagesLogger demux = new DemuxMessagesLogger(DemuxMessagesLoggerSettings.builder()
                .instanceId("demux")
                .demuxedLogger(settingsOf(outer))
                .build(), ObjectRegistry.empty());

        demux.getLogger("engine", "fixInstanceId", fixSessionId, messageTypeRegistry, probes);

        verify(outer).getLogger("engine", "fixInstanceId", fixSessionId, messageTypeRegistry, probes);
    }

    @Test
    void theTestCoversEveryLoggerItWrapsAndNamesTheOnesThatFail() throws Exception {
        Deadline deadline = Deadline.unlimited();
        FixMessagesLogger nothingToTest = mock(FixMessagesLogger.class);
        FixMessagesLogger working = mock(FixMessagesLogger.class);
        when(working.test(any())).thenReturn(Optional.of("reached"));
        FixMessagesLogger failing = mock(FixMessagesLogger.class);
        when(failing.test(any())).thenThrow(new IOException("refused"));

        assertThat(demuxOf(nothingToTest).test(deadline)).isEmpty();
        assertThat(demuxOf(nothingToTest, working).test(deadline)).contains("demuxedLoggers[1]: reached");
        DemuxMessagesLogger withFailures = demuxOf(failing, working, failing);
        assertThatThrownBy(() -> withFailures.test(deadline)).isInstanceOf(IOException.class)
                .hasMessage("demuxedLoggers[0]: java.io.IOException: refused; demuxedLoggers[2]: java.io.IOException: refused");
    }

    @Test
    void aLoggerThatHangsLeavesTheirShareOfTheTimeToTheOthers() throws Exception {
        List<Duration> timesLeft = new ArrayList<>();
        FixMessagesLogger hanging = mock(FixMessagesLogger.class);
        when(hanging.test(any())).thenAnswer(invocation -> {
            Duration timeLeft = invocation.<Deadline>getArgument(0).getRemainingTime();
            timesLeft.add(timeLeft);
            Thread.sleep(timeLeft.toMillis());
            throw new IOException("no answer");
        });
        FixMessagesLogger last = mock(FixMessagesLogger.class);
        when(last.test(any())).thenAnswer(invocation -> {
            timesLeft.add(invocation.<Deadline>getArgument(0).getRemainingTime());
            return Optional.of("reached");
        });

        assertThatThrownBy(() -> demuxOf(hanging, last).test(Deadline.of(Duration.ofMillis(600)))).hasMessage("demuxedLoggers[0]: java.io.IOException: no answer");

        assertThat(timesLeft).hasSize(2).allSatisfy(timeLeft -> assertThat(timeLeft).isBetween(Duration.ofMillis(150), Duration.ofMillis(300)));
    }

    private static DemuxMessagesLogger demuxOf(FixMessagesLogger... wrapped) {
        DemuxMessagesLoggerSettings.DemuxMessagesLoggerSettingsBuilder<?, ?> settings = DemuxMessagesLoggerSettings.builder();
        for (FixMessagesLogger logger : wrapped) {
            settings.demuxedLogger(settingsOf(logger));
        }
        return new DemuxMessagesLogger(settings.build(), ObjectRegistry.empty());
    }
}
