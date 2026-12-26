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
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ComponentProbeScope;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.FixInitiatorTarget;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.admin.AdminApi.ResetFixSessionMode;
import org.lolaf.staffix.api.admin.FixAcceptorSessions;
import org.lolaf.staffix.api.admin.FixInitiatorTargets;
import org.lolaf.staffix.api.admin.FixSessionComponents;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.ProbeDefinition;
import org.lolaf.staffix.api.alerting.ProbeId;
import org.lolaf.staffix.api.alerting.ProbeScope;
import org.lolaf.staffix.api.alerting.ProbeState;
import org.lolaf.staffix.api.alerting.ProbesListener;
import org.lolaf.staffix.api.alerting.ScopedProbeState;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.components.EngineComponent;
import org.lolaf.staffix.api.monitoring.FixMeterDescriptor;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionId.FixSessionIdBuilder;
import org.lolaf.staffix.api.session.FixSessionProbeScope;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.ha.HaAdmin;
import org.lolaf.staffix.api.ha.HaSessionStatus;
import org.lolaf.staffix.api.ha.HaStatus;
import org.lolaf.staffix.api.ha.LeaderElection;
import org.lolaf.staffix.api.ha.SwitchoverOutcome;
import org.lolaf.staffix.api.stores.StoredMessageFilter;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.tests.TestPorts;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AdminApiEndpointsTest {

    private static final String TOKEN = "alpha-token";
    private static final FixSessionId TRADING = id("trading");
    private static final FixSessionId TRADING_DRP = id("trading-drp");
    private static final FixSessionId DROP_COPY = id("drop-copy");

    private final HttpClient client;
    private final List<HttpAdminApi> exporters;
    private AdminApi adminApi;
    private int port;

    AdminApiEndpointsTest() {
        this.client = HttpClient.newHttpClient();
        this.exporters = new ArrayList<>();
    }

    private static FixSessionId id(String name) {
        return FixSessionId.of(FixRegularVersion.VERSION_44, FixSessionIdBuilder.builder()
                .group("alpha").name(name).senderCompID("US").targetCompID("ALPHA").build());
    }

    private static AdminApi adminApi(String instanceId) {
        AdminApi adminApi = mock(AdminApi.class);
        when(adminApi.getInstanceId()).thenReturn(instanceId);
        when(adminApi.getAcceptorsSessions()).thenReturn(List.of(FixAcceptorSessions.builder()
                .instanceId("alpha-acceptor").fixSessionId(DROP_COPY).build()));
        running(adminApi, TRADING);
        return adminApi;
    }

    private static void running(AdminApi adminApi, FixSessionId activeConfig) {
        FixSession trading = mock(FixSession.class);
        FixSessionSettings settings = mock(FixSessionSettings.class);
        when(settings.getFixSessionType()).thenReturn(FixSession.FixSessionType.INITIATOR);
        when(trading.getFixSessionId()).thenReturn(activeConfig);
        when(trading.getFixSessionSettings()).thenReturn(settings);
        FixApplication application = mock(FixApplication.class);
        when(application.getDictionaryId()).thenReturn(FixDictionaryId.of(FixRegularVersion.VERSION_44));
        doReturn(application).when(trading).getApplication();
        when(adminApi.getManagedFixSessions()).thenReturn(List.of(trading));
        when(adminApi.getManagedFixSessionsSettings()).thenReturn(List.of(FixSessionSettings.builder()
                .fixSessionId(activeConfig).fixSessionType(FixSession.FixSessionType.INITIATOR).build()));
        when(adminApi.getInitiatorsTargets()).thenReturn(List.of(FixInitiatorTargets.builder()
                .instanceId("alpha-initiator")
                .activeFixSessionId(activeConfig)
                .mainTarget(FixInitiatorTarget.builder().fixSessionId(TRADING).build())
                .backupTarget(FixInitiatorTarget.builder().fixSessionId(TRADING_DRP).build())
                .build()));
    }

    private HttpAdminApi export(AdminApi adminApi, int port, String token) {
        return export(adminApi, port, token, null);
    }

    private HttpAdminApi export(AdminApi adminApi, int port, String token, String readOnlyToken) {
        HttpAdminApi exporter = new HttpAdminApi(HttpAdminApiSettings.builder()
                .bindAddress("127.0.0.1").port(port).apiToken(token).readOnlyApiToken(readOnlyToken).build());
        exporters.add(exporter);
        exporter.export(adminApi);
        return exporter;
    }

    @BeforeEach
    void setUp() {
        adminApi = adminApi("alpha-engine");
        port = export(adminApi, 0, TOKEN).getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        exporters.forEach(exporter -> exporter.shutdown(Deadline.of(Duration.ofSeconds(1))));
    }

    private HttpResponse<String> call(String method, String path, String body, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        return call(method, path, body, TOKEN);
    }

    @Test
    void aRequestWithoutTheTokenIsRefused() throws Exception {
        assertThat(call("GET", "/engines/alpha-engine/v1/status", null, null).statusCode()).isEqualTo(401);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/logon", null, "wrong").statusCode()).isEqualTo(401);
        verify(adminApi, never()).logonSession(any());
    }

    @Test
    void statusListsTheSessions() throws Exception {
        HttpResponse<String> response = call("GET", "/engines/alpha-engine/v1/status", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(response.body()).contains("\"engineId\":\"alpha-engine\"", "\"name\":\"trading\"");
    }

    @Test
    void statusTellsWhetherASessionHasASettingsUpdatePending() throws Exception {
        FixSession trading = adminApi.getManagedFixSessions().get(0);
        assertThat(call("GET", "/engines/alpha-engine/v1/status", null).body()).contains("\"pendingSettingsUpdate\":false");

        when(trading.hasPendingSettingsUpdate()).thenReturn(true);

        assertThat(call("GET", "/engines/alpha-engine/v1/status", null).body()).contains("\"pendingSettingsUpdate\":true");
    }

    @Test
    void sessionsAreServedWithTheVersionStatusReportsAsTheirETag() throws Exception {
        HttpResponse<String> sessions = call("GET", "/engines/alpha-engine/v1/sessions", null);

        assertThat(sessions.statusCode()).isEqualTo(200);
        assertThat(sessions.body()).contains("\"name\":\"trading\"", "\"configs\":[{\"name\":\"trading\"");
        String etag = sessions.headers().firstValue("ETag").orElseThrow();
        assertThat(call("GET", "/engines/alpha-engine/v1/status", null).body()).contains("\"sessionsVersion\":" + etag);

        HttpResponse<String> unchanged = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/engines/alpha-engine/v1/sessions"))
                .header("Authorization", "Bearer " + TOKEN)
                .header("If-None-Match", etag)
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(unchanged.statusCode()).isEqualTo(304);
    }

    @Test
    void aSessionsProbesAreServedWithTheVersionStatusReportsAsTheirETag() throws Exception {
        when(adminApi.getProbeDefinitions(FixSessionProbeScope.of(TRADING))).thenReturn(List.of(ProbeDefinition.builder()
                .name("order-flow").description("Time since the last order")
                .evaluationInterval(Duration.ofSeconds(1)).reminderInterval(Duration.ofMinutes(1))
                .label("team", "fix_ops").runbookUrl(URI.create("https://wiki.example.com/order-flow"))
                .onlyWhileActive(false).build()));

        HttpResponse<String> probes = call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/probes", null);

        assertThat(probes.statusCode()).isEqualTo(200);
        assertThat(probes.body()).isEqualTo("[{\"name\":\"order-flow\",\"description\":\"Time since the last order\","
                + "\"evaluationInterval\":\"PT1S\",\"reminderInterval\":\"PT1M\",\"labels\":{\"team\":\"fix_ops\"},"
                + "\"runbookUrl\":\"https://wiki.example.com/order-flow\",\"onlyWhileActive\":false}]");
        String etag = probes.headers().firstValue("ETag").orElseThrow();
        assertThat(call("GET", "/engines/alpha-engine/v1/status", null).body()).contains("\"probesVersion\":" + etag);
        HttpResponse<String> unchanged = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/engines/alpha-engine/v1/sessions/alpha/trading/probes"))
                .header("Authorization", "Bearer " + TOKEN)
                .header("If-None-Match", etag)
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(unchanged.statusCode()).isEqualTo(304);
    }

    @Test
    void aProbeAddedChangesTheProbesVersion() throws Exception {
        String before = call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/probes", null).headers()
                .firstValue("ETag").orElseThrow();
        ProbeDefinition added = ProbeDefinition.builder().name("queue").description("d").evaluationInterval(Duration.ofSeconds(1)).build();
        when(adminApi.getProbeDefinitions(FixSessionProbeScope.of(TRADING))).thenReturn(List.of(added));
        ArgumentCaptor<ProbesListener> listener = ArgumentCaptor.forClass(ProbesListener.class);
        verify(adminApi).addProbesListener(listener.capture());

        listener.getValue().onProbeAdded(FixSessionProbeScope.of(TRADING), added);

        assertThat(call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/probes", null).headers()
                .firstValue("ETag")).isNotEqualTo(Optional.of(before));
    }

    @Test
    void aSuspendedProbeIsServedAsSuspended() throws Exception {
        when(adminApi.getProbeStates(FixSessionProbeScope.of(TRADING))).thenReturn(List.of(ProbeState.builder().probeName("orders")
                .lastEvaluation(Instant.parse("2026-10-10T10:00:05Z")).suspended(true).build()));

        assertThat(call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/probes/states", null).body())
                .isEqualTo("[{\"probe\":\"orders\",\"lastEvaluation\":\"2026-10-10T10:00:05Z\",\"suspended\":true}]");
    }

    @Test
    void aProbeSuspendedBeforeItsFirstEvaluationHasNoLastEvaluation() throws Exception {
        when(adminApi.getProbeStates(FixSessionProbeScope.of(TRADING))).thenReturn(List.of(ProbeState.builder().probeName("orders").suspended(true).build()));

        assertThat(call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/probes/states", null).body())
                .isEqualTo("[{\"probe\":\"orders\",\"suspended\":true}]");
    }

    @Test
    void probeStatesAndAlertsNameTheSessionAfterItsMainConfig() throws Exception {
        running(adminApi, TRADING_DRP);
        ProbeState alerting = ProbeState.builder().probeName("session-down").alert(Alert.critical("down"))
                .since(Instant.parse("2026-10-10T10:00:00Z")).lastEvaluation(Instant.parse("2026-10-10T10:00:05Z")).build();
        when(adminApi.getProbeStates(FixSessionProbeScope.of(TRADING_DRP))).thenReturn(List.of(alerting));
        when(adminApi.getActiveAlerts()).thenReturn(List.of(new ScopedProbeState(FixSessionProbeScope.of(TRADING_DRP), alerting,
                URI.create("https://wiki.example.com/session-down"))));

        assertThat(call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/probes/states", null).body())
                .isEqualTo("[{\"probe\":\"session-down\",\"level\":\"CRITICAL\",\"message\":\"down\","
                        + "\"since\":\"2026-10-10T10:00:00Z\",\"lastEvaluation\":\"2026-10-10T10:00:05Z\",\"suspended\":false}]");
        assertThat(call("GET", "/engines/alpha-engine/v1/alerts", null).body())
                .startsWith("{\"engineId\":\"alpha-engine\",\"alertsVersion\":")
                .endsWith("\"alerts\":[{\"group\":\"alpha\",\"name\":\"trading\",\"selectedConfig\":\"trading-drp\","
                        + "\"probe\":\"session-down\",\"level\":\"CRITICAL\",\"message\":\"down\",\"since\":\"2026-10-10T10:00:00Z\","
                        + "\"runbookUrl\":\"https://wiki.example.com/session-down\"}]}");
        assertThat(call("GET", "/engines/alpha-engine/v1/status", null).body()).contains("\"alertLevel\":\"CRITICAL\"");
    }

    @Test
    void anEngineComponentsProbesStatesAndAlertsAreServedUnderItsName() throws Exception {
        ProbeScope ha = ComponentProbeScope.of("ha");
        ProbeState alerting = ProbeState.builder().probeName("followers").alert(Alert.major("no follower"))
                .since(Instant.parse("2026-10-10T10:00:00Z")).lastEvaluation(Instant.parse("2026-10-10T10:00:05Z")).build();
        when(adminApi.getComponentProbeScopes()).thenReturn(List.of(ha));
        when(adminApi.getProbeDefinitions(ha)).thenReturn(List.of(ProbeDefinition.builder().name("followers")
                .description("A follower in sync").evaluationInterval(Duration.ofSeconds(1)).build()));
        when(adminApi.getProbeStates(ha)).thenReturn(List.of(alerting));
        when(adminApi.getActiveAlerts()).thenReturn(List.of(new ScopedProbeState(ha, alerting)));

        HttpResponse<String> probes = call("GET", "/engines/alpha-engine/v1/engine/ha/probes", null);

        assertThat(probes.statusCode()).isEqualTo(200);
        assertThat(probes.body()).contains("\"name\":\"followers\"");
        assertThat(call("GET", "/engines/alpha-engine/v1/status", null).body()).contains("\"components\":[{\"component\":\"ha\","
                + "\"probesVersion\":" + probes.headers().firstValue("ETag").orElseThrow() + ",\"alertLevel\":\"MAJOR\"}]");
        assertThat(call("GET", "/engines/alpha-engine/v1/engine/ha/probes/states", null).body())
                .startsWith("[{\"probe\":\"followers\",\"level\":\"MAJOR\"");
        assertThat(call("GET", "/engines/alpha-engine/v1/alerts", null).body())
                .endsWith("\"alerts\":[{\"component\":\"ha\",\"probe\":\"followers\",\"level\":\"MAJOR\","
                        + "\"message\":\"no follower\",\"since\":\"2026-10-10T10:00:00Z\"}]}");
        assertThat(call("GET", "/engines/alpha-engine/v1/engine/other/probes", null).statusCode()).isEqualTo(404);
        assertThat(call("GET", "/engines/alpha-engine/v1/engine/other/probes/states", null).statusCode()).isEqualTo(404);
    }

    @Test
    void clearingAComponentsAlertAnswers204WhenAccepted409WhenRefusedAnd404ForAnUnknownProbeOrComponent() throws Exception {
        ProbeScope ha = ComponentProbeScope.of("ha");
        when(adminApi.getComponentProbeScopes()).thenReturn(List.of(ha));
        when(adminApi.getProbeDefinitions(ha)).thenReturn(List.of(
                ProbeDefinition.builder().name("unprotected").description("d").evaluationInterval(Duration.ofSeconds(1)).build(),
                ProbeDefinition.builder().name("followers").description("d").evaluationInterval(Duration.ofSeconds(1)).build()));
        when(adminApi.clearAlert(ProbeId.of(ha, "unprotected"))).thenReturn(true);

        assertThat(call("POST", "/engines/alpha-engine/v1/engine/ha/probes/unprotected/clear", null).statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/engine/ha/probes/followers/clear", null).statusCode()).isEqualTo(409);
        assertThat(call("POST", "/engines/alpha-engine/v1/engine/ha/probes/unknown/clear", null).statusCode()).isEqualTo(404);
        assertThat(call("POST", "/engines/alpha-engine/v1/engine/other/probes/followers/clear", null).statusCode()).isEqualTo(404);
        verify(adminApi, never()).clearAlert(ProbeId.of(ha, "unknown"));
    }

    @Test
    void anAlertTransitionMovesTheAlertsVersion() throws Exception {
        ArgumentCaptor<ProbesListener> listener = ArgumentCaptor.forClass(ProbesListener.class);
        verify(adminApi).addProbesListener(listener.capture());
        long before = alertsVersion();

        listener.getValue().onAlertTransition(FixSessionProbeScope.of(TRADING), ProbeState.builder().probeName("queue").lastEvaluation(Instant.EPOCH).build());

        assertThat(alertsVersion()).isEqualTo(before + 1);
    }

    @Test
    void theProbesListenerIsRemovedWhenTheExporterShutsDown() {
        ArgumentCaptor<ProbesListener> listener = ArgumentCaptor.forClass(ProbesListener.class);
        verify(adminApi).addProbesListener(listener.capture());

        exporters.get(0).shutdown(Deadline.of(Duration.ofSeconds(1)));

        verify(adminApi).removeProbesListener(listener.getValue());
    }

    private long alertsVersion() throws Exception {
        String status = call("GET", "/engines/alpha-engine/v1/status", null).body();
        Matcher version = Pattern.compile("\"alertsVersion\":(\\d+)").matcher(status);
        assertThat(version.find()).isTrue();
        return Long.parseLong(version.group(1));
    }

    @Test
    void sessionOperationsReachTheAdminApi() throws Exception {
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/logon", null).statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/logout", null).statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/reset", "{\"mode\":\"RESET_SEQUENCE\"}").statusCode()).isEqualTo(204);
        assertThat(call("PUT", "/engines/alpha-engine/v1/sessions/alpha/trading/seqnums", "{\"outgoing\":42}").statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/messages",
                "{\"messages\":[\"35=B|148=hello|\",\"35=B|148=again|\"],\"separator\":\"|\",\"possDup\":true}").statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/activate", "{\"config\":\"trading-drp\"}").statusCode()).isEqualTo(204);

        verify(adminApi).logonSession(TRADING);
        verify(adminApi).logoutSession(TRADING);
        verify(adminApi).resetSession(TRADING, ResetFixSessionMode.RESET_SEQUENCE);
        verify(adminApi).setOutgoingSeqNum(TRADING, 42);
        verify(adminApi, never()).setIncomingSeqNum(any(), anyLong());
        verify(adminApi).sendFixMessages(TRADING, List.of("35=B|148=hello|", "35=B|148=again|"), '|', true);
        verify(adminApi).switchInitiatorSession(TRADING_DRP);
    }

    @Test
    void clearingAnAlertAnswers204WhenAccepted409WhenRefusedAnd404ForAnUnknownProbe() throws Exception {
        when(adminApi.getProbeDefinitions(FixSessionProbeScope.of(TRADING))).thenReturn(List.of(
                ProbeDefinition.builder().name("rejects").description("d").evaluationInterval(Duration.ofSeconds(1)).build(),
                ProbeDefinition.builder().name("queue").description("d").evaluationInterval(Duration.ofSeconds(1)).build()));
        when(adminApi.clearAlert(ProbeId.of(FixSessionProbeScope.of(TRADING), "rejects"))).thenReturn(true);

        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/probes/rejects/clear", null).statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/probes/queue/clear", null).statusCode()).isEqualTo(409);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/probes/unknown/clear", null).statusCode()).isEqualTo(404);
        verify(adminApi, never()).clearAlert(ProbeId.of(FixSessionProbeScope.of(TRADING), "unknown"));
    }

    @Test
    void aSessionRunningABackupIsStillAddressedByItsName() throws Exception {
        running(adminApi, TRADING_DRP);

        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/logon", null).statusCode()).isEqualTo(204);
        assertThat(call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/settings", null).statusCode()).isEqualTo(200);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading-drp/logon", null).statusCode())
                .as("a backup's name is not a session's").isEqualTo(404);
        verify(adminApi).logonSession(TRADING_DRP);
    }

    @Test
    void aSwitchWhileAnOperationRunsAsksForARetry() throws Exception {
        doAnswer(invocation -> {
            running(adminApi, TRADING_DRP);
            throw new IllegalArgumentException("Unknown session ID: " + TRADING);
        }).when(adminApi).logonSession(TRADING);

        HttpResponse<String> response = call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/logon", null);

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).contains("retry");
    }

    @Test
    void onlyAnInitiatorSessionsOwnConfigsCanBeActivated() throws Exception {
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/activate", "{\"config\":\"trading-uat\"}").statusCode())
                .isEqualTo(404);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/drop-copy/activate", "{\"config\":\"drop-copy\"}").statusCode())
                .isEqualTo(409);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/activate", "{}").statusCode()).isEqualTo(400);
        verify(adminApi, never()).switchInitiatorSession(any());
    }

    @Test
    void theResetModeIsNoLongerAcceptedUnderItsFirstMisspeltName() throws Exception {
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/reset", "{\"mode\":\"LOGOUT_LOGON_RESET_NUM_FLAG\"}").statusCode())
                .isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/reset", "{\"mode\":\"LOGOUT_LOGON_REST_NUM_FLAG\"}").statusCode())
                .isEqualTo(400);
    }

    @Test
    void theEngineTellsItsVersionAndTheApiVersionsItServes() throws Exception {
        HttpResponse<String> engine = call("GET", "/engines/alpha-engine/", null);

        assertThat(engine.statusCode()).isEqualTo(200);
        assertThat(engine.body()).contains("\"engineId\":\"alpha-engine\"", "\"staffixVersion\":\"0.0.0-test\"", "\"apiVersions\":[\"v1\"]");
        HttpResponse<String> unknownVersion = call("GET", "/engines/alpha-engine/v2/status", null);
        assertThat(unknownVersion.statusCode()).isEqualTo(404);
        assertThat(unknownVersion.body()).contains("this engine serves v1");
    }

    @Test
    void theReadOnlyTokenReadsButChangesNothing() throws Exception {
        port = export(adminApi("beta-engine"), 0, "beta-token", "beta-reader").getAddress().getPort();

        assertThat(call("GET", "/engines/beta-engine/v1/status", null, "beta-reader").statusCode()).isEqualTo(200);
        HttpResponse<String> refused = call("POST", "/engines/beta-engine/v1/sessions/alpha/trading/logon", null, "beta-reader");
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(call("POST", "/engines/beta-engine/v1/sessions/alpha/trading/logon", null, "beta-token").statusCode()).isEqualTo(204);
    }

    @Test
    void anUnexpectedFailureDoesNotExposeItsCause() throws Exception {
        doThrow(new NullPointerException("internal detail")).when(adminApi).logonSession(TRADING);

        HttpResponse<String> response = call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/logon", null);

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).doesNotContain("internal detail", "NullPointerException");
    }

    @Test
    void settingsStoresAreObjects() throws Exception {
        when(adminApi.getFixSessionsSettingsStoresInstanceIds()).thenReturn(List.of("main-store"));
        when(adminApi.isFixSessionsSettingsStorePersistent("main-store")).thenReturn(true);

        assertThat(call("GET", "/engines/alpha-engine/v1/session-settings-stores", null).body())
                .isEqualTo("[{\"instanceId\":\"main-store\",\"persistent\":true}]");
    }

    @Test
    void componentTypesAreThoseOfTheJarsTheEngineHas() throws Exception {
        String body = call("GET", "/engines/alpha-engine/v1/schemas/components", null).body();

        assertThat(body).contains("{\"type\":\"MemoryMessageStoreSettings\",\"kind\":\"messages-store\",\"summary\":\"Keeps outgoing messages",
                "{\"type\":\"TestingFixMessagesStoreSettings\",\"kind\":\"messages-store\",\"described\":false}");
    }

    @Test
    void aComponentTypeHasASchemaNamingTheObjectsItsSettingsCanUse() throws Exception {
        when(adminApi.getObjectRefs(StoredMessageFilter.class, MemoryMessageStoreSettings.class))
                .thenReturn(List.of(ObjectRef.of("no-heartbeats", StoredMessageFilter.class).describedAs("Leaves heartbeats out")));

        HttpResponse<String> response = call("GET", "/engines/alpha-engine/v1/schemas/components/MemoryMessageStoreSettings", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/schema+json");
        assertThat(response.body()).contains("\"x-staffix-objects\":[{\"name\":\"no-heartbeats\",\"description\":\"Leaves heartbeats out\"}]", "\"guide\":{\"summary\"");
    }

    @Test
    void aTypeTheEngineOnlyTakesWhenBuiltHasASchemaButIsNotListed() throws Exception {
        HttpResponse<String> response = call("GET", "/engines/alpha-engine/v1/schemas/components/HttpAdminApiSettings", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"readOnlyApiToken\":{");
        assertThat(call("GET", "/engines/alpha-engine/v1/schemas/components", null).body()).doesNotContain("HttpAdminApiSettings");
    }

    @Test
    void anUnknownComponentTypeIsNotFound() throws Exception {
        HttpResponse<String> response = call("GET", "/engines/alpha-engine/v1/schemas/components/Unknown", null);

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("MemoryMessageStoreSettings");
    }

    @Test
    void aComponentTypeWithoutMetadataHasNoSchema() throws Exception {
        assertThat(call("GET", "/engines/alpha-engine/v1/schemas/components/TestingFixMessagesStoreSettings", null).statusCode())
                .isEqualTo(404);
    }

    @Test
    void pluginsSharingAnInstanceIdAreToldApartByTheirType() throws Exception {
        EngineComponent first = plugin(new FirstPluginSettings());
        EngineComponent second = plugin(new SecondPluginSettings());
        when(adminApi.getChangeableComponents()).thenReturn(List.of(first, second));
        String plugin = "/engines/alpha-engine/v1/components/session-plugin/default";

        assertThat(call("DELETE", plugin, null).statusCode()).isEqualTo(400);
        assertThat(call("DELETE", plugin + "?type=OtherSettings", null).statusCode()).isEqualTo(404);
        assertThat(call("DELETE", plugin + "?type=SecondPluginSettings", null).statusCode()).isEqualTo(204);

        verify(adminApi).removeComponent(second);
    }

    private static EngineComponent plugin(InstanceProvider<?> settings) {
        EngineComponent component = mock(EngineComponent.class);
        doReturn(settings).when(component).getSettings();
        return component;
    }

    @Test
    void sessionComponentsNamePluginTypesAsTheSettingsKeyThem() throws Exception {
        when(adminApi.getFixSessionComponents()).thenReturn(FixSessionComponents.builder()
                .applicationFactory(FixSessionComponents.ApplicationFactory.builder()
                        .instanceId("default").applicationId("drop-copy").applicationId("orders").build())
                .messagesStore("default")
                .messagesLogger("clients-otlp")
                .messagesPipeline("async")
                .alertsPublisher("pager")
                .sessionsPlugin(FixSessionComponents.SessionsPlugin.builder()
                        .instanceId("metrics").pluginType(FixSessionsMonitoringManager.class).build())
                .build());

        assertThat(call("GET", "/engines/alpha-engine/v1/session-components", null).body()).isEqualTo(
                "{\"applicationFactories\":[{\"instanceId\":\"default\",\"applicationIds\":[\"drop-copy\",\"orders\"]}],"
                        + "\"messagesStores\":[\"default\"],\"messagesLoggers\":[\"clients-otlp\"],\"messagesPipelines\":[\"async\"],\"alertsPublishers\":[\"pager\"],"
                        + "\"sessionsPlugins\":[{\"instanceId\":\"metrics\",\"pluginTypes\":[\"org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager\"]}]}");
    }

    @Test
    void metersAreDescribedPerSessionAndForEveryRunningSession() throws Exception {
        FixMeterDescriptor pricing = FixMeterDescriptor.builder()
                .name("orders.pricing").type(FixMeterDescriptor.Type.TIMER).description("Pricing an order")
                .tagKey("venue").percentiles(true).custom(true).build();
        when(adminApi.getFixSessionMeters(TRADING)).thenReturn(List.of(pricing));
        FixSession session = mock(FixSession.class);
        FixSessionsMonitoringContext monitoring = mock(FixSessionsMonitoringContext.class);
        when(monitoring.getMeterDescriptors()).thenReturn(List.of(pricing));
        when(session.getFixSessionId()).thenReturn(TRADING);
        when(session.getPluginContext(FixSessionsMonitoringContext.class)).thenReturn(Optional.of(monitoring));
        when(adminApi.getManagedFixSessions()).thenReturn(List.of(session));
        String meter = "{\"name\":\"orders.pricing\",\"type\":\"TIMER\",\"description\":\"Pricing an order\","
                + "\"tagKeys\":[\"venue\"],\"percentiles\":true,\"custom\":true}";

        assertThat(call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/meters", null).body()).isEqualTo("[" + meter + "]");
        assertThat(call("GET", "/engines/alpha-engine/v1/sessions/meters", null).body())
                .isEqualTo("[{\"group\":\"alpha\",\"name\":\"trading\",\"meters\":[" + meter + "]}]");
        assertThat(call("GET", "/engines/alpha-engine/v1/meters", null).statusCode()).isEqualTo(404);
    }

    @Test
    void theEnginesOwnMetersAreListed() throws Exception {
        when(adminApi.getEngineMeters()).thenReturn(List.of(FixMeterDescriptor.builder().name("ha.role")
                .type(FixMeterDescriptor.Type.GAUGE).description("The role").build()));

        assertThat(call("GET", "/engines/alpha-engine/v1/engine/meters", null).body())
                .isEqualTo("[{\"name\":\"ha.role\",\"type\":\"GAUGE\",\"description\":\"The role\",\"tagKeys\":[],"
                        + "\"percentiles\":false,\"custom\":false}]");
    }

    @Test
    void settingsAreJson() throws Exception {
        HttpResponse<String> response = call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/settings", null);

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading-drp/settings", null).statusCode()).isEqualTo(404);
    }

    @Test
    void aDictionaryIsServedWithItsHashAsETag() throws Exception {
        HttpResponse<String> dictionary = call("GET", "/engines/alpha-engine/v1/dictionaries/alpha-FIX.4.4", null);

        assertThat(dictionary.statusCode()).isEqualTo(200);
        assertThat(dictionary.headers().firstValue("Content-Type")).hasValue("application/xml");
        assertThat(dictionary.body()).startsWith("<fix major=\"4\"");
        String etag = dictionary.headers().firstValue("ETag").orElseThrow();
        assertThat(etag).isEqualTo("\"" + Dictionaries.hash("alpha-FIX.4.4").orElseThrow() + "\"");

        HttpResponse<String> unchanged = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/engines/alpha-engine/v1/dictionaries/alpha-FIX.4.4"))
                .header("Authorization", "Bearer " + TOKEN)
                .header("If-None-Match", etag)
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(unchanged.statusCode()).isEqualTo(304);
        assertThat(call("GET", "/engines/alpha-engine/v1/dictionaries/beta-FIX.4.4", null).statusCode()).isEqualTo(404);
    }

    @Test
    void aProblemAfterADocumentHoldsOnlyItself() throws Exception {
        assertThat(call("GET", "/engines/alpha-engine/v1/status", null).statusCode()).isEqualTo(200);

        HttpResponse<String> problem = call("GET", "/engines/alpha-engine/v1/ha", null);

        assertThat(problem.statusCode()).isEqualTo(404);
        assertThat(problem.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(problem.body()).isEqualTo("{\"status\":404,\"detail\":\"This engine has no high availability\"}");
    }

    @Test
    void errorsAreProblemDetails() throws Exception {
        doThrow(new IllegalStateException("trading is not logged in"))
                .when(adminApi).sendFixMessages(any(), anyList(), anyChar(), anyBoolean());

        HttpResponse<String> refused = call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/messages",
                "{\"messages\":[\"35=B|\"],\"separator\":\"|\"}");
        assertThat(refused.statusCode()).isEqualTo(409);
        assertThat(refused.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(refused.body()).isEqualTo("{\"status\":409,\"detail\":\"trading is not logged in\"}");
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/messages", "{\"messages\":[],\"separator\":\"|\"}").body())
                .isEqualTo("{\"status\":400,\"detail\":\"No message to send\"}");
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/messages", "{\"messages\":[\"35=B|\"]}").statusCode())
                .isEqualTo(400);

        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/beta/trading/logon", null).statusCode()).isEqualTo(404);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading-drp/logon", null).statusCode()).isEqualTo(404);
        assertThat(call("GET", "/engines/alpha-engine/v1/sessions/alpha/trading/logon", null).statusCode()).isEqualTo(405);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/reset", "{\"mode\":\"NOPE\"}").statusCode()).isEqualTo(400);
        assertThat(call("POST", "/engines/alpha-engine/v1/sessions/alpha/trading/reset", "{}").statusCode()).isEqualTo(400);
        assertThat(call("GET", "/engines/gamma-engine/v1/status", null).statusCode()).isEqualTo(404);
    }

    @Test
    void enginesOfOneJvmShareAPortEachWithItsOwnToken() throws Exception {
        int sharedPort = TestPorts.findFree();
        AdminApi alpha = adminApi("alpha-engine");
        AdminApi beta = adminApi("beta-engine");
        export(alpha, sharedPort, "alpha-token");
        HttpAdminApi betaExporter = export(beta, sharedPort, "beta-token");
        port = sharedPort;

        assertThat(call("POST", "/engines/beta-engine/v1/sessions/alpha/trading/logon", null, "beta-token").statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/beta-engine/v1/sessions/alpha/trading/logon", null, "alpha-token").statusCode()).isEqualTo(401);
        verify(beta).logonSession(TRADING);
        verify(alpha, never()).logonSession(any());

        betaExporter.shutdown(Deadline.of(Duration.ofSeconds(1)));
        assertThat(call("GET", "/engines/beta-engine/v1/status", null, "beta-token").statusCode()).isEqualTo(404);
        assertThat(call("GET", "/engines/alpha-engine/v1/status", null, "alpha-token").statusCode()).isEqualTo(200);
    }

    @Test
    void anEngineWithoutHighAvailabilityAnswersNotFound() throws Exception {
        HttpResponse<String> response = call("GET", "/engines/alpha-engine/v1/ha", null);

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.body()).contains("This engine has no high availability");
        assertThat(call("GET", "/engines/alpha-engine/v1/ha/sessions", null).statusCode()).isEqualTo(404);
    }

    @Test
    void theHighAvailabilityAndItsSessionsAreRead() throws Exception {
        HaAdmin ha = mock(HaAdmin.class);
        when(ha.getStatus()).thenReturn(HaStatus.builder().nodeId("1").pairName("gateway").role(LeaderElection.Role.LEADER).epoch(7)
                .leaderId("1").leadershipValid(true).leaderElectionType("PrimosLeaderElection")
                .roleSince(Instant.parse("2026-10-10T10:00:00Z")).switchoverMaxDuration(Duration.ofMinutes(1)).monitoringInstanceId("metrics")
                .peer("2")
                .syncFollower("2")
                .followerConnection(HaStatus.FollowerConnection.builder().nodeId("2").lane(1).address("/10.0.0.2:40000").connected(true).inSync(true)
                        .syncFollower(true).unsentBytes(0).appliedOffset(4096).lagNanos(3_250_000).catchUpNanos(1_200_000_000).cipher("AES/CTR/NoPadding 256 HmacSHA256").build())
                .droppedFollower(HaStatus.DroppedFollower.builder().nodeId("3").lane(1)
                        .droppedAt(Instant.parse("2026-10-10T10:05:00Z"))
                        .heldOffUntil(Instant.parse("2026-10-10T10:05:02Z")).build())
                .sessionSettingsDifference(HaStatus.SessionSettingsDifference.builder().store("files")
                        .fixSessionType(FixSession.FixSessionType.ACCEPTOR).fixSessionId("s")
                        .kind(HaStatus.SessionSettingsDifference.Kind.DIFFERENT).build())
                .build());
        when(ha.getSessionStatuses()).thenReturn(List.of(HaSessionStatus.builder().fixSessionId(TRADING)
                .fixSessionType(FixSession.FixSessionType.INITIATOR).replicationMode(ReplicationMode.ASYNC)
                .replicationAckTimeout(Duration.ZERO).unencryptedMessageType("S").inSync(true).nextIncomingSeqNum(-1)
                .nextOutgoingSeqNum(-1).build()));
        when(adminApi.getHa()).thenReturn(Optional.of(ha));

        assertThat(call("GET", "/engines/alpha-engine/v1/ha", null).body())
                .isEqualTo("{\"nodeId\":\"1\",\"pairName\":\"gateway\",\"role\":\"LEADER\",\"epoch\":7,\"leaderId\":\"1\",\"leadershipValid\":true,"
                        + "\"leaderElectionType\":\"PrimosLeaderElection\",\"roleSince\":\"2026-10-10T10:00:00Z\","
                        + "\"transferLeadershipSupported\":false,\"electableSupported\":false,\"electable\":false,\"switchoverMaxDuration\":\"PT1M\",\"monitoringInstanceId\":\"metrics\",\"peers\":[\"2\"],\"syncFollowers\":[\"2\"],"
                        + "\"followerConnections\":[{\"nodeId\":\"2\",\"lane\":1,\"address\":\"/10.0.0.2:40000\",\"connected\":true,\"inSync\":true,"
                        + "\"syncFollower\":true,\"snapshotInProgress\":false,\"unsentBytes\":0,\"appliedOffset\":4096,\"lagNanos\":3250000,\"catchUpNanos\":1200000000,\"cipher\":\"AES/CTR/NoPadding 256 HmacSHA256\"}],"
                        + "\"droppedFollowers\":[{\"nodeId\":\"3\",\"lane\":1,\"droppedAt\":\"2026-10-10T10:05:00Z\","
                        + "\"heldOffUntil\":\"2026-10-10T10:05:02Z\"}],"
                        + "\"sessionSettingsDifferences\":[{\"store\":\"files\",\"fixSessionType\":\"ACCEPTOR\",\"fixSessionId\":\"s\",\"kind\":\"DIFFERENT\"}],"
                        + "\"lanePositions\":[]}");
        assertThat(call("GET", "/engines/alpha-engine/v1/ha/sessions", null).body())
                .isEqualTo("[{\"group\":\"alpha\",\"name\":\"trading\",\"fixSessionType\":\"INITIATOR\",\"replicationMode\":\"ASYNC\","
                        + "\"replicationAckTimeout\":\"PT0S\",\"replicationQuorum\":0,\"unencryptedMessageTypes\":[\"S\"],\"inSync\":true,\"lastSendUnacknowledged\":false,"
                        + "\"unacknowledgedSends\":0,\"nextIncomingSeqNum\":-1,\"nextOutgoingSeqNum\":-1,\"handedOver\":false,\"pendingWrites\":0,\"lostWrites\":0}]");
    }

    @Test
    void theHighAvailabilityActionsReachItsAdmin() throws Exception {
        HaAdmin ha = mock(HaAdmin.class);
        when(ha.getSessionStatuses()).thenReturn(List.of(HaSessionStatus.builder().fixSessionId(TRADING)
                .fixSessionType(FixSession.FixSessionType.INITIATOR).replicationMode(ReplicationMode.ASYNC)
                .replicationAckTimeout(Duration.ZERO).build()));
        when(adminApi.getHa()).thenReturn(Optional.of(ha));

        assertThat(call("POST", "/engines/alpha-engine/v1/ha/electable", "{\"electable\":false}").statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/ha/resync", null).statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/ha/sessions/alpha/trading/resync", null).statusCode()).isEqualTo(204);
        assertThat(call("POST", "/engines/alpha-engine/v1/ha/sessions/alpha/drop-copy/resync", null).statusCode()).isEqualTo(404);

        when(ha.switchover()).thenReturn(SwitchoverOutcome.NOT_TRANSFERRED);
        HttpResponse<String> switchover = call("POST", "/engines/alpha-engine/v1/ha/switchover", null);
        assertThat(switchover.statusCode()).isEqualTo(200);
        assertThat(switchover.body()).isEqualTo("{\"outcome\":\"NOT_TRANSFERRED\"}");
        when(ha.switchover("node 2")).thenReturn(SwitchoverOutcome.TRANSFERRED);
        assertThat(call("POST", "/engines/alpha-engine/v1/ha/switchover?to=node%202", null).body())
                .isEqualTo("{\"outcome\":\"TRANSFERRED\"}");
        when(ha.switchover("3")).thenThrow(new IllegalArgumentException("not a sync follower"));
        assertThat(call("POST", "/engines/alpha-engine/v1/ha/switchover?to=3", null).statusCode()).isEqualTo(400);

        verify(ha).setElectable(false);
        verify(ha).resync();
        verify(ha).resync(TRADING, FixSession.FixSessionType.INITIATOR);
    }

    @Test
    void aSessionListedButNotYetReplicatedCannotBeResynced() throws Exception {
        HaAdmin ha = mock(HaAdmin.class);
        when(ha.getSessionStatuses()).thenReturn(List.of(HaSessionStatus.builder().fixSessionId(TRADING)
                .fixSessionType(FixSession.FixSessionType.INITIATOR).replicationMode(ReplicationMode.ASYNC)
                .replicationAckTimeout(Duration.ZERO).build()));
        doThrow(new IllegalArgumentException("FIX session INITIATOR " + TRADING + " is not replicated"))
                .when(ha).resync(TRADING, FixSession.FixSessionType.INITIATOR);
        when(adminApi.getHa()).thenReturn(Optional.of(ha));

        HttpResponse<String> response = call("POST", "/engines/alpha-engine/v1/ha/sessions/alpha/trading/resync", null);

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).contains("is not replicated until it is next built");
    }

    @Test
    void aHighAvailabilityActionTheNodeCannotTakeIsAConflict() throws Exception {
        HaAdmin ha = mock(HaAdmin.class);
        doThrow(new IllegalStateException("Only the leader re-syncs its followers")).when(ha).resync();
        when(adminApi.getHa()).thenReturn(Optional.of(ha));

        HttpResponse<String> response = call("POST", "/engines/alpha-engine/v1/ha/resync", null);

        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(response.body()).contains("Only the leader re-syncs its followers");
    }

    @Test
    void aSecondEngineWithTheSameInstanceIdIsNotServed() throws Exception {
        int sharedPort = TestPorts.findFree();
        export(adminApi("alpha-engine"), sharedPort, "first");
        HttpAdminApi duplicate = export(adminApi("alpha-engine"), sharedPort, "second");
        port = sharedPort;

        assertThat(duplicate.getAddress()).isNull();
        assertThat(call("GET", "/engines/alpha-engine/v1/status", null, "first").statusCode()).isEqualTo(200);
    }

    @Test
    void aGeneratedTokenIsUnguessable() {
        HttpAdminApi generated = export(adminApi("beta-engine"), 0, null);

        assertThat(generated.getApiToken()).hasSize(43).isNotEqualTo(export(adminApi("gamma-engine"), 0, null).getApiToken());
    }

    private static class FirstPluginSettings implements FixSessionsPluginSettings<FixSessionsPlugin<?>> {
        @Override
        public String getInstanceId() {
            return DEFAULT_INSTANCE_ID;
        }
    }

    private static class SecondPluginSettings extends FirstPluginSettings {
    }
}
