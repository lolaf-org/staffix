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
package org.lolaf.staffix.plugins.throttling;

import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.session.plugins.PluginContext;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ThrottlingFixSessionsPluginTest {

    private static final FixSessionId SESSION = FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
    private static final FixSessionId DECLINED_SESSION = FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "OTHER");
    private static final MessageType NEW_ORDER_SINGLE = MessageType.of("D", false);
    private static final int MAX_SENT_MESSAGES = 2;

    private final RecordingSessionsPlugin delegate;
    private final ThrottlingFixSessionsPluginSettings settings;
    private final ThrottlingFixSessionsPlugin<PluginContext> throttling;

    ThrottlingFixSessionsPluginTest() {
        this.delegate = new RecordingSessionsPlugin();
        this.settings = settings().build();
        this.throttling = new ThrottlingFixSessionsPlugin<>(settings, ObjectRegistry.empty());
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends FixSessionsPlugin<?>> asPluginClass(Class<?> type) {
        return (Class<? extends FixSessionsPlugin<?>>) type;
    }

    @Test
    void unwrapsToThePluginItWraps() {
        FixSessionsMonitoringManager monitoring = mock(FixSessionsMonitoringManager.class);
        when(monitoring.unwrap(FixSessionsMonitoringManager.class)).thenCallRealMethod();
        FixSessionsPluginSettings<?> delegateSettings = mock(FixSessionsPluginSettings.class);
        when(delegateSettings.instance(any())).thenAnswer(invocation -> monitoring);

        ThrottlingFixSessionsPlugin<?> throttlingFixSessionsPlugin = new ThrottlingFixSessionsPlugin<>(ThrottlingFixSessionsPluginSettings.builder()
                .delegateSettings(delegateSettings).build(), ObjectRegistry.empty());

        assertThat(throttlingFixSessionsPlugin.unwrap(FixSessionsMonitoringManager.class)).containsSame(monitoring);
        assertThat(throttlingFixSessionsPlugin.unwrap(ThrottlingFixSessionsPlugin.class)).containsSame(throttlingFixSessionsPlugin);
        assertThat(throttlingFixSessionsPlugin.unwrap(String.class)).isEmpty();
    }

    @Test
    void refusesSettingsWithoutAPluginToWrap() {
        ThrottlingFixSessionsPluginSettings noDelegate = ThrottlingFixSessionsPluginSettings.builder().build();

        assertThat(SettingsChecker.violations(noDelegate)).containsExactly("delegateSettings must be set");
        assertThat(noDelegate.getInstanceId()).as("names the settings refused").isEqualTo("default");
    }

    @Test
    void refusesAWindowThatIsNotStrictlyPositive() {
        for (Duration window : new Duration[]{null, Duration.ZERO, Duration.ofSeconds(-1)}) {
            ThrottlingFixSessionsPluginSettings invalid = settings().window(window).build();

            assertThat(SettingsChecker.violations(invalid)).as("window %s", window).singleElement().asString().startsWith("window must be ");
        }
    }

    @Test
    void theEngineFindsTheWrapperFromItsSettings() {
        assertThat(settings.instance()).isInstanceOf(ThrottlingFixSessionsPlugin.class);
    }

    @Test
    void aSessionNamingTheWrappedPluginResolvesToTheWrapper() {
        assertThat(throttling.getInstanceId()).isEqualTo(RecordingSessionsPluginSettings.INSTANCE_ID);
        assertThat(settings.getInstanceId()).isEqualTo(RecordingSessionsPluginSettings.INSTANCE_ID);
        assertThat(settings.getPluginTypes())
                .containsExactlyInAnyOrder(asPluginClass(ThrottlingFixSessionsPlugin.class), RecordingSessionsPlugin.class);
        assertThat(throttling.matchesPluginClass(RecordingSessionsPlugin.class)).isTrue();
        assertThat(throttling.matchesPluginClass(asPluginClass(ThrottlingFixSessionsPlugin.class))).isTrue();
        assertThat(throttling.matchesPluginClass(asPluginClass(FixSessionsMonitoringManager.class))).isFalse();
    }

    @Test
    void measuresTimeForEverySessionAsAdmissionReadsTheEnginesTimestamps() {
        assertThat(throttling.requiresTimeMeasurement(SESSION, mock(FixSessionSettings.class))).isTrue();
        assertThat(throttling.requiresTimeMeasurement(DECLINED_SESSION, mock(FixSessionSettings.class))).isTrue();
    }

    @Test
    void leavesASessionTheWrappedPluginDeclinesWithoutPlugin() {
        assertThat(sessionCreated(DECLINED_SESSION)).isEmpty();
    }

    @Test
    void throttlesTheSessionsCallbacksToTheConfiguredLimit() {
        FixSessionPlugin<PluginContext, Object> sessionPlugin = sessionCreated(SESSION).orElseThrow();
        UTCTime sendingTime = UTCTime.ImmutableTimeImpl.from(1_000, 0);

        for (int i = 0; i < MAX_SENT_MESSAGES + 1; i++) {
            sessionPlugin.onMessageSent(NEW_ORDER_SINGLE, 100, 1_000L, sendingTime, 2_000L);
        }

        assertThat(sessionPlugin).isInstanceOf(ThrottlingFixSessionPlugin.class);
        assertThat(delegate.events).containsExactly("onMessageSent", "onMessageSent");
    }

    @Test
    void startsAndStopsTheWrappedPlugin() {
        throttling.start();
        throttling.stop(Deadline.of(Duration.ofSeconds(1)));

        assertThat(delegate.events).containsExactly("started", "stopped");
    }

    private ThrottlingFixSessionsPluginSettings.ThrottlingFixSessionsPluginSettingsBuilder settings() {
        return ThrottlingFixSessionsPluginSettings.builder()
                .delegateSettings(new RecordingSessionsPluginSettings(delegate))
                .maxSentMessages(MAX_SENT_MESSAGES)
                .window(Duration.ofHours(1));
    }

    private Optional<FixSessionPlugin<PluginContext, Object>> sessionCreated(FixSessionId sessionId) {
        FixSession session = mock(FixSession.class);
        when(session.getFixSessionId()).thenReturn(sessionId);
        return throttling.onSessionCreated("engine", "acceptor", session, List.of(), List.of());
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

        private final List<String> events;

        RecordingSessionsPlugin() {
            this.events = new ArrayList<>();
        }

        @Override
        public String getInstanceId() {
            return RecordingSessionsPluginSettings.INSTANCE_ID;
        }

        @Override
        public Optional<RecordingSessionPlugin> onSessionCreated(String fixEngineId, String fixInstanceId, FixSession fixSession,
                                                                 Collection<MessageType> incomingMessageTypes,
                                                                 Collection<MessageType> outgoingMessageTypes) {
            return fixSession.getFixSessionId().equals(SESSION) ? Optional.of(new RecordingSessionPlugin(events)) : Optional.empty();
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

        private final List<String> events;

        RecordingSessionPlugin(List<String> events) {
            this.events = events;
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
        public void onMessageSent(MessageType messageType, int payloadSize, long localSendingTimeInNanos, UTCTime localSendingTime,
                                  long endTimeInNanos) {
            events.add("onMessageSent");
        }

        @Override
        public void onSessionDestroyed(String fixInstanceId, FixSessionId fixSessionId) {
            events.add("onSessionDestroyed");
        }
    }

    @Test
    void theTestIsTheOneOfThePluginItWraps() throws Exception {
        FixSessionsMonitoringManager monitoring = mock(FixSessionsMonitoringManager.class);
        FixSessionsPluginSettings<?> delegateSettings = mock(FixSessionsPluginSettings.class);
        when(delegateSettings.instance(any())).thenAnswer(invocation -> monitoring);
        ThrottlingFixSessionsPlugin<?> wrapper = new ThrottlingFixSessionsPlugin<>(ThrottlingFixSessionsPluginSettings.builder()
                .delegateSettings(delegateSettings).build(), ObjectRegistry.empty());
        Deadline deadline = Deadline.unlimited();

        when(monitoring.test(deadline)).thenReturn(Optional.of("reached")).thenThrow(new IOException("refused"));

        assertThat(wrapper.test(deadline)).contains("reached");
        assertThatThrownBy(() -> wrapper.test(deadline)).isInstanceOf(IOException.class).hasMessage("refused");
    }
}
