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

import lombok.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.components.EngineComponent;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.version.FixApiVersion;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.api.version.SemVer;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.tests.TestingFixAlertsPublisherSettings;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;
import org.lolaf.staffix.tests.TestingFixSessionMonitoringManagerSettings;
import org.lolaf.staffix.tests.TestingLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Components added and removed through the admin API. What a live session prevents is in
 * {@link TestFixSessionSettingsUpdates}.
 */
class TestFixEngineComponentsChanges {

    private static final String DECLARED = "declared";
    private static final String CHANGES = "changes";

    private final ControllableSettingsStore sessions;
    private final ComponentsStore changes;
    private final List<String> lifecycle;
    private final ComponentDefinition firstStore;
    private FixEngine fixEngine;
    private AdminApi adminApi;

    TestFixEngineComponentsChanges() {
        this.sessions = new ControllableSettingsStore("sessions");
        this.changes = mock(ComponentsStore.class);
        this.lifecycle = new ArrayList<>();
        this.firstStore = definition(store("default"));
    }

    private static ComponentDefinition definition(InstanceProvider<?> settings) {
        return new Definition(settings, Optional.empty());
    }

    private static FixSessionSettings session(String name) {
        return FixSessionSettings.builder()
                .fixSessionId(FixSessionId.of(name, FixRegularVersion.VERSION_44, "SENDER", name))
                .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
                .desiredSessionState(FixSessionDesiredState.LOGGED_OUT)
                .build();
    }

    private TestingFixMessagesStoreSettings store(String instanceId) {
        return TestingFixMessagesStoreSettings.builder()
                .instanceId(instanceId)
                .testingFixSessionMessagesStore(new TestingFixSessionMessagesStore())
                .onStart(() -> lifecycle.add("start " + instanceId))
                .onStop(() -> lifecycle.add("stop " + instanceId))
                .build();
    }

    private ComponentDefinition logger(String instanceId) {
        return definition(TestingFixMessagesLoggerSettings.builder()
                .instanceId(instanceId)
                .testingLogger(new TestingLogger(instanceId))
                .onStart(() -> lifecycle.add("start " + instanceId))
                .onStop(() -> lifecycle.add("stop " + instanceId))
                .build());
    }

    private static ComponentDefinition monitoring(String instanceId) {
        FixSessionsMonitoringManager mock = mock(FixSessionsMonitoringManager.class);
        when(mock.matchesPluginClass(FixSessionsMonitoringManager.class)).thenReturn(true);
        return definition(TestingFixSessionMonitoringManagerSettings.builder().instanceId(instanceId).mock(mock).build());
    }

    @BeforeEach
    void startEngine() {
        FixApplication application = mock(FixApplication.class);
        when(application.getFixApiVersion()).thenReturn(FixApiVersion.of("test app", SemVer.of(1, 0, 0), "test vendor"));
        when(application.getDictionaryId()).thenReturn(FixDictionaryId.of(FixRegularVersion.VERSION_44));
        when(changes.getInstanceId()).thenReturn(CHANGES);
        when(changes.isPersistent()).thenReturn(true);
        fixEngine = FixEngineBuilder.builder()
                .instanceId("engine")
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId(DECLARED)
                        .fixMessagesStore((TestingFixMessagesStoreSettings) firstStore.getSettings())
                        .build())
                .componentsStore(new SettingsOf(changes))
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder()
                        .application(InstanceProvider.DEFAULT_INSTANCE_ID, application)
                        .build())
                .fixSessionsSettingsStore(new ControllableSettingsStore.Settings(sessions))
                .build()
                .instance();
        fixEngine.start();
        adminApi = (AdminApi) fixEngine;
    }

    @AfterEach
    void stopEngine() {
        fixEngine.stop(Deadline.unlimited());
    }

    @Test
    void theComponentsStoresAreListed() {
        assertThat(adminApi.getComponentsStoresInstanceIds()).containsExactly(DECLARED, CHANGES);
        assertThat(adminApi.isComponentsStorePersistent(DECLARED)).isFalse();
        assertThat(adminApi.isComponentsStorePersistent(CHANGES)).isTrue();
        assertThatThrownBy(() -> adminApi.isComponentsStorePersistent("elsewhere"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("No components store 'elsewhere'");
    }

    @Test
    void anAddedComponentIsStartedSavedAndCanBeNamed() {
        ComponentDefinition second = new Definition(store("second"), Optional.of("as written: ${env:SECRET}"));
        FixSessionSettings onSecond = session("alpha").toBuilder().fixMessageStoreInstanceId("second").build();
        assertThatThrownBy(() -> adminApi.addFixSessionSettings("sessions", onSecond)).isInstanceOf(IllegalArgumentException.class);

        adminApi.addComponent(CHANGES, second);

        assertThat(lifecycle).containsExactly("start default", "start second");
        verify(changes).save(second);
        assertThat(adminApi.getComponents())
                .extracting(EngineComponent::getSettings, EngineComponent::getDocument, EngineComponent::getComponentsStoreInstanceId)
                .containsExactly(tuple(firstStore.getSettings(), Optional.empty(), DECLARED),
                        tuple(second.getSettings(), second.getDocument(), CHANGES));
        assertThat(adminApi.getComponentsSettings()).contains(second.getSettings());
        adminApi.addFixSessionSettings("sessions", onSecond);
        assertThat(sessions.getSettings()).containsExactly(onSecond);
    }

    @Test
    void aRemovedComponentIsStoppedAndLeavesTheStoreHoldingIt() {
        ComponentDefinition second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);

        adminApi.removeComponent(definition(store("second")));

        assertThat(lifecycle).containsExactly("start default", "start second", "stop second");
        verify(changes).remove(any());
        assertThat(adminApi.getComponents()).extracting(EngineComponent::getSettings).containsExactly(firstStore.getSettings());
        assertThatThrownBy(() -> adminApi.removeComponent(second)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The engine has no messages-store 'second'");
    }

    @Test
    void anIdAlreadyTakenIsRefused() {
        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, definition(store("default"))))
                .isInstanceOf(IllegalStateException.class).hasMessage("The engine already has messages-store 'default'");
        assertThat(lifecycle).containsExactly("start default");
        verify(changes, never()).save(any());
    }

    @Test
    void settingsNamingAnUnknownObjectAreRefused() {
        ComponentDefinition invalid = definition(TestingFixMessagesLoggerSettings.builder()
                .messageFilter(ObjectRef.of("nowhere", LoggedMessageFilter.class)).build());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, invalid))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nowhere");
        assertThatThrownBy(() -> adminApi.addComponent("elsewhere", logger("default")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("No components store 'elsewhere'");
        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, definition(SimpleApplicationFactorySettings.builder().build())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("A components store cannot hold");
    }

    @Test
    void aComponentThatDoesNotStartIsNotSaved() {
        ComponentDefinition broken = definition(store("broken").toBuilder().onStart(() -> {
            throw new IllegalStateException("no disk");
        }).build());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, broken)).hasMessage("no disk");

        verify(changes, never()).save(any());
        assertThat(adminApi.getComponents()).hasSize(1);
    }

    @Test
    void aComponentThatCannotBeSavedIsStoppedAndNotAdded() {
        doThrow(new IllegalStateException("read only")).when(changes).save(any());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, definition(store("second")))).hasMessage("read only");

        assertThat(lifecycle).containsExactly("start default", "start second", "stop second");
        assertThat(adminApi.getComponents()).hasSize(1);
    }

    @Test
    void aComponentItsStoreCannotRemoveStaysInTheEngine() {
        ComponentDefinition second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);
        doThrow(new IllegalStateException("read only")).when(changes).remove(any());

        assertThatThrownBy(() -> adminApi.removeComponent(second)).hasMessage("read only");

        assertThat(lifecycle).containsExactly("start default", "start second");
        assertThat(adminApi.getComponents()).hasSize(2);
        adminApi.addFixSessionSettings("sessions", session("alpha").toBuilder().fixMessageStoreInstanceId("second").build());
    }

    @Test
    void aComponentFailingToStopIsRemovedAllTheSame() {
        ComponentDefinition second = definition(store("second").toBuilder().onStop(() -> {
            throw new IllegalStateException("stuck");
        }).build());
        adminApi.addComponent(CHANGES, second);

        adminApi.removeComponent(second);

        assertThat(adminApi.getComponents()).hasSize(1);
    }

    /**
     * No acceptor runs these sessions: what counts is that one can later.
     */
    @Test
    void aComponentSessionsNameIsNotRemoved() {
        ComponentDefinition second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);
        for (String name : List.of("beta", "alpha")) {
            sessions.add(session(name).toBuilder().fixMessageStoreInstanceId("second").build());
        }

        assertThatThrownBy(() -> adminApi.removeComponent(second)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Cannot remove messages-store 'second', which these name: [default.alpha, default.beta]");
        verify(changes, never()).remove(any());
    }

    @Test
    void theLastMessagesStoreIsNotRemoved() {
        assertThatThrownBy(() -> adminApi.removeComponent(firstStore)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the engine does not start without a messages-store");
    }

    @Test
    void theFirstLoggerMustBeTheOneEverySessionNames() {
        sessions.add(session("alpha"));
        sessions.add(session("beta").toBuilder().fixMessageLoggerInstanceId("files").build());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, logger("files"))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("[default.alpha]");
        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, logger("default"))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("[default.beta]");

        sessions.remove(sessions.find(session("beta").getFixSessionId(), FixSession.FixSessionType.ACCEPTOR).orElseThrow());
        adminApi.addComponent(CHANGES, logger("default"));
        adminApi.addComponent(CHANGES, logger("files"));
        assertThat(adminApi.getFixSessionComponents().getMessagesLoggers()).containsExactly("default", "files");
        assertThat(lifecycle).as("a refused one never starts").containsExactly("start default", "start default", "start files");
    }

    @Test
    void theFirstAlertsPublisherMustBeTheOneEverySessionNames() {
        sessions.add(session("alpha"));

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES,
                definition(TestingFixAlertsPublisherSettings.builder().instanceId("mail").build())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("[default.alpha]");
        adminApi.addComponent(CHANGES, definition(TestingFixAlertsPublisherSettings.builder().build()));

        assertThat(adminApi.getFixSessionComponents().getAlertsPublishers()).containsExactly("default");
    }

    @Test
    void aPluginIsRemovedOnlyOnceNoSessionNamesIt() {
        FixSessionSettings alpha = session("alpha").toBuilder()
                .fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "metrics").build();
        sessions.add(alpha);
        ComponentDefinition metrics = monitoring("metrics");

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, monitoring("other"))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("[default.alpha]");
        adminApi.addComponent(CHANGES, metrics);
        assertThatThrownBy(() -> adminApi.removeComponent(metrics)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("[default.alpha]");

        sessions.remove(alpha);
        adminApi.removeComponent(metrics);
        assertThat(adminApi.getFixSessionComponents().getSessionsPlugins()).isEmpty();
    }

    @Test
    void aStoppedEngineRefusesChangesAndStopsTheComponentsAddedToIt() {
        ComponentDefinition second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);

        fixEngine.stop(Deadline.unlimited());

        assertThat(lifecycle).endsWith("stop default", "stop second");
        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, logger("default"))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is not started");
        assertThatThrownBy(() -> adminApi.removeComponent(second)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is not started");
    }

    @Value
    private static class Definition implements ComponentDefinition {

        InstanceProvider<?> settings;
        Optional<String> document;
    }

    @Value
    private static class SettingsOf implements ComponentsStoreSettings {

        ComponentsStore store;

        @Override
        public String getInstanceId() {
            return store.getInstanceId();
        }

        @Override
        public ComponentsStore instance(ObjectRegistry objects) {
            return store;
        }
    }
}
