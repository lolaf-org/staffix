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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.*;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.admin.FixSessionComponents;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.AlertEvent;
import org.lolaf.staffix.api.alerting.AlertLevel;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.alerting.ProbeDefinition;
import org.lolaf.staffix.api.alerting.ProbeId;
import org.lolaf.staffix.api.alerting.ProbeScope;
import org.lolaf.staffix.api.alerting.ProbeState;
import org.lolaf.staffix.api.alerting.ProbesListener;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionProbeScope;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.session.plugins.PluginContext;
import org.lolaf.staffix.api.version.FixApiVersion;
import org.lolaf.staffix.api.version.FixApplVerID;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.api.version.SemVer;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.impl.session.SessionDownEvaluator;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.tests.TestingFixAlertsPublisherSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;
import org.lolaf.staffix.tests.TestingFixSessionMonitoringManagerSettings;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestFixEngineSessionsSettingsWrites {

    private static final String STORE_ID = "test-store";
    private static final String RESOLVED = "resolved-value";
    private static final Probe STORE_PROBE = Probe.builder().name("store-probe").description("Contributed by the store")
            .evaluator(Optional::empty).build();
    private static final FixApplicationSessionSettingDescriptor ACCOUNT =
            FixApplicationSessionSettingDescriptor.of("writes.account", "The account orders are booked to");

    private final ControllableSettingsStore store = new ControllableSettingsStore(STORE_ID);
    private final TestingFixAlertsPublisherSettings alertsPublisher = TestingFixAlertsPublisherSettings.builder().build();
    private final FixApplication application = mock(FixApplication.class);
    private FixEngine fixEngine;
    private AdminApi adminApi;

    private static FixSessionSettings session(String name, String target) {
        return FixSessionSettings.builder()
                .fixSessionId(FixSessionId.of(name, FixRegularVersion.VERSION_44, "SENDER", target))
                .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
                .desiredSessionState(FixSessionDesiredState.LOGGED_OUT)
                .fixApplicationSessionSetting(ACCOUNT, "ACC-1")
                .build();
    }

    @BeforeEach
    void startEngineWithAnAcceptorOnTheStore() {
        when(application.getFixApiVersion()).thenReturn(FixApiVersion.of("test app", SemVer.of(1, 0, 0), "test vendor"));
        when(application.getDictionaryId()).thenReturn(FixDictionaryId.of(FixRegularVersion.VERSION_44));
        when(application.getRequiredFixSessionSettings()).thenReturn(List.of(ACCOUNT));
        FixSessionsMonitoringManager monitoring = mock(FixSessionsMonitoringManager.class);
        when(monitoring.getInstanceId()).thenReturn("metrics");
        when(monitoring.matchesPluginClass(FixSessionsMonitoringManager.class)).thenReturn(true);
        fixEngine = FixEngineBuilder.builder()
                .instanceId("engine")
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(TestingFixMessagesStoreSettings.builder()
                                .testingFixSessionMessagesStore(new TestingFixSessionMessagesStore())
                                .probe(STORE_PROBE)
                                .build())
                        .fixAlertsPublisher(alertsPublisher)
                        .fixSessionsPlugin(TestingFixSessionMonitoringManagerSettings.builder()
                                .instanceId("metrics")
                                .mock(monitoring)
                                .build())
                        .fixSessionsPlugin(new OtherPluginSettings())
                        .build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder()
                        .application(ComponentSettings.DEFAULT_INSTANCE_ID, application)
                        .build())
                .fixSessionsSettingsStore(new ControllableSettingsStore.Settings(store))
                .build()
                .instance();
        fixEngine.start();
        fixEngine.newAcceptor(FixAcceptorBuilder.builder()
                .instanceId("acceptor")
                .bindAddress(new InetSocketAddress("localhost", 0))
                .targetFixSessionsSettingsStoreInstancesIds(List.of(STORE_ID))
                .build()).start();
        adminApi = (AdminApi) fixEngine;
    }

    @AfterEach
    void stopEngine() {
        fixEngine.stop(Deadline.unlimited());
    }

    @Test
    void listsWhatASessionsSettingsCanName() {
        FixSessionComponents components = adminApi.getFixSessionComponents();

        assertThat(components.getApplicationFactories()).singleElement().satisfies(factory -> {
            assertThat(factory.getInstanceId()).isEqualTo(ComponentSettings.DEFAULT_INSTANCE_ID);
            assertThat(factory.getApplicationIds()).containsExactly(ComponentSettings.DEFAULT_INSTANCE_ID);
        });
        assertThat(components.getMessagesStores()).containsExactly(ComponentSettings.DEFAULT_INSTANCE_ID);
        assertThat(components.getMessagesLoggers()).isEmpty();
        assertThat(components.getMessagesPipelines()).containsExactly(ComponentSettings.DEFAULT_INSTANCE_ID);
        assertThat(components.getAlertsPublishers()).containsExactly(ComponentSettings.DEFAULT_INSTANCE_ID);
        assertThat(components.getSessionsPlugins()).satisfiesExactly(
                plugin -> {
                    assertThat(plugin.getInstanceId()).isEqualTo("metrics");
                    assertThat(plugin.getPluginTypes()).containsExactly(FixSessionsMonitoringManager.class);
                },
                plugin -> {
                    assertThat(plugin.getInstanceId()).isEqualTo("metrics");
                    assertThat(plugin.getPluginTypes()).containsExactly(OtherPlugin.class);
                });
    }

    @Test
    void aSessionWithoutMonitoringHasNoMetersAndAnUnknownOneIsRefused() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);

        assertThat(adminApi.getFixSessionMeters(alpha.getFixSessionId())).isEmpty();
        assertThatThrownBy(() -> adminApi.getFixSessionMeters(session("beta", "BETA").getFixSessionId()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anAddedSessionIsServedAndFoundInItsStore() {
        FixSessionSettings alpha = session("alpha", "ALPHA");

        adminApi.addFixSessionSettings(STORE_ID, alpha);

        assertThat(adminApi.getIncomingSeqNum(alpha.getFixSessionId())).isPositive();
        assertThat(adminApi.findFixSessionsSettingsStore(alpha.getFixSessionId(), FixSession.FixSessionType.ACCEPTOR))
                .contains(STORE_ID);
        assertThat(adminApi.isFixSessionsSettingsStorePersistent(STORE_ID)).isFalse();
        assertThat(adminApi.getFixSessionsSettingsStoreConfigValueResolvers(STORE_ID)).isEmpty();
        assertThatThrownBy(() -> adminApi.getFixSessionsSettingsStoreConfigValueResolvers("missing")).isInstanceOf(IllegalArgumentException.class);
        assertThat(adminApi.getFixApplicationSessionSettingDescriptors(alpha.getFixSessionId())).containsExactly(ACCOUNT);
    }

    @Test
    void aNameAlreadyTakenIsRefused() {
        adminApi.addFixSessionSettings(STORE_ID, session("alpha", "ALPHA"));

        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, session("alpha", "BETA")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already has a session default.alpha");
    }

    @Test
    void invalidSettingsOrAnUnknownStoreAreRefusedBeforeAnythingChanges() {
        FixSessionSettings invalid = session("alpha", "ALPHA").toBuilder()
                .validationSettings(FixSessionSettings.ValidationSettings.builder().maxMessageSize(0).build())
                .build();

        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adminApi.addFixSessionSettings("missing", session("alpha", "ALPHA")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing");
        assertThat(store.getSettings()).isEmpty();
    }

    @Test
    void settingsNamingAComponentTheEngineDoesNotHaveAreRefusedBeforeAnythingChanges() {
        FixSessionSettings alpha = session("alpha", "ALPHA");

        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, alpha.toBuilder().fixMessageStoreInstanceId("jdbc").build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("The engine has no messages-store 'jdbc' within: 'default'");
        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, alpha.toBuilder().fixApplicationFactoryInstanceId("spring").build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("application factory for id spring");
        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, alpha.toBuilder().fixApplicationInstanceId("orders").build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("application for id 'orders' in application factory 'default' within: 'default'");
        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, alpha.toBuilder()
                .fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "otlp").build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("FixSessionsMonitoringManager 'otlp'")
                .hasMessageContaining("OtherPlugin 'metrics'");
        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, alpha.toBuilder().fixAlertsPublisherInstanceId("pager").build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("The engine has no alerts-publisher 'pager' within: 'default'");
        assertThat(store.getSettings()).isEmpty();
    }

    private static Stream<Arguments> placesNamingAComponent() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        return Stream.of(
                Arguments.of("/fixMessageStoreInstanceId", alpha.toBuilder().fixMessageStoreInstanceId(RESOLVED)),
                Arguments.of("/fixMessagesPipelineInstanceId", alpha.toBuilder().fixMessagesPipelineInstanceId(RESOLVED)),
                Arguments.of("/fixAlertsPublisherInstanceId", alpha.toBuilder().fixAlertsPublisherInstanceId(RESOLVED)),
                Arguments.of("/fixApplicationFactoryInstanceId", alpha.toBuilder().fixApplicationFactoryInstanceId(RESOLVED)),
                Arguments.of("/fixApplicationInstanceId", alpha.toBuilder().fixApplicationInstanceId(RESOLVED)),
                Arguments.of("/fixSessionPluginsInstanceIds/" + FixSessionsMonitoringManager.class.getName(),
                        alpha.toBuilder().fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, RESOLVED)));
    }

    @ParameterizedTest
    @MethodSource("placesNamingAComponent")
    void aComponentTheEngineDoesNotHaveIsNamedByItsPlaceholder(String place, FixSessionSettings.FixSessionSettingsBuilder<?, ?> naming) {
        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, naming.placeholders(Map.of(place, "${env:NAME}")).build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("the value of ${env:NAME}")
                .hasMessageNotContaining(RESOLVED);
        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, naming.placeholders(Map.of(place, "${env:NAME:hunter2}")).build()))
                .hasMessageContaining("the value of a placeholder")
                .hasMessageNotContaining("hunter2");
    }

    @Test
    void anUpdateNamingAnApplicationTheFactoryDoesNotServeIsRefused() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);

        assertThatThrownBy(() -> adminApi.updateFixSessionSettings(alpha.getFixSessionId(),
                alpha.toBuilder().fixApplicationInstanceId("orders").build(), true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(store.getSettings()).containsExactly(alpha);
    }

    @Test
    void aSessionOnAnotherVersionThanItsApplicationIsRefusedBeforeAnythingChanges() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        FixSessionSettings alpha42 = alpha.toBuilder()
                .fixSessionId(FixSessionId.of("alpha", FixRegularVersion.VERSION_42, "SENDER", "ALPHA"))
                .build();

        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, alpha42))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("speaks FIX.4.4");
        adminApi.addFixSessionSettings(STORE_ID, alpha);
        assertThatThrownBy(() -> adminApi.updateFixSessionSettings(alpha.getFixSessionId(), alpha42, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("speaks FIX.4.4");
        assertThat(store.getSettings()).containsExactly(alpha);
    }

    @Test
    void aFixtSessionCarryingItsApplicationsVersionIsAccepted() {
        FixSessionSettings alpha = session("alpha", "ALPHA").toBuilder()
                .fixSessionId(FixSessionId.ofFIXT11("alpha", FixApplVerID.FIX44, "SENDER", "ALPHA"))
                .build();

        adminApi.addFixSessionSettings(STORE_ID, alpha);

        assertThat(store.getSettings()).containsExactly(alpha);
    }

    @Test
    void aSessionSelectingAPluginTheEngineHasIsAccepted() {
        FixSessionSettings alpha = session("alpha", "ALPHA").toBuilder()
                .fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "metrics")
                .build();

        adminApi.addFixSessionSettings(STORE_ID, alpha);

        assertThat(store.getSettings()).containsExactly(alpha);
    }

    @Test
    void aSessionLackingASettingItsApplicationDeclaresIsRefusedAndCanBeAddedOnceItHasIt() {
        FixSessionSettings alpha = session("alpha", "ALPHA");

        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, withoutAccount(alpha)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("default.alpha")
                .hasMessageContaining("writes.account");
        assertThat(store.getSettings()).isEmpty();

        adminApi.addFixSessionSettings(STORE_ID, alpha);
        assertThat(adminApi.getIncomingSeqNum(alpha.getFixSessionId())).isPositive();
    }

    @Test
    void aReloadBringingASessionThatCannotStartIsRefusedBeforeAnythingChanges() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        FixSessionSettings beta = session("beta", "BETA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);

        store.setSource(session("gamma", "GAMMA"), withoutAccount(beta));
        assertThatThrownBy(() -> adminApi.reloadFixSessionsSettingsStore(STORE_ID, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Session default.beta lacks application settings its application declares: 'writes.account'");
        store.setSource(session("gamma", "GAMMA"), beta.toBuilder().fixMessageStoreInstanceId("no-such-store").build());
        assertThatThrownBy(() -> adminApi.reloadFixSessionsSettingsStore(STORE_ID, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no-such-store");

        assertThat(store.getSettings()).containsExactly(alpha);
        assertThat(adminApi.getIncomingSeqNum(alpha.getFixSessionId())).isPositive();
    }

    @Test
    void aReloadGoesOnAfterTheSessionsThatFailToStartAndNamesThem() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        FixSessionSettings beta = session("beta", "BETA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);
        adminApi.addFixSessionSettings(STORE_ID, beta);
        FixSessionSettings changedAlpha = alpha.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build();
        FixSessionSettings changedBeta = beta.toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build();
        FixSessionSettings delta = session("delta", "DELTA");
        FixSessionSettings gamma = session("gamma", "GAMMA");
        when(application.setup(argThat(settings -> List.of(changedAlpha, delta).contains(settings)), any(), any()))
                .thenThrow(new IllegalStateException("application down"), new IllegalStateException("application down"))
                .thenReturn(List.of());
        store.setSource(delta, gamma, changedAlpha, changedBeta);

        assertThatThrownBy(() -> adminApi.reloadFixSessionsSettingsStore(STORE_ID, true)).isInstanceOf(IllegalStateException.class)
                .hasMessage("The settings are reloaded, but these sessions failed to start: [default.alpha, default.delta]");

        assertThat(store.getSettings()).containsExactlyInAnyOrder(changedAlpha, changedBeta, gamma, delta);
        assertThat(adminApi.getManagedFixSessions()).extracting(FixSession::getFixSessionId)
                .containsExactlyInAnyOrder(beta.getFixSessionId(), gamma.getFixSessionId());

        adminApi.updateFixSessionSettings(alpha.getFixSessionId(), changedAlpha, true);
        assertThat(adminApi.getIncomingSeqNum(alpha.getFixSessionId())).as("tried again").isPositive();
    }

    @Test
    void aSessionThatCannotStartIsNotAdded() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        when(application.setup(any(), any(), any())).thenThrow(new IllegalStateException("application down")).thenReturn(List.of());

        assertThatThrownBy(() -> adminApi.addFixSessionSettings(STORE_ID, alpha)).hasMessageContaining("application down");
        assertThat(store.getSettings()).isEmpty();

        adminApi.addFixSessionSettings(STORE_ID, alpha);
        assertThat(adminApi.getIncomingSeqNum(alpha.getFixSessionId())).isPositive();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALPHA", "ALPHA2"})
    void anUpdateLackingASettingTheApplicationDeclaresLeavesTheSessionAsItWas(String target) {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);

        assertThatThrownBy(() -> adminApi.updateFixSessionSettings(alpha.getFixSessionId(), withoutAccount(session("alpha", target)), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("writes.account");

        assertThat(store.getSettings()).containsExactly(alpha);
        assertThat(adminApi.getIncomingSeqNum(alpha.getFixSessionId())).isPositive();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALPHA", "ALPHA2"})
    void anUpdateTheSessionCannotStartOnIsTakenBack(String target) {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);
        FixSessionSettings changed = session("alpha", target).toBuilder().sendingTimeAccuracy(TimeUnit.SECONDS).build();
        when(application.setup(any(), any(), any())).thenThrow(new IllegalStateException("application down")).thenReturn(List.of());

        assertThatThrownBy(() -> adminApi.updateFixSessionSettings(alpha.getFixSessionId(), changed, true))
                .hasMessageContaining("application down");

        assertThat(store.getSettings()).containsExactly(alpha);
        assertThat(adminApi.getManagedFixSessionsSettings()).containsExactly(alpha);
        assertThat(adminApi.getIncomingSeqNum(alpha.getFixSessionId())).isPositive();
    }

    private static FixSessionSettings withoutAccount(FixSessionSettings settings) {
        return settings.toBuilder().clearFixApplicationSessionSettings().build();
    }

    @Test
    void anUpdateKeepingTheIdReplacesTheSettingsInPlace() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);
        FixSessionSettings loggedIn = alpha.toBuilder().desiredSessionState(FixSessionDesiredState.LOGGED_IN).build();

        adminApi.updateFixSessionSettings(alpha.getFixSessionId(), loggedIn, false);

        assertThat(store.getSettings()).containsExactly(loggedIn);
    }

    @Test
    void anUpdateChangingTheCompIdsReplacesTheSession() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);
        FixSessionSettings retargeted = session("alpha", "ALPHA2");

        adminApi.updateFixSessionSettings(alpha.getFixSessionId(), retargeted, true);

        assertThat(store.getSettings()).containsExactly(retargeted);
        assertThat(adminApi.getIncomingSeqNum(retargeted.getFixSessionId())).isPositive();
        assertThatThrownBy(() -> adminApi.getIncomingSeqNum(alpha.getFixSessionId())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anUpdateChangingTheCompIdsWithoutARestartIsRefused() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);

        assertThatThrownBy(() -> adminApi.updateFixSessionSettings(alpha.getFixSessionId(), session("alpha", "ALPHA2"), false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ask for the restart");
        assertThat(store.getSettings()).containsExactly(alpha);
    }

    @Test
    void anUpdateCannotTakeAnotherSessionsName() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);
        adminApi.addFixSessionSettings(STORE_ID, session("beta", "BETA"));

        assertThatThrownBy(() -> adminApi.updateFixSessionSettings(alpha.getFixSessionId(), session("beta", "ALPHA"), true))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.getSettings()).contains(alpha);
    }

    @Test
    void aRemovedSessionIsNoLongerServed() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);

        adminApi.removeFixSessionSettings(alpha.getFixSessionId(), FixSession.FixSessionType.ACCEPTOR);

        assertThat(store.getSettings()).isEmpty();
        assertThatThrownBy(() -> adminApi.getIncomingSeqNum(alpha.getFixSessionId())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aSessionsProbesAreEvaluatedAndClearedWhenTheSessionIsRemoved() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);
        FixSession session = adminApi.getManagedFixSessions().stream()
                .filter(s -> s.getFixSessionId().equals(alpha.getFixSessionId()))
                .findFirst().orElseThrow();

        session.getProbes().add(Probe.builder().name("queue").description("Orders waiting")
                .evaluator(() -> Optional.of(Alert.warning("100 queued"))).onlyWhileActive(false).build());
        await().atMost(Duration.ofSeconds(5)).until(() -> !alertsPublisher.getEvents().isEmpty());
        adminApi.removeFixSessionSettings(alpha.getFixSessionId(), FixSession.FixSessionType.ACCEPTOR);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(alertsPublisher.getEvents())
                .extracting(AlertEvent::getType, event -> event.getProbeId().getScope())
                .containsExactly(tuple(AlertEvent.Type.RAISED, FixSessionProbeScope.of(alpha.getFixSessionId())),
                        tuple(AlertEvent.Type.CLEARED, FixSessionProbeScope.of(alpha.getFixSessionId()))));
    }

    @Test
    void theAdminApiListsASessionsProbesTheirStatesAndTheEnginesActiveAlerts() {
        List<String> added = new CopyOnWriteArrayList<>();
        List<ProbeState> transitions = new CopyOnWriteArrayList<>();
        adminApi.addProbesListener(new ProbesListener() {
            @Override
            public void onProbeAdded(ProbeScope scope, ProbeDefinition probe) {
                added.add(probe.getName());
            }

            @Override
            public void onProbeRemoved(ProbeScope scope, String probeName) {
            }

            @Override
            public void onAlertTransition(ProbeScope scope, ProbeState state) {
                transitions.add(state);
            }
        });
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);
        FixSession session = adminApi.getManagedFixSessions().stream()
                .filter(s -> s.getFixSessionId().equals(alpha.getFixSessionId()))
                .findFirst().orElseThrow();

        session.getProbes().add(Probe.builder().name("queue").description("Orders waiting")
                .evaluator(() -> Optional.of(Alert.warning("100 queued"))).onlyWhileActive(false).build());

        assertThat(adminApi.getProbeDefinitions(FixSessionProbeScope.of(alpha.getFixSessionId()))).extracting(ProbeDefinition::getName)
                .containsExactlyElementsOf(added).contains(SessionDownEvaluator.PROBE_NAME, "queue");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(adminApi.getActiveAlerts())
                .singleElement().satisfies(active -> {
                    assertThat(active.getScope()).isEqualTo(FixSessionProbeScope.of(alpha.getFixSessionId()));
                    assertThat(active.getProbeState().getProbeName()).isEqualTo("queue");
                }));
        assertThat(adminApi.getProbeStates(FixSessionProbeScope.of(alpha.getFixSessionId()))).extracting(ProbeState::getProbeName).contains("queue");
        // the evaluator marks the probe in alert before it notifies the listeners
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(transitions).extracting(ProbeState::getProbeName)
                .containsExactly("queue"));
        assertThatThrownBy(() -> adminApi.getProbeStates(FixSessionProbeScope.of(session("beta", "BETA").getFixSessionId())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> adminApi.clearAlert(ProbeId.of(FixSessionProbeScope.of(alpha.getFixSessionId()), "unknown")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aSessionCarriesTheProbesItsStoreContributes() {
        FixSessionSettings alpha = session("alpha", "ALPHA");
        adminApi.addFixSessionSettings(STORE_ID, alpha);

        FixSession session = adminApi.getManagedFixSessions().stream()
                .filter(s -> s.getFixSessionId().equals(alpha.getFixSessionId()))
                .findFirst().orElseThrow();
        assertThat(session.getProbes().list()).contains(STORE_PROBE);
    }

    @Test
    void aSessionWaitingForItsPeerInsideSessionTimeRaisesSessionDown() {
        FixSessionSettings alpha = session("alpha", "ALPHA").toBuilder()
                .desiredSessionState(FixSessionDesiredState.LOGGED_IN)
                .sessionDownAlertDelay(Duration.ofSeconds(1))
                .build();

        adminApi.addFixSessionSettings(STORE_ID, alpha);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(alertsPublisher.getEvents()).singleElement().satisfies(event -> {
            assertThat(event.getType()).isEqualTo(AlertEvent.Type.RAISED);
            assertThat(event.getSource()).isEqualTo("engine");
            assertThat(event.getProbeId().getName()).isEqualTo(SessionDownEvaluator.PROBE_NAME);
            assertThat(event.getAlert().getLevel()).isEqualTo(AlertLevel.CRITICAL);
        }));
    }

    @Test
    void anInitiatorSessionKeepsTheIdItsTargetsGiveIt() {
        FixSessionSettings initiator = session("alpha", "ALPHA").toBuilder()
                .fixSessionType(FixSession.FixSessionType.INITIATOR)
                .build();

        assertThatThrownBy(() -> adminApi.updateFixSessionSettings(initiator.getFixSessionId(), initiator.toBuilder()
                .fixSessionId(FixSessionId.of("alpha", FixRegularVersion.VERSION_44, "SENDER", "ALPHA2"))
                .build(), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("set by the initiator's targets");
    }

    @Test
    void writesToASessionNoStoreHoldsAreRefused() {
        FixSessionSettings alpha = session("alpha", "ALPHA");

        assertThatThrownBy(() -> adminApi.updateFixSessionSettings(alpha.getFixSessionId(), alpha, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No store holds");
        assertThatThrownBy(() -> adminApi.removeFixSessionSettings(alpha.getFixSessionId(), FixSession.FixSessionType.ACCEPTOR))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Of another type than the monitoring manager, so it may have the same id.
     */
    private static class OtherPluginSettings implements FixSessionsPluginSettings<OtherPlugin> {

        @Override
        public String getInstanceId() {
            return "metrics";
        }

        @Override
        public OtherPlugin instance(ObjectRegistry objects) {
            return new OtherPlugin();
        }
    }

    private static class OtherPlugin implements FixSessionsPlugin<PluginContext> {

        @Override
        public String getInstanceId() {
            return "metrics";
        }

        @Override
        public Optional<FixSessionPlugin<PluginContext, ?>> onSessionCreated(
                String fixEngineId, String fixInstanceId, FixSession fixSession, Collection<MessageType> incomingMessageTypes,
                Collection<MessageType> outgoingMessageTypes) {
            return Optional.empty();
        }
    }
}
