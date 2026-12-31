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
package org.lolaf.staffix.plugins.async;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.idling.BusySpinIdleStrategy;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.executor.IdleStrategyFactory;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.session.plugins.PluginContext;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.io.IOException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AsyncFixSessionsPluginTest {

    private static final FixSessionId SESSION = FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
    private static final FixSessionId UNMEASURED_SESSION = FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "OTHER");
    private static final int BUFFERED_LOGONS = 50;
    private static final IdleStrategyFactory SPIN = BusySpinIdleStrategy::getInstance;
    private static final ObjectRegistry OBJECTS = ObjectRegistry.of(Map.of("spin", SPIN));

    private final RecordingSessionsPlugin delegate;
    private final AsyncFixSessionsPluginSettings settings;
    private final AsyncFixSessionsPlugin<PluginContext> async;

    AsyncFixSessionsPluginTest() {
        this.delegate = new RecordingSessionsPlugin();
        this.settings = AsyncFixSessionsPluginSettings.builder()
                .delegateSettings(new RecordingSessionsPluginSettings(delegate))
                .consumerIdleStrategy(ObjectRef.of("spin", IdleStrategyFactory.class))
                .producerIdleStrategy(ObjectRef.of("spin", IdleStrategyFactory.class))
                .build();
        this.async = new AsyncFixSessionsPlugin<>(settings, OBJECTS);
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends FixSessionsPlugin<?>> asPluginClass(Class<?> type) {
        return (Class<? extends FixSessionsPlugin<?>>) type;
    }

    @AfterEach
    void stopPlugin() {
        if (async.isStarted()) {
            async.stop(Deadline.of(Duration.ofSeconds(5)));
        }
    }

    @Test
    void unwrapsToThePluginItWraps() {
        FixSessionsMonitoringManager monitoring = mock(FixSessionsMonitoringManager.class);
        when(monitoring.unwrap(FixSessionsMonitoringManager.class)).thenCallRealMethod();
        FixSessionsPluginSettings<?> delegateSettings = mock(FixSessionsPluginSettings.class);
        when(delegateSettings.instance(any())).thenAnswer(invocation -> monitoring);

        AsyncFixSessionsPlugin<?> asyncFixSessionsPlugin = new AsyncFixSessionsPlugin<>(AsyncFixSessionsPluginSettings.builder()
                .delegateSettings(delegateSettings).build(), ObjectRegistry.empty());

        assertThat(asyncFixSessionsPlugin.unwrap(FixSessionsMonitoringManager.class)).containsSame(monitoring);
        assertThat(asyncFixSessionsPlugin.unwrap(AsyncFixSessionsPlugin.class)).containsSame(asyncFixSessionsPlugin);
        assertThat(asyncFixSessionsPlugin.unwrap(String.class)).isEmpty();
    }

    @Test
    void refusesSettingsWithoutAPluginToWrap() {
        AsyncFixSessionsPluginSettings noDelegate = AsyncFixSessionsPluginSettings.builder().build();

        assertThat(SettingsChecker.violations(noDelegate)).containsExactly("delegateSettings must be set");
        assertThat(noDelegate.getInstanceId()).as("names the settings refused").isEqualTo("default");
    }

    @Test
    void theEngineFindsTheWrapperFromItsSettings() {
        assertThat(settings.instance(OBJECTS)).isInstanceOf(AsyncFixSessionsPlugin.class);
    }

    @Test
    void aSessionNamingTheWrappedPluginResolvesToTheWrapper() {
        assertThat(async.getInstanceId()).isEqualTo(RecordingSessionsPluginSettings.INSTANCE_ID);
        assertThat(settings.getInstanceId()).isEqualTo(RecordingSessionsPluginSettings.INSTANCE_ID);
        assertThat(settings.getPluginTypes()).containsExactlyInAnyOrder(asPluginClass(AsyncFixSessionsPlugin.class), RecordingSessionsPlugin.class);
        assertThat(async.matchesPluginClass(RecordingSessionsPlugin.class)).isTrue();
        assertThat(async.matchesPluginClass(asPluginClass(AsyncFixSessionsPlugin.class))).isTrue();
        assertThat(async.matchesPluginClass(asPluginClass(FixSessionsMonitoringManager.class))).isFalse();
    }

    @Test
    void measuresTimeForTheSessionsTheWrappedPluginMeasures() {
        assertThat(async.requiresTimeMeasurement(SESSION, mock(FixSessionSettings.class))).isTrue();
        assertThat(async.requiresTimeMeasurement(UNMEASURED_SESSION, mock(FixSessionSettings.class))).isFalse();
    }

    @Test
    void leavesASessionTheWrappedPluginDeclinesWithoutPlugin() {
        async.start();

        assertThat(sessionCreated(UNMEASURED_SESSION)).isEmpty();
    }

    @Test
    void replaysTheSessionsCallbacksOffTheCallingThread() {
        async.start();
        Thread caller = Thread.currentThread();

        FixSessionPlugin<PluginContext, Object> sessionPlugin = sessionCreated(SESSION).orElseThrow();
        sessionPlugin.onLogon();

        assertThat(sessionPlugin).isInstanceOf(AsyncFixSessionPlugin.class);
        await().atMost(Duration.ofSeconds(5)).until(() -> delegate.events.contains("onLogon"));
        assertThat(delegate.callbackThreads).doesNotContain(caller);
    }

    @Test
    void stopsTheWrappedPluginOnlyOnceEveryBufferedCallbackReachedIt() {
        delegate.slowCallbacks = true;
        async.start();
        FixSessionPlugin<PluginContext, Object> sessionPlugin = sessionCreated(SESSION).orElseThrow();
        for (int i = 0; i < BUFFERED_LOGONS; i++) {
            sessionPlugin.onLogon();
        }
        sessionPlugin.onSessionDestroyed("acceptor", SESSION);

        async.stop(Deadline.of(Duration.ofSeconds(5)));

        assertThat(delegate.events).hasSize(BUFFERED_LOGONS + 3)
                .endsWith("onSessionDestroyed", "stopped")
                .first().isEqualTo("started");
    }

    @Test
    void theWrappedPluginLearnsThatASessionIsDestroyedBeforeItsNextOneIsCreated() {
        delegate.slowCallbacks = true;
        async.start();
        FixSessionPlugin<PluginContext, Object> sessionPlugin = sessionCreated(SESSION).orElseThrow();
        for (int i = 0; i < BUFFERED_LOGONS; i++) {
            sessionPlugin.onLogon();
        }

        sessionPlugin.onSessionDestroyed("acceptor", SESSION);

        assertThat(delegate.events).endsWith("onSessionDestroyed");
    }

    @Test
    void aStuckWrappedPluginDoesNotHoldASessionsDestructionForEver() {
        CountDownLatch stuck = new CountDownLatch(1);
        delegate.beforeLogon = () -> awaitUninterruptibly(stuck);
        async.start();
        FixSessionPlugin<PluginContext, Object> sessionPlugin = sessionCreated(SESSION).orElseThrow();
        sessionPlugin.onLogon();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> sessionPlugin.onSessionDestroyed("acceptor", SESSION));
            assertThat(delegate.events).doesNotContain("onSessionDestroyed");
        } finally {
            stuck.countDown();
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> delegate.events.contains("onSessionDestroyed"));
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Optional<FixSessionPlugin<PluginContext, Object>> sessionCreated(FixSessionId sessionId) {
        FixSession session = mock(FixSession.class);
        when(session.getFixSessionId()).thenReturn(sessionId);
        return async.onSessionCreated("engine", "acceptor", session, List.of(), List.of());
    }

    private static final class RecordingSessionsPluginSettings implements FixSessionsPluginSettings<RecordingSessionsPlugin> {

        static final String INSTANCE_ID = "recording";

        private final RecordingSessionsPlugin plugin;

        RecordingSessionsPluginSettings(RecordingSessionsPlugin plugin) {
            this.plugin = plugin;
        }

        @Override
        public String getInstanceId() {
            return INSTANCE_ID;
        }

        @Override
        public RecordingSessionsPlugin instance(ObjectRegistry objects) {
            return plugin;
        }
    }

    private static final class RecordingSessionsPlugin extends Startable.SimpleStartable<RecordingSessionsPlugin>
            implements FixSessionsPlugin<PluginContext> {

        private final ConcurrentLinkedQueue<String> events;
        private final ConcurrentLinkedQueue<Thread> callbackThreads;
        private volatile boolean slowCallbacks;
        private volatile Runnable beforeLogon;

        RecordingSessionsPlugin() {
            this.events = new ConcurrentLinkedQueue<>();
            this.callbackThreads = new ConcurrentLinkedQueue<>();
            this.slowCallbacks = false;
            this.beforeLogon = () -> { };
        }

        @Override
        public String getInstanceId() {
            return RecordingSessionsPluginSettings.INSTANCE_ID;
        }

        @Override
        public boolean requiresTimeMeasurement(FixSessionId fixSessionId, FixSessionSettings fixSessionSettings) {
            return fixSessionId.equals(SESSION);
        }

        @Override
        public Optional<RecordingSessionPlugin> onSessionCreated(String fixEngineId, String fixInstanceId, FixSession fixSession,
                                                                 Collection<MessageType> incomingMessageTypes,
                                                                 Collection<MessageType> outgoingMessageTypes) {
            return fixSession.getFixSessionId().equals(SESSION) ? Optional.of(new RecordingSessionPlugin(this)) : Optional.empty();
        }

        @Override
        protected void startMe() {
            events.add("started");
        }

        @Override
        protected void stopMe(Deadline stopDeadline) {
            events.add("stopped");
        }
    }

    private static final class RecordingSessionPlugin implements FixSessionPlugin<PluginContext, Object> {

        private final RecordingSessionsPlugin plugin;

        RecordingSessionPlugin(RecordingSessionsPlugin plugin) {
            this.plugin = plugin;
        }

        @Override
        public boolean isForPluginContext(Class<? extends PluginContext> pluginClass) {
            return false;
        }

        @Override
        public Optional<PluginContext> getPluginContext() {
            return Optional.empty();
        }

        @Override
        public void onLogon() {
            plugin.beforeLogon.run();
            if (plugin.slowCallbacks) {
                LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
            }
            plugin.callbackThreads.add(Thread.currentThread());
            plugin.events.add("onLogon");
        }

        @Override
        public void onSessionDestroyed(String fixInstanceId, FixSessionId fixSessionId) {
            plugin.events.add("onSessionDestroyed");
        }
    }

    @Test
    void theTestIsTheOneOfThePluginItWraps() throws Exception {
        FixSessionsMonitoringManager monitoring = mock(FixSessionsMonitoringManager.class);
        FixSessionsPluginSettings<?> delegateSettings = mock(FixSessionsPluginSettings.class);
        when(delegateSettings.instance(any())).thenAnswer(invocation -> monitoring);
        AsyncFixSessionsPlugin<?> wrapper = new AsyncFixSessionsPlugin<>(AsyncFixSessionsPluginSettings.builder()
                .delegateSettings(delegateSettings).build(), ObjectRegistry.empty());
        Deadline deadline = Deadline.unlimited();

        when(monitoring.test(deadline)).thenReturn(Optional.of("reached")).thenThrow(new IOException("refused"));

        assertThat(wrapper.test(deadline)).contains("reached");
        assertThatThrownBy(() -> wrapper.test(deadline)).isInstanceOf(IOException.class).hasMessage("refused");
    }
}
