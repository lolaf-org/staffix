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
package org.lolaf.staffix.spring.boot;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.tests.TestingFixSessionsSettingsStoreSettings;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.ArgumentMatchers.any;

class TestPostProcessingSessionsSettingsStore {

    private static final String ADDED_BY_THE_POST_PROCESSOR = "alerts";

    private RecordingStore source;
    private FixSessionsSettingsStore store;
    private FixSessionsSettingsStore.Listener listener;

    @BeforeEach
    void startOnOneSession() {
        source = new RecordingStore();
        source.content.add(session("alpha", "store"));
        store = new PostProcessingSessionsSettingsStore(source, List.of(TestPostProcessingSessionsSettingsStore::processed));
        listener = mock(FixSessionsSettingsStore.Listener.class);
        store.register(listener);
        store.start();
    }

    private static FixSessionSettings session(String name, String messageStore) {
        return FixSessionSettings.builder()
                .fixSessionId(FixSessionId.of(name, FixRegularVersion.VERSION_44, "SENDER", "TARGET"))
                .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
                .fixMessageStoreInstanceId(messageStore)
                .build();
    }

    private static FixSessionSettings processed(FixSessionSettings settings) {
        return settings.toBuilder().fixAlertsPublisherInstanceId(ADDED_BY_THE_POST_PROCESSOR).build();
    }

    private FixSessionSettings only(Iterable<FixSessionSettings> settings) {
        assertThat(settings).hasSize(1);
        return settings.iterator().next();
    }

    @Test
    void theSettingsOfThePostProcessedStoreStayReadableForTheAdminApi() {
        FixSessionsSettingsStoreSettings files = TestingFixSessionsSettingsStoreSettings.builder().instanceId("files").build();

        PostProcessingSessionsSettingsStore.Settings settings =
                new PostProcessingSessionsSettingsStore.Settings(files, List.of(session -> session));

        assertThat(settings.getInstanceId()).isEqualTo("files");
        assertThat(settings.getDelegate()).isSameAs(files);
    }

    @Test
    void aRemovedSessionLeavesTheStoreAndItsSource() {
        store.remove(only(store.getSettings()));

        assertThat(source.deleted).containsExactly(session("alpha", "store"));
        assertThat(store.getSettings()).isEmpty();
        verify(listener).onRemovedSession(processed(session("alpha", "store")));
    }

    @Test
    void aSessionAReloadNoLongerFindsLeavesTheStoreAndNotItsSource() {
        store.forget(only(store.getSettings()));

        assertThat(source.deleted).isEmpty();
        assertThat(store.getSettings()).isEmpty();
        verify(listener).onRemovedSession(processed(session("alpha", "store")));
    }

    @Test
    void aSessionEditedInTheSourceIsNotWrittenBackByAReload() {
        source.content.clear();
        source.content.add(session("alpha", "other store"));

        store.update(only(store.load()));

        assertThat(source.written).isEmpty();
        assertThat(store.getSettings()).containsExactly(processed(session("alpha", "other store")));
        verify(listener).onUpdatedSession(processed(session("alpha", "store")), processed(session("alpha", "other store")));
    }

    @Test
    void aSessionNewInTheSourceIsNotWrittenBackByAReload() {
        source.content.clear();
        source.content.add(session("beta", "store"));

        store.add(only(store.load()));

        assertThat(source.written).isEmpty();
        verify(listener).onAddedSession(processed(session("beta", "store")));
    }

    @Test
    void anAddedSessionIsWrittenAsGivenAndRunsPostProcessed() {
        store.add(session("beta", "store"));

        assertThat(source.written).containsExactly(session("beta", "store"));
        assertThat(store.getSettings()).contains(processed(session("beta", "store")));
        verify(listener).onAddedSession(processed(session("beta", "store")));
    }

    @Test
    void anUnregisteredListenerIsNotToldAnything() {
        store.unregister(listener);

        store.add(session("beta", "store"));

        verify(listener, never()).onAddedSession(any());
    }

    private static final class RecordingStore extends FixSessionsSettingsStore.AbstractFixSessionSettingsStore {

        private final Set<FixSessionSettings> content;
        private final List<FixSessionSettings> written;
        private final List<FixSessionSettings> deleted;

        private RecordingStore() {
            this.content = new HashSet<>();
            this.written = new ArrayList<>();
            this.deleted = new ArrayList<>();
        }

        @Override
        public String getInstanceId() {
            return "recording";
        }

        @Override
        public boolean isPersistent() {
            return true;
        }

        @Override
        protected void startMe() {
            content.forEach(this::hold);
        }

        @Override
        protected void stopMe(Deadline stopDeadline) {
            // nothing to do
        }

        @Override
        protected Set<FixSessionSettings> onLoad() {
            return Set.copyOf(content);
        }

        @Override
        protected FixSessionSettings onAdd(FixSessionSettings settings) {
            written.add(settings);
            return settings;
        }

        @Override
        protected FixSessionSettings onUpdate(FixSessionSettings settings) {
            written.add(settings);
            return settings;
        }

        @Override
        protected void onRemove(FixSessionSettings settings) {
            deleted.add(settings);
        }
    }
}
