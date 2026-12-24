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
package org.lolaf.staffix.impl;

import lombok.Getter;
import lombok.Setter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.betty.api.io.IOSession;
import org.lolaf.betty.api.io.IOWorkersGroup;
import org.lolaf.betty.api.settings.IOWorkersGroupSettings;
import org.lolaf.betty.api.settings.IOSettings;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixInitiator;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.codec.FixFieldsDecoderMapper;
import org.lolaf.staffix.api.codec.FixMessageDecoder;
import org.lolaf.staffix.api.fields.FieldLocation;
import org.lolaf.staffix.api.fields.FieldType;
import org.lolaf.staffix.api.fields.FieldsRegistry;
import org.lolaf.staffix.api.fields.FixField;
import org.lolaf.staffix.api.msg.DecodedFixMessage;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.*;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.fix44.encoders.EmailEncoder;
import org.lolaf.staffix.fix44.encoders.MarketDataRequestRejectEncoder;
import org.lolaf.staffix.fix44.fields.Subject;
import org.lolaf.staffix.fix44.msg.MessageTypes;
import org.lolaf.staffix.impl.session.FixSessionImpl;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;

import java.io.EOFException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TestFixMessagesSending extends AbstractFixTests {

    /**
     * A tag inside the user defined range, see {@link FixField#isUserDefined(int)}. Named rather than repeated so
     * that the two ends of the exchange below - the encoder adding it and the decoder mapping it - cannot drift.
     */
    private static final int USER_DEFINED_TAG = 5001;

    @Override
    void setupMessageDecoders(ConnectorType connectorType) {
        super.setupMessageDecoders(connectorType);
        Map<MessageType, FixMessageDecoder> targetMap = connectorType.select(initiatorMessageDecoders, acceptorMessageDecoders);
        FixMessageDecoder mdr = spy(new TestMarketDataRequestRejectDecoder());
        targetMap.put(mdr.getMessageType(), mdr);

        when(getFixApplication(connectorType).setup(any(), any(), any()))
                .thenReturn(List.of(mdr, getDecoder(testMessageType, connectorType)));
    }

    @Test
    void testSendMessageWithUserDefinedField() {
        setupInitiatorSessionSettings(s ->
                s.validationSettings(FixSessionSettings.ValidationSettings.builder()
                        .allowUserDefinedFields(true)
                        .build()).build());

        logonClient();

        MarketDataRequestRejectEncoder e = fixAcceptorSession.newEncoder(MarketDataRequestRejectEncoder.class).begin()
                .addInt(FixField.of(USER_DEFINED_TAG, FieldType.INT, FieldLocation.TRAILER), 1234);

        fixAcceptorSession.send(e, null);

        TestMarketDataRequestRejectDecoder decoder = (TestMarketDataRequestRejectDecoder) getDecoder(MessageTypes.MarketDataRequestReject, ConnectorType.INITIATOR);

        await().untilAsserted(() -> verify(decoder).onDecoded(any(), eq(false), eq(false)));
        assertThat(decoder.userDefinedFieldReceived).isEqualTo(1234);
        verify(fixInitiatorApplication, never()).onMessageReject(any(), any(), anyInt(), anyLong(), anyInt(), any());

    }

    /**
     * A message sent on a session that has never been connected is not lost: it consumes an outgoing sequence number
     * and is persisted, so once the counterparty finally logs on it notices the gap, asks for a resend, and receives
     * the message flagged {@code PossDupFlag(43)=Y}.
     * <p>
     * The sending side is started on its own, with nothing to connect to, so that {@code send} takes the
     * {@code NO_CONNECTED_SESSION} path rather than writing to a socket - {@code ioSession} is assigned on TCP
     * connection, not on logon, so merely suppressing the Logon would not be enough. The session is reached through
     * {@link FixSessionRegistry} of its engine, which it enters when its control starts managing it, well before any
     * connection.
     */
    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void testSendOffLineSessionMessage(ConnectorType connectorType) {
        // LOGGED_OUT so that the initiator does not log on by itself the moment the connection comes up: this test
        // drives the logon, after the offline message has been sent.
        setupInitiatorSessionSettings(s -> s.desiredSessionState(FixSessionDesiredState.LOGGED_OUT).build());

        // Start only the sending side, so its session exists and is registered but has never been connected.
        Startable<?> sender = getConnector(connectorType);
        sender.start();
        trapCreatedFixSession(connectorType);

        FixSession createdSession = getFixSession(connectorType);
        FixSessionId offLineSessionId = createdSession.getFixSessionId();
        FixSessionRegistry registry = connectorType.select(initiatorFixEngine, acceptorFixEngine).getFixSessionRegistry();
        FixSession offLineSession = registry.find(offLineSessionId)
                .orElseThrow(() -> new AssertionError("session " + offLineSessionId + " is not in the FixSessionRegistry"));
        assertThat(offLineSession).isSameAs(createdSession);
        assertThat(offLineSession.isConnected()).isFalse();

        // The sending side is the one asked to resend, once the counterparty spots the gap.
        when(getFixApplication(connectorType).onResendRequest(any(FixSession.class), any(MessageType.class), any(DecodedFixMessage.class)))
                .thenReturn(true);

        EmailEncoder encoder = offLineSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("offline-message");
        offLineSession.send(encoder, null);

        // Now bring the counterparty up and let the session log on: the gap triggers the resend.
        logonClient();

        List<TestingDecodedFixMessage> messagesReceiverList = getDecodedFixMessages(connectorType.inverse());
        assertPossDupMessageReceived(messagesReceiverList, Subject.get(), "offline-message");
    }

    /**
     * Each message sent while disconnected used to keep its sending context, so the session's pool ran dry after a
     * few dozen and the next send blocked forever, on the IO thread too. The sends are queued on the session's
     * owner now, so the store is what says they all went through: the caller no longer waits for them.
     */
    @Test
    void testAnEncodersPoolFromAnotherDictionaryIsRefused() {
        logonClient();

        assertThatThrownBy(() -> fixAcceptorSession.newEncodersPool("fix50sp2-emails", false,
                org.lolaf.staffix.fix50sp2.encoders.EmailEncoder.class))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("default-FIX.5.0-SP2")
                .hasMessageContaining("speaks");
    }

    @Test
    void testSendingOffLineDoesNotExhaustTheSendingContexts() {
        setupInitiatorSessionSettings(s -> s.desiredSessionState(FixSessionDesiredState.LOGGED_OUT).build());
        Startable<?> sender = getConnector(ConnectorType.INITIATOR);
        sender.start();
        trapCreatedFixSession(ConnectorType.INITIATOR);
        FixSession offLineSession = getFixSession(ConnectorType.INITIATOR);

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            for (int i = 0; i < 1000; i++) {
                EmailEncoder encoder = offLineSession.newEncoder(EmailEncoder.class);
                encoder.begin().setSubject("offline-message-" + i);
                offLineSession.send(encoder, null);
            }
        });

        await().untilAsserted(() -> assertThat(getFixMessagesStore(ConnectorType.INITIATOR).getOutgoingSeqNum()).isEqualTo(1001));
    }

    /**
     * A message sent while the session is down is numbered and stored by the thread that owns it then, the
     * engine's offline one, rather than by whichever application thread called: two callers would otherwise
     * renumber each other.
     */
    @Test
    void testSendingOffLineRunsOnTheSessionOwner() {
        setupInitiatorSessionSettings(s -> s.desiredSessionState(FixSessionDesiredState.LOGGED_OUT).build());
        getConnector(ConnectorType.INITIATOR).start();
        trapCreatedFixSession(ConnectorType.INITIATOR);
        FixSession offLineSession = getFixSession(ConnectorType.INITIATOR);

        AtomicReference<Thread> sendingThread = new AtomicReference<>();
        EmailEncoder encoder = offLineSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("offline-message");
        offLineSession.send(encoder, null, (sendingError, param1, param2) -> sendingThread.set(Thread.currentThread()), null, null);

        await().untilAsserted(() -> assertThat(sendingThread.get()).isNotNull());
        assertThat(sendingThread.get()).isNotSameAs(Thread.currentThread());
        assertThat(sendingThread.get().getName()).startsWith("staffix-offline-sessions-");
    }

    /**
     * An offline send still queued on the engine's offline thread when the engine stops: the stop waits for it, so
     * it is numbered and stored before the store stops, and its sender is told it went nowhere but is kept.
     */
    @Test
    void testOfflineSendQueuedWhenTheEngineStopsIsStoredBeforeTheStoreStops() throws Exception {
        List<Throwable> offlineThreadFailures = new CopyOnWriteArrayList<>();
        ExecutorService offlineExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "staffix-offline-sessions-test");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, ex) -> offlineThreadFailures.add(ex));
            return thread;
        });
        restartInitiatorEngineWith(offlineExecutor);
        logonClient();

        fixInitiatorSession.logoutPermanently("queueing work while down");
        await().untilAsserted(() -> assertThat(fixInitiatorSession.isConnected()).isFalse());
        CountDownLatch offlineThreadReleased = new CountDownLatch(1);
        offlineExecutor.execute(() -> awaitUninterruptibly(offlineThreadReleased));

        TestingFixSessionMessagesStore store = getFixMessagesStore(ConnectorType.INITIATOR);
        long queuedSendSeqNum = store.getOutgoingSeqNum();
        AtomicReference<Optional<Exception>> sendOutcome = new AtomicReference<>();
        fixInitiatorSession.send(encodeTestMessage(1), null,
                (sendingError, param1, param2) -> sendOutcome.set(Optional.ofNullable(sendingError)), null, null);

        CompletableFuture<Void> stopping = CompletableFuture.runAsync(() -> initiatorFixEngine.stop(Deadline.of(ENGINE_STOP_DEADLINE)));
        await().during(Duration.ofMillis(200)).untilAsserted(() -> assertThat(stopping).isNotDone());
        offlineThreadReleased.countDown();
        stopping.get(10, TimeUnit.SECONDS);

        assertThat(sendOutcome.get()).as("kept for the peer to ask for once it logs on")
                .hasValueSatisfying(error -> assertThat(error).hasMessage("No connected session"));
        assertThat(store.getOutgoingSeqNum()).isEqualTo(queuedSendSeqNum + 1);
        assertThat(store.getWritesRefusedWhileStopped()).isEmpty();
        assertThat(offlineThreadFailures).isEmpty();
        offlineExecutor.shutdown();
    }

    /**
     * A supplied executor is the application's to shut down, possibly before the engine stops: what it already holds
     * still runs after its shutdown, so the session waits for it rather than taking the refusal as "nothing queued".
     */
    @Test
    void testOfflineSendQueuedOnAnExecutorShutDownBeforeTheEngineIsStoredBeforeTheStoreStops() throws Exception {
        ExecutorService offlineExecutor = Executors.newSingleThreadExecutor();
        restartInitiatorEngineWith(offlineExecutor);
        logonClient();

        fixInitiatorSession.logoutPermanently("queueing work while down");
        await().untilAsserted(() -> assertThat(fixInitiatorSession.isConnected()).isFalse());
        CountDownLatch offlineThreadReleased = new CountDownLatch(1);
        offlineExecutor.execute(() -> awaitUninterruptibly(offlineThreadReleased));

        TestingFixSessionMessagesStore store = getFixMessagesStore(ConnectorType.INITIATOR);
        long queuedSendSeqNum = store.getOutgoingSeqNum();
        fixInitiatorSession.send(encodeTestMessage(1), null, null, null, null);
        offlineExecutor.shutdown();

        CompletableFuture<Void> stopping = CompletableFuture.runAsync(() -> initiatorFixEngine.stop(Deadline.of(ENGINE_STOP_DEADLINE)));
        await().during(Duration.ofMillis(200)).untilAsserted(() -> assertThat(stopping).isNotDone());
        offlineThreadReleased.countDown();
        stopping.get(10, TimeUnit.SECONDS);

        assertThat(store.getOutgoingSeqNum()).isEqualTo(queuedSendSeqNum + 1);
        assertThat(store.getWritesRefusedWhileStopped()).isEmpty();
    }

    /**
     * Once the engine has stopped no thread will own the session again, so a send is not queued for one: it meets
     * the stopped store, and its sender is told the message was not kept rather than that it is waiting offline.
     */
    @Test
    void testSendAfterTheEngineStoppedIsToldItWasNotStored() {
        logonClient();
        initiatorFixEngine.stop(Deadline.of(ENGINE_STOP_DEADLINE));

        AtomicReference<Exception> sendingFailure = new AtomicReference<>();
        fixInitiatorSession.send(encodeTestMessage(1), null,
                (sendingError, param1, param2) -> sendingFailure.set(sendingError), null, null);

        assertThat(sendingFailure.get()).isInstanceOf(FixMessagesStore.FixSessionMessagesStore.StoreException.class);
        initiatorMessagesStore.getWritesRefusedWhileStopped().clear();
    }

    /**
     * A connection gone before its onDisconnection ran still refuses tasks: the offline owner must run them itself
     * rather than hand them straight back to it, which looped forever and filled that connection's task queue.
     */
    @Test
    void testOfflineTaskRefusedByADeadConnectionIsNotHandedBackToIt() {
        ExecutorService offlineExecutor = Executors.newSingleThreadExecutor();
        restartInitiatorEngineWith(offlineExecutor);
        fixInitiator.start();
        trapCreatedFixSession(ConnectorType.INITIATOR);
        CountDownLatch offlineThreadReleased = new CountDownLatch(1);
        offlineExecutor.execute(() -> awaitUninterruptibly(offlineThreadReleased));
        fixInitiatorSession.send(encodeTestMessage(1), null, null, null, null);

        List<Runnable> refusedTasks = new CopyOnWriteArrayList<>();
        IOSession deadConnection = mock(IOSession.class);
        doAnswer(invocation -> {
            refusedTasks.add(invocation.getArgument(0));
            invocation.<BiConsumer<Runnable, Exception>>getArgument(1)
                    .accept(invocation.getArgument(0), new EOFException("connection gone"));
            return null;
        }).when(deadConnection).processTask(any(), any());
        assertThat(((FixSessionImpl) fixInitiator.getSession()).onConnection(deadConnection, List.of())).isTrue();
        offlineThreadReleased.countDown();

        await().during(Duration.ofMillis(500)).untilAsserted(() -> assertThat(refusedTasks).isNotEmpty().doesNotHaveDuplicates());
        offlineExecutor.shutdown();
    }

    private void restartInitiatorEngineWith(ExecutorService offlineExecutor) {
        initiatorFixEngine.stop(Deadline.of(ENGINE_STOP_DEADLINE));
        initiatorFixEngine = initiatorFixEngineBuilder.toBuilder()
                .disconnectedSessionsExecutor(offlineExecutor)
                .build()
                .instance().start();
        fixInitiator = initiatorFixEngine.newInitiator(fixInitiatorBuilder);
    }

    private void restartAcceptorEngineWithAStorePerSession() {
        acceptorFixEngine.stop(Deadline.of(ENGINE_STOP_DEADLINE));
        acceptorFixEngine = acceptorFixEngineBuilder.toBuilder()
                .clearComponentsStores()
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().build())
                        .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().testingLogger(acceptorLogger).build())
                        .build())
                .build()
                .instance().start();
        fixAcceptor = acceptorFixEngine.newAcceptor(fixAcceptorBuilder);
    }

    /**
     * IO threads shared with other connections keep running when an initiator stops, and the stop of a connection gives
     * up on a busy one at its own deadline: the store must wait for the callback still running there, not close under
     * it.
     */
    @Test
    void testStopOfAnInitiatorOnSharedIOThreadsWaitsForTheCallbackStillRunningBeforeReleasingTheStore() throws Exception {
        IOWorkersGroup sharedIOThreads = IOWorkersGroupSettings.builder().id("shared-io-threads").build().newInstance();
        sharedIOThreads.start();
        try {
            fixInitiator = initiatorFixEngine.newInitiator(fixInitiatorBuilder.toBuilder()
                    .instanceId("shared-io-initiator")
                    .ioWorkersGroup(sharedIOThreads)
                    .shutdownMaxDelay(Duration.ofSeconds(4))
                    .build());
            logonClient();
            CountDownLatch callbackHeld = new CountDownLatch(1);
            CountDownLatch callbackReleased = new CountDownLatch(1);
            doAnswer(invocation -> {
                callbackHeld.countDown();
                awaitUninterruptibly(callbackReleased);
                return invocation.callRealMethod();
            }).when(getDecoder(testMessageType, ConnectorType.INITIATOR)).onDecoded(any(), anyBoolean(), anyBoolean());
            fixAcceptorSession.send(encodeTestMessage(), null);
            assertThat(callbackHeld.await(10, TimeUnit.SECONDS)).isTrue();

            Thread stopping = new Thread(fixInitiator::stop, "stopping-initiator");
            try {
                stopping.start();
                await().until(() -> isIn(stopping, "releaseResources"));

                assertThat(initiatorMessagesStore.isStarted()).as("kept for the callback still running").isTrue();
            } finally {
                callbackReleased.countDown();
            }
            stopping.join(10_000);
            assertThat(stopping.isAlive()).as("the stop returned").isFalse();
            assertThat(initiatorMessagesStore.isStarted()).isFalse();
            assertThat(initiatorMessagesStore.getWritesRefusedWhileStopped()).isEmpty();
        } finally {
            sharedIOThreads.stop(Deadline.of(Duration.ofSeconds(5)));
        }
    }

    /**
     * A callback still running when the whole stop deadline has passed does not hold the stop: the store is released
     * at the deadline and that callback's writes are refused, so nothing is left to release after the stop returned,
     * where it could stop the store a restarted session took over.
     */
    @Test
    void testStopOfAnInitiatorOnSharedIOThreadsReleasesTheStoreAtItsDeadlineUnderACallbackStillRunning() throws Exception {
        IOWorkersGroup sharedIOThreads = IOWorkersGroupSettings.builder().id("shared-io-threads").build().newInstance();
        sharedIOThreads.start();
        try {
            Duration shutdownMaxDelay = Duration.ofSeconds(1);
            fixInitiator = initiatorFixEngine.newInitiator(fixInitiatorBuilder.toBuilder()
                    .instanceId("shared-io-initiator")
                    .ioWorkersGroup(sharedIOThreads)
                    .shutdownMaxDelay(shutdownMaxDelay)
                    .build());
            logonClient();
            CountDownLatch callbackHeld = new CountDownLatch(1);
            CountDownLatch callbackReleased = new CountDownLatch(1);
            CountDownLatch callbackReturned = new CountDownLatch(1);
            doAnswer(invocation -> {
                callbackHeld.countDown();
                awaitUninterruptibly(callbackReleased);
                try {
                    return invocation.callRealMethod();
                } finally {
                    callbackReturned.countDown();
                }
            }).when(getDecoder(testMessageType, ConnectorType.INITIATOR)).onDecoded(any(), anyBoolean(), anyBoolean());
            fixAcceptorSession.send(encodeTestMessage(), null);
            assertThat(callbackHeld.await(10, TimeUnit.SECONDS)).isTrue();

            try {
                long stoppingSince = System.nanoTime();
                fixInitiator.stop();

                assertThat(Duration.ofNanos(System.nanoTime() - stoppingSince)).isLessThan(shutdownMaxDelay.multipliedBy(3));
                assertThat(initiatorMessagesStore.isStarted()).as("released at the deadline").isFalse();
            } finally {
                callbackReleased.countDown();
            }
            assertThat(callbackReturned.await(10, TimeUnit.SECONDS)).isTrue();
            await().untilAsserted(() -> assertThat(initiatorMessagesStore.getWritesRefusedWhileStopped())
                    .as("the late callback's writes").containsExactly("storeNextIncomingSeqNum 3", "getNextOutgoingSeqNum"));
            initiatorMessagesStore.getWritesRefusedWhileStopped().clear();
        } finally {
            sharedIOThreads.stop(Deadline.of(Duration.ofSeconds(5)));
        }
    }

    private static boolean isIn(Thread thread, String methodName) {
        return Arrays.stream(thread.getStackTrace()).anyMatch(frame -> frame.getMethodName().equals(methodName));
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * A broadcast asking for every configured session, not just the connected ones, reaches sessions that have never
     * been connected: each stores the message under its own outgoing sequence number, and each counterparty gets it
     * back as a resend once it logs on.
     * <p>
     * Only an acceptor can do this, having more than one session to broadcast to, so the test gives it two - the
     * second added to its settings store after start up - and stands up an initiator for each.
     */
    @Test
    void testSendOffLineBroadcastedMessage() {
        FixSessionId secondAcceptorSessionId = FixSessionId.of("second", FixRegularVersion.VERSION_44,
                "TARGET44_TEST_2", "SENDER44_TEST_2");
        FixSessionId secondInitiatorSessionId = FixSessionId.of("second", FixRegularVersion.VERSION_44,
                "SENDER44_TEST_2", "TARGET44_TEST_2");

        // the testing store hands every session the same store, and two sessions resending from it drain each other's buffers
        restartAcceptorEngineWithAStorePerSession();
        startFixAcceptor();
        acceptorFixEngine.getFixSessionsSettingsStores().get(0)
                .add(getAcceptorFixSessionSettings().fixSessionId(secondAcceptorSessionId).build());

        // two sessions, neither ever connected: this is what makes the broadcast an offline one
        assertThat(fixAcceptor.getSessions()).hasSize(2).allMatch(s -> !s.isConnected());

        // the acceptor is the one asked to resend, once each counterparty spots the gap
        when(fixAcceptorApplication.onResendRequest(any(FixSession.class), any(MessageType.class), any(DecodedFixMessage.class)))
                .thenReturn(true);

        EmailEncoder encoder = fixAcceptorSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("offline-broadcast");
        // connectedSessionsOnly = false, so the configured-but-unconnected sessions are included
        fixAcceptor.broadcast(encoder, null, null, false);

        // The first pair first: logonClient traps the session through the initiator application mock and wants exactly
        // one onSessionCreated on it, so the second initiator - which shares that mock - may only come up afterwards.
        logonClient();
        // a decoder is not thread safe, and the two initiators decode on IO threads of their own
        when(fixInitiatorApplication.setup(any(), any(), any())).thenAnswer(invocation ->
                List.of(new TestDecodedFixMessageDecoder(testMessageType, decodedInitiatorMessages::add)));

        // the second initiator needs an engine of its own: one engine may not hold two sessions with the same id, and
        // its settings store carries the second session alone
        FixEngine secondInitiatorEngine = initiatorFixEngineBuilder.toBuilder()
                .clearComponentsStores()
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(TestingFixMessagesStoreSettings.builder()
                                .testingFixSessionMessagesStore(new TestingFixSessionMessagesStore())
                                .build())
                        .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().testingLogger(initiatorLogger).build())
                        .build())
                .clearFixSessionsSettingsStores()
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder()
                        .fixSessionSetting(getInitiatorFixSessionSettings().fixSessionId(secondInitiatorSessionId).build())
                        .build())
                .build().instance();
        try {
            secondInitiatorEngine.start();
            FixInitiator secondInitiator = secondInitiatorEngine.newInitiator(fixInitiatorBuilder.toBuilder()
                    .instanceId("second-initiator")
                    .mainTarget(fixInitiatorBuilder.getMainTarget().toBuilder().fixSessionId(secondInitiatorSessionId).build())
                    .build());
            secondInitiator.start();
            secondInitiator.getSession().logon();
            await().untilAsserted(() -> assertThat(secondInitiator.getSession().isLoggedIn()).isTrue());

            // both initiator sessions decode into the same list, so the broadcast landing on both is a count of two
            await().untilAsserted(() -> assertThat(getDecodedFixMessages(ConnectorType.INITIATOR).stream()
                    .filter(TestingDecodedFixMessage::isPossDuplicate)
                    .filter(m -> "offline-broadcast".equals(m.getString(Subject.get(), "")))
                    .count()).isEqualTo(2L));
        } finally {
            secondInitiatorEngine.stop(Deadline.unlimited());
        }
    }

    @Test
    void testSendBroadcastedMessage() {
                logonClient();

        EmailEncoder encoder = getFixSession(ConnectorType.ACCEPTOR).newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("test-subject-1");

        fixAcceptor.broadcast(encoder, null, null, true);

        List<TestingDecodedFixMessage> messagesReceiverList = getDecodedFixMessages(ConnectorType.INITIATOR);
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject-1");

        encoder.begin().setSubject("test-subject-2");
        fixAcceptor.broadcast(encoder, null,
                s -> s.getFixSessionId().getFixVersion().equals(FixRegularVersion.VERSION_44), true);

        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject-1");

        encoder.begin().setSubject("test-subject-3");
        fixAcceptor.broadcast(encoder, null,
                s -> s.getFixSessionId().getFixVersion().equals(FixRegularVersion.VERSION_43), true);

        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));

        assertNoMessageReceived(messagesReceiverList, Subject.get(), "test-subject-3");
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void testSendMessage(ConnectorType connectorType) {
                logonClient();

        FixSession fixSession = getFixSession(connectorType);
        EmailEncoder encoder = fixSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("test-subject");
        fixSession.send(encoder, null);

        List<TestingDecodedFixMessage> messagesReceiverList = getDecodedFixMessages(connectorType.inverse());
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject");
    }

    @Test
    void theStoreFilterIsGivenTheWholeMessageSent() {
        List<String> filtered = new CopyOnWriteArrayList<>();
        initiatorMessagesStore = new TestingFixSessionMessagesStore((messageType, message) -> {
            filtered.add(StandardCharsets.UTF_8.decode(message).toString());
            return false;
        });
        initiatorFixEngine.stop(Deadline.of(ENGINE_STOP_DEADLINE));
        initiatorFixEngine = initiatorFixEngineBuilder.toBuilder()
                .clearComponentsStores()
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(TestingFixMessagesStoreSettings.builder()
                                .testingFixSessionMessagesStore(initiatorMessagesStore)
                                .build())
                        .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().testingLogger(initiatorLogger).build())
                        .build())
                .build()
                .instance().start();
        fixInitiator = initiatorFixEngine.newInitiator(fixInitiatorBuilder);
        logonClient();

        long seqNum = initiatorMessagesStore.getOutgoingSeqNum();
        EmailEncoder encoder = fixInitiatorSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("test-subject");
        fixInitiatorSession.send(encoder, null);

        await().untilAsserted(() -> assertThat(storedMessage(seqNum)).contains("test-subject"));
        assertThat(filtered).containsExactly(storedMessage(seqNum));
    }

    /**
     * Sending on a session whose connection is down is not an error: the message is numbered and stored, and the
     * peer gets it on the next connection through the gap it leaves behind. It only works because the store belongs
     * to the session rather than to the connection - stopped between two connections, it would be being written to
     * while closed, and a store that releases native memory on stop (the file one releases its mapping) would take
     * the process down rather than fail.
     */
    @Test
    void aMessageSentWhileDisconnectedIsStoredAndOutlivesTheReconnection() {
        logonThenDisconnectClient();

        long seqNumOfOfflineMessage = getFixMessagesStore(ConnectorType.INITIATOR).getOutgoingSeqNum();
        EmailEncoder encoder = fixInitiatorSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("sent-while-disconnected");
        fixInitiatorSession.send(encoder, null);

        // numbering moves the store's counter before the message is stored, so the counter alone proves nothing
        await().untilAsserted(() -> assertThat(storedMessage(seqNumOfOfflineMessage))
                .as("the offline message was numbered and stored").contains("sent-while-disconnected"));

        fixInitiatorSession.logon();
        await().untilAsserted(() -> assertThat(fixInitiatorSession.isLoggedIn()).isTrue());

        // and the store carried the session across the gap rather than being torn down with the connection: it is
        // the same one, still numbering messages, on the other side of the reconnection
        EmailEncoder afterReconnect = fixInitiatorSession.newEncoder(EmailEncoder.class);
        afterReconnect.begin().setSubject("sent-after-reconnect");
        fixInitiatorSession.send(afterReconnect, null);
        assertMessageReceived(decodedAcceptorMessages, Subject.get(), "sent-after-reconnect");
    }

    @Test
    void aFailedSendIsLoggedWithItsMessage() {
        sendWhileDisconnected("kept-in-the-log");

        await().untilAsserted(() -> assertThat(initiatorLogger.getEvents())
                .anyMatch(event -> event.startsWith("Failed to send message") && event.contains("kept-in-the-log")));
    }

    @Test
    void aFailedSendIsLoggedWithoutItsMessageWhenOutgoingMessagesAreNotLogged() {
        initiatorLogger.setLoggingOutgoing(false);

        sendWhileDisconnected("not-to-be-logged");

        await().untilAsserted(() -> assertThat(initiatorLogger.getEvents())
                .anyMatch(event -> event.startsWith("Failed to send message")));
        assertThat(initiatorLogger.getEvents()).noneMatch(event -> event.contains("not-to-be-logged"));
        assertThat(initiatorLogger.getOutgoingMessages()).isEmpty();
    }

    private void sendWhileDisconnected(String subject) {
        logonThenDisconnectClient();
        EmailEncoder encoder = fixInitiatorSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject(subject);
        fixInitiatorSession.send(encoder, null);
    }

    /**
     * A send while disconnected is handed to the session's owner, in an encoder the session owns: the caller's reusable
     * encoder is free when {@code send} returns, and each message is stored with its own content.
     */
    @Test
    void aReusableEncoderSentWhileDisconnectedIsFreeWhenSendReturns() {
        logonThenDisconnectClient();
        long firstSeqNum = getFixMessagesStore(ConnectorType.INITIATOR).getOutgoingSeqNum();
        EmailEncoder reusable = fixInitiatorSession.newEncoder(EmailEncoder.class).asReusable();

        reusable.begin().setSubject("first-while-down");
        fixInitiatorSession.send(reusable, null);
        assertThat(reusable.isAvailable()).isTrue();
        reusable.begin().setSubject("second-while-down");
        fixInitiatorSession.send(reusable, null);

        await().untilAsserted(() -> assertThat(storedMessage(firstSeqNum + 1)).contains("second-while-down"));
        assertThat(storedMessage(firstSeqNum)).contains("first-while-down");
        assertThat(getFixMessagesStore(ConnectorType.INITIATOR).getOutgoingSeqNum()).isEqualTo(firstSeqNum + 2);
    }

    /**
     * A send on the IO thread queued behind a write the socket has only partly taken, its peer not reading, is moved to
     * an encoder the session owns: the caller's reusable encoder is free when {@code send} returns.
     */
    @Test
    void aReusableEncoderQueuedBehindAPartialWriteIsFreeWhenSendReturns() throws Exception {
        logonClient();
        CountDownLatch peerReading = new CountDownLatch(1);
        fixAcceptorSession.processTask(() -> awaitUninterruptibly(peerReading));
        EmailEncoder reusable = fixInitiatorSession.newEncoder(EmailEncoder.class).asReusable();
        CompletableFuture<Boolean> availableWhenSendReturned = new CompletableFuture<>();
        String filler = "x".repeat(1500);

        fixInitiatorSession.processTask(() -> {
            try {
                IOSession connection = ((FixSessionImpl) fixInitiatorSession).currentIOSession();
                for (int i = 0; i < 100_000 && connection.waitForAllMessagesSent(Deadline.immediate()); i++) {
                    EmailEncoder fill = fixInitiatorSession.newEncoder(EmailEncoder.class);
                    fill.begin().setSubject(filler);
                    fixInitiatorSession.send(fill, null);
                }
                reusable.begin().setSubject("queued-behind-a-partial-write");
                fixInitiatorSession.send(reusable, null);
                availableWhenSendReturned.complete(reusable.isAvailable());
            } catch (RuntimeException e) {
                availableWhenSendReturned.completeExceptionally(e);
            }
        });

        boolean available;
        try {
            available = availableWhenSendReturned.get(10, TimeUnit.SECONDS);
        } finally {
            peerReading.countDown();
        }
        // asserted once everything is delivered, so the engines never stop with megabytes still in flight
        assertMessageReceived(decodedAcceptorMessages, Subject.get(), "queued-behind-a-partial-write");
        assertThat(available).isTrue();
    }

    private String storedMessage(long seqNum) {
        StringBuilder found = new StringBuilder();
        getFixMessagesStore(ConnectorType.INITIATOR).find(seqNum, seqNum, (storedSeqNum, message) -> {
            byte[] bytes = new byte[message.remaining()];
            message.duplicate().get(bytes);
            found.append(new String(bytes, StandardCharsets.US_ASCII));
            return true;
        });
        return found.toString();
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void testSendMessageFromIOThread(ConnectorType connectorType) {
                logonClient();

        FixSession fixSession = getFixSession(connectorType);
        fixSession.processTask(() -> {
            EmailEncoder encoder = fixSession.newEncoder(EmailEncoder.class);
            encoder.begin().setSubject("test-subject");
            fixSession.send(encoder, null);

        });

        List<TestingDecodedFixMessage> messagesReceiverList = getDecodedFixMessages(connectorType.inverse());
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject");
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void testSendMessageWithCallback(ConnectorType connectorType) {

                logonClient();

        FixSession fixSession = getFixSession(connectorType);
        EmailEncoder encoder = fixSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("test-subject");

        FixSession.MessageSendOperationCallback callback = mock(FixSession.MessageSendOperationCallback.class);

        fixSession.send(encoder, null, callback, "param1", "param2");

        List<TestingDecodedFixMessage> messagesReceiverList = getDecodedFixMessages(connectorType.inverse());
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject");
        // awaited rather than verified outright: what has just been awaited is the message arriving at the RECEIVER,
        // while the callback fires on the SENDER's side, and the two are different threads either side of a socket
        await().untilAsserted(() -> verify(callback).onMessageCallback(null, "param1", "param2"));
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void testBufferedSendMessageUnderRingBufferSize(ConnectorType connectorType) {
                logonClient();
        FixSession fixSession = getFixSession(connectorType);

        for (int i = 1; i <= IOSettings.DEFAULT_TASKS_RING_BUFFER_SIZE / 2; i++) {
            EmailEncoder encoder = fixSession.newEncoder(EmailEncoder.class);
            encoder.begin().setSubject("test-subject-" + i);
            fixSession.bufferize(encoder, null);
        }
        fixSession.flush();

        List<TestingDecodedFixMessage> messagesReceiverList = getDecodedFixMessages(connectorType.inverse());
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject-1");
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject-" + (IOSettings.DEFAULT_TASKS_RING_BUFFER_SIZE / 2));
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void testBufferedSendMessageOverRingBufferSize(ConnectorType connectorType) {
                logonClient();
        FixSession fixSession = getFixSession(connectorType);

        for (int i = 1; i <= IOSettings.DEFAULT_TASKS_RING_BUFFER_SIZE * 2; i++) {
            EmailEncoder encoder = fixSession.newEncoder(EmailEncoder.class);
            encoder.begin().setSubject("test-subject-" + i);
            fixSession.bufferize(encoder, null);
        }
        fixSession.flush();

        List<TestingDecodedFixMessage> messagesReceiverList = getDecodedFixMessages(connectorType.inverse());
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject-1");
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject-" + (IOSettings.DEFAULT_TASKS_RING_BUFFER_SIZE * 2));
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void testBufferedMessageWithCallback(ConnectorType connectorType) {
                logonClient();
        FixSession fixSession = getFixSession(connectorType);

        FixSession.MessageSendOperationCallback callback1 = mock(FixSession.MessageSendOperationCallback.class);

        for (int i = 0; i < 32; i++) {
            EmailEncoder encoder = fixSession.newEncoder(EmailEncoder.class);
            encoder.begin().setSubject("test-subject-" + i);
            fixSession.bufferize(encoder, null, callback1, "param1", "param2");
        }
        FixSession.MessageSendOperationCallback callback2 = mock(FixSession.MessageSendOperationCallback.class);
        EmailEncoder encoder = fixSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("test-subject");
        fixSession.bufferize(encoder, null, callback2, "param11", "param22");
        fixSession.flush();

        List<TestingDecodedFixMessage> messagesReceiverList = getDecodedFixMessages(connectorType.inverse());
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject-0");
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject-31");
        assertMessageReceived(messagesReceiverList, Subject.get(), "test-subject");

        verify(callback1, times(32)).onMessageCallback(null, "param1", "param2");
        verify(callback2).onMessageCallback(null, "param11", "param22");
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void testMultiThreadedWrites(ConnectorType connectorType) {
                logonClient();
        FixSession fixSession = getFixSession(connectorType);

        for (int i = 0; i < 10; i++) {
            new Thread(() -> {
                for (int j = 0; j < 200; j++) {
                    fixSession.send(fixSession.newEncoder(EmailEncoder.class).begin().setSubject("test-subject"), null);
                }
            }).start();
        }

        List<TestingDecodedFixMessage> messagesReceiverList = getDecodedFixMessages(connectorType.inverse());
        await().untilAsserted(() -> assertThat(messagesReceiverList).size().isEqualTo(2000));
    }

    @Setter
    @Getter
    private static class TestMarketDataRequestRejectDecoder implements FixMessageDecoder {

        int userDefinedFieldReceived;

        @Override
        public void mapFieldsForDecoding(FixFieldsDecoderMapper fixFieldsDecoderMapper, FieldsRegistry fieldsRegistry) {
            FixField userField = fieldsRegistry.addUserDefinedField(USER_DEFINED_TAG, FieldType.INT, FieldLocation.BODY);
            fixFieldsDecoderMapper.withFieldsAutoResetDisabled()
                    .mapIntField(userField, this::setUserDefinedFieldReceived, 0);
        }

        @Override
        public MessageType getMessageType() {
            return MessageTypes.MarketDataRequestReject;
        }

    }

}