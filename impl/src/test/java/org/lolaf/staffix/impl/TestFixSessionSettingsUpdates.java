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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.fields.CoreFields;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.msg.CoreMessageType;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionStatus;
import org.lolaf.staffix.impl.session.FixSessionImpl;
import org.lolaf.staffix.tests.FixMessageFields;
import org.lolaf.staffix.tests.TestingClock;
import org.lolaf.staffix.tests.TestingFixAlertsPublisherSettings;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;
import org.lolaf.staffix.tests.TestingLogger;

import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Settings updated or removed through the admin API, as an operator does from the console.
 */
class TestFixSessionSettingsUpdates extends AbstractFixTests {

    private static final ZonedDateTime SESSION_TIME = ZonedDateTime.of(2026, 3, 9, 12, 0, 0, 0, ZoneOffset.UTC);

    @Test
    void anInitiatorUpdatedWhileLoggedOutLogsOnWithTheNewSettings() {
        assertTheNextLogonUsesTheUpdate(ConnectorType.INITIATOR);
    }

    @Test
    void anAcceptorUpdatedWhileLoggedOutLogsOnWithTheNewSettings() {
        assertTheNextLogonUsesTheUpdate(ConnectorType.ACCEPTOR);
    }

    @Test
    void anInitiatorLoggedOutByAnOperatorStaysLoggedOutAcrossAnUpdate() {
        setupInitiatorSessionSettings(s -> s.desiredSessionState(FixSessionDesiredState.LOGGED_IN).build());
        logonClient();
        FixSessionSettings settings = logoutThroughTheAdminApi(ConnectorType.INITIATOR);

        updateThroughTheAdminApi(ConnectorType.INITIATOR, settings.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build());

        assertThat(currentSession(ConnectorType.INITIATOR, settings.getFixSessionId()).getStatus())
                .isEqualTo(FixSessionStatus.LOGGED_OUT_BY_OPERATOR);
    }

    /**
     * The acceptor answers nothing to a Logon it refuses, so the initiator timing out on it, and logging on again, is
     * what shows the refusal.
     */
    @Test
    void anAcceptorLoggedOutByAnOperatorStaysLoggedOutAcrossAnUpdate() {
        setupInitiatorSessionSettings(s -> s.logInOrOutResponseTimeout(Duration.ofMillis(300)).build());
        logonClient();
        FixSessionSettings settings = logoutThroughTheAdminApi(ConnectorType.ACCEPTOR);

        updateThroughTheAdminApi(ConnectorType.ACCEPTOR, settings.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build());
        int logonsBefore = logonsSent(ConnectorType.INITIATOR).size();
        getFixSession(ConnectorType.INITIATOR).logon();

        await().untilAsserted(() -> assertThat(logonsSent(ConnectorType.INITIATOR)).hasSizeGreaterThan(logonsBefore + 1));
        assertThat(getFixSession(ConnectorType.INITIATOR).isLoggedIn()).isFalse();
        assertThat(currentSession(ConnectorType.ACCEPTOR, settings.getFixSessionId()).getStatus())
                .isEqualTo(FixSessionStatus.LOGGED_OUT_BY_OPERATOR);
    }

    /**
     * The initiator's settings say logged out, as does the operator's logout, so only the update can log it on.
     */
    @Test
    void anUpdateChangingTheDesiredStateOverridesTheOperatorsLogout() {
        logonClient();
        FixSessionSettings settings = logoutThroughTheAdminApi(ConnectorType.INITIATOR);
        assertThat(settings.getDesiredSessionState()).isEqualTo(FixSessionDesiredState.LOGGED_OUT);

        updateThroughTheAdminApi(ConnectorType.INITIATOR, settings.toBuilder()
                .desiredSessionState(FixSessionDesiredState.LOGGED_IN)
                .build());

        await().untilAsserted(() -> assertThat(currentSession(ConnectorType.INITIATOR, settings.getFixSessionId()).isLoggedIn()).isTrue());
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aRestartAppliesTheUpdateToTheLiveSessionAtOnce(ConnectorType connectorType) {
        logonClient();
        FixSessionImpl liveSession = getFixSessionImpl(connectorType);
        FixSessionSettings settings = liveSession.getFixSessionSettings();
        int logonsBefore = logonsSent(connectorType).size();

        adminApi(connectorType).updateFixSessionSettings(settings.getFixSessionId(),
                settings.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build(), true);

        assertThat(currentSession(connectorType, settings.getFixSessionId())).isNotSameAs(liveSession);
        assertTheLogonAfterUsesTheUpdate(connectorType, logonsBefore, "Restarted by the admin API on its pending settings");
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aRemovalStopsTheLiveSessionForGood(ConnectorType connectorType) {
        logonClient();
        FixSessionImpl liveSession = getFixSessionImpl(connectorType);
        int logonsBefore = logonsSent(connectorType).size();

        removeThroughTheAdminApi(connectorType);

        await().untilAsserted(() -> assertThat(liveSession.isConnected()).isFalse());
        await().during(Duration.ofSeconds(1)).untilAsserted(() -> assertThat(logonsSent(connectorType)).hasSize(logonsBefore));
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aHeldUpdateAppliesAfterAnOperatorsLogoutAndLogon(ConnectorType connectorType) {
        logonClient();
        int logonsBefore = holdAnUpdateOfTheLiveSession(connectorType);

        FixSessionSettings settings = logoutThroughTheAdminApi(connectorType);
        adminApi(connectorType).logonSession(settings.getFixSessionId());
        if (connectorType == ConnectorType.ACCEPTOR) {
            getFixSession(ConnectorType.INITIATOR).logon();
        }

        assertTheLogonAfterUsesTheUpdate(connectorType, logonsBefore, "Rebuilt on its pending settings");
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aHeldUpdateAppliesOnReconnection(ConnectorType connectorType) {
        logonClient();
        int logonsBefore = holdAnUpdateOfTheLiveSession(connectorType);

        getFixSessionImpl(connectorType).disconnect();

        assertTheLogonAfterUsesTheUpdate(connectorType, logonsBefore, "Rebuilt on its pending settings");
    }

    /**
     * The initiator answers the acceptor's silence outside the window by timing out and logging on again, which is
     * what brings it back once the window reopens.
     */
    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aHeldUpdateAppliesWhenTheSessionTimeWindowReopens(ConnectorType connectorType) {
        TestingClock clock = connectorType.select(fixInitiatorClock, fixAcceptorClock);
        clock.toAdvanceableTime(SESSION_TIME.toInstant());
        if (connectorType == ConnectorType.ACCEPTOR) {
            setupInitiatorSessionSettings(s -> s.logInOrOutResponseTimeout(Duration.ofMillis(300)).build());
        }
        LocalTime base = SESSION_TIME.toLocalTime();
        setupSessionSettings(connectorType, s -> s
                .sessionScheduleSettings(weeklyWindow(base.minusSeconds(2), base.plusSeconds(3)))
                .desiredSessionState(FixSessionDesiredState.LOGGED_IN)
                .build());
        logonClient();
        int logonsBefore = holdAnUpdateOfTheLiveSession(connectorType);

        clock.advance(Duration.ofSeconds(4));
        await().untilAsserted(() -> assertThat(getLogger(connectorType).getEvents()).contains("FIX session outside of timeframe"));
        clock.advance(Duration.ofDays(7).minusSeconds(5));

        assertTheLogonAfterUsesTheUpdate(connectorType, logonsBefore, "Rebuilt on its pending settings");
    }

    private static FixSessionSettings.SessionScheduleSettings weeklyWindow(LocalTime start, LocalTime end) {
        return FixSessionSettings.SessionScheduleSettings.builder()
                .timeZone(TimeZone.getTimeZone("UTC"))
                .sessionSchedule(FixSessionSettings.SessionScheduleSettings.ScheduleEntry.builder()
                        .startDay(SESSION_TIME.getDayOfWeek())
                        .startTime(start)
                        .endDay(SESSION_TIME.getDayOfWeek())
                        .endTime(end)
                        .build())
                .build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInitiatorStartsOnTheSettingsItsStoreHoldsNow(boolean startedBefore) {
        FixSessionSettings settings = getInitiatorFixSessionSettings().build();
        if (startedBefore) {
            fixInitiator.start().stop();
        }

        updateThroughTheAdminApi(ConnectorType.INITIATOR, settings.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build());
        fixInitiator.start();

        assertThat(((FixSessionImpl) fixInitiator.getSession()).getFixSessionSettings().getSendingTimeAccuracy()).isEqualTo(TimeUnit.SECONDS);
        assertThat(adminApi(ConnectorType.INITIATOR).getManagedFixSessions()).containsExactly(fixInitiator.getSession());
    }

    @Test
    void anInitiatorWhoseSessionWasRemovedBeforeItsStartRunsOnceItIsAddedBack() {
        FixSessionSettings settings = getInitiatorFixSessionSettings().build();
        AdminApi admin = adminApi(ConnectorType.INITIATOR);
        String store = admin.findFixSessionsSettingsStore(settings.getFixSessionId(), settings.getFixSessionType()).orElseThrow();
        admin.removeFixSessionSettings(settings.getFixSessionId(), settings.getFixSessionType());

        fixInitiator.start();
        assertThat(fixInitiator.isStarted()).isTrue();
        assertThat(fixInitiator.getSession()).isNull();

        admin.addFixSessionSettings(store, settings);
        assertThat(fixInitiator.getSession().getFixSessionId()).isEqualTo(settings.getFixSessionId());
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void theComponentsALiveSessionLeavesAreRemovableOnlyOnceItHasLeftThem(ConnectorType connectorType) {
        AtomicBoolean stopped = new AtomicBoolean();
        ComponentDefinition<?> component = definition(TestingFixMessagesStoreSettings.builder().instanceId("old").onStop(() -> stopped.set(true))
                .testingFixSessionMessagesStore(new TestingFixSessionMessagesStore()).build());
        AdminApi admin = adminApi(connectorType);
        admin.addComponent(admin.getComponentsStoresInstanceIds().get(0), component);
        logonClient();
        FixSessionSettings settings = getFixSessionImpl(connectorType).getFixSessionSettings();
        FixSessionId id = settings.getFixSessionId();
        admin.updateFixSessionSettings(id, settings.toBuilder().fixMessageStoreInstanceId("old").build(), true);
        await().untilAsserted(() -> assertThat(currentSession(connectorType, id).isLoggedIn()).isTrue());

        admin.updateFixSessionSettings(id, settings, false);

        assertThatThrownBy(() -> admin.removeComponent(component)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("which these sessions still run on").hasMessageContaining(id.getQualifiedName());
        assertThat(stopped).isFalse();

        admin.updateFixSessionSettings(id, settings, true);
        admin.removeComponent(component);
        assertThat(stopped).isTrue();
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aLiveSessionMovesToAReplacedComponentWhenItNextConnects(ConnectorType connectorType) {
        LoggerReplacement logger = new LoggerReplacement(connectorType);
        logonClient();
        FixSessionImpl liveSession = getFixSessionImpl(connectorType);

        logger.replace(false);

        assertThat(currentSession(connectorType, liveSession.getFixSessionId())).as("held, not restarted").isSameAs(liveSession);
        assertThat(liveSession.hasPendingSettingsUpdate()).isTrue();
        assertThat(liveSession.isLoggedIn()).isTrue();
        assertThat(logger.oldStopped).isFalse();

        liveSession.disconnect();

        await().ignoreException(NoSuchElementException.class).untilAsserted(() -> assertThat(currentSession(connectorType, liveSession.getFixSessionId()).isLoggedIn()).isTrue());
        assertThat(logger.replacement.getOutgoingMessages()).isNotEmpty();
        await().untilTrue(logger.oldStopped);
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aRestartMovesALiveSessionToAReplacedComponentAtOnce(ConnectorType connectorType) {
        LoggerReplacement logger = new LoggerReplacement(connectorType);
        logonClient();
        FixSessionImpl liveSession = getFixSessionImpl(connectorType);

        logger.replace(true);

        assertThat(currentSession(connectorType, liveSession.getFixSessionId())).isNotSameAs(liveSession);
        await().untilTrue(logger.oldStopped);
        await().untilAsserted(() -> assertThat(logger.replacement.getOutgoingMessages()).isNotEmpty());
    }

    @Test
    void aSessionThatIsNotConnectedMovesToAReplacedComponentAtOnce() {
        LoggerReplacement logger = new LoggerReplacement(ConnectorType.ACCEPTOR);
        fixAcceptor.start();
        FixSession session = fixAcceptor.getSessions().iterator().next();

        logger.replace(false);

        assertThat(currentSession(ConnectorType.ACCEPTOR, session.getFixSessionId())).isNotSameAs(session);
        await().untilTrue(logger.oldStopped);
    }

    @Test
    void anAcceptorSessionThatFailedToStartOnAReplacementRunsOnTheNextOne() {
        logonClient();
        FixSessionId id = logoutThroughTheAdminApi(ConnectorType.ACCEPTOR).getFixSessionId();
        // it dials again, and a connected session would only move to the replacement later
        fixInitiator.stop();
        await().untilAsserted(() -> assertThat(currentSession(ConnectorType.ACCEPTOR, id).isConnected()).isFalse());
        AdminApi admin = adminApi(ConnectorType.ACCEPTOR);

        assertThatThrownBy(() -> admin.replaceComponent(brokenLogger(ConnectorType.ACCEPTOR), false, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(id.getQualifiedName());
        assertThat(fixAcceptor.getSessions()).isEmpty();
        admin.replaceComponent(workingLogger(ConnectorType.ACCEPTOR), false, false);

        assertThat(currentSession(ConnectorType.ACCEPTOR, id).getStatus())
                .as("the operator's logout is kept").isEqualTo(FixSessionStatus.LOGGED_OUT_BY_OPERATOR);
        admin.logonSession(id);
        fixInitiator.start();
        fixInitiator.getSession().logon();
        await().untilAsserted(() -> assertThat(currentSession(ConnectorType.ACCEPTOR, id).isLoggedIn()).isTrue());
    }

    @Test
    void anAcceptorSessionThatFailedToStartKeepsTheOperatorsLogoutOnceItsSettingsRepairIt() {
        AtomicBoolean applicationDown = new AtomicBoolean();
        doAnswer(invocation -> {
            if (applicationDown.get()) {
                throw new IllegalStateException("application down");
            }
            return List.of();
        }).when(fixAcceptorApplication).setup(any(), any(), any());
        logonClient();
        FixSessionSettings settings = logoutThroughTheAdminApi(ConnectorType.ACCEPTOR);
        fixInitiator.stop();
        await().untilAsserted(() -> assertThat(currentSession(ConnectorType.ACCEPTOR, settings.getFixSessionId()).isConnected()).isFalse());
        AdminApi admin = adminApi(ConnectorType.ACCEPTOR);
        applicationDown.set(true);
        assertThatThrownBy(() -> admin.replaceComponent(workingLogger(ConnectorType.ACCEPTOR), false, false))
                .isInstanceOf(IllegalStateException.class);
        applicationDown.set(false);

        admin.updateFixSessionSettings(settings.getFixSessionId(), settings.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build(), false);

        assertThat(currentSession(ConnectorType.ACCEPTOR, settings.getFixSessionId()).getStatus()).isEqualTo(FixSessionStatus.LOGGED_OUT_BY_OPERATOR);
    }

    @Test
    void anAcceptorSessionThatFailsToStartReleasesItsComponents() {
        AtomicBoolean stopped = new AtomicBoolean();
        fixAcceptor.start();
        AdminApi admin = adminApi(ConnectorType.ACCEPTOR);
        doThrow(new IllegalStateException("application down")).when(fixAcceptorApplication).setup(any(), any(), any());

        assertThatThrownBy(() -> admin.replaceComponent(definition(TestingFixMessagesLoggerSettings.builder()
                .testingLogger(getLogger(ConnectorType.ACCEPTOR)).onStop(() -> stopped.set(true)).build()), false, false))
                .isInstanceOf(IllegalStateException.class);

        verify(fixAcceptorApplication, times(2)).onSessionPreDestroy(any());
        setupOrResetFixAcceptorApplication();
        admin.replaceComponent(workingLogger(ConnectorType.ACCEPTOR), false, false);
        assertThat(fixAcceptor.getSessions()).hasSize(1);
        await().untilTrue(stopped);
    }

    @Test
    void anInitiatorSessionThatFailedToStartOnAReplacementRunsOnTheNextOne() {
        logonClient();
        FixSessionId id = logoutThroughTheAdminApi(ConnectorType.INITIATOR).getFixSessionId();
        AdminApi admin = adminApi(ConnectorType.INITIATOR);

        assertThatThrownBy(() -> admin.replaceComponent(brokenLogger(ConnectorType.INITIATOR), false, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(id.getQualifiedName());
        assertThat(fixInitiator.isStarted()).isTrue();
        admin.replaceComponent(workingLogger(ConnectorType.INITIATOR), false, false);

        assertThat(fixInitiator.getSession().getStatus()).as("the operator's logout is kept").isEqualTo(FixSessionStatus.LOGGED_OUT_BY_OPERATOR);
        admin.logonSession(id);
        await().untilAsserted(() -> assertThat(fixInitiator.getSession().isLoggedIn()).isTrue());
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aLiveSessionThatFailsToRestartOnAReplacementIsNamed(ConnectorType connectorType) {
        logonClient();
        FixSessionId id = getFixSessionImpl(connectorType).getFixSessionId();
        AdminApi admin = adminApi(connectorType);

        assertThatThrownBy(() -> admin.replaceComponent(brokenLogger(connectorType), true, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("failed to start").hasMessageContaining(id.getQualifiedName());

        assertThat(admin.getManagedFixSessions()).noneMatch(FixSession::isLoggedIn);
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aSessionWhoseOldComponentFailsToCloseRunsOnTheReplacement(ConnectorType connectorType) {
        AdminApi admin = adminApi(connectorType);
        admin.replaceComponent(loggerFailingAsItsSessionsEnd(), false, false);
        logonClient();
        FixSessionImpl liveSession = getFixSessionImpl(connectorType);
        TestingLogger replacement = new TestingLogger("REPLACEMENT");

        admin.replaceComponent(definition(TestingFixMessagesLoggerSettings.builder().testingLogger(replacement).build()), true, false);

        await().ignoreException(NoSuchElementException.class)
                .untilAsserted(() -> assertThat(currentSession(connectorType, liveSession.getFixSessionId()).isLoggedIn()).isTrue());
        assertThat(currentSession(connectorType, liveSession.getFixSessionId())).isNotSameAs(liveSession);
        assertThat(replacement.getOutgoingMessages()).isNotEmpty();
    }

    private static ComponentDefinition<?> loggerFailingAsItsSessionsEnd() {
        FixMessagesLogger.Logger logger = mock(FixMessagesLogger.Logger.class);
        when(logger.isLoggingEvents()).thenReturn(true);
        try {
            doThrow(new IllegalStateException("no disk")).when(logger).logEvent(any(), eq("FIX Session destroyed"));
        } catch (FixMessagesLogger.LoggingException neverThrown) {
            throw new AssertionError(neverThrown);
        }
        when(logger.stop(any())).thenThrow(new IllegalStateException("cannot flush"));
        return definition(TestingFixMessagesLoggerSettings.builder().testingLogger(logger).build());
    }

    private ComponentDefinition<?> workingLogger(ConnectorType connectorType) {
        return definition(TestingFixMessagesLoggerSettings.builder().testingLogger(getLogger(connectorType)).build());
    }

    private static ComponentDefinition<?> brokenLogger(ConnectorType connectorType) {
        return definition(TestingFixMessagesLoggerSettings.builder().testingLogger(new TestingLogger(connectorType.name()) {
            @Override
            public boolean isLoggingOutgoing() {
                throw new IllegalStateException("no disk");
            }
        }).build());
    }

    @Test
    void aSessionNamingAPublisherTheEngineDidNotHaveMovesToItOnceAdded() {
        AdminApi admin = adminApi(ConnectorType.ACCEPTOR);
        logonClient();
        FixSessionImpl liveSession = getFixSessionImpl(ConnectorType.ACCEPTOR);
        assertThat(liveSession.hasPendingSettingsUpdate()).isFalse();

        admin.addComponent(admin.getComponentsStoresInstanceIds().get(0), definition(TestingFixAlertsPublisherSettings.builder().build()));

        assertThat(liveSession.hasPendingSettingsUpdate()).isTrue();
        assertThat(liveSession.isLoggedIn()).isTrue();
    }

    private static ComponentDefinition<?> definition(ComponentSettings<?> settings) {
        ComponentDefinition<?> definition = mock(ComponentDefinition.class, CALLS_REAL_METHODS);
        doReturn(settings).when(definition).getSettings();
        return definition;
    }

    /**
     * Replaces the logger of a side twice: the first time so that the one its sessions start on tells when it stops.
     */
    private class LoggerReplacement {

        private final AdminApi admin;
        private final AtomicBoolean oldStopped;
        private final TestingLogger replacement;

        private LoggerReplacement(ConnectorType connectorType) {
            this.admin = adminApi(connectorType);
            this.oldStopped = new AtomicBoolean();
            this.replacement = new TestingLogger("REPLACEMENT");
            admin.replaceComponent(definition(TestingFixMessagesLoggerSettings.builder()
                    .testingLogger(getLogger(connectorType)).onStop(() -> oldStopped.set(true)).build()), false, false);
        }

        private void replace(boolean restartLiveSessions) {
            admin.replaceComponent(definition(TestingFixMessagesLoggerSettings.builder().testingLogger(replacement).build()),
                    restartLiveSessions, false);
        }
    }

    /**
     * @return the number of Logons the side had sent before the update
     */
    private int holdAnUpdateOfTheLiveSession(ConnectorType connectorType) {
        FixSessionImpl liveSession = getFixSessionImpl(connectorType);
        FixSessionSettings settings = liveSession.getFixSessionSettings();
        assertThat(settings.getSendingTimeAccuracy()).isNotEqualTo(TimeUnit.SECONDS);
        int logonsBefore = logonsSent(connectorType).size();

        updateThroughTheAdminApi(connectorType, settings.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build());

        assertThat(currentSession(connectorType, settings.getFixSessionId())).as("held, not restarted").isSameAs(liveSession);
        assertThat(liveSession.hasPendingSettingsUpdate()).isTrue();
        await().untilAsserted(() -> assertThat(getLogger(connectorType).getEvents())
                .contains("Settings updated, applying them when it next connects"));
        return logonsBefore;
    }

    private void assertTheNextLogonUsesTheUpdate(ConnectorType connectorType) {
        logonClient();
        FixSessionSettings settings = logoutThroughTheAdminApi(connectorType);
        assertThat(settings.getSendingTimeAccuracy()).isNotEqualTo(TimeUnit.SECONDS);
        int logonsBefore = logonsSent(connectorType).size();

        updateThroughTheAdminApi(connectorType, settings.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build());
        adminApi(connectorType).logonSession(settings.getFixSessionId());
        if (connectorType == ConnectorType.ACCEPTOR) {
            getFixSession(ConnectorType.INITIATOR).logon();
        }

        assertTheLogonAfterUsesTheUpdate(connectorType, logonsBefore, "Rebuilt on updated settings");
    }

    private void assertTheLogonAfterUsesTheUpdate(ConnectorType connectorType, int logonsBefore, String rebuildEvent) {
        await().untilAsserted(() -> assertThat(logonsSent(connectorType)).hasSizeGreaterThan(logonsBefore));
        String logon = logonsSent(connectorType).get(logonsBefore);
        assertThat(FixMessageFields.valuesOf(logon, CoreFields.SENDING_TIME))
                .as("SendingTime(52) to the second: %s", logon)
                .singleElement().asString().doesNotContain(".");
        FixSession running = connectorType == ConnectorType.INITIATOR ? fixInitiator.getSession()
                : fixAcceptor.getSessions().iterator().next();
        assertThat(running.hasPendingSettingsUpdate()).isFalse();
        await().untilAsserted(() -> assertThat(getLogger(connectorType).getEvents()).contains(rebuildEvent));
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aLiveSessionThatCannotRestartOnNewSettingsRunsAgainOnItsOldOnes(ConnectorType connectorType) {
        refuseASendingTimeToTheSecond(connectorType);
        logonClient();
        FixSessionSettings settings = getFixSessionImpl(connectorType).getFixSessionSettings();

        assertAnUpdateTheApplicationRefusesIsTakenBack(connectorType, settings, true);

        await().untilAsserted(() -> assertThat(currentSession(connectorType, settings.getFixSessionId()).isLoggedIn()).isTrue());
    }

    @ParameterizedTest
    @MethodSource("initiatorOrAcceptorParams")
    void aSessionLoggedOutByTheOperatorIsStillSoOnceItsOldSettingsAreBack(ConnectorType connectorType) {
        refuseASendingTimeToTheSecond(connectorType);
        logonClient();
        FixSessionSettings settings = logoutThroughTheAdminApi(connectorType);

        assertAnUpdateTheApplicationRefusesIsTakenBack(connectorType, settings, false);

        assertThat(currentSession(connectorType, settings.getFixSessionId()).getStatus()).isEqualTo(FixSessionStatus.LOGGED_OUT_BY_OPERATOR);
        adminApi(connectorType).logonSession(settings.getFixSessionId());
        getFixSession(ConnectorType.INITIATOR).logon();
        await().untilAsserted(() -> assertThat(currentSession(connectorType, settings.getFixSessionId()).isLoggedIn()).isTrue());
    }

    // to call before the engine threads run: Mockito would stub the callback one of them makes during the stubbing
    private void refuseASendingTimeToTheSecond(ConnectorType connectorType) {
        doThrow(new IllegalStateException("application down")).when(connectorType.select(fixInitiatorApplication, fixAcceptorApplication))
                .setup(argThat(settings -> settings.getSendingTimeAccuracy() == TimeUnit.SECONDS), any(), any());
    }

    private void assertAnUpdateTheApplicationRefusesIsTakenBack(ConnectorType connectorType, FixSessionSettings settings, boolean restart) {
        AdminApi admin = adminApi(connectorType);
        FixSessionSettings refused = settings.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build();

        assertThatThrownBy(() -> admin.updateFixSessionSettings(settings.getFixSessionId(), refused, restart)).hasMessage("application down");

        assertThat(admin.getManagedFixSessionsSettings()).contains(settings).doesNotContain(refused);
        assertThat(((FixSessionImpl) currentSession(connectorType, settings.getFixSessionId())).getFixSessionSettings()).isEqualTo(settings);
    }

    private FixSessionSettings logoutThroughTheAdminApi(ConnectorType connectorType) {
        FixSessionSettings settings = getFixSessionImpl(connectorType).getFixSessionSettings();
        adminApi(connectorType).logoutSession(settings.getFixSessionId());
        await().untilAsserted(() -> assertThat(getFixSession(ConnectorType.INITIATOR).isLoggedIn()).isFalse());
        await().untilAsserted(() -> assertThat(getFixSession(connectorType).isConnected()).isFalse());
        return settings;
    }

    private void updateThroughTheAdminApi(ConnectorType connectorType, FixSessionSettings settings) {
        adminApi(connectorType).updateFixSessionSettings(settings.getFixSessionId(), settings, false);
    }

    private void removeThroughTheAdminApi(ConnectorType connectorType) {
        FixSessionSettings settings = getFixSessionImpl(connectorType).getFixSessionSettings();
        adminApi(connectorType).removeFixSessionSettings(settings.getFixSessionId(), settings.getFixSessionType());
    }

    private AdminApi adminApi(ConnectorType connectorType) {
        return (AdminApi) connectorType.select(initiatorFixEngine, acceptorFixEngine);
    }

    private FixSession currentSession(ConnectorType connectorType, FixSessionId fixSessionId) {
        if (connectorType == ConnectorType.INITIATOR) {
            return fixInitiator.getSession();
        }
        return fixAcceptor.getSessions().stream()
                .filter(session -> session.getFixSessionId().equals(fixSessionId))
                .findFirst().orElseThrow();
    }

    private List<String> logonsSent(ConnectorType connectorType) {
        return getLogger(connectorType).getOutgoingMessages().stream()
                .filter(message -> FixMessageFields.hasFieldWithValue(message, CoreFields.MESSAGE_TYPE, CoreMessageType.LOGON.code()))
                .collect(Collectors.toList());
    }
}
