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
package org.lolaf.staffix.stores.sessions.file;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.session.CancelOnDisconnectType;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.version.FixtVersion;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a session takes from {@code default.yaml}, and what is left of it once the session was saved.
 */
class TestSessionSettingsDefaultsFile {

    private static final String PROPERTY = "staffix.test.defaults.address";

    @TempDir
    private Path directory;

    @AfterEach
    void clearProperty() {
        System.clearProperty(PROPERTY);
    }

    private void writeDefaults(String settings) throws IOException {
        Files.writeString(directory.resolve("default.yaml"), "schemaVersion: 1\n" + settings);
    }

    private void writeSession(String settings) throws IOException {
        Files.writeString(directory.resolve("session.yaml"), "schemaVersion: 1\n"
                + "fixSessionId:\n"
                + "  name: session\n"
                + "  fixVersion: FIX.5.0\n"
                + "  senderCompID: SENDER\n"
                + "  targetCompID: TARGET\n"
                + "fixSessionType: ACCEPTOR\n" + settings);
    }

    private FileFixSessionsSettingsStore startedStore() {
        FileFixSessionsSettingsStore store = new FileFixSessionsSettingsStore.FileStoreFactoryImpl()
                .newInstance(FileSessionsSettingsStoreSettings.builder()
                        .instanceId("test")
                        .fixSessionSettingsDirectory(directory.toFile())
                        .build(), ObjectRegistry.empty());
        store.start();
        return store;
    }

    private static FixSessionSettings session(FileFixSessionsSettingsStore store) {
        assertThat(store.getSettings()).hasSize(1);
        return store.getSettings().iterator().next();
    }

    private static List<String> addresses(FixSessionSettings settings) {
        return settings.getAllowedAddresses().stream().map(InetAddress::getHostAddress).collect(Collectors.toList());
    }

    @Test
    void aSessionTakesTheCancelOnDisconnectSettingsItLeavesOut() throws IOException {
        writeDefaults("cancelOnDisconnectSettings:\n"
                + "  enabled: true\n"
                + "  cancelOnDisconnectTypeFieldCode: 9001\n"
                + "  codTimeoutWindowFieldCode: 9002\n"
                + "  codTimeoutWindow: PT20S\n");
        writeSession("cancelOnDisconnectSettings:\n  cancelOnDisconnectType: CANCEL_ON_LOGOUT_ONLY\n");

        FixSessionSettings.CancelOnDisconnectSettings settings = session(startedStore()).getCancelOnDisconnectSettings();

        assertThat(settings.isEnabled()).isTrue();
        assertThat(settings.getCancelOnDisconnectTypeFieldCode()).isEqualTo(9001);
        assertThat(settings.getCodTimeoutWindowFieldCode()).isEqualTo(9002);
        assertThat(settings.getCodTimeoutWindow()).isEqualTo(Duration.ofSeconds(20));
        assertThat(settings.getCancelOnDisconnectType()).isEqualTo(CancelOnDisconnectType.CANCEL_ON_LOGOUT_ONLY);
    }

    @Test
    void aSessionTurnsOffTheCancelOnDisconnectOfTheDefaults() throws IOException {
        writeDefaults("cancelOnDisconnectSettings:\n  enabled: true\n");
        writeSession("cancelOnDisconnectSettings:\n  enabled: false\n");

        assertThat(session(startedStore()).getCancelOnDisconnectSettings().isEnabled()).isFalse();
    }

    @Test
    void cancelOnDisconnectHasTheEngineDefaultsWithoutADefaultsFile() throws IOException {
        writeSession("cancelOnDisconnectSettings:\n  enabled: true\n");

        FixSessionSettings.CancelOnDisconnectSettings settings = session(startedStore()).getCancelOnDisconnectSettings();

        assertThat(settings).isEqualTo(FixSessionSettings.CancelOnDisconnectSettings.builder().enabled(true).build());
    }

    @Test
    void aSessionRunsOverFixtWhenTheDefaultsSaySo() throws IOException {
        writeDefaults("fixSessionId:\n  fixTSession: true\n");
        writeSession("");

        assertThat(session(startedStore()).getFixSessionId().getFixVersion()).isEqualTo(FixtVersion.FIXT_11);
    }

    @Test
    void theListOfASessionReplacesTheOneOfTheDefaults() throws IOException {
        writeDefaults("allowedAddresses:\n  - 10.0.0.1\n");

        writeSession("allowedAddresses:\n  - 10.0.0.2\n");
        assertThat(addresses(session(startedStore()))).containsExactly("10.0.0.2");
        writeSession("allowedAddresses: []\n");
        assertThat(addresses(session(startedStore()))).isEmpty();
        writeSession("allowedAddresses:\n");
        assertThat(addresses(session(startedStore()))).containsExactly("10.0.0.1");
        writeSession("");
        assertThat(addresses(session(startedStore()))).containsExactly("10.0.0.1");
    }

    @Test
    void messageTypesEncryptedAgainStayEncrypted() throws IOException {
        writeDefaults("highAvailability:\n  unencryptedMessageTypes:\n    - S\n");
        writeSession("");
        FileFixSessionsSettingsStore store = startedStore();
        FixSessionSettings loaded = session(store);

        store.update(loaded.toBuilder().highAvailability(loaded.getHighAvailability().toBuilder().clearUnencryptedMessageTypes().build()).build());

        assertThat(session(startedStore()).getHighAvailability().getUnencryptedMessageTypes()).isEmpty();
    }

    @Test
    void aPlaceholderOfTheDefaultsIsSavedForASettingLeftEmpty() throws IOException {
        System.setProperty(PROPERTY, "PT45S");
        writeDefaults("logInOrOutResponseTimeout: \"${sysprop:" + PROPERTY + "}\"\n");
        writeSession("logInOrOutResponseTimeout:\n");
        FileFixSessionsSettingsStore store = startedStore();

        store.update(session(store).toBuilder().testingMode(true).build());

        assertThat(directory.resolve("session.yaml")).content().contains("${sysprop:" + PROPERTY + "}").doesNotContain("PT45S");
    }

    @Test
    void savingASessionDoesNotRepeatTheListOfTheDefaults() throws IOException {
        writeDefaults("allowedAddresses:\n  - 10.0.0.1\n");
        writeSession("allowedAddresses:\n  - 10.0.0.2\n");
        FileFixSessionsSettingsStore store = startedStore();
        FixSessionSettings loaded = session(store);

        store.update(loaded.toBuilder().testingMode(true).build());

        assertThat(addresses(session(startedStore()))).isEqualTo(addresses(loaded));
    }

    @Test
    void anAddressRemovedFromASessionDoesNotComeBackFromTheDefaults() throws IOException {
        writeDefaults("allowedAddresses:\n  - 10.0.0.1\n  - 10.0.0.2\n");
        writeSession("");
        FileFixSessionsSettingsStore store = startedStore();
        FixSessionSettings loaded = session(store);

        store.update(loaded.toBuilder().clearAllowedAddresses().allowedAddress(loaded.getAllowedAddresses().get(0)).build());

        assertThat(addresses(session(startedStore()))).containsExactly("10.0.0.1");
    }

    @Test
    void aPlaceholderInAListOfTheDefaultsStaysOnItsOwnEntry() throws IOException {
        System.setProperty(PROPERTY, "10.0.0.3");
        writeDefaults("allowedAddresses:\n  - 10.0.0.1\n  - \"${sysprop:" + PROPERTY + "}\"\n");
        writeSession("allowedAddresses:\n  - 10.0.0.2\n");
        FileFixSessionsSettingsStore store = startedStore();
        FixSessionSettings loaded = session(store);

        store.update(loaded.toBuilder().testingMode(true).build());

        assertThat(directory.resolve("session.yaml")).content().doesNotContain("10.0.0.3");
        assertThat(addresses(session(startedStore()))).isEqualTo(addresses(loaded));
    }
}
