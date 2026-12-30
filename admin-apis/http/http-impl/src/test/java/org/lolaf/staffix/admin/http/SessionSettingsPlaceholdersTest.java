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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.version.FixApiVersion;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.api.version.SemVer;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.components.document.ComponentDocuments;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.file.FileSessionsSettingsStoreSettings;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Placeholders in the settings sent to an engine whose sessions are in files.
 */
class SessionSettingsPlaceholdersTest {

    private static final String TOKEN = "token";
    private static final String STORE_ID = "files";
    private static final String HELD_PROPERTY = "staffix.test.admin.held";
    private static final String TYPED_PROPERTY = "staffix.test.admin.typed";
    private static final String HELD = "${sysprop:" + HELD_PROPERTY + "}";
    private static final String TYPED = "${sysprop:" + TYPED_PROPERTY + "}";
    private static final String PASSWORD = "venue.password";
    private static final String ACCOUNT = "account";
    private static final String TIMEOUT = "logInOrOutResponseTimeout";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    private Path directory;
    private FixEngine engine;
    private HttpAdminApi exporter;
    private TestingAdminClient client;

    @BeforeEach
    void startAnEngineWithASessionWhosePasswordIsAPlaceholder() throws IOException {
        System.setProperty(HELD_PROPERTY, "held-value");
        System.setProperty(TYPED_PROPERTY, "typed-value");
        Files.writeString(directory.resolve("alpha.yaml"), "schemaVersion: 1\n"
                + "fixSessionId:\n"
                + "  name: alpha\n"
                + "  senderCompID: SENDER\n"
                + "  targetCompID: ALPHA\n"
                + "  fixVersion: FIX.4.4\n"
                + "fixSessionType: ACCEPTOR\n"
                + "desiredSessionState: LOGGED_OUT\n"
                + TIMEOUT + ": PT30S\n"
                + "fixApplicationSessionSettings:\n"
                + "  " + PASSWORD + ": " + HELD + "\n"
                + "  " + ACCOUNT + ": ACC-1\n");
        FixApplication application = mock(FixApplication.class);
        when(application.getFixApiVersion()).thenReturn(FixApiVersion.of("test app", SemVer.of(1, 0, 0), "test vendor"));
        when(application.getDictionaryId()).thenReturn(FixDictionaryId.of(FixRegularVersion.VERSION_44));
        engine = FixEngineBuilder.builder()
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
        engine.start();
        engine.newAcceptor(FixAcceptorBuilder.builder()
                .instanceId("acceptor")
                .bindAddress(new InetSocketAddress("localhost", 0))
                .targetFixSessionsSettingsStoreInstancesIds(List.of(STORE_ID))
                .build()).start();
        exporter = new HttpAdminApi(HttpAdminApiSettings.builder().bindAddress("127.0.0.1").port(0).apiToken(TOKEN).build());
        exporter.export((AdminApi) engine);
        client = new TestingAdminClient(exporter, "/engines/engine/v1/", TOKEN);
    }

    @AfterEach
    void stopTheEngine() {
        exporter.shutdown(Deadline.of(Duration.ofSeconds(1)));
        engine.stop(Deadline.unlimited());
        System.clearProperty(HELD_PROPERTY);
        System.clearProperty(TYPED_PROPERTY);
    }

    private ObjectNode readAlpha() throws Exception {
        HttpResponse<String> response = client.call("GET", "sessions/default/alpha/settings", null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return (ObjectNode) JSON.readTree(response.body());
    }

    private HttpResponse<String> updateAlpha(ObjectNode settings) throws Exception {
        return client.call("PUT", "sessions/default/alpha/settings?restart=true", settings.toString());
    }

    private static void assertAccepted(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isBetween(200, 299);
    }

    private static ObjectNode withApplicationSetting(ObjectNode settings, String id, String value) {
        settings.withObject("/fixApplicationSessionSettings").put(id, value);
        return settings;
    }

    private static ObjectNode withFixSessionId(ObjectNode settings, String field, String value) {
        settings.withObject("/fixSessionId").put(field, value);
        return settings;
    }

    private FixSessionSettings running(String name) {
        return ((AdminApi) engine).getManagedFixSessionsSettings().stream()
                .filter(settings -> settings.getFixSessionId().getName().equals(name))
                .findFirst().orElseThrow();
    }

    private String applicationSettingOf(String name, String id) {
        return running(name).getFixApplicationSessionSettings().get(FixApplicationSessionSettingDescriptor.of(id));
    }

    private String savedSessions() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(file -> file.toString().endsWith(".yaml")).sorted()
                    .map(SessionSettingsPlaceholdersTest::contentOf)
                    .collect(Collectors.joining("\n"));
        }
    }

    private static String contentOf(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void placeholdersAreShownInsteadOfWhatTheyResolveTo() throws Exception {
        System.setProperty(TYPED_PROPERTY, "PT45S");
        assertAccepted(updateAlpha(readAlpha().put(TIMEOUT, TYPED)));

        ObjectNode alpha = readAlpha();

        assertThat(alpha.path(TIMEOUT).asText()).isEqualTo(TYPED);
        assertThat(alpha.at("/fixApplicationSessionSettings/" + PASSWORD).asText()).isEqualTo(HELD);
        assertThat(alpha.at("/fixApplicationSessionSettings/" + ACCOUNT).asText()).isEqualTo("ACC-1");
        assertThat(alpha.toString()).doesNotContain("held-value", "PT45S");
    }

    @Test
    void aSecretsPlaceholderStaysMaskedWhenItsTextMayTellTheSecret() throws Exception {
        for (String telling : List.of("${sysprop:" + TYPED_PROPERTY + ":hunter2}", "hunter2" + TYPED)) {
            assertAccepted(updateAlpha(withApplicationSetting(readAlpha(), PASSWORD, telling)));

            ObjectNode alpha = readAlpha();

            assertThat(alpha.toString()).doesNotContain("hunter2");
            assertThat(alpha.at("/fixApplicationSessionSettings/" + PASSWORD).asText()).isEqualTo(ComponentDocuments.MASK);
            assertAccepted(updateAlpha(withApplicationSetting(alpha, ACCOUNT, "ACC-2")));
            assertThat(savedSessions()).contains(telling);
        }
    }

    @Test
    void anUpdateElsewhereIsNotRefusedOnceTheSourceOfAPlaceholderChanged() throws Exception {
        assertAccepted(updateAlpha(withApplicationSetting(readAlpha(), ACCOUNT, TYPED)));
        System.setProperty(TYPED_PROPERTY, "changed-since");
        System.setProperty(HELD_PROPERTY, "changed-since");

        assertAccepted(updateAlpha(readAlpha().put(TIMEOUT, "PT45S")));

        assertThat(applicationSettingOf("alpha", ACCOUNT)).isEqualTo("typed-value");
        assertThat(applicationSettingOf("alpha", PASSWORD)).isEqualTo("held-value");
        assertThat(savedSessions()).contains(HELD, TYPED, "PT45S").doesNotContain("changed-since");
    }

    @Test
    void anUpdateElsewhereKeepsThePlaceholderOfASecret() throws Exception {
        assertAccepted(updateAlpha(withApplicationSetting(readAlpha(), ACCOUNT, "ACC-2")));

        assertThat(applicationSettingOf("alpha", PASSWORD)).isEqualTo("held-value");
        assertThat(savedSessions()).contains(HELD, "ACC-2").doesNotContain("held-value");
    }

    @Test
    void aComponentTheEngineDoesNotHaveIsNamedByItsPlaceholder() throws Exception {
        for (String setting : List.of("fixMessageStoreInstanceId", "fixApplicationInstanceId")) {
            HttpResponse<String> response = updateAlpha(readAlpha().put(setting, TYPED));

            assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
            assertThat(response.body()).contains("the value of " + TYPED).doesNotContain("typed-value");
        }
    }

    @Test
    void aCertificateThatCannotBeReadIsNamedWithoutWhatItsPlaceholdersResolveTo() throws Exception {
        for (String field : List.of("type", "filePath")) {
            ObjectNode alpha = readAlpha();
            alpha.putArray("allowedCertificates").addObject().put("type", "X.509").put("filePath", "missing.pem").put(field, TYPED);

            HttpResponse<String> response = updateAlpha(alpha);

            assertThat(response.statusCode()).as(response.body()).isEqualTo(400);
            assertThat(response.body()).contains("allowedCertificates[0]").doesNotContain("typed-value");
        }
    }

    @Test
    void aPlaceholderTypedOverAPlainValueIsResolvedAndSavedAsTyped() throws Exception {
        assertAccepted(updateAlpha(withApplicationSetting(readAlpha(), ACCOUNT, TYPED)));

        assertThat(applicationSettingOf("alpha", ACCOUNT)).isEqualTo("typed-value");
        assertThat(savedSessions()).contains(HELD, TYPED).doesNotContain("typed-value");
    }

    @Test
    void aPlaceholderIsAcceptedInASettingThatIsNotAText() throws Exception {
        System.setProperty(TYPED_PROPERTY, "PT45S");

        assertAccepted(updateAlpha(readAlpha().put(TIMEOUT, TYPED)));

        assertThat(running("alpha").getLogInOrOutResponseTimeout()).isEqualTo(Duration.ofSeconds(45));
        assertThat(savedSessions()).contains(TYPED).doesNotContain("PT45S");
    }

    @Test
    void aPlaceholderIsReplacedByAnother() throws Exception {
        assertAccepted(updateAlpha(withApplicationSetting(readAlpha(), PASSWORD, TYPED)));

        assertThat(applicationSettingOf("alpha", PASSWORD)).isEqualTo("typed-value");
        assertThat(savedSessions()).contains(TYPED).doesNotContain(HELD, "typed-value");
    }

    @Test
    void aPlainValueReplacesThePlaceholderOfASettingThatIsNoSecret() throws Exception {
        System.setProperty(TYPED_PROPERTY, "PT45S");
        assertAccepted(updateAlpha(withApplicationSetting(readAlpha().put(TIMEOUT, TYPED), ACCOUNT, TYPED)));

        assertAccepted(updateAlpha(withApplicationSetting(readAlpha().put(TIMEOUT, "PT12S"), ACCOUNT, "ACC-3")));

        assertThat(running("alpha").getLogInOrOutResponseTimeout()).isEqualTo(Duration.ofSeconds(12));
        assertThat(applicationSettingOf("alpha", ACCOUNT)).isEqualTo("ACC-3");
        assertThat(savedSessions()).contains(HELD, "PT12S", "ACC-3").doesNotContain(TYPED, "held-value");
    }

    @Test
    void aSettingLeftOutGoesBackToItsDefault() throws Exception {
        System.setProperty(TYPED_PROPERTY, "PT45S");
        assertAccepted(updateAlpha(readAlpha().put(TIMEOUT, TYPED)));
        ObjectNode alpha = readAlpha();
        alpha.remove(TIMEOUT);

        assertAccepted(updateAlpha(alpha));

        assertThat(running("alpha").getLogInOrOutResponseTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(savedSessions()).doesNotContain(TYPED);
    }

    @Test
    void aPlainValueReplacesAPlaceholderWhenTheIdChanges() throws Exception {
        assertAccepted(updateAlpha(withApplicationSetting(readAlpha(), ACCOUNT, TYPED)));

        assertAccepted(updateAlpha(withApplicationSetting(withFixSessionId(readAlpha(), "targetCompID", "ALPHA2"), ACCOUNT, "ACC-3")));

        assertThat(savedSessions()).contains("ALPHA2", HELD, "ACC-3").doesNotContain(TYPED, "held-value");
    }

    @Test
    void aPlainValueReplacesAPlaceholderInAList() throws Exception {
        System.setProperty(TYPED_PROPERTY, "10.0.0.1");
        ObjectNode alpha = readAlpha();
        alpha.putArray("allowedAddresses").add(TYPED).add("10.0.0.2");
        assertAccepted(updateAlpha(alpha));
        alpha.putArray("allowedAddresses").add("10.0.0.3").add("10.0.0.2");

        assertAccepted(updateAlpha(alpha));

        assertThat(running("alpha").getAllowedAddresses()).extracting(InetAddress::getHostAddress).containsExactly("10.0.0.3", "10.0.0.2");
        assertThat(savedSessions()).contains("10.0.0.3").doesNotContain(TYPED);
    }

    @Test
    void thePlaceholderOfASecretIsNotReplacedByAPlainValue() throws Exception {
        String before = savedSessions();

        assertThat(updateAlpha(withApplicationSetting(readAlpha(), PASSWORD, "plain")).statusCode()).isEqualTo(409);

        assertThat(applicationSettingOf("alpha", PASSWORD)).isEqualTo("held-value");
        assertThat(savedSessions()).isEqualTo(before);
    }

    @Test
    void theRefusalOfAPlainValueDoesNotTellTheSecretInAPlaceholder() throws Exception {
        assertAccepted(updateAlpha(withApplicationSetting(readAlpha(), PASSWORD, "${sysprop:" + TYPED_PROPERTY + ":hunter2}")));

        HttpResponse<String> response = updateAlpha(withApplicationSetting(readAlpha(), PASSWORD, "plain"));

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).contains(PASSWORD + " is configured as a placeholder").doesNotContain("hunter2");
    }

    @Test
    void aValueRefusedByTheEngineIsNamedByItsPlaceholder() throws Exception {
        System.setProperty(TYPED_PROPERTY, "PT-7S");

        HttpResponse<String> response = updateAlpha(readAlpha().put(TIMEOUT, TYPED));

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains(TIMEOUT + " must be positive, got the value of " + TYPED + ", not shown as it may be a secret").doesNotContain("PT-7S");
    }

    @Test
    void aValueThatLooksLikeAPlaceholderIsNotResolvedAgain() throws Exception {
        System.setProperty(TYPED_PROPERTY, "ab${cd");
        assertAccepted(updateAlpha(withApplicationSetting(readAlpha(), PASSWORD, TYPED)));

        assertAccepted(updateAlpha(withApplicationSetting(readAlpha(), ACCOUNT, "ACC-2")));

        assertThat(applicationSettingOf("alpha", PASSWORD)).isEqualTo("ab${cd");
        assertThat(savedSessions()).contains(TYPED, "ACC-2").doesNotContain("ab${cd");
    }

    @Test
    void aPlaceholderNothingResolvesIsABadRequestNamingIt() throws Exception {
        System.clearProperty(TYPED_PROPERTY);
        String before = savedSessions();

        HttpResponse<String> response = updateAlpha(withApplicationSetting(readAlpha(), ACCOUNT, TYPED));

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains(TYPED_PROPERTY);
        assertThat(applicationSettingOf("alpha", ACCOUNT)).isEqualTo("ACC-1");
        assertThat(savedSessions()).isEqualTo(before);
    }

    @Test
    void anAddedSessionResolvesItsPlaceholdersAndSavesThemAsTyped() throws Exception {
        ObjectNode beta = withFixSessionId(withFixSessionId(readAlpha(), "name", "beta"), "targetCompID", "BETA");

        assertAccepted(client.call("POST", "session-settings-stores/" + STORE_ID + "/sessions",
                withApplicationSetting(beta, PASSWORD, TYPED).toString()));

        assertThat(applicationSettingOf("beta", PASSWORD)).isEqualTo("typed-value");
        assertThat(savedSessions()).contains(TYPED).doesNotContain("typed-value");
    }

    @Test
    void aChangeOfIdKeepsThePlaceholders() throws Exception {
        assertAccepted(updateAlpha(withFixSessionId(readAlpha(), "targetCompID", "ALPHA2")));

        assertThat(applicationSettingOf("alpha", PASSWORD)).isEqualTo("held-value");
        assertThat(savedSessions()).contains("ALPHA2", HELD).doesNotContain("held-value");
    }

    @Test
    void aChangeOfIdDoesNotReplaceThePlaceholderOfASecretByAPlainValue() throws Exception {
        String before = savedSessions();
        FixSessionId id = running("alpha").getFixSessionId();

        HttpResponse<String> response = updateAlpha(withApplicationSetting(
                withFixSessionId(readAlpha(), "targetCompID", "ALPHA2"), PASSWORD, "plain"));

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(running("alpha").getFixSessionId()).isEqualTo(id);
        assertThat(savedSessions()).isEqualTo(before);
    }
}
