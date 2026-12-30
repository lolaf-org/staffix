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

import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.staffix.api.FixAcceptor;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.codec.FixFieldsEncoder;
import org.lolaf.staffix.api.fields.CoreFields;
import org.lolaf.staffix.api.msg.CoreMessageType;
import org.lolaf.staffix.api.msg.DecodedFixMessage;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.fix44.fields.EmailThreadID;
import org.lolaf.staffix.fix44.fields.EmailType;
import org.lolaf.staffix.fix44.fields.EncryptMethod;
import org.lolaf.staffix.fix44.fields.HeartBtInt;
import org.lolaf.staffix.fix44.fields.NoLinesOfText;
import org.lolaf.staffix.fix44.fields.ResetSeqNumFlag;
import org.lolaf.staffix.fix44.fields.Subject;
import org.lolaf.staffix.fix44.fields.TestReqID;
import org.lolaf.staffix.fix44.fields.Text;
import org.lolaf.staffix.fix44.msg.MessageTypes;
import org.lolaf.staffix.impl.jaas.JaasHelper;
import org.lolaf.staffix.impl.session.FixSessionImpl;
import org.lolaf.staffix.impl.utils.TestingLoginModule;
import org.lolaf.staffix.tests.FixMessageFields;
import org.lolaf.staffix.tests.RawFixSocketClient;
import org.mockito.Mockito;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

/**
 * Every logon-rejection test here pins itself to a single dialling attempt with
 * {@link AbstractFixTests#rejectedLogonEndsDialling()} and then verifies the rejection callbacks with
 * {@link AbstractFixTests#awaitSingleRejectedLogon(String)}, which checks them exactly
 * and holds the check. Left to itself an initiator re-dials every 100ms after a rejection and is rejected again, so
 * the callback counts never settle: an exactly-once verification is only true for the first ~100ms, which makes it a
 * race against Awaitility's own 100ms poll interval that, once lost, can never be satisfied again - the condition is
 * monotonically unsatisfiable and the test burns its full timeout before failing on a count in the hundreds. Ending
 * the dialling instead of loosening the verification keeps the counts exact, so a reject path that fires its
 * callbacks twice for one attempt still fails the test.
 */
@SuppressWarnings("java:S2699")
class TestFixLogonValidations extends AbstractFixTests {

    private static final Duration PEER_TIMEOUT = Duration.ofSeconds(10);
    /**
     * Long enough for messages sent meanwhile to be read first; a slower machine makes a test pass, never fail.
     */
    private static final Duration LATE_ANSWER = Duration.ofMillis(300);
    private static final int MESSAGES_SENT_AFTER_LOGON = 3;

    @Test
    void testLogonRejectedWithFailedCompletedFuture() {
        when(fixAcceptorApplication.validateLogon(any(FixSession.class), any(DecodedFixMessage.class), any(Executor.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("test error")));

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("Failed to validate logon request");
    }

    @Test
    void testLogonAcceptWithJaasHelper() {
        Mockito.doAnswer(invocationOnMock ->
                        JaasHelper.jaasLogin(invocationOnMock.getArgument(0, FixSession.class),
                                invocationOnMock.getArgument(1, DecodedFixMessage.class),
                                invocationOnMock.getArgument(2, Executor.class),
                                TestingLoginModule.class, null, "Invalid credentials"))
                .when(fixAcceptorApplication).validateLogon(any(FixSession.class), any(DecodedFixMessage.class), any(Executor.class));

        doAnswer(invocationOnMock -> {
            Supplier<FixFieldsEncoder<?>> bodyAppender = invocationOnMock.getArgument(3, Supplier.class);
            bodyAppender.get().addString(JaasHelper.USERNAME, TestingLoginModule.TEST_USER);
            bodyAppender.get().addString(JaasHelper.PASSWORD, TestingLoginModule.TEST_PASSWORD);
            return null;
        }).when(fixInitiatorApplication).onAdminMessageEncoding(any(), any(), any(), any(), any());

        logonClient();

        assertThat(fixAcceptorSession.getAuthenticatedSubject()).isNotNull();
        assertThat(fixAcceptorSession.getAuthenticatedSubject().getPrincipals()).hasSize(1);
    }

    @Test
    void testLogonRejectWithJaasHelper() {
        Mockito.doAnswer(invocationOnMock ->
                        JaasHelper.jaasLogin(invocationOnMock.getArgument(0, FixSession.class),
                                invocationOnMock.getArgument(1, DecodedFixMessage.class),
                                invocationOnMock.getArgument(2, Executor.class),
                                TestingLoginModule.class, null, "Invalid test credentials"))
                .when(fixAcceptorApplication).validateLogon(any(FixSession.class), any(DecodedFixMessage.class), any(Executor.class));

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("Invalid test credentials");

        assertThat(fixAcceptorSession.getAuthenticatedSubject()).isNull();
    }

    @Test
    void testLogonRejectedWithImmediateCompletedFuture() {
        when(fixAcceptorApplication.validateLogon(any(FixSession.class), any(DecodedFixMessage.class), any(Executor.class)))
                .thenReturn(CompletableFuture.completedFuture(Optional.of("Test logon reject")));

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("Test logon reject");
    }

    @Test
    void testLogonAcceptedWithCompletedFuture() {
        Mockito.doAnswer(invocationOnMock ->
                        CompletableFuture.completedFuture(Optional.empty()))
                .when(fixAcceptorApplication).validateLogon(any(FixSession.class), any(DecodedFixMessage.class), any(Executor.class));

        logonClient();
    }

    @Test
    void testLogonAcceptedWithAsyncCompletedFuture() {
        Mockito.doAnswer(invocationOnMock ->
                        CompletableFuture.supplyAsync(Optional::empty, invocationOnMock.getArgument(2, Executor.class)))
                .when(fixAcceptorApplication).validateLogon(any(FixSession.class), any(DecodedFixMessage.class), any(Executor.class));

        logonClient();
    }

    @Test
    void testLogonAcceptedWithAsyncCompletedFutureAndSimulatedBlockingIO() {
        Mockito.doAnswer(invocationOnMock ->
                        CompletableFuture.supplyAsync(() -> {
                            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
                            return Optional.empty();
                        }, invocationOnMock.getArgument(2, Executor.class)))
                .when(fixAcceptorApplication).validateLogon(any(FixSession.class), any(DecodedFixMessage.class), any(Executor.class));

        logonClient();
    }

    @Test
    void testLogonRejectedWithAsyncCompletedFuture() {
        Mockito.doAnswer(invocationOnMock -> {
            Executor executor = invocationOnMock.getArgument(2, Executor.class);
            return CompletableFuture.supplyAsync(() -> Optional.of("Test logon reject"), executor);
        }).when(fixAcceptorApplication).validateLogon(any(FixSession.class), any(DecodedFixMessage.class), any(Executor.class));

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("Test logon reject");
    }

    /**
     * A peer refused while the session is held logged out is accepted once it is allowed again. The refused Logon
     * counted, the peer having been answered, so it comes back on MsgSeqNum(34) 2.
     */
    @Test
    void testLogonAcceptedOnceAllowedAgainAfterARefusedConnection() throws Exception {
        setupAcceptorSessionSettings(s -> s.desiredSessionState(FixSessionDesiredState.LOGGED_OUT).build());
        startFixAcceptor();

        FixSessionId initiator = getInitiatorFixSessionSettings().build().getFixSessionId();
        try (RawFixSocketClient.Session peer = RawFixSocketClient.connect(acceptorPort, initiator.getFixVersion(),
                initiator.getSenderCompID().getValue(), initiator.getTargetCompID().getValue(), Duration.ofSeconds(10))) {
            peer.send(peer.message(MessageTypes.Logon, 1).set(EncryptMethod.get(), "0").set(HeartBtInt.get(), "5"));

            String refusal = peer.readMessageOfType(MessageTypes.Logout, Duration.ofSeconds(10));
            assertThat(FixMessageFields.hasFieldWithValue(refusal, CoreFields.MESSAGE_TYPE, CoreMessageType.LOGOUT.code()))
                    .as("a session held logged out answers with a Logout, but got: %s", refusal)
                    .isTrue();
        }
        await().untilAsserted(() -> assertThat(fixAcceptorSession.isConnected()).isFalse());

        fixAcceptorSession.logon();

        try (RawFixSocketClient.Session peer = RawFixSocketClient.connect(acceptorPort, initiator.getFixVersion(),
                initiator.getSenderCompID().getValue(), initiator.getTargetCompID().getValue(), Duration.ofSeconds(10))) {
            peer.send(peer.message(MessageTypes.Logon, 2).set(EncryptMethod.get(), "0").set(HeartBtInt.get(), "5"));

            String response = peer.readMessageOfType(MessageTypes.Logon, Duration.ofSeconds(10));
            assertThat(FixMessageFields.hasFieldWithValue(response, CoreFields.MESSAGE_TYPE, CoreMessageType.LOGON.code()))
                    .as("the logon is acknowledged rather than logged out, the refused connection having left the "
                            + "numbering where the peer thinks it is, but got: %s", response)
                    .isTrue();
            await().untilAsserted(() -> assertThat(fixAcceptorSession.isLoggedIn()).isTrue());
        }
        // awaited, not verified outright: bringSessionUp() flips the session state and calls the application on
        // adjacent lines, so isLoggedIn() above is the earlier of the two signals and a loaded machine can sit
        // between them for longer than it takes this thread to get here
        await().untilAsserted(() -> verify(fixAcceptorApplication).onLogon(any(), any()));
        // both connections: the acceptor took the first one too, the refusal being the session's Logout
        await().untilAsserted(() -> verify(fixSessionEventsListener, times(2)).onFixSessionAccepted(any()));
    }

    @Test
    void testLogonRejectedWhenFixSessionNotSetupToAllowLogins() {
        setupAcceptorSessionSettings(s -> s.desiredSessionState(FixSessionDesiredState.LOGGED_OUT).build());

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("Logon rejected, session not setup to accept login requests for now");
    }

    @Test
    void testLogonRejectedWithTestMessageIndicatorSetAndNotEnabledOnAcceptorSide() {
        setupInitiatorSessionSettings(s -> s.testingMode(true).build());

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("Session not configured for accepting login with TestMessageIndicator(464) enabled");
    }

    @Test
    void testLogonRejectedWithTestMessageIndicatorSetOnAcceptorSideAndNotEnabledOnClient() {
        setupAcceptorSessionSettings(s -> s.testingMode(true).build());

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("Session configured for only accepting login with TestMessageIndicator(464) enabled");
    }

    @Test
    void testLogonAttemptByInitiatorOutsideOfSessionTimeAreRejected() {
        LocalDateTime now = LocalDateTime.now();
        setupAcceptorSessionSettings(s -> s.sessionScheduleSettings(FixSessionSettings.SessionScheduleSettings.builder()
                .sessionSchedule(FixSessionSettings.SessionScheduleSettings.ScheduleEntry.builder()
                        .startDay(now.getDayOfWeek().plus(1))
                        .endDay(now.getDayOfWeek().plus(1))
                        .startTime(LocalTime.of(0, 0))
                        .endTime(LocalTime.of(23, 59))
                        .build())
                .build()).build());

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("Logon attempt outside of configured session time");
    }

    @Test
    void testLogonRejectedWhenReceivedMaxMessageSizeIsSmallerThanConfiguredOnAcceptorSide() {
        // Initiator advertises it can only receive 2048 bytes; the acceptor requires the peer to be able to receive
        // at least 4096 bytes, so per the FIX session layer spec it terminates the session with a Logout.
        setupInitiatorSessionSettings(s -> s.validationSettings(
                FixSessionSettings.ValidationSettings.builder().maxMessageSize(2048).build()).build());

        setupAcceptorSessionSettings(s -> s.validationSettings(
                FixSessionSettings.ValidationSettings.builder().requiredPeerMaxMessageSize(4096).build()).build());

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("MaxMessageSize(383) = 2048 < required message size 4096");
    }

    /**
     * Section 4.8.1: "the FIX session should be terminated if the incoming message MsgSeqNum(34) is less than
     * NextNumIn and PossDupFlag(43) is not set to Y, except if the message is the SequenceReset(35=4) with the
     * GapFillFlag(123) set to N". A Logon(35=A) is not that exception, and a peer whose numbering went backwards
     * without announcing it - no ResetSeqNumFlag(141)=Y - is indistinguishable from one replaying an old message.
     * <p>
     * This used to answer with a ResendRequest(35=2) instead, over a range computed as
     * {@code [expected .. MsgSeqNum - 1]} and therefore running backwards - asking the peer to replay messages it no
     * longer believes it sent. Driven from a raw socket, a real initiator session having no way to send a Logon at a
     * sequence number of the test's choosing.
     */
    @Test
    void testLogonWithMsgSeqNumTooLowIsLoggedOut() throws Exception {
        // the acceptor closes once its Logout goes unanswered, which the default timeout 10s makes exactly as long as the
        // wait for the close below
        setupAcceptorSessionSettings(s -> s.logInOrOutResponseTimeout(Duration.ofSeconds(1)).build());
        startFixAcceptor();
        // an established session the peer has fallen behind: the acceptor expects 10 next
        acceptorMessagesStore.setCurrentIncomingSeqNum(10);

        FixSessionId initiator = getInitiatorFixSessionSettings().build().getFixSessionId();
        try (RawFixSocketClient.Session peer = RawFixSocketClient.connect(acceptorPort, initiator.getFixVersion(),
                initiator.getSenderCompID().getValue(), initiator.getTargetCompID().getValue(), Duration.ofSeconds(10))) {
            peer.send(peer.message(MessageTypes.Logon, 1).set(EncryptMethod.get(), "0").set(HeartBtInt.get(), "5"));

            assertThat(FixMessageFields.valuesOf(
                    peer.readMessageOfType(MessageTypes.Logout, Duration.ofSeconds(10)), CoreFields.TEXT))
                    .as("a Logon whose MsgSeqNum went backwards unannounced ends the session, section 4.8.1")
                    .containsExactly("MsgSeqNum too low, expecting 10 but received 1");
            assertThat(peer.isClosedByPeer(Duration.ofSeconds(10)))
                    .as("and the connection is dropped rather than left running on numbering neither end agrees about")
                    .isTrue();
            assertThat(acceptorLogger.getOutgoingMessages())
                    .as("nothing may have been asked of the peer: the range would run backwards")
                    .noneMatch(message -> FixMessageFields.hasFieldWithValue(message, CoreFields.MESSAGE_TYPE, CoreMessageType.RESEND_REQUEST.code()));
        }
        verify(fixAcceptorApplication).onPreLogout(any(FixSession.class), startsWith("MsgSeqNum too low"), eq(true));
    }

    /**
     * The announced restart, which is the same Logon with ResetSeqNumFlag(141)=Y and must still be accepted: section
     * 4.4.3 has both ends go back to 1, so its MsgSeqNum(34) being below what was expected is the point of it.
     */
    @Test
    void testLogonWithMsgSeqNumTooLowAndResetSeqNumFlagIsAccepted() throws Exception {
        startFixAcceptor();
        acceptorMessagesStore.setCurrentIncomingSeqNum(10);

        FixSessionId initiator = getInitiatorFixSessionSettings().build().getFixSessionId();
        try (RawFixSocketClient.Session peer = RawFixSocketClient.connect(acceptorPort, initiator.getFixVersion(),
                initiator.getSenderCompID().getValue(), initiator.getTargetCompID().getValue(), Duration.ofSeconds(10))) {
            peer.send(peer.message(MessageTypes.Logon, 1).set(EncryptMethod.get(), "0").set(HeartBtInt.get(), "5")
                    .set(ResetSeqNumFlag.get(), "Y"));

            assertThat(FixMessageFields.valuesOf(
                    peer.readMessageOfType(MessageTypes.Logon, Duration.ofSeconds(10)), CoreFields.RESET_NUM_FLAG))
                    .as("the acceptor follows the announced reset and acknowledges it")
                    .containsExactly("Y");
            await().untilAsserted(() -> assertThat(fixAcceptorSession.isLoggedIn()).isTrue());
        }
    }

    /**
     * The other way a Logon below what was expected is legitimate: an acceptor configured to restart the numbering
     * for every logon of its own accord, which is exactly what such a Logon looks like on arrival.
     */
    @Test
    void testLogonWithMsgSeqNumTooLowIsAcceptedWhenResettingOnLogon() throws Exception {
        setupAcceptorSessionSettings(s -> s.resetSeqNumOnLogon(true).build());
        startFixAcceptor();
        acceptorMessagesStore.setCurrentIncomingSeqNum(10);

        FixSessionId initiator = getInitiatorFixSessionSettings().build().getFixSessionId();
        try (RawFixSocketClient.Session peer = RawFixSocketClient.connect(acceptorPort, initiator.getFixVersion(),
                initiator.getSenderCompID().getValue(), initiator.getTargetCompID().getValue(), Duration.ofSeconds(10))) {
            peer.send(peer.message(MessageTypes.Logon, 1).set(EncryptMethod.get(), "0").set(HeartBtInt.get(), "5"));

            assertThat(FixMessageFields.valuesOf(
                    peer.readMessageOfType(MessageTypes.Logon, Duration.ofSeconds(10)), CoreFields.RESET_NUM_FLAG))
                    .as("the acceptor restarts the numbering itself and says so")
                    .containsExactly("Y");
            await().untilAsserted(() -> assertThat(fixAcceptorSession.isLoggedIn()).isTrue());
        }
    }

    @Test
    void testLogonRejectedWhenHeartbeatIntervalIsOutsideAcceptorBounds() {
        setupInitiatorSessionSettings(s -> s.heartBeatInterval(
                FixSessionSettings.HeartbeatInterval.builder()
                        .initiatorInterval(Duration.ofSeconds(5))
                        .build()).build());

        setupAcceptorSessionSettings(s -> s.heartBeatInterval(
                FixSessionSettings.HeartbeatInterval.builder()
                        .acceptorLowerBoundInterval(Duration.ofSeconds(1))
                        .acceptorUpperBoundInterval(Duration.ofSeconds(3))
                        .build()).build());

        startFixInitiatorAndAcceptor();
        rejectedLogonEndsDialling();

        fixInitiatorSession.logon();

        awaitSingleRejectedLogon("HeartBtInt(108) = 5 is not within accepted bounds [1, 3]");
    }

    /**
     * A validation's answer used to reach whichever connection the session had when it completed: one finishing after
     * its connection closed logged on the next one, whatever that connection's own Logon said.
     */
    @Test
    void testLogonValidatedAfterItsConnectionClosedDoesNotLogOnTheNextConnection() throws Exception {
        CompletableFuture<Optional<String>> firstValidation = new CompletableFuture<>();
        CompletableFuture<Optional<String>> secondValidation = new CompletableFuture<>();
        when(fixAcceptorApplication.validateLogon(any(FixSession.class), any(DecodedFixMessage.class), any(Executor.class)))
                .thenReturn(firstValidation, secondValidation);
        startFixAcceptor();
        FixSessionId initiator = getInitiatorFixSessionSettings().build().getFixSessionId();

        try (RawFixSocketClient.Session first = connectAs(initiator)) {
            first.send(resettingLogon(first));
            await().untilAsserted(() -> verify(fixAcceptorApplication).validateLogon(any(), any(), any()));
        }
        await().untilAsserted(() -> assertThat(fixAcceptorSession.isConnected()).isFalse());

        try (RawFixSocketClient.Session second = connectAs(initiator)) {
            second.send(resettingLogon(second));
            await().untilAsserted(() -> verify(fixAcceptorApplication, times(2)).validateLogon(any(), any(), any()));

            firstValidation.complete(Optional.empty());
            secondValidation.complete(Optional.of("second connection refused"));

            String answer = second.readMessage(Duration.ofSeconds(10));
            assertThat(FixMessageFields.hasFieldWithValue(answer, CoreFields.MESSAGE_TYPE, CoreMessageType.LOGOUT.code()))
                    .as("the second connection's own refusal comes first, not a Logon, but got: %s", answer)
                    .isTrue();
        }
        assertThat(fixAcceptorSession.isLoggedIn()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(LogonAnswer.class)
    void testMessagesSentRightAfterTheLogonAreReceivedOnce(LogonAnswer initiatorAnswer) {
        initiatorAnswersFirstLogon(initiatorAnswer);
        acceptorSendsMessagesOnFirstLogon();
        startFixInitiatorAndAcceptor();

        fixInitiatorSession.logon();

        assertInitiatorReceivesEachMessageOnce();
    }

    @ParameterizedTest
    @CsvSource({
            "ACCEPTED_AT_ONCE, true", "ACCEPTED_LATER, true", "REFUSED_AT_ONCE, true", "REFUSED_LATER, true",
            "ACCEPTED_AT_ONCE, false", "ACCEPTED_LATER, false", "REFUSED_AT_ONCE, false", "REFUSED_LATER, false"})
    void testMessagesRetransmittedRightAfterTheLogonAreReceivedOnce(LogonAnswer initiatorAnswer, boolean nextExpectedMsgSeqNum) {
        setupInitiatorSessionSettings(s -> s.enabledLogonNextExpectedMsgSeqNum(nextExpectedMsgSeqNum).build());
        setupAcceptorSessionSettings(s -> s.enabledLogonNextExpectedMsgSeqNum(nextExpectedMsgSeqNum).build());
        logonThenDisconnectClient();
        await().untilAsserted(() -> assertThat(fixAcceptorSession.isConnected()).isFalse());
        long firstMissedSeqNum = acceptorMessagesStore.getOutgoingSeqNum();
        sendMessagesAfterLogon(fixAcceptorSession);
        await().untilAsserted(() -> assertThat(acceptorMessagesStore.getOutgoingSeqNum())
                .isEqualTo(firstMissedSeqNum + MESSAGES_SENT_AFTER_LOGON));
        when(fixAcceptorApplication.onResendRequest(any(), any(), any())).thenReturn(true);
        initiatorLogger.clear();
        initiatorAnswersFirstLogon(initiatorAnswer);

        fixInitiatorSession.logon();

        assertInitiatorReceivesEachMessageOnce();
    }

    @ParameterizedTest
    @CsvSource({"INITIATOR, ACCEPTED_AT_ONCE", "INITIATOR, ACCEPTED_LATER", "ACCEPTOR, ACCEPTED_AT_ONCE", "ACCEPTOR, ACCEPTED_LATER"})
    void testMessagesSentRightAfterALogonThatResetsAreReceivedOnce(ConnectorType resettingSide, LogonAnswer initiatorAnswer) {
        setupSessionSettings(resettingSide, s -> s.resetSeqNumOnLogon(true).build());
        initiatorAnswersFirstLogon(initiatorAnswer);
        acceptorSendsMessagesOnFirstLogon();
        startFixInitiatorAndAcceptor();

        fixInitiatorSession.logon();

        assertInitiatorReceivesEachMessageOnce();
    }

    /**
     * What follows a refused reset is numbered from 1 again: below, at or above what this session expects next.
     */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 10})
    void testMessagesFollowingARefusedResetAreIgnored(long expectedSeqNum) throws Exception {
        setupInitiatorSessionSettings(s -> s.resetSeqNumOnLogon(false).build());
        initiatorMessagesStore.setCurrentIncomingSeqNum(expectedSeqNum);
        try (ServerSocket rawAcceptor = new ServerSocket(acceptorPort);
             RawFixSocketClient.Session peer = acceptInitiator(rawAcceptor)) {
            peer.send(resettingLogon(peer));
            sendMessagesFrom(peer, 2);

            assertThat(readMessageTypesUpToLogout(peer)).containsExactly(CoreMessageType.LOGOUT.code());
            peer.send(peer.message(MessageTypes.Logout, 2L + MESSAGES_SENT_AFTER_LOGON));

            assertThat(peer.isClosedByPeer(PEER_TIMEOUT.dividedBy(2)))
                    .as("the answer to the Logout ends the connection, before the timeout waiting for it")
                    .isTrue();
        }
        assertThat(initiatorMessagesStore.getIncomingSeqNum()).isEqualTo(expectedSeqNum);
        assertThat(decodedInitiatorMessages).isEmpty();
    }

    @Test
    void testMessagesReceivedByAnAcceptorCheckingALogonAreReceivedOnce() throws Exception {
        CompletableFuture<Optional<String>> validation = validationOf(fixAcceptorApplication);
        startFixAcceptor();
        try (RawFixSocketClient.Session peer = connectAs(getInitiatorFixSessionSettings().build().getFixSessionId())) {
            peer.send(logon(peer));
            sendMessagesFrom(peer, 2);
            LockSupport.parkNanos(LATE_ANSWER.toNanos());

            validation.complete(Optional.empty());

            assertThat(FixMessageFields.valuesOf(peer.readMessage(PEER_TIMEOUT), CoreFields.MESSAGE_TYPE))
                    .containsExactly(CoreMessageType.LOGON.code());
            await().untilAsserted(() -> assertThat(receivedBy(ConnectorType.ACCEPTOR)).isEqualTo(messagesSentAfterLogon()));
            await().untilAsserted(() -> assertThat(acceptorMessagesStore.getIncomingSeqNum()).isEqualTo(2L + MESSAGES_SENT_AFTER_LOGON));
        }
    }

    @Test
    void testMessagesReceivedByAnAcceptorRefusingALogonLaterAreNotCounted() throws Exception {
        CompletableFuture<Optional<String>> validation = validationOf(fixAcceptorApplication);
        startFixAcceptor();
        try (RawFixSocketClient.Session peer = connectAs(getInitiatorFixSessionSettings().build().getFixSessionId())) {
            peer.send(logon(peer));
            sendMessagesFrom(peer, 2);
            LockSupport.parkNanos(LATE_ANSWER.toNanos());

            validation.complete(Optional.of("refused"));

            assertThat(readMessageTypesUpToLogout(peer)).containsExactly(CoreMessageType.LOGOUT.code());
            peer.send(peer.message(MessageTypes.Logout, 2L + MESSAGES_SENT_AFTER_LOGON));
            assertThat(peer.isClosedByPeer(PEER_TIMEOUT.dividedBy(2)))
                    .as("the answer to the Logout ends the connection, before the timeout waiting for it")
                    .isTrue();
        }
        assertThat(acceptorMessagesStore.getIncomingSeqNum()).isEqualTo(2);
        assertThat(decodedAcceptorMessages).isEmpty();
    }

    @Test
    void testTestRequestReceivedWhileTheLogonIsCheckedIsAnsweredOnceLoggedOn() throws Exception {
        CompletableFuture<Optional<String>> validation = validationOf(fixInitiatorApplication);
        try (ServerSocket rawAcceptor = new ServerSocket(acceptorPort);
             RawFixSocketClient.Session peer = acceptInitiator(rawAcceptor)) {
            peer.send(logon(peer));
            sendMessagesFrom(peer, 2);
            long testRequestSeqNum = 2L + MESSAGES_SENT_AFTER_LOGON;
            peer.send(peer.message(MessageTypes.TestRequest, testRequestSeqNum).set(TestReqID.get(), "during the check"));
            assertThat(peer.readMessage(LATE_ANSWER)).isEmpty();

            validation.complete(Optional.empty());

            String answer = peer.readMessageWithField(TestReqID.get(), "during the check", PEER_TIMEOUT.dividedBy(2));
            assertThat(FixMessageFields.valuesOf(answer, CoreFields.MESSAGE_TYPE)).containsExactly(CoreMessageType.HEARTBEAT.code());
            await().untilAsserted(() -> assertThat(receivedBy(ConnectorType.INITIATOR)).isEqualTo(messagesSentAfterLogon()));
            await().untilAsserted(() -> assertThat(initiatorMessagesStore.getIncomingSeqNum()).isEqualTo(testRequestSeqNum + 1));
            assertThat(fixInitiatorSession.isLoggedIn()).isTrue();
        }
    }

    @Test
    void testLogoutReceivedWhileTheLogonIsCheckedEndsTheSession() throws Exception {
        CompletableFuture<Optional<String>> validation = validationOf(fixInitiatorApplication);
        try (ServerSocket rawAcceptor = new ServerSocket(acceptorPort);
             RawFixSocketClient.Session peer = acceptInitiator(rawAcceptor)) {
            peer.send(logon(peer));
            sendMessagesFrom(peer, 2);
            peer.send(peer.message(MessageTypes.Logout, 2L + MESSAGES_SENT_AFTER_LOGON));

            assertThat(readMessageTypesUpToLogout(peer)).containsExactly(CoreMessageType.LOGOUT.code());

            validation.complete(Optional.empty());

            await().during(LATE_ANSWER).untilAsserted(() -> verify(fixInitiatorApplication, never()).onLogon(any(), any()));
            assertThat(initiatorMessagesStore.getIncomingSeqNum())
                    .as("the messages never handed over are still expected")
                    .isEqualTo(2);
        }
    }

    /**
     * What is held is decoded with the decoder already holding the half read message: too early, it would corrupt it.
     */
    @Test
    void testLogonAcceptedInTheMiddleOfAMessage() throws Exception {
        CompletableFuture<Optional<String>> validation = validationOf(fixInitiatorApplication);
        try (ServerSocket rawAcceptor = new ServerSocket(acceptorPort);
             RawFixSocketClient.Session peer = acceptInitiator(rawAcceptor)) {
            peer.send(logon(peer));
            sendMessagesFrom(peer, 2);
            byte[] splitMessage = testMessage(peer, 2L + MESSAGES_SENT_AFTER_LOGON, MESSAGES_SENT_AFTER_LOGON).build();

            sendSplitAroundTheAcceptance(peer, splitMessage, validation);

            List<String> expected = new ArrayList<>(messagesSentAfterLogon());
            expected.add("test thread id " + MESSAGES_SENT_AFTER_LOGON);
            await().untilAsserted(() -> assertThat(receivedBy(ConnectorType.INITIATOR)).isEqualTo(expected));
            await().untilAsserted(() -> assertThat(initiatorMessagesStore.getIncomingSeqNum()).isEqualTo(3L + MESSAGES_SENT_AFTER_LOGON));
        }
    }

    @Test
    void testLogonAcceptedInTheMiddleOfALogout() throws Exception {
        CompletableFuture<Optional<String>> validation = validationOf(fixInitiatorApplication);
        try (ServerSocket rawAcceptor = new ServerSocket(acceptorPort);
             RawFixSocketClient.Session peer = acceptInitiator(rawAcceptor)) {
            peer.send(logon(peer));
            sendMessagesFrom(peer, 2);

            sendSplitAroundTheAcceptance(peer, peer.message(MessageTypes.Logout, 2L + MESSAGES_SENT_AFTER_LOGON).set(Text.get(), "bye").build(),
                    validation);

            assertThat(readMessageTypesUpToLogout(peer)).containsExactly(CoreMessageType.LOGOUT.code());
            assertThat(receivedBy(ConnectorType.INITIATOR)).isEqualTo(messagesSentAfterLogon());
            await().untilAsserted(() -> assertThat(initiatorMessagesStore.getIncomingSeqNum()).isEqualTo(3L + MESSAGES_SENT_AFTER_LOGON));
        }
    }

    @Test
    void testMessagesOverTheLimitWhileTheLogonIsCheckedAreRecovered() {
        setupInitiatorSessionSettings(s -> s.maxOutOfSequenceMessagesQueued(MESSAGES_SENT_AFTER_LOGON - 1).build());
        initiatorAnswersFirstLogon(LogonAnswer.ACCEPTED_LATER);
        acceptorSendsMessagesOnFirstLogon();
        startFixInitiatorAndAcceptor();
        fixInitiatorSession.logon();
        await().untilAsserted(() -> assertThat(receivedBy(ConnectorType.INITIATOR)).hasSize(MESSAGES_SENT_AFTER_LOGON - 1));

        fixAcceptorSession.send(encodeTestMessage(MESSAGES_SENT_AFTER_LOGON), null);

        List<String> expected = new ArrayList<>(messagesSentAfterLogon());
        expected.add("test thread id " + MESSAGES_SENT_AFTER_LOGON);
        await().untilAsserted(() -> assertThat(receivedBy(ConnectorType.INITIATOR)).isEqualTo(expected));
    }

    @Test
    void testMessageWithoutDecoderReceivedWhileTheLogonIsCheckedIsRejectedOnce() throws Exception {
        CompletableFuture<Optional<String>> validation = validationOf(fixInitiatorApplication);
        when(fixInitiatorApplication.onNoDecoderSetupForMessage(any(), any())).thenReturn(true);
        try (ServerSocket rawAcceptor = new ServerSocket(acceptorPort);
             RawFixSocketClient.Session peer = acceptInitiator(rawAcceptor)) {
            peer.send(logon(peer));
            peer.send(peer.message(MessageTypes.TradingSessionStatusRequest, 2));
            assertThat(peer.readMessage(LATE_ANSWER)).isEmpty();

            validation.complete(Optional.empty());

            assertThat(FixMessageFields.valuesOf(peer.readMessage(PEER_TIMEOUT.dividedBy(2)), CoreFields.MESSAGE_TYPE))
                    .containsExactly(MessageTypes.BusinessMessageReject.code());
            verify(fixInitiatorApplication).onNoDecoderSetupForMessage(any(), any());
        }
    }

    @Test
    void testDisconnectionWhileProcessingHeldMessagesLeavesTheRestUncounted() throws Exception {
        CompletableFuture<Optional<String>> validation = validationOf(fixInitiatorApplication);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            invocation.getArgument(0, FixSessionImpl.class).disconnect();
            return null;
        }).when(getDecoder(testMessageType, ConnectorType.INITIATOR)).onDecoded(any(), anyBoolean(), anyBoolean());
        try (ServerSocket rawAcceptor = new ServerSocket(acceptorPort);
             RawFixSocketClient.Session peer = acceptInitiator(rawAcceptor)) {
            peer.send(logon(peer));
            sendMessagesFrom(peer, 2);
            LockSupport.parkNanos(LATE_ANSWER.toNanos());

            validation.complete(Optional.empty());

            assertThat(peer.isClosedByPeer(PEER_TIMEOUT)).isTrue();
            assertThat(receivedBy(ConnectorType.INITIATOR)).containsExactly("test thread id 0");
            assertThat(initiatorMessagesStore.getIncomingSeqNum()).isEqualTo(3);
        }
    }

    private void sendSplitAroundTheAcceptance(RawFixSocketClient.Session peer, byte[] message,
                                              CompletableFuture<Optional<String>> validation) throws IOException {
        int afterMsgSeqNum = message.length - 15;
        peer.send(Arrays.copyOf(message, afterMsgSeqNum));
        LockSupport.parkNanos(LATE_ANSWER.toNanos());
        validation.complete(Optional.empty());
        await().untilAsserted(() -> assertThat(fixInitiatorSession.isLoggedIn()).isTrue());
        assertThat(receivedBy(ConnectorType.INITIATOR)).isEmpty();
        peer.send(Arrays.copyOfRange(message, afterMsgSeqNum, message.length));
    }

    private void initiatorAnswersFirstLogon(LogonAnswer firstAnswer) {
        AtomicBoolean answered = new AtomicBoolean();
        when(fixInitiatorApplication.validateLogon(any(), any(), any())).thenAnswer(invocation ->
                answered.getAndSet(true) ? CompletableFuture.completedFuture(Optional.empty()) : firstAnswer.toFuture());
    }

    private static CompletableFuture<Optional<String>> validationOf(FixApplication application) {
        CompletableFuture<Optional<String>> validation = new CompletableFuture<>();
        when(application.validateLogon(any(), any(), any())).thenReturn(validation);
        return validation;
    }

    private void acceptorSendsMessagesOnFirstLogon() {
        AtomicBoolean sent = new AtomicBoolean();
        doAnswer(invocation -> {
            if (!sent.getAndSet(true)) {
                sendMessagesAfterLogon(invocation.getArgument(0, FixSession.class));
            }
            return null;
        }).when(fixAcceptorApplication).onLogon(any(), any());
        when(fixAcceptorApplication.onResendRequest(any(), any(), any())).thenReturn(true);
    }

    private void sendMessagesAfterLogon(FixSession sender) {
        IntStream.range(0, MESSAGES_SENT_AFTER_LOGON).forEach(i -> sender.send(encodeTestMessage(i), null));
    }

    private static void sendMessagesFrom(RawFixSocketClient.Session peer, long firstSeqNum) throws IOException {
        for (int i = 0; i < MESSAGES_SENT_AFTER_LOGON; i++) {
            peer.send(testMessage(peer, firstSeqNum + i, i));
        }
    }

    private static RawFixSocketClient.Session.Message testMessage(RawFixSocketClient.Session peer, long seqNum, int index) {
        return peer.message(MessageTypes.Email, seqNum).set(EmailThreadID.get(), "test thread id " + index)
                .set(EmailType.get(), "0").set(Subject.get(), "test").set(NoLinesOfText.get(), "1").set(Text.get(), "test");
    }

    private static List<String> messagesSentAfterLogon() {
        return IntStream.range(0, MESSAGES_SENT_AFTER_LOGON).mapToObj(i -> "test thread id " + i).collect(toList());
    }

    private List<String> receivedBy(ConnectorType connectorType) {
        return getDecodedFixMessages(connectorType).stream()
                .map(message -> message.getString(EmailThreadID.get(), ""))
                .collect(toList());
    }

    private void assertInitiatorReceivesEachMessageOnce() {
        await().untilAsserted(() -> assertThat(receivedBy(ConnectorType.INITIATOR)).isEqualTo(messagesSentAfterLogon()));
        await().during(REJECTION_SETTLE_TIME).untilAsserted(() -> {
            assertThat(fixInitiatorSession.isLoggedIn()).isTrue();
            assertThat(initiatorMessagesStore.getIncomingSeqNum()).isEqualTo(acceptorMessagesStore.getOutgoingSeqNum());
            assertThat(acceptorMessagesStore.getIncomingSeqNum()).isEqualTo(initiatorMessagesStore.getOutgoingSeqNum());
        });
        assertThat(receivedBy(ConnectorType.INITIATOR)).isEqualTo(messagesSentAfterLogon());
        assertThat(initiatorLogger.getOutgoingMessages())
                .flatExtracting(message -> FixMessageFields.valuesOf(message, CoreFields.MESSAGE_TYPE))
                .doesNotContain(MessageTypes.BusinessMessageReject.code(), MessageTypes.SequenceReset.code());
    }

    private RawFixSocketClient.Session acceptInitiator(ServerSocket rawAcceptor) throws IOException {
        fixInitiator.start();
        trapCreatedFixSession(ConnectorType.INITIATOR);
        fixInitiatorSession.logon();
        FixSessionId initiator = getInitiatorFixSessionSettings().build().getFixSessionId();
        RawFixSocketClient.Session peer = RawFixSocketClient.wrap(rawAcceptor.accept(), initiator.getFixVersion(),
                initiator.getTargetCompID().getValue(), initiator.getSenderCompID().getValue());
        peer.readMessageOfType(MessageTypes.Logon, PEER_TIMEOUT);
        return peer;
    }

    /**
     * Ends early, without a Logout, once nothing more arrives.
     */
    private static List<String> readMessageTypesUpToLogout(RawFixSocketClient.Session peer) throws IOException {
        List<String> messageTypes = new ArrayList<>();
        String message;
        do {
            message = peer.readMessage(PEER_TIMEOUT.dividedBy(2));
            messageTypes.addAll(FixMessageFields.valuesOf(message, CoreFields.MESSAGE_TYPE));
        } while (!message.isEmpty() && !messageTypes.contains(CoreMessageType.LOGOUT.code()));
        return messageTypes;
    }

    private RawFixSocketClient.Session connectAs(FixSessionId initiator) throws IOException {
        return RawFixSocketClient.connect(acceptorPort, initiator.getFixVersion(), initiator.getSenderCompID().getValue(),
                initiator.getTargetCompID().getValue(), Duration.ofSeconds(10));
    }

    private static RawFixSocketClient.Session.Message logon(RawFixSocketClient.Session peer) {
        return peer.message(MessageTypes.Logon, 1).set(EncryptMethod.get(), "0").set(HeartBtInt.get(), "5");
    }

    private static RawFixSocketClient.Session.Message resettingLogon(RawFixSocketClient.Session peer) {
        return logon(peer).set(ResetSeqNumFlag.get(), "Y");
    }

    @RequiredArgsConstructor
    private enum LogonAnswer {
        ACCEPTED_AT_ONCE(Optional.empty(), Duration.ZERO),
        ACCEPTED_LATER(Optional.empty(), LATE_ANSWER),
        REFUSED_AT_ONCE(Optional.of("not yet"), Duration.ZERO),
        REFUSED_LATER(Optional.of("not yet"), LATE_ANSWER);

        private final Optional<String> refusal;
        private final Duration delay;

        private CompletableFuture<Optional<String>> toFuture() {
            return delay.isZero() ? CompletableFuture.completedFuture(refusal)
                    : CompletableFuture.supplyAsync(() -> refusal, CompletableFuture.delayedExecutor(delay.toMillis(), TimeUnit.MILLISECONDS));
        }
    }
}
