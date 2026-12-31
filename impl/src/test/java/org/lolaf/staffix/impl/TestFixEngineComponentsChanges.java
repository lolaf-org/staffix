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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixAcceptorBuilder;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.components.StoredComponentDefinition;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.monitoring.FixSessionMonitoringManagerSettings;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.stores.StoredMessageFilter;
import org.lolaf.staffix.api.version.FixApiVersion;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.api.version.SemVer;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.tests.TestingFixAlertsPublisherSettings;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;
import org.lolaf.staffix.tests.TestingFixSessionMonitoringManagerSettings;
import org.lolaf.staffix.tests.TestingLogger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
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
    private static final ObjectRef<LoggedMessageFilter> STORES_ONLY = ObjectRef.of("stores-only", LoggedMessageFilter.class);

    private final ControllableSettingsStore sessions;
    private final ComponentsStore changes;
    private final List<String> lifecycle;
    private final ComponentDefinition<?> firstStore;
    private final FixApplication application;
    private FixEngine fixEngine;
    private AdminApi adminApi;

    TestFixEngineComponentsChanges() {
        this.sessions = new ControllableSettingsStore("sessions");
        this.changes = mock(ComponentsStore.class);
        this.lifecycle = new CopyOnWriteArrayList<>();
        this.firstStore = definition(store("default"));
        this.application = mock(FixApplication.class);
    }

    private static <S extends ComponentSettings<?>> ComponentDefinition<S> definition(S settings) {
        return ComponentDefinition.of(settings);
    }

    private List<ComponentSettings<?>> changeableSettings() {
        return adminApi.getChangeableComponents().stream().map(StoredComponentDefinition::getSettings).collect(Collectors.toList());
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

    private ComponentDefinition<?> logger(String instanceId) {
        return definition(TestingFixMessagesLoggerSettings.builder()
                .instanceId(instanceId)
                .testingLogger(new TestingLogger(instanceId))
                .onStart(() -> lifecycle.add("start " + instanceId))
                .onStop(() -> lifecycle.add("stop " + instanceId))
                .build());
    }

    private static ComponentDefinition<?> monitoring(String instanceId) {
        FixSessionsMonitoringManager mock = mock(FixSessionsMonitoringManager.class);
        when(mock.matchesPluginClass(FixSessionsMonitoringManager.class)).thenReturn(true);
        return definition(TestingFixSessionMonitoringManagerSettings.builder().instanceId(instanceId).mock(mock).build());
    }

    @BeforeEach
    void startEngine() {
        when(application.getFixApiVersion()).thenReturn(FixApiVersion.of("test app", SemVer.of(1, 0, 0), "test vendor"));
        when(application.getDictionaryId()).thenReturn(FixDictionaryId.of(FixRegularVersion.VERSION_44));
        when(changes.getInstanceId()).thenReturn(CHANGES);
        when(changes.isPersistent()).thenReturn(true);
        when(changes.save(any())).thenAnswer(returnsFirstArg());
        fixEngine = FixEngineBuilder.builder()
                .instanceId("engine")
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId(DECLARED)
                        .fixMessagesStore((TestingFixMessagesStoreSettings) firstStore.getSettings())
                        .build())
                .componentsStore(new SettingsOf(changes))
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder()
                        .application(ComponentSettings.DEFAULT_INSTANCE_ID, application)
                        .build())
                .fixSessionsSettingsStore(new ControllableSettingsStore.Settings(sessions))
                .registerObject(STORES_ONLY.forComponents(FixMessagesStoreSettings.class), LoggedMessageFilter.NONE)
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
    void theResolversOfAComponentsStoreAreGiven() {
        ConfigValueResolver resolver = placeholder -> Optional.empty();
        when(changes.getConfigValueResolvers()).thenReturn(List.of(resolver));

        assertThat(adminApi.getComponentsStoreConfigValueResolvers(DECLARED)).isEmpty();
        assertThat(adminApi.getComponentsStoreConfigValueResolvers(CHANGES)).containsExactly(resolver);
        assertThatThrownBy(() -> adminApi.getComponentsStoreConfigValueResolvers("elsewhere")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aComponentIsListedAsItsStoreSavedIt() {
        ComponentDefinition<TestingFixMessagesStoreSettings> sent = definition(store("second"));
        ComponentDefinition<TestingFixMessagesStoreSettings> saved = ComponentDefinition.of(sent.getSettings(), "with its placeholders", Map.of());
        when(changes.save(sent)).thenReturn(saved);

        adminApi.addComponent(CHANGES, sent);

        assertThat(adminApi.getChangeableComponents()).extracting(StoredComponentDefinition::getDocument).contains(saved.getDocument());
    }

    @Test
    void anAddedComponentIsStartedSavedAndCanBeNamed() {
        ComponentDefinition<?> second = ComponentDefinition.of(store("second"), "as written: ${env:SECRET}", Map.of());
        FixSessionSettings onSecond = session("alpha").toBuilder().fixMessageStoreInstanceId("second").build();
        assertThatThrownBy(() -> adminApi.addFixSessionSettings("sessions", onSecond)).isInstanceOf(IllegalArgumentException.class);

        adminApi.addComponent(CHANGES, second);

        assertThat(lifecycle).containsExactly("start default", "start second");
        verify(changes).save(second);
        assertThat(adminApi.getChangeableComponents())
                .extracting(StoredComponentDefinition::getSettings, StoredComponentDefinition::getDocument, StoredComponentDefinition::getComponentsStoreInstanceId)
                .containsExactly(tuple(firstStore.getSettings(), Optional.empty(), DECLARED),
                        tuple(second.getSettings(), second.getDocument(), CHANGES));
        assertThat(adminApi.getComponentsSettings()).contains(second.getSettings());
        adminApi.addFixSessionSettings("sessions", onSecond);
        assertThat(sessions.getSettings()).containsExactly(onSecond);
    }

    @Test
    void aRemovedComponentIsStoppedAndLeavesTheStoreHoldingIt() {
        ComponentDefinition<?> second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);

        adminApi.removeComponent(definition(store("second")));

        assertThat(lifecycle).containsExactly("start default", "start second", "stop second");
        verify(changes).remove(any());
        assertThat(changeableSettings()).containsExactly(firstStore.getSettings());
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
        ComponentDefinition<?> invalid = definition(TestingFixMessagesLoggerSettings.builder()
                .messageFilter(ObjectRef.of("nowhere", LoggedMessageFilter.class)).build());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, invalid))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nowhere");
        assertThatThrownBy(() -> adminApi.addComponent("elsewhere", logger("default")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("No components store 'elsewhere'");
        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, definition(SimpleApplicationFactorySettings.builder().build())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("A components store cannot hold");
    }

    @Test
    void settingsNamingAnObjectForOtherComponentsAreRefused() {
        ComponentDefinition<?> invalid = definition(TestingFixMessagesLoggerSettings.builder().messageFilter(STORES_ONLY).build());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, invalid)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("messageFilter: 'stores-only' is registered for FixMessagesStoreSettings, not for TestingFixMessagesLoggerSettings");
        assertThatThrownBy(() -> adminApi.replaceComponent(invalid, false, false)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'stores-only' is registered for FixMessagesStoreSettings");
        verify(changes, never()).save(any());
    }

    @Test
    void aComponentThatDoesNotStartIsNotSaved() {
        ComponentDefinition<?> broken = definition(store("broken").toBuilder().onStart(() -> {
            throw new IllegalStateException("no disk");
        }).build());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, broken)).hasMessage("no disk");

        verify(changes, never()).save(any());
        assertThat(adminApi.getChangeableComponents()).hasSize(1);
    }

    private static Stream<Throwable> startFailures() {
        return Stream.of(new Startable.StartStopException("no disk"), new UncheckedIOException("no disk", new IOException()),
                new NoClassDefFoundError("no disk"));
    }

    @ParameterizedTest
    @MethodSource("startFailures")
    void whyAComponentDoesNotStartIsToldAndTheEngineKeepsWhatItHad(Throwable failure) {
        ComponentDefinition<?> second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);
        TestingFixMessagesStoreSettings broken = store("broken").toBuilder().onStart(() -> sneakyThrow(failure)).build();

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, definition(broken))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("messages-store 'broken' failed to start, so the engine keeps what it had")
                .hasMessageContaining("no disk").hasCause(failure);
        assertThatThrownBy(() -> adminApi.replaceComponent(definition(broken.toBuilder().instanceId("second").build()), false, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("messages-store 'second' failed to start, so the engine keeps what it had");

        assertThat(changeableSettings())
                .containsExactly(firstStore.getSettings(), second.getSettings());
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void sneakyThrow(Throwable failure) throws T {
        throw (T) failure;
    }

    @Test
    void whyAChangeIsNotSavedIsTold() {
        ComponentDefinition<?> second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);
        UncheckedIOException readOnly = new UncheckedIOException("Unable to save it", new IOException("read-only file system"));
        doThrow(readOnly).when(changes).save(any());
        doThrow(readOnly).when(changes).remove(any());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, definition(store("third")))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unable to save it").hasMessageContaining("read-only file system");
        assertThatThrownBy(() -> adminApi.removeComponent(second)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read-only file system");

        assertThat(adminApi.getChangeableComponents()).hasSize(2);
    }

    @ParameterizedTest
    @MethodSource("failuresAndErrors")
    void aComponentThatCannotBeSavedIsStoppedAndNotAdded(Throwable readOnly) {
        doThrow(readOnly).when(changes).save(any());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, definition(store("second")))).isSameAs(readOnly);

        assertThat(lifecycle).containsExactly("start default", "start second", "stop second");
        assertThat(adminApi.getChangeableComponents()).hasSize(1);
    }

    @Test
    void aComponentItsStoreCannotRemoveStaysInTheEngine() {
        ComponentDefinition<?> second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);
        doThrow(new IllegalStateException("read only")).when(changes).remove(any());

        assertThatThrownBy(() -> adminApi.removeComponent(second)).hasMessage("read only");

        assertThat(lifecycle).containsExactly("start default", "start second");
        assertThat(adminApi.getChangeableComponents()).hasSize(2);
        startAcceptor();
        FixSessionSettings alpha = session("alpha").toBuilder().fixMessageStoreInstanceId("second").build();
        adminApi.addFixSessionSettings("sessions", alpha);
        assertThat(adminApi.getManagedFixSessions()).extracting(FixSession::getFixSessionId).containsExactly(alpha.getFixSessionId());
    }

    private void startAcceptor() {
        fixEngine.newAcceptor(FixAcceptorBuilder.builder()
                .bindAddress(new InetSocketAddress("localhost", 0))
                .targetFixSessionsSettingsStoreInstancesIds(List.of("sessions"))
                .build()).start();
    }

    private static Stream<Throwable> failuresAndErrors() {
        return Stream.of(new IllegalStateException("not now"), new NoClassDefFoundError("not on the class path"));
    }

    @ParameterizedTest
    @MethodSource("failuresAndErrors")
    void theSessionsThatFailToMoveAreAllNamedAndTheOthersMove(Throwable applicationDown) {
        for (String name : List.of("alpha", "beta", "gamma")) {
            sessions.add(session(name));
        }
        startAcceptor();
        doThrow(applicationDown).when(application)
                .setup(argThat(settings -> settings != null && !settings.getFixSessionId().getName().equals("beta")), any(), any());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, logger("default"))).isInstanceOf(IllegalStateException.class)
                .hasMessage("The component has changed, but these sessions failed to start: [default.alpha, default.gamma]");

        assertThat(adminApi.getFixSessionComponents().getMessagesLoggers()).containsExactly("default");
        assertThat(adminApi.getManagedFixSessions()).extracting(managed -> managed.getFixSessionId().getName()).containsExactly("beta");
        doReturn(List.of()).when(application).setup(any(), any(), any());
        adminApi.replaceComponent(logger("default"), false, false);
        assertThat(adminApi.getManagedFixSessions()).hasSize(3);
    }

    @Test
    void aComponentFailingToStopIsRemovedAllTheSame() {
        ComponentDefinition<?> second = definition(store("second").toBuilder().onStop(() -> {
            throw new IllegalStateException("stuck");
        }).build());
        adminApi.addComponent(CHANGES, second);

        adminApi.removeComponent(second);

        assertThat(adminApi.getChangeableComponents()).hasSize(1);
    }

    /**
     * No acceptor runs these sessions: what counts is that one can later.
     */
    @Test
    void aComponentSessionsNameIsNotRemoved() {
        ComponentDefinition<?> second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);
        for (String name : List.of("beta", "alpha")) {
            sessions.add(session(name).toBuilder().fixMessageStoreInstanceId("second").build());
        }

        assertThatThrownBy(() -> adminApi.removeComponent(second)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Cannot remove messages-store 'second', which these name: [default.alpha, default.beta]");
        verify(changes, never()).remove(any());
    }

    @Test
    void theSessionsUsingAComponentAreThoseChoosingItByNameOrByDefault() {
        ComponentDefinition<?> second = definition(store("second"));
        ComponentDefinition<?> monitoring = monitoring("monitoring");
        FixSessionSettings alpha = session("alpha").toBuilder().fixMessageStoreInstanceId("second")
                .fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "monitoring").build();
        assertThat(adminApi.getSessionsUsing(second)).as("not in the engine").isEmpty();
        assertThat(adminApi.isUsedByHighAvailability(second)).isFalse();
        adminApi.addComponent(CHANGES, second);
        adminApi.addComponent(CHANGES, monitoring);
        sessions.add(session("gamma"));
        sessions.add(session("beta"));
        sessions.add(alpha);

        assertThat(adminApi.getSessionsUsing(firstStore)).extracting(FixSessionId::getName).containsExactly("beta", "gamma");
        assertThat(adminApi.getSessionsUsing(second)).containsExactly(alpha.getFixSessionId());
        assertThat(adminApi.getSessionsUsing(monitoring)).containsExactly(alpha.getFixSessionId());
        assertThat(adminApi.isUsedByHighAvailability(second)).isFalse();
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
        ComponentDefinition<?> metrics = monitoring("metrics");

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
    void aPluginAnotherOfItsIdAlreadyServesTheTypeOfIsRefused() {
        adminApi.addComponent(CHANGES, monitoring("metrics"));

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, definition(new OtherMonitoringSettings("metrics"))))
                .isInstanceOf(IllegalStateException.class).hasMessage("The engine already has session-plugin 'metrics'");

        adminApi.addComponent(CHANGES, definition(new OtherMonitoringSettings("other")));
    }

    @Test
    void aReplacedComponentKeepsItsPlaceAndTheOldOneStops() {
        ComponentDefinition<?> replacement = ComponentDefinition.of(store("default").toBuilder()
                .onStart(() -> lifecycle.add("start new")).build(), "as written", Map.of());
        adminApi.addComponent(CHANGES, definition(store("second")));

        adminApi.replaceComponent(replacement, false, false);

        assertThat(adminApi.getChangeableComponents())
                .extracting(component -> component.getSettings().getInstanceId(), StoredComponentDefinition::getDocument, StoredComponentDefinition::getComponentsStoreInstanceId)
                .containsExactly(tuple("default", Optional.of("as written"), DECLARED), tuple("second", Optional.empty(), CHANGES));
        await().untilAsserted(() -> assertThat(lifecycle).containsExactly("start default", "start second", "start new", "stop default"));
    }

    @Test
    void aReplacementThatDoesNotWorkLeavesTheOldOneRunning() {
        ComponentDefinition<?> second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);

        assertThatThrownBy(() -> adminApi.replaceComponent(definition(store("second").toBuilder().onStart(() -> {
            throw new IllegalStateException("no disk");
        }).build()), true, true)).hasMessage("no disk");
        doThrow(new IllegalStateException("read only")).when(changes).save(any());
        assertThatThrownBy(() -> adminApi.replaceComponent(definition(store("second").toBuilder()
                .onStart(() -> lifecycle.add("start new")).onStop(() -> lifecycle.add("stop new")).build()), true, true)).hasMessage("read only");

        assertThat(adminApi.getChangeableComponents()).last().extracting(StoredComponentDefinition::getSettings).isSameAs(second.getSettings());
        assertThat(lifecycle).containsExactly("start default", "start second", "start new", "stop new");
    }

    @Test
    void whyAComponentIsRefusedIsToldEvenWhenItFailsToStop() {
        doThrow(new IllegalStateException("read only")).when(changes).save(any());

        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, definition(store("second").toBuilder().onStop(() -> {
            throw new IllegalStateException("still busy");
        }).build()))).hasMessage("read only").satisfies(refusal -> assertThat(refusal.getSuppressed())
                .singleElement().extracting(Throwable::getMessage).isEqualTo("still busy"));
    }

    @Test
    void onlyAComponentTheEngineHasIsReplaced() {
        assertThatThrownBy(() -> adminApi.replaceComponent(definition(store("second")), false, false))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("The engine has no messages-store 'second'");
    }

    @Test
    void aComponentIsNotReplacedByOneOfAnotherType() {
        FixMessagesStoreSettings anotherType = mock(FixMessagesStoreSettings.class, CALLS_REAL_METHODS);
        when(anotherType.getInstanceId()).thenReturn("default");

        assertThatThrownBy(() -> adminApi.replaceComponent(definition(anotherType), false, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("Cannot replace messages-store 'default', a TestingFixMessagesStoreSettings, by a ");
        assertThat(lifecycle).containsExactly("start default");
    }

    @Test
    void aStoreKeepingMessagesElsewhereReplacesTheOneOfSessionsOnlyWhenTheLossIsAccepted() {
        sessions.add(session("alpha"));

        assertThatThrownBy(() -> adminApi.replaceComponent(definition(store("default")), false, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("may lose the stored messages").hasMessageContaining("[default.alpha]");
        assertThat(lifecycle).as("the new one is stopped").containsExactly("start default", "start default", "stop default");
        assertThat(adminApi.getChangeableComponents()).first().extracting(StoredComponentDefinition::getSettings).isSameAs(firstStore.getSettings());

        adminApi.replaceComponent(definition(store("default")), false, true);
        assertThat(adminApi.getChangeableComponents()).first().extracting(StoredComponentDefinition::getSettings).isNotSameAs(firstStore.getSettings());
    }

    @Test
    void aStoreKeepingMessagesInTheSamePlaceReplacesTheOneOfSessions() {
        adminApi.addComponent(CHANGES, definition(storeOn("disk 1")));
        sessions.add(session("alpha").toBuilder().fixMessageStoreInstanceId("second").build());

        adminApi.replaceComponent(definition(storeOn("disk 1")), false, false);

        assertThatThrownBy(() -> adminApi.replaceComponent(definition(storeOn("disk 2")), false, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("may lose the stored messages");
    }

    private TestingFixMessagesStoreSettings storeOn(String storageIdentity) {
        return store("second").toBuilder().testingFixSessionMessagesStore(new TestingFixSessionMessagesStore() {
            @Override
            public Optional<String> getStorageIdentity() {
                return Optional.of(storageIdentity);
            }
        }).build();
    }

    @Test
    void aStoreThatDeniesStoringInTheSamePlaceReplacesTheOneOfSessionsOnlyWhenTheLossIsAccepted() {
        FixMessagesStore old = mockStoreOn("disk 1");
        FixMessagesStore replacement = mockStoreOn("disk 1");
        when(replacement.isSameStorageAs(old)).thenReturn(false, true);
        adminApi.addComponent(CHANGES, definition(new StoreSettings(old)));
        sessions.add(session("alpha").toBuilder().fixMessageStoreInstanceId("second").build());

        assertThatThrownBy(() -> adminApi.replaceComponent(definition(new StoreSettings(replacement)), false, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("may lose the stored messages");

        adminApi.replaceComponent(definition(new StoreSettings(replacement)), false, false);
    }

    private static FixMessagesStore mockStoreOn(String storageIdentity) {
        FixMessagesStore.FixSessionMessagesStore sessionStore = mock(FixMessagesStore.FixSessionMessagesStore.class);
        when(sessionStore.getStorageIdentity()).thenReturn(Optional.of(storageIdentity));
        FixMessagesStore store = mock(FixMessagesStore.class);
        when(store.getInstanceId()).thenReturn("second");
        when(store.getStore(any(), any())).thenReturn(sessionStore);
        return store;
    }

    /**
     * @param release lets the component start
     * @return the change, under way until then
     */
    private CompletableFuture<Void> addAComponentThatHangsAsItStarts(CountDownLatch release) throws InterruptedException {
        CountDownLatch starting = new CountDownLatch(1);
        TestingFixMessagesStoreSettings stuck = store("stuck").toBuilder().onStart(() -> {
            starting.countDown();
            await().until(() -> release.getCount() == 0);
            lifecycle.add("start stuck");
        }).build();
        CompletableFuture<Void> change = CompletableFuture.runAsync(() -> adminApi.addComponent(CHANGES, definition(stuck)));
        assertThat(starting.await(5, TimeUnit.SECONDS)).isTrue();
        return change;
    }

    private void assertUndone(CompletableFuture<Void> change) {
        assertThat(change).failsWithin(Duration.ofSeconds(5)).withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalStateException.class).withMessageContaining("Engine engine is not started");
        verify(changes, never()).save(any());
        assertThat(adminApi.getChangeableComponents()).hasSize(1);
    }

    @Test
    void theEngineStopsByItsDeadlineWhileAComponentHangsAsItStarts() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> change = addAComponentThatHangsAsItStarts(release);
        try {
            assertThat(CompletableFuture.runAsync(() -> fixEngine.stop(Deadline.of(Duration.ofMillis(200))))).succeedsWithin(Duration.ofSeconds(5));
            assertThat(lifecycle).containsExactly("start default", "stop default");
        } finally {
            release.countDown();
        }

        assertUndone(change);
        assertThat(lifecycle).containsExactly("start default", "stop default", "start stuck", "stop stuck");
    }

    @Test
    void aComponentThatStartsWhileTheEngineStopsIsStoppedBeforeTheOthers() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> change = addAComponentThatHangsAsItStarts(release);
        CompletableFuture<Void> stop = CompletableFuture.runAsync(() -> fixEngine.stop(Deadline.unlimited()));
        await().until(() -> fixEngine.getState() == Startable.State.STOPPING);

        release.countDown();

        assertThat(stop).succeedsWithin(Duration.ofSeconds(5));
        assertUndone(change);
        assertThat(lifecycle).containsExactly("start default", "start stuck", "stop stuck", "stop default");
    }

    private interface ComponentTest {

        Optional<String> test(Deadline deadline) throws Exception;
    }

    private static ComponentDefinition<?> tested(FixMessagesStore store, ComponentTest test) {
        try {
            when(store.getInstanceId()).thenReturn("tested");
            when(store.test(any())).thenAnswer(call -> test.test(call.getArgument(0)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return definition(new StoreSettings(store));
    }

    @Test
    void aComponentIsTestedWithoutBeingStartedNorKept() {
        FixMessagesStore store = mock(FixMessagesStore.class);

        assertThat(adminApi.testComponent(tested(store, deadline -> Optional.of("read the tables")), Duration.ofSeconds(5))).contains("read the tables");

        verify(store, never()).start();
        verify(store, never()).stop(any());
        verify(changes, never()).save(any());
        assertThat(adminApi.getChangeableComponents()).hasSize(1);
    }

    @Test
    void aTestIsToldWhenToGiveUp() {
        Duration timeout = Duration.ofSeconds(5);

        Optional<String> timeLeft = adminApi.testComponent(tested(mock(FixMessagesStore.class),
                deadline -> Optional.of(deadline.getRemainingTime().toString())), timeout);

        assertThat(timeLeft.map(Duration::parse).orElseThrow()).isPositive().isLessThanOrEqualTo(timeout);
    }

    @Test
    void aComponentTheEngineRunsIsTestedBesideIt() {
        assertThat(adminApi.testComponent(firstStore, Duration.ofSeconds(5))).as("it has nothing to try").isEmpty();

        assertThat(lifecycle).containsExactly("start default");
    }

    private static Stream<Throwable> testFailures() {
        return Stream.of(new SQLException("no table"), new IllegalArgumentException("no table"), new NoClassDefFoundError("no table"));
    }

    @ParameterizedTest
    @MethodSource("testFailures")
    void whyAComponentDoesNotWorkIsTold(Throwable failure) {
        ComponentDefinition<?> broken = tested(mock(FixMessagesStore.class), deadline -> {
            TestFixEngineComponentsChanges.<RuntimeException>sneakyThrow(failure);
            return Optional.empty();
        });

        assertThatThrownBy(() -> adminApi.testComponent(broken, Duration.ofSeconds(5))).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("The test of ").hasMessageEndingWith(" failed: " + failure).hasCause(failure);
    }

    @Test
    void aTestThatNeverEndsIsInterruptedAndHoldsNoChangeBack() throws InterruptedException {
        CountDownLatch testing = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        ComponentDefinition<?> stuck = tested(mock(FixMessagesStore.class), deadline -> {
            testing.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                interrupted.countDown();
            }
            return Optional.empty();
        });
        CompletableFuture<Optional<String>> test = CompletableFuture.supplyAsync(() -> adminApi.testComponent(stuck, Duration.ofSeconds(1)));
        assertThat(testing.await(5, TimeUnit.SECONDS)).isTrue();

        adminApi.addComponent(CHANGES, definition(store("second")));

        assertThat(test).as("the change did not wait for it").isNotDone();
        assertThat(test).failsWithin(Duration.ofSeconds(5)).withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(IllegalStateException.class).withMessageContaining("did not end within 1000 ms");
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void onlyAComponentThatCanChangeAndWhoseSettingsAreValidIsTested() {
        ComponentDefinition<?> unknownObject = definition(MemoryMessageStoreSettings.builder()
                .messageFilter(ObjectRef.of("unknown", StoredMessageFilter.class)).build());

        assertThatThrownBy(() -> adminApi.testComponent(unknownObject, Duration.ofSeconds(5))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No object is registered as 'unknown'");
        assertThatThrownBy(() -> adminApi.testComponent(definition(new SettingsOf(changes)), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("A components store cannot hold");
    }

    @Test
    void aDefaultPipelineTakesThePlaceOfTheEnginesOwn() {
        MessagesPipelines pipelines = mock(MessagesPipelines.class);
        when(pipelines.getInstanceId()).thenReturn("default");
        ComponentDefinition<?> pipeline = definition(new PipelineSettings(pipelines));

        adminApi.addComponent(CHANGES, pipeline);

        verify(pipelines).start();
        assertThat(adminApi.getFixSessionComponents().getMessagesPipelines()).containsExactly("default");
        adminApi.removeComponent(pipeline);
        verify(pipelines).stop(any());
        assertThat(adminApi.getFixSessionComponents().getMessagesPipelines()).containsExactly("default");
    }

    @Test
    void aStoppedEngineRefusesChangesAndStopsTheComponentsAddedToIt() {
        ComponentDefinition<?> second = definition(store("second"));
        adminApi.addComponent(CHANGES, second);

        fixEngine.stop(Deadline.unlimited());

        assertThat(lifecycle).endsWith("stop default", "stop second");
        assertThatThrownBy(() -> adminApi.addComponent(CHANGES, logger("default"))).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is not started");
        assertThatThrownBy(() -> adminApi.removeComponent(second)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is not started");
    }

    @Value
    private static class OtherMonitoringSettings implements FixSessionMonitoringManagerSettings {

        String instanceId;

        @Override
        public FixSessionsMonitoringManager instance(ObjectRegistry objects) {
            return mock(FixSessionsMonitoringManager.class);
        }
    }

    @Value
    private static class StoreSettings implements FixMessagesStoreSettings {

        FixMessagesStore store;
        ObjectRef<StoredMessageFilter> messageFilter = null;

        @Override
        public String getInstanceId() {
            return store.getInstanceId();
        }

        @Override
        public FixMessagesStore instance(ObjectRegistry objects) {
            return store;
        }
    }

    @Value
    private static class PipelineSettings implements MessagesPipelineSettings {

        MessagesPipelines pipelines;

        @Override
        public String getInstanceId() {
            return pipelines.getInstanceId();
        }

        @Override
        public MessagesPipelines instance(ObjectRegistry objects) {
            return pipelines;
        }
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
