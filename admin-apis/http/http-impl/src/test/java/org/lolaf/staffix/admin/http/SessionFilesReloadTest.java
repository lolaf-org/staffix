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
package org.lolaf.staffix.admin.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixAcceptorBuilder;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.version.FixApiVersion;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.api.version.SemVer;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.file.FileSessionsSettingsStoreSettings;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a reload does to the session files an operator edited, on a real engine and store.
 */
class SessionFilesReloadTest {

    private static final String STORE_ID = "sessions";

    @TempDir
    private Path directory;
    private FixEngine engine;

    @BeforeEach
    void startOnOneSession() throws IOException {
        writeSession("alpha.yaml", "alpha", "OLD");
        engine = startedEngine();
    }

    @AfterEach
    void stopTheEngine() {
        engine.stop(Deadline.unlimited());
    }

    private FixEngine startedEngine() {
        FixApplication application = mock(FixApplication.class);
        when(application.getFixApiVersion()).thenReturn(FixApiVersion.of("test app", SemVer.of(1, 0, 0), "test vendor"));
        when(application.getDictionaryId()).thenReturn(FixDictionaryId.of(FixRegularVersion.VERSION_44));
        FixEngine started = FixEngineBuilder.builder()
                .instanceId("engine")
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().build())
                        .build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder()
                        .application(ComponentSettings.DEFAULT_INSTANCE_ID, application)
                        .build())
                .fixSessionsSettingsStore(FileSessionsSettingsStoreSettings.builder()
                        .instanceId(STORE_ID)
                        .fixSessionSettingsDirectory(directory.toFile())
                        .build())
                .build()
                .instance();
        started.start();
        started.newAcceptor(FixAcceptorBuilder.builder()
                .instanceId("acceptor")
                .bindAddress(new InetSocketAddress("localhost", 0))
                .targetFixSessionsSettingsStoreInstancesIds(List.of(STORE_ID))
                .build()).start();
        return started;
    }

    private void writeSession(String file, String name, String targetCompId) throws IOException {
        Files.writeString(directory.resolve(file), "schemaVersion: 1\n"
                + "fixSessionId:\n"
                + "  name: " + name + "\n"
                + "  senderCompID: SENDER\n"
                + "  targetCompID: " + targetCompId + "\n"
                + "  fixVersion: FIX.4.4\n"
                + "fixSessionType: ACCEPTOR\n"
                + "desiredSessionState: LOGGED_OUT\n");
    }

    private void reload() {
        ((AdminApi) engine).reloadFixSessionsSettingsStore(STORE_ID, false);
    }

    private void restartTheEngine() {
        engine.stop(Deadline.unlimited());
        engine = startedEngine();
    }

    private List<String> sessions() {
        return ((AdminApi) engine).getManagedFixSessionsSettings().stream().map(settings -> settings.getFixSessionId().getName() + " "
                + settings.getFixSessionId().getTargetCompID().getValue()).sorted().collect(Collectors.toList());
    }

    @Test
    void aSessionWhoseCompIdWasEditedReplacesTheOldOneAndOutlivesARestart() throws IOException {
        writeSession("alpha.yaml", "alpha", "NEW");

        reload();

        assertThat(sessions()).containsExactly("alpha NEW");
        assertThat(directory.resolve("alpha.yaml")).content().contains("NEW");
        restartTheEngine();
        assertThat(sessions()).containsExactly("alpha NEW");
    }

    @Test
    void aSessionRenamedInItsFileReplacesTheOldOneAndOutlivesARestart() throws IOException {
        writeSession("alpha.yaml", "beta", "OLD");

        reload();

        assertThat(sessions()).containsExactly("beta OLD");
        restartTheEngine();
        assertThat(sessions()).containsExactly("beta OLD");
    }

    @Test
    void aSessionCopiedUnderAnotherNameRunsBesideTheOldOne() throws IOException {
        writeSession("beta.yaml", "beta", "OLD");

        reload();

        assertThat(sessions()).containsExactly("alpha OLD", "beta OLD");
        restartTheEngine();
        assertThat(sessions()).containsExactly("alpha OLD", "beta OLD");
    }

    @Test
    void aSessionWhoseFileWasDeletedIsStopped() throws IOException {
        writeSession("beta.yaml", "beta", "OLD");
        Files.delete(directory.resolve("alpha.yaml"));

        reload();

        assertThat(sessions()).containsExactly("beta OLD");
    }
}
