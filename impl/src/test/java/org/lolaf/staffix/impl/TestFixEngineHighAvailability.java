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
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ComponentProbeScope;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.AlertEvent;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.alerting.ProbeDefinition;
import org.lolaf.staffix.api.alerting.ProbeId;
import org.lolaf.staffix.api.alerting.ProbeScope;
import org.lolaf.staffix.api.alerting.ProbeState;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.alerting.ScopedProbeState;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.StoredComponentDefinition;
import org.lolaf.staffix.api.ha.FixEngineHa;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.monitoring.FixEngineMonitoringContext;
import org.lolaf.staffix.api.monitoring.FixEngineMonitoringManager;
import org.lolaf.staffix.api.monitoring.FixMeterDescriptor;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.msg.DecodedFixMessage;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionProbeScope;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.api.session.plugins.FixSessionPlugin;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.fix44.encoders.EmailEncoder;
import org.lolaf.staffix.fix44.fields.Subject;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.tests.TestingFixAlertsPublisherSettings;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;
import org.lolaf.staffix.tests.TestingFixSessionMonitoringManagerSettings;
import org.lolaf.staffix.tests.TestingHaSettings;
import org.lolaf.staffix.tests.TestingLogger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class TestFixEngineHighAvailability extends AbstractFixTests {

    private static final FixSessionId ADDED_SESSION = FixSessionId.of("added", FixRegularVersion.VERSION_44, "ADDED", "CLIENT");

    private final FixEngineHa ha;
    private final List<RecordingReplication> replications;
    private volatile FixEngineHa.EngineAccess engine;
    private boolean leadsOnBind;

    TestFixEngineHighAvailability() {
        this.ha = mock(FixEngineHa.class);
        this.replications = new CopyOnWriteArrayList<>();
    }

    private static FixSessionSettings.HaSessionSettings replicated(ReplicationMode mode) {
        return FixSessionSettings.HaSessionSettings.builder().replicationMode(mode).build();
    }

    /**
     * A highly available engine starts standby; this one leads as soon as it is bound.
     */
    private void withHighAvailability() {
        leadsOnBind = true;
        withStandbyHighAvailability();
    }

    private void withStandbyHighAvailability() {
        doAnswer(invocation -> {
            engine = invocation.getArgument(0);
            if (leadsOnBind) {
                engine.activate();
            }
            return null;
        }).when(ha).bind(any());
        when(ha.newReplication(any(), any(), any())).then(invocation -> {
            RecordingReplication replication = new RecordingReplication(invocation.getArgument(1));
            replications.add(replication);
            return replication;
        });
        initiatorFixEngineBuilder = initiatorFixEngineBuilder.toBuilder()
                .highAvailability(TestingHaSettings.builder().mock(ha).build())
                .build();
    }

    private static StoredComponentDefinition<?> component(AdminApi admin, String instanceId) {
        return admin.getChangeableComponents().stream()
                .filter(component -> component.getSettings().getInstanceId().equals(instanceId)).findFirst().orElseThrow();
    }

    private static boolean listening(InetSocketAddress address) {
        try (Socket socket = new Socket(address.getHostString(), address.getPort())) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void aStandbyEngineBuildsNoSessionUntilItLeads() {
        withStandbyHighAvailability();
        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)).build());
        startFixAcceptor();

        fixInitiator.start();

        assertThat(fixInitiator.isStarted()).isTrue();
        assertThat(fixInitiator.getSession()).isNull();
        verify(ha, never()).newReplication(any(), any(), any());
        verify(fixInitiatorApplication, never()).onSessionCreated(any(), any(), any(), any());

        engine.activate();
        trapCreatedFixSession(ConnectorType.INITIATOR);
        fixInitiatorSession.logon();

        await().untilAsserted(() -> verify(fixAcceptorApplication).onLogon(any(FixSession.class), any(DecodedFixMessage.class)));
    }

    @Test
    void anEngineThatNoLongerLeadsDropsItsSessionsWithoutALogoutAndRunsThemAgainOnceItLeads() {
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)).build());
        logonClient();

        engine.deactivate();

        await().untilAsserted(() -> verify(fixAcceptorApplication).onDisconnected(any()));
        verify(fixAcceptorApplication, never()).onLogout(any(), any(), notNull());
        assertThat(fixInitiator.isConnected()).isFalse();
        assertThat(replications.get(0).isStoreStarted()).as("the session's store is closed").isFalse();

        clearInvocations(fixInitiatorApplication);
        engine.activate();
        trapCreatedFixSession(ConnectorType.INITIATOR);
        fixInitiatorSession.logon();

        await().untilAsserted(() -> verify(fixInitiatorApplication).onLogon(any(FixSession.class), any(DecodedFixMessage.class)));
    }

    @Test
    void anEngineThatNoLongerLeadsManagesNoSessionUntilItLeadsAgain() {
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)).build());
        logonClient();
        AdminApi admin = (AdminApi) initiatorFixEngine;
        assertThat(admin.getManagedFixSessions()).hasSize(1);

        engine.deactivate();
        assertThat(admin.getManagedFixSessions()).isEmpty();

        engine.activate();
        assertThat(admin.getManagedFixSessions()).hasSize(1);
    }

    @Test
    void anEngineHandingLeadershipOverLogsItsSessionsOutAndClosesTheirStores() {
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)).build());
        logonClient();

        engine.deactivateWithLogout(Deadline.of(Duration.ofSeconds(5)));

        await().untilAsserted(() -> verify(fixAcceptorApplication).onLogout(any(), any(), notNull()));
        assertThat(fixInitiator.isConnected()).isFalse();
        assertThat(replications.get(0).isStoreStarted()).as("the session's store is closed").isFalse();
    }

    @Test
    void aStandbyAcceptorListsItsSessionsForItsHighAvailabilityWithoutRunningThem() {
        acceptorFixEngineBuilder = acceptorFixEngineBuilder.toBuilder()
                .highAvailability(TestingHaSettings.builder().mock(ha).build())
                .build();
        withStandbyHighAvailability();
        setupAcceptorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);

        fixAcceptor.start();

        assertThat(engine.getFixSessionsSettings()).extracting(FixSessionSettings::getFixSessionType)
                .contains(FixSession.FixSessionType.ACCEPTOR);
        assertThat(listening(fixAcceptorBuilder.getBindAddress())).isFalse();
        engine.activate();
        engine.deactivate();
        assertThat(engine.getFixSessionsSettings()).as("still listed once the engine stood down")
                .extracting(FixSessionSettings::getFixSessionType).contains(FixSession.FixSessionType.ACCEPTOR);
    }

    @Test
    void aStandbyAcceptorFollowsTheChangesOfItsSettingsStore() {
        standbyAcceptorStarted();
        FixSessionSettings settings = acceptorSettings();
        FixSessionSettings added = settings.toBuilder().fixSessionId(ADDED_SESSION).build();
        FixSessionSettings updated = added.toBuilder().logInOrOutResponseTimeout(Duration.ofSeconds(11)).build();

        acceptorStore().add(added);
        assertThat(engine.getFixSessionsSettings()).contains(added);

        acceptorStore().update(updated);
        assertThat(engine.getFixSessionsSettings()).contains(updated).doesNotContain(added);

        acceptorStore().remove(updated);
        assertThat(engine.getFixSessionsSettings()).containsExactly(settings);
        assertThat(listening(fixAcceptorBuilder.getBindAddress())).isFalse();
    }

    @Test
    void aSessionAddedToAStandbyAcceptorRunsOnceItLeadsAndAOneRemovedDoesNot() {
        standbyAcceptorStarted();
        FixSessionSettings settings = acceptorSettings();
        FixSessionSettings added = settings.toBuilder().fixSessionId(ADDED_SESSION).build();
        acceptorStore().add(added);
        acceptorStore().remove(settings);

        engine.activate();

        assertThat(fixAcceptor.getSessions()).extracting(FixSession::getFixSessionId).containsExactly(added.getFixSessionId());
        assertThat(engine.getFixSessionsSettings()).containsExactly(added);
    }

    @Test
    void aStoreChangeIsFollowedAfterStandingDown() {
        standbyAcceptorStarted();
        FixSessionSettings settings = acceptorSettings();
        engine.activate();
        engine.deactivate();

        acceptorStore().remove(settings);

        assertThat(engine.getFixSessionsSettings()).isEmpty();
    }

    @Test
    void anInitiatorSessionRemovedOnAStandbyIsNotListedAndDoesNotRunOnceItLeads() {
        withStandbyHighAvailability();
        setupInitiatorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);
        fixInitiator.start();
        FixSessionSettings settings = initiatorStore().getSettings().iterator().next();

        initiatorStore().remove(settings);
        assertThat(engine.getFixSessionsSettings()).isEmpty();

        engine.activate();
        assertThat(fixInitiator.getSession()).isNull();

        initiatorStore().add(settings);
        assertThat(engine.getFixSessionsSettings()).containsExactly(settings);
    }

    private void standbyAcceptorStarted() {
        acceptorFixEngineBuilder = acceptorFixEngineBuilder.toBuilder()
                .highAvailability(TestingHaSettings.builder().mock(ha).build())
                .build();
        withStandbyHighAvailability();
        setupAcceptorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);
        fixAcceptor.start();
    }

    private FixSessionSettings acceptorSettings() {
        return acceptorStore().getSettings().iterator().next();
    }

    private FixSessionsSettingsStore acceptorStore() {
        return acceptorFixEngine.getFixSessionsSettingsStores().get(0);
    }

    private FixSessionsSettingsStore initiatorStore() {
        return initiatorFixEngine.getFixSessionsSettingsStores().get(0);
    }

    @Test
    void anAdminChangeToASettingsStoreAsksTheHighAvailabilityButItsOwnChangesDoNot() {
        standbyAcceptorStarted();
        FixSessionSettings settings = acceptorSettings();
        AdminApi admin = (AdminApi) acceptorFixEngine;
        String storeId = acceptorStore().getInstanceId();
        doThrow(new IllegalStateException("not here")).when(ha).requireSettingsStoreWritable(any());
        FixSessionSettings added = settings.toBuilder().fixSessionId(ADDED_SESSION).build();

        List<ThrowingCallable> refused = List.of(
                () -> admin.addFixSessionSettings(storeId, added),
                () -> admin.updateFixSessionSettings(settings.getFixSessionId(), settings, true),
                () -> admin.removeFixSessionSettings(settings.getFixSessionId(), settings.getFixSessionType()),
                () -> admin.reloadFixSessionsSettingsStore(storeId, true));
        refused.forEach(change -> assertThatThrownBy(change).hasMessage("not here"));
        assertThat(acceptorStore().getSettings()).containsExactly(settings);

        engine.applySessionSettings(storeId, added);
        engine.reloadSessionSettings(storeId);
        assertThat(acceptorStore().find(added.getFixSessionId(), added.getFixSessionType())).isPresent();

        engine.removeSessionSettings(storeId, added);
        assertThat(acceptorStore().find(added.getFixSessionId(), added.getFixSessionType())).isEmpty();
    }

    @Test
    void aFollowerReloadsTheSessionsItCouldNotStart() {
        ControllableSettingsStore store = new ControllableSettingsStore(ComponentSettings.DEFAULT_INSTANCE_ID);
        FixSessionSettings settings = getAcceptorFixSessionSettings().build();
        acceptorFixEngineBuilder = acceptorFixEngineBuilder.toBuilder()
                .highAvailability(TestingHaSettings.builder().mock(ha).build())
                .build();
        withStandbyHighAvailability();
        setupAcceptorSessionsSettingsStore(settings, new ControllableSettingsStore.Settings(store));
        fixAcceptor.start();
        FixSessionSettings withoutItsLogger = settings.toBuilder().fixSessionId(ADDED_SESSION).fixMessageLoggerInstanceId("missing").build();
        store.setSource(settings, withoutItsLogger);

        engine.reloadSessionSettings(store.getInstanceId());

        assertThat(engine.getFixSessionsSettings()).containsExactlyInAnyOrder(settings, withoutItsLogger);
    }

    @Test
    void visitingTheSettingsMeetsThoseListed() {
        acceptorFixEngineBuilder = acceptorFixEngineBuilder.toBuilder()
                .highAvailability(TestingHaSettings.builder().mock(ha).build())
                .build();
        withStandbyHighAvailability();
        setupAcceptorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);
        fixAcceptor.start();
        List<FixSessionSettings> visited = new CopyOnWriteArrayList<>();

        engine.forEachFixSessionSettings(visited::add);

        assertThat(visited).isNotEmpty().containsExactlyInAnyOrderElementsOf(engine.getFixSessionsSettings());
    }

    @Test
    void aStandbyRefusesEverySessionActionWithAClearMessage() {
        withStandbyHighAvailability();
        setupInitiatorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);
        fixInitiator.start();
        AdminApi admin = (AdminApi) initiatorFixEngine;
        FixSessionId id = fixInitiatorBuilder.getMainTarget().getFixSessionId();

        List<ThrowingCallable> actions = List.of(
                () -> admin.logonSession(id),
                () -> admin.logoutSession(id),
                () -> admin.resetSession(id, AdminApi.ResetFixSessionMode.RESET_SEQUENCE),
                () -> admin.setIncomingSeqNum(id, 5),
                () -> admin.setOutgoingSeqNum(id, 5),
                () -> admin.sendFixMessage(id, "35=0|", '|', false),
                () -> admin.getIncomingSeqNum(id),
                () -> admin.getOutgoingSeqNum(id),
                () -> admin.switchInitiatorSession(id));
        actions.forEach(action -> assertThatThrownBy(action)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not lead and does not run FIX session " + id)
                .hasMessageContaining("on the engine that leads"));
    }

    @Test
    void anEngineThatNoLongerLeadsRefusesSessionActions() {
        withHighAvailability();
        setupInitiatorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);
        logonClient();
        AdminApi admin = (AdminApi) initiatorFixEngine;
        FixSessionId id = fixInitiatorBuilder.getMainTarget().getFixSessionId();
        assertThat(admin.getOutgoingSeqNum(id)).isPositive();

        engine.deactivate();

        assertThatThrownBy(() -> admin.setOutgoingSeqNum(id, 100)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aStandbyAcceptorBindsNothingUntilItsEngineLeads() {
        acceptorFixEngineBuilder = acceptorFixEngineBuilder.toBuilder()
                .highAvailability(TestingHaSettings.builder().mock(ha).build())
                .build();
        withStandbyHighAvailability();
        setupAcceptorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);

        fixAcceptor.start();

        assertThat(listening(fixAcceptorBuilder.getBindAddress())).isFalse();
        engine.activate();
        assertThat(listening(fixAcceptorBuilder.getBindAddress())).isTrue();
    }

    @Test
    void theAdminApiShowsTheHighAvailabilityOnlyWhenTheEngineHasOne() {
        setupInitiatorSessionSettings(b -> b.build());
        assertThat(((AdminApi) initiatorFixEngine).getHa()).isEmpty();

        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.build());
        assertThat(((AdminApi) initiatorFixEngine).getHa()).containsSame(ha);
    }

    @Test
    void theHighAvailabilityGetsTheEngineMetersOfTheMonitoringItNamesAndTheAdminApiListsThem() {
        FixSessionsMonitoringManager monitoring = mock(FixSessionsMonitoringManager.class,
                withSettings().extraInterfaces(FixEngineMonitoringManager.class));
        FixEngineMonitoringContext engineMeters = mock(FixEngineMonitoringContext.class);
        FixMeterDescriptor role = FixMeterDescriptor.builder().name("ha.role").type(FixMeterDescriptor.Type.GAUGE).build();
        when(((FixEngineMonitoringManager) monitoring).engineContext(any())).thenReturn(engineMeters);
        when(engineMeters.getMeterDescriptors()).thenReturn(List.of(role));
        initiatorFixEngineBuilder = initiatorFixEngineBuilder.toBuilder()
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId("monitoring")
                        .fixSessionsPlugin(TestingFixSessionMonitoringManagerSettings.builder().instanceId("monitoring").mock(monitoring).build())
                        .build())
                .build();
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.build());

        assertThat(((AdminApi) initiatorFixEngine).getEngineMeters()).isEmpty();
        assertThat(engine.monitoring("monitoring")).isSameAs(engineMeters);
        verify((FixEngineMonitoringManager) monitoring).engineContext(((AdminApi) initiatorFixEngine).getInstanceId());
        assertThat(((AdminApi) initiatorFixEngine).getEngineMeters()).containsExactly(role);
        assertThatThrownBy(() -> engine.monitoring("elsewhere")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("has no engine monitoring manager elsewhere");
        AdminApi admin = (AdminApi) initiatorFixEngine;
        StoredComponentDefinition<?> plugin = component(admin, "monitoring");
        assertThat(admin.isUsedByHighAvailability(plugin)).isTrue();
        assertThatThrownBy(() -> admin.removeComponent(plugin)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("[high availability]");
    }

    @Test
    void theHighAvailabilityGetsComponentProbesTheEngineEvaluatesAndPublishesToThePublisherItNames() {
        TestingFixAlertsPublisherSettings alerts = TestingFixAlertsPublisherSettings.builder().instanceId("alerts").build();
        initiatorFixEngineBuilder = initiatorFixEngineBuilder.toBuilder()
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId("alerting").fixAlertsPublisher(alerts).build())
                .build();
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.fixAlertsPublisherInstanceId("alerts").build());
        AdminApi admin = (AdminApi) initiatorFixEngine;
        ProbeScope haScope = ComponentProbeScope.of("ha");
        AtomicBoolean leading = new AtomicBoolean(true);

        Probes probes = engine.probes("ha", "alerts", leading::get);
        probes.add(Probe.builder().name("followers").description("No follower").evaluator(() -> Optional.of(Alert.major("none"))).build());

        assertThat(engine.probes("ha", "alerts", () -> false)).isSameAs(probes);
        assertThat(admin.getComponentProbeScopes()).containsExactly(haScope);
        assertThat(admin.getProbeDefinitions(haScope)).extracting(ProbeDefinition::getName).containsExactly("followers");
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(alerts.getEvents())
                .filteredOn(event -> event.getProbeId().getScope().equals(haScope)).singleElement().satisfies(event -> {
                    assertThat(event.getProbeId()).isEqualTo(ProbeId.of(haScope, "followers"));
                    assertThat(event.getLabels()).containsEntry(ComponentProbeScope.COMPONENT_LABEL, "ha");
                }));
        assertThat(admin.getActiveAlerts()).extracting(ScopedProbeState::getScope).contains(haScope);
        assertThat(admin.getProbeStates(haScope)).extracting(ProbeState::getProbeName).containsExactly("followers");

        leading.set(false);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(alerts.getEvents())
                .filteredOn(event -> event.getProbeId().getScope().equals(haScope))
                .extracting(AlertEvent::getType).containsExactly(AlertEvent.Type.RAISED, AlertEvent.Type.CLEARED));
        StoredComponentDefinition<?> publisher = component(admin, "alerts");
        assertThat(admin.isUsedByHighAvailability(publisher)).isTrue();
        assertThat(admin.getSessionsUsing(publisher)).containsExactly(fixInitiatorBuilder.getMainTarget().getFixSessionId());
        assertThatThrownBy(() -> admin.removeComponent(publisher)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("component ha");
        assertThatThrownBy(() -> admin.replaceComponent(publisher, true, true)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("component ha");
        assertThatThrownBy(() -> engine.probes("other", "elsewhere", () -> true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> admin.getProbeStates(ComponentProbeScope.of("other"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theHighAvailabilityAlertsReachThePublisherItNamesOnceAdded() {
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.fixAlertsPublisherInstanceId("alerts").build());
        AdminApi admin = (AdminApi) initiatorFixEngine;
        ProbeScope haScope = ComponentProbeScope.of("ha");
        Probes probes = engine.probes("ha", "alerts", () -> true);
        probes.add(Probe.builder().name("followers").description("No follower").evaluator(() -> Optional.of(Alert.major("none"))).build());
        await().untilAsserted(() -> assertThat(admin.getActiveAlerts()).extracting(ScopedProbeState::getScope).contains(haScope));
        TestingFixAlertsPublisherSettings alerts = TestingFixAlertsPublisherSettings.builder().instanceId("alerts").build();

        admin.addComponent(admin.getComponentsStoresInstanceIds().get(0), ComponentDefinition.of(alerts));

        await().untilAsserted(() -> assertThat(alerts.getEvents())
                .filteredOn(event -> event.getProbeId().equals(ProbeId.of(haScope, "followers")))
                .extracting(AlertEvent::getType).containsExactly(AlertEvent.Type.RAISED));
        assertThat(engine.probes("ha", "alerts", () -> true)).isSameAs(probes);
        assertThat(admin.getComponentProbeScopes()).containsExactly(haScope);
    }

    @Test
    void anUnencryptedMessageTypeIsCheckedAgainstTheSessionsDictionaryWhenTheEngineLoadsIt() {
        withHighAvailability();

        assertThatThrownBy(() -> setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)
                .toBuilder().unencryptedMessageType("ZZ").build()).build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("names ZZ, which is no message type of the session's dictionary");
    }

    @Test
    void anUnencryptedMessageTypeOfTheSessionsDictionaryIsAccepted() {
        withHighAvailability();

        assertThatCode(() -> setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)
                .toBuilder().unencryptedMessageType("C").build()).build()))
                .doesNotThrowAnyException();
    }

    @Test
    void aReplicatedSessionIsRefusedOnAnEngineWithoutHighAvailability() {
        assertThatThrownBy(() -> setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)).build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("asks for replication mode ASYNC, but engine default has no high availability configured");
    }

    @Test
    void aReplicatedSessionIsReplicated() {
        withHighAvailability();

        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.SYNC_APPLIED)).build());
        logonClient();

        verify(ha).start();
        verify(ha).newReplication(argThat(settings -> settings.getHighAvailability().getReplicationMode() == ReplicationMode.SYNC_APPLIED),
                any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void theReplicationGetsTheSessionsMetersOnceItsPluginsExist() {
        FixSessionsMonitoringManager monitoring = mock(FixSessionsMonitoringManager.class);
        FixSessionPlugin<FixSessionsMonitoringContext, Void> plugin = mock(FixSessionPlugin.class);
        FixSessionsMonitoringContext sessionMeters = mock(FixSessionsMonitoringContext.class);
        when(plugin.isForPluginContext(FixSessionsMonitoringContext.class)).thenReturn(true);
        when(plugin.getPluginContext()).thenReturn(Optional.of(sessionMeters));
        when(monitoring.matchesPluginClass(FixSessionsMonitoringManager.class)).thenReturn(true);
        doReturn(Optional.of(plugin)).when(monitoring).onSessionCreated(any(), any(), any(), any(), any());
        initiatorFixEngineBuilder = initiatorFixEngineBuilder.toBuilder()
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId("monitoring")
                        .fixSessionsPlugin(TestingFixSessionMonitoringManagerSettings.builder().instanceId("monitoring").mock(monitoring).build())
                        .build())
                .build();
        withHighAvailability();

        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.SYNC_APPLIED))
                .fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "monitoring").build());
        logonClient();

        verify(replications.get(0).getStore()).onSessionMeters(sessionMeters);
    }

    @Test
    void aSyncSessionStoresEachMessageOnceThenWaitsForItsReplicationBeforeWritingIt() {
        withHighAvailability();

        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.SYNC_APPLIED)).build());
        logonClient();

        await().untilAsserted(() -> assertThat(replications.get(0).outgoingWrites)
                .startsWith("outgoing 2", "await")
                .containsOnlyOnce("outgoing 2"));
    }

    @Test
    void aSyncBatchStoresAllItsMessagesThenWaitsOnceBeforeWritingThem() {
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.SYNC_APPLIED)).build());
        logonClient();
        FixSession fixSession = getFixSession(ConnectorType.INITIATOR);
        await().until(() -> replications.get(0).outgoingWrites.contains("await"));
        replications.get(0).outgoingWrites.clear();

        for (int i = 1; i <= 3; i++) {
            fixSession.bufferize(fixSession.newEncoder(EmailEncoder.class).begin().setSubject("subject-" + i), null);
        }
        fixSession.flush();

        await().untilAsserted(() -> assertThat(replications.get(0).outgoingWrites)
                .containsExactly("message 2 C", "message 3 C", "message 4 C", "await"));
        List<TestingDecodedFixMessage> received = getDecodedFixMessages(ConnectorType.ACCEPTOR);
        assertMessageReceived(received, Subject.get(), "subject-1");
        assertMessageReceived(received, Subject.get(), "subject-3");
    }

    @Test
    void aSyncMessageSentWithNoConnectionIsReplicatedWithoutWaitingAndTheNextLogonWaitsForIt() {
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.SYNC_APPLIED)).build());
        logonThenDisconnectClient();
        List<String> writes = replications.get(0).outgoingWrites;
        writes.clear();

        EmailEncoder encoder = fixInitiatorSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("sent-while-disconnected");
        fixInitiatorSession.send(encoder, null);
        await().untilAsserted(() -> assertThat(writes).hasSize(1));
        fixInitiatorSession.logon();

        await().untilAsserted(() -> assertThat(writes).hasSizeGreaterThanOrEqualTo(3));
        assertThat(writes.get(0)).startsWith("message ").endsWith(" C");
        assertThat(writes.get(1)).startsWith("outgoing ");
        assertThat(writes.get(2)).isEqualTo("await");
    }

    @Test
    void anAsyncSessionNeverWaitsForReplication() {
        withHighAvailability();

        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)).build());
        logonClient();

        await().untilAsserted(() -> assertThat(replications.get(0).outgoingWrites)
                .containsOnlyOnce("outgoing 2")
                .doesNotContain("await"));
    }

    @Test
    void theEngineLendsItsSessionsSettingsAndStoresToItsHighAvailability() {
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)).build());

        FixSessionSettings settings = engine.getFixSessionsSettings().stream()
                .filter(s -> s.getFixSessionType() == FixSession.FixSessionType.INITIATOR)
                .findFirst().orElseThrow();
        FixSessionMessagesStore store = engine.openStore(settings);

        store.start();
        store.storeNextIncomingSeqNum(42);
        assertThat(store.getIncomingSeqNum()).isEqualTo(42);
        store.stop(Deadline.unlimited());
    }

    @Test
    void theProbesOfAStoreOpenedForAReplicaAreEvaluatedWhileItRuns() {
        initiatorFixEngineBuilder = initiatorFixEngineBuilder.toBuilder()
                .clearComponentsStores()
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(TestingFixMessagesStoreSettings.builder()
                                .testingFixSessionMessagesStore(initiatorMessagesStore)
                                .probe(Probe.builder().name("store-queue").description("Store queue full")
                                        .evaluator(() -> Optional.of(Alert.major("full"))).build())
                                .build())
                        .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().testingLogger(initiatorLogger).build())
                        .build())
                .build();
        withStandbyHighAvailability();
        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.ASYNC)).build());
        AdminApi admin = (AdminApi) initiatorFixEngine;
        FixSessionSettings settings = engine.getFixSessionsSettings().get(0);
        ProbeScope sessionScope = FixSessionProbeScope.of(settings.getFixSessionId());
        FixSessionMessagesStore store = engine.openStore(settings);

        store.start();

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(admin.getActiveAlerts())
                .extracting(ScopedProbeState::getScope).containsExactly(sessionScope));

        store.stop(Deadline.unlimited());

        assertThat(admin.getActiveAlerts()).isEmpty();
    }

    @Test
    void aFollowersMessageStoreIsNotReplacedByOneStoringElsewhereWhileAReplicaWritesToIt() {
        initiatorFixEngineBuilder = initiatorFixEngineBuilder.toBuilder()
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId("replicated").fixMessagesStore(storeOn("here")).build())
                .build();
        withStandbyHighAvailability();
        setupInitiatorSessionSettings(b -> b.fixMessageStoreInstanceId("replicated").highAvailability(replicated(ReplicationMode.ASYNC)).build());
        AdminApi admin = (AdminApi) initiatorFixEngine;
        FixSessionMessagesStore replica = engine.openStore(engine.getFixSessionsSettings().get(0)).start();
        ComponentDefinition<?> elsewhere = ComponentDefinition.of(storeOn("elsewhere"));

        assertThatThrownBy(() -> admin.replaceComponent(elsewhere, false, true)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("this node follows");

        admin.replaceComponent(ComponentDefinition.of(storeOn("here")), false, false);
        replica.stop(Deadline.unlimited());
        admin.replaceComponent(elsewhere, false, true);
        assertThat(component(admin, "replicated").getSettings()).isSameAs(elsewhere.getSettings());
    }

    @Test
    void anEngineThatStopsLeadingWhileItsNewMessageStoreStartsKeepsTheOldOne() {
        initiatorFixEngineBuilder = initiatorFixEngineBuilder.toBuilder()
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId("replicated").fixMessagesStore(storeOn("here")).build())
                .build();
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.fixMessageStoreInstanceId("replicated").highAvailability(replicated(ReplicationMode.ASYNC)).build());
        AdminApi admin = (AdminApi) initiatorFixEngine;
        ComponentSettings<?> old = component(admin, "replicated").getSettings();
        List<FixSessionMessagesStore> replicas = new ArrayList<>();
        ComponentDefinition<?> elsewhere = ComponentDefinition.of(storeOn("elsewhere").toBuilder().onStart(() -> {
            engine.deactivate();
            replicas.add(engine.openStore(engine.getFixSessionsSettings().get(0)).start());
        }).build());

        assertThatThrownBy(() -> admin.replaceComponent(elsewhere, false, true)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("this node follows");

        assertThat(component(admin, "replicated").getSettings()).isSameAs(old);
        replicas.forEach(replica -> replica.stop(Deadline.unlimited()));
    }

    private static TestingFixMessagesStoreSettings storeOn(String storageIdentity) {
        return TestingFixMessagesStoreSettings.builder().instanceId("replicated")
                .testingFixSessionMessagesStore(new TestingFixSessionMessagesStore() {
                    @Override
                    public Optional<String> getStorageIdentity() {
                        return Optional.of(storageIdentity);
                    }
                }).build();
    }

    @Test
    void theHighAvailabilityIsToldOfAnAddedComponent() {
        withStandbyHighAvailability();
        setupInitiatorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);
        AdminApi admin = (AdminApi) initiatorFixEngine;
        verify(ha, never()).onComponentAdded();

        admin.addComponent(admin.getComponentsStoresInstanceIds().get(0),
                ComponentDefinition.of(TestingFixMessagesLoggerSettings.builder().instanceId("late").testingLogger(new TestingLogger("late")).build()));

        verify(ha).onComponentAdded();
    }

    @Test
    void anUnreplicatedSessionKeepsItsStoreUnwrapped() {
        withHighAvailability();

        setupInitiatorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);
        logonClient();

        verify(ha, never()).newReplication(any(), any(), any());
        verify(ha).onSessionNotReplicated(argThat(settings -> settings.getFixSessionId().equals(fixInitiatorSession.getFixSessionId())));
    }

    @Test
    void aReplicationTurnedOffThroughTheAdminApiReachesTheHighAvailabilityAsTheSessionRestarts() {
        withHighAvailability();
        setupInitiatorSessionSettings(b -> b.highAvailability(replicated(ReplicationMode.SYNC_APPLIED)).build());
        logonClient();
        AdminApi admin = (AdminApi) initiatorFixEngine;
        FixSessionSettings sync = admin.getManagedFixSessionsSettings().get(0);

        admin.updateFixSessionSettings(sync.getFixSessionId(), sync.toBuilder().highAvailability(replicated(ReplicationMode.NONE)).build(), true);

        await().untilAsserted(() -> verify(ha).onSessionNotReplicated(argThat(settings -> settings.getFixSessionId().equals(sync.getFixSessionId()))));
        verify(ha).newReplication(any(), any(), any());
    }

    @Test
    void theHighAvailabilityStopsWithTheEngine() {
        withHighAvailability();
        setupInitiatorSessionSettings(FixSessionSettings.FixSessionSettingsBuilder::build);

        initiatorFixEngine.stop(Deadline.unlimited());

        verify(ha).stop(any());
    }

    private static final class RecordingReplication implements SessionReplication {

        private final FixSessionMessagesStore store;
        private final FixSessionMessagesStore replicatedStore;
        private final List<String> outgoingWrites;

        private RecordingReplication(FixSessionMessagesStore store) {
            this.store = store;
            this.outgoingWrites = new CopyOnWriteArrayList<>();
            this.replicatedStore = mock(FixSessionMessagesStore.class, delegatesTo(store));
        }

        private boolean isStoreStarted() {
            return store.isStarted();
        }

        @Override
        public FixSessionMessagesStore getStore() {
            return replicatedStore;
        }

        @Override
        public void messageStored(MessageType messageType, long outgoingSeqNum, ByteBuffer message) {
            outgoingWrites.add("message " + outgoingSeqNum + " " + (messageType == null ? "untyped" : messageType.code()));
        }

        @Override
        public void nextIncomingSeqNumStored(long nextIncomingSeqNum) {
            // nothing to record
        }

        @Override
        public void nextOutgoingSeqNumStored(long nextOutgoingSeqNum) {
            outgoingWrites.add("outgoing " + nextOutgoingSeqNum);
        }

        @Override
        public void awaitReplicated() {
            outgoingWrites.add("await");
        }
    }
}
