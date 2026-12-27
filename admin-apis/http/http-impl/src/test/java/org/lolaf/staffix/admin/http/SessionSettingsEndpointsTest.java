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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixInitiatorTarget;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.admin.FixAcceptorSessions;
import org.lolaf.staffix.api.admin.FixInitiatorTargets;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionId.FixSessionIdBuilder;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.components.document.ComponentDocuments;
import org.mockito.ArgumentCaptor;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionSettingsEndpointsTest {

    private static final String TOKEN = "alpha-token";
    private static final String ENGINE = "/engines/alpha-engine/v1/";
    private static final FixSessionId TRADING = id("trading");
    private static final FixSessionId TRADING_DRP = id("trading-drp");
    private static final FixSessionId DROP_COPY = id("drop-copy");
    private static final FixApplicationSessionSettingDescriptor PASSWORD =
            FixApplicationSessionSettingDescriptor.secret("endpoints.logon", "The Logon password");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AdminApi adminApi = mock(AdminApi.class);
    private HttpAdminApi exporter;
    private TestingAdminClient client;

    private static FixSessionId id(String name) {
        return FixSessionId.of(FixRegularVersion.VERSION_44, FixSessionIdBuilder.builder()
                .group("alpha").name(name).senderCompID("US").targetCompID("ALPHA").build());
    }

    private static FixSessionSettings settings(FixSessionId fixSessionId, FixSessionType type) {
        return FixSessionSettings.builder()
                .fixSessionId(fixSessionId)
                .fixSessionType(type)
                .fixApplicationSessionSetting(PASSWORD, "hunter2")
                .fixApplicationSessionSetting(FixApplicationSessionSettingDescriptor.of("account"), "ACC-1")
                .build();
    }

    private void running(FixSessionId initiatorConfig) {
        when(adminApi.getInitiatorsTargets()).thenReturn(List.of(FixInitiatorTargets.builder()
                .instanceId("alpha-initiator")
                .activeFixSessionId(initiatorConfig)
                .mainTarget(FixInitiatorTarget.builder().fixSessionId(TRADING).build())
                .backupTarget(FixInitiatorTarget.builder().fixSessionId(TRADING_DRP).build())
                .build()));
        FixSessionSettings initiatorSettings = settings(TRADING, FixSessionType.INITIATOR).toBuilder()
                .fixSessionId(initiatorConfig).build();
        when(adminApi.getManagedFixSessionsSettings())
                .thenReturn(List.of(initiatorSettings, settings(DROP_COPY, FixSessionType.ACCEPTOR)));
    }

    @BeforeEach
    void export() {
        when(adminApi.getInstanceId()).thenReturn("alpha-engine");
        when(adminApi.getAcceptorsSessions()).thenReturn(List.of(FixAcceptorSessions.builder()
                .instanceId("alpha-acceptor").fixSessionId(DROP_COPY).build()));
        when(adminApi.getFixSessionsSettingsStoresInstanceIds()).thenReturn(List.of("main-store"));
        running(TRADING);
        exporter = new HttpAdminApi(HttpAdminApiSettings.builder().bindAddress("127.0.0.1").port(0).apiToken(TOKEN).build());
        exporter.export(adminApi);
        client = new TestingAdminClient(exporter, ENGINE, TOKEN);
    }

    @AfterEach
    void shutdown() {
        exporter.shutdown(Deadline.of(Duration.ofSeconds(1)));
    }

    private JsonNode settingsOf(String session) throws Exception {
        HttpResponse<String> response = client.call("GET", "sessions/alpha/" + session + "/settings", null);
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    @Test
    void theSchemaDescribesResolvedValues() throws Exception {
        HttpResponse<String> response = client.call("GET", "schemas/session-settings", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/schema+json");
        JsonNode timeout = JSON.readTree(response.body()).path("properties").path("logInOrOutResponseTimeout");
        assertThat(timeout.has("anyOf")).as("no placeholder alternative").isFalse();
        assertThat(timeout.path("description").asText()).isNotEmpty();
    }

    @Test
    void settingsAreTheSessionsDocumentWithSecretsMasked() throws Exception {
        JsonNode settings = settingsOf("drop-copy");

        assertThat(settings.path("schemaVersion").intValue()).isEqualTo(1);
        assertThat(settings.at("/fixSessionId/name").asText()).isEqualTo("drop-copy");
        assertThat(settings.path("logInOrOutResponseTimeout").asText()).isEqualTo("PT10S");
        assertThat(settings.at("/fixApplicationSessionSettings/endpoints.logon").asText()).isEqualTo(ComponentDocuments.MASK);
        assertThat(settings.at("/fixApplicationSessionSettings/account").asText()).isEqualTo("ACC-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"venue.apiKey", "venue.api-key", "Authorization", "venue.password"})
    void aSettingNobodyDeclaredSecretIsMaskedWhenItsNameLooksIt(String id) throws Exception {
        FixSessionSettings settings = settings(DROP_COPY, FixSessionType.ACCEPTOR).toBuilder()
                .fixApplicationSessionSetting(FixApplicationSessionSettingDescriptor.of(id), "hunter2")
                .build();

        assertThat(JSON.readTree(SessionSettingsDocuments.write(settings)).path("fixApplicationSessionSettings").path(id).asText())
                .isEqualTo(ComponentDocuments.MASK);
    }

    @Test
    void aSessionRunningABackupShowsItsMainSettings() throws Exception {
        running(TRADING_DRP);

        assertThat(settingsOf("trading").at("/fixSessionId/name").asText()).isEqualTo("trading");
    }

    @Test
    void anUpdateKeepsTheSecretsSentBackMasked() throws Exception {
        ObjectNode settings = (ObjectNode) settingsOf("drop-copy");
        settings.put("desiredSessionState", "LOGGED_OUT");

        assertThat(client.call("PUT", "sessions/alpha/drop-copy/settings?restart=true", settings.toString()).statusCode()).isEqualTo(204);

        ArgumentCaptor<FixSessionSettings> updated = ArgumentCaptor.forClass(FixSessionSettings.class);
        verify(adminApi).updateFixSessionSettings(eq(DROP_COPY), updated.capture(), eq(true));
        assertThat(updated.getValue().getDesiredSessionState()).isEqualTo(FixSessionDesiredState.LOGGED_OUT);
        assertThat(updated.getValue().getFixApplicationSessionSettings()).containsEntry(PASSWORD, "hunter2");
    }

    @Test
    void anInvalidDocumentIsABadRequest() throws Exception {
        ObjectNode settings = (ObjectNode) settingsOf("drop-copy");

        assertThat(client.call("PUT", "sessions/alpha/drop-copy/settings?restart=true", settings.deepCopy().put("unknown", 1).toString()).statusCode())
                .isEqualTo(400);
        assertThat(client.call("PUT", "sessions/alpha/drop-copy/settings?restart=true", settings.deepCopy().put("schemaVersion", 2).toString()).statusCode())
                .isEqualTo(400);
        assertThat(client.call("PUT", "sessions/alpha/drop-copy/settings?restart=true", settings.deepCopy().without("schemaVersion").toString()).statusCode())
                .isEqualTo(400);
        settings.remove("fixSessionId");
        assertThat(client.call("PUT", "sessions/alpha/drop-copy/settings?restart=true", settings.toString()).statusCode()).isEqualTo(400);
        verify(adminApi, never()).updateFixSessionSettings(any(), any(), anyBoolean());
    }

    @Test
    void anUpdatePassesOnWhetherToRestartTheLiveSession() throws Exception {
        String settings = settingsOf("drop-copy").toString();

        assertThat(client.call("PUT", "sessions/alpha/drop-copy/settings?restart=false", settings).statusCode()).isEqualTo(204);

        verify(adminApi).updateFixSessionSettings(eq(DROP_COPY), any(), eq(false));
    }

    /**
     * The engine makes one change at a time, so one can wait for a component to start or a session to log out.
     */
    @ParameterizedTest
    @CsvSource({"PUT, sessions/alpha/drop-copy/settings?restart=false, 204",
            "DELETE, sessions/alpha/drop-copy/settings, 204",
            "POST, session-settings-stores/main-store/sessions, 201",
            "POST, session-settings-stores/main-store/reload?restart=false, 204",
            "POST, sessions/alpha/trading/activate, 204"})
    void theOtherRequestsAreAnsweredWhileAChangeToTheSessionsWaits(String method, String path, int expectedStatus) throws Exception {
        String body = path.endsWith("activate") ? "{\"config\":\"trading-drp\"}"
                : settingsOf("drop-copy").toString().replace("******", "s3cret");
        CountDownLatch changing = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        AdminApi waiting = doAnswer(invocation -> {
            changing.countDown();
            changed.await();
            return null;
        }).when(adminApi);
        if (method.equals("PUT")) {
            waiting.updateFixSessionSettings(any(), any(), anyBoolean());
        } else if (method.equals("DELETE")) {
            waiting.removeFixSessionSettings(any(), any());
        } else if (path.contains("reload")) {
            waiting.reloadFixSessionsSettingsStore(any(), anyBoolean());
        } else if (path.endsWith("activate")) {
            waiting.switchInitiatorSession(any());
        } else {
            waiting.addFixSessionSettings(any(), any());
        }

        CompletableFuture<HttpResponse<String>> change = client.callAsync(method, path, body);
        try {
            assertThat(changing.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(client.call("GET", "session-settings-stores", null).statusCode()).isEqualTo(200);
            assertThat(change).isNotDone();
        } finally {
            changed.countDown();
        }
        assertThat(change.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(expectedStatus);
    }

    @Test
    void aSessionIsRemovedFromItsStore() throws Exception {
        assertThat(client.call("DELETE", "sessions/alpha/drop-copy/settings", null).statusCode()).isEqualTo(204);

        verify(adminApi).removeFixSessionSettings(DROP_COPY, FixSessionType.ACCEPTOR);
    }

    @Test
    void aStoreReloadPassesOnWhetherToRestartLiveSessions() throws Exception {
        assertThat(client.call("POST", "session-settings-stores/main-store/reload?restart=false", null).statusCode()).isEqualTo(204);

        verify(adminApi).reloadFixSessionsSettingsStore("main-store", false);
    }

    @Test
    void whetherToRestartALiveSessionMustBeStated() throws Exception {
        String settings = settingsOf("drop-copy").toString();

        assertThat(client.call("PUT", "sessions/alpha/drop-copy/settings", settings).statusCode()).isEqualTo(400);
        assertThat(client.call("PUT", "sessions/alpha/drop-copy/settings?restart=yes", settings).statusCode()).isEqualTo(400);
        assertThat(client.call("POST", "session-settings-stores/main-store/reload?other=true", null).statusCode()).isEqualTo(400);

        verify(adminApi, never()).updateFixSessionSettings(any(), any(), anyBoolean());
        verify(adminApi, never()).reloadFixSessionsSettingsStore(any(), anyBoolean());
    }

    @Test
    void anAddedSessionIsCreatedAtItsName() throws Exception {
        ObjectNode settings = (ObjectNode) settingsOf("drop-copy");
        ((ObjectNode) settings.get("fixSessionId")).put("name", "drop-copy-2");
        ((ObjectNode) settings.get("fixApplicationSessionSettings")).put("endpoints.logon", "s3cret");

        HttpResponse<String> response = client.call("POST", "session-settings-stores/main-store/sessions", settings.toString());

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.headers().firstValue("Location")).hasValue("/engines/alpha-engine/v1/sessions/alpha/drop-copy-2");
        verify(adminApi).addFixSessionSettings(eq("main-store"), any());
    }

    @Test
    void theLocationOfASessionEncodesTheIdOfItsEngine() throws Exception {
        ObjectNode settings = (ObjectNode) settingsOf("drop-copy");
        ((ObjectNode) settings.get("fixApplicationSessionSettings")).put("endpoints.logon", "s3cret");
        when(adminApi.getInstanceId()).thenReturn("alpha engine/1");
        HttpAdminApi other = new HttpAdminApi(HttpAdminApiSettings.builder().bindAddress("127.0.0.1").port(0).apiToken(TOKEN).build());
        other.export(adminApi);
        try {
            TestingAdminClient otherClient = new TestingAdminClient(other, "", TOKEN);

            String location = otherClient.call("POST", "/engines/alpha%20engine%2F1/v1/session-settings-stores/main-store/sessions", settings.toString())
                    .headers().firstValue("Location").orElseThrow();

            assertThat(location).isEqualTo("/engines/alpha%20engine%2F1/v1/sessions/alpha/drop-copy");
            assertThat(otherClient.call("GET", location + "/settings", null).statusCode()).isEqualTo(200);
        } finally {
            other.shutdown(Deadline.of(Duration.ofSeconds(1)));
        }
    }

    @Test
    void aMaskedSecretCannotStartANewSession() throws Exception {
        ObjectNode settings = (ObjectNode) settingsOf("drop-copy");
        ((ObjectNode) settings.get("fixSessionId")).put("name", "drop-copy-2");

        assertThat(client.call("POST", "session-settings-stores/main-store/sessions", settings.toString()).statusCode()).isEqualTo(400);
    }

    @Test
    void addingToAnUnknownStoreOrATakenNameIsRefused() throws Exception {
        String settings = settingsOf("drop-copy").toString();
        doThrow(new IllegalStateException("The engine already has a session alpha.drop-copy"))
                .when(adminApi).addFixSessionSettings(eq("main-store"), any());

        assertThat(client.call("POST", "session-settings-stores/missing/sessions", settings).statusCode()).isEqualTo(404);
        assertThat(client.call("POST", "session-settings-stores/main-store/sessions", settings.replace("******", "x")).statusCode()).isEqualTo(409);
    }

    @Test
    void theApplicationSettingsASessionDeclaresSayWhichAreSecret() throws Exception {
        when(adminApi.getFixApplicationSessionSettingDescriptors(DROP_COPY)).thenReturn(List.of(PASSWORD));

        JsonNode declared = JSON.readTree(client.call("GET", "sessions/alpha/drop-copy/application-settings", null).body());

        assertThat(declared.get(0).path("id").asText()).isEqualTo("endpoints.logon");
        assertThat(declared.get(0).path("description").asText()).isEqualTo("The Logon password");
        assertThat(declared.get(0).path("secret").asBoolean()).isTrue();
    }
}
