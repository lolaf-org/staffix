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
import com.github.valfirst.slf4jtest.LoggingEvent;
import com.github.valfirst.slf4jtest.TestLogger;
import com.github.valfirst.slf4jtest.TestLoggerFactory;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AnnouncerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final List<JsonNode> announcements = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private HttpServer console;
    private volatile int consoleStatus = 204;
    private volatile String consoleAnswer = "";
    private HttpAdminApi exporter;

    @BeforeEach
    void startConsole() throws Exception {
        TestLoggerFactory.clearAll();
        startConsole(HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0));
    }

    private void startConsole(HttpServer server) {
        console = server;
        console.createContext(Announcer.ANNOUNCE_PATH, exchange -> {
            announcements.add(MAPPER.readTree(exchange.getRequestBody()));
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] answer = consoleAnswer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(consoleStatus, answer.length == 0 ? -1 : answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        console.start();
    }

    @AfterEach
    void stop() {
        if (exporter != null) {
            exporter.shutdown(Deadline.of(Duration.ofSeconds(1)));
        }
        console.stop(0);
    }

    private void export(String instanceId) {
        export(instanceId, null);
    }

    private void export(String instanceId, ScheduledExecutorService scheduler) {
        export(announcement().scheduler(scheduler), instanceId);
    }

    private HttpAdminApiSettings.AnnouncementSettings.AnnouncementSettingsBuilder announcement() {
        return HttpAdminApiSettings.AnnouncementSettings.builder()
                .url("http://127.0.0.1:" + console.getAddress().getPort() + "/")
                .username("engine")
                .password("secret")
                .interval(Duration.ofMillis(50));
    }

    private void export(HttpAdminApiSettings.AnnouncementSettings.AnnouncementSettingsBuilder announcement, String instanceId) {
        export(announcement.build(), instanceId);
    }

    private void export(HttpAdminApiSettings.AnnouncementSettings announcement, String instanceId) {
        AdminApi adminApi = mock(AdminApi.class);
        when(adminApi.getInstanceId()).thenReturn(instanceId);
        exporter = new HttpAdminApi(HttpAdminApiSettings.builder()
                .bindAddress("127.0.0.1")
                .port(0)
                .apiToken("alpha-token")
                .readOnlyApiToken("read-only-token")
                .announcement(announcement)
                .build());
        exporter.export(adminApi);
    }

    @Test
    void announcesWhereAndHowToReachTheEngineOnEveryInterval() throws Exception {
        export("alpha engine");

        await().atMost(Duration.ofSeconds(5)).until(() -> announcements.size() >= 2);
        JsonNode announcement = announcements.get(0);
        String baseUrl = "http://127.0.0.1:" + exporter.getAddress().getPort() + "/engines/alpha%20engine";
        assertThat(announcement.get("engineId").asText()).isEqualTo("alpha engine");
        assertThat(announcement.get("baseUrl").asText()).isEqualTo(baseUrl);
        assertThat(announcement.get("token").asText()).isEqualTo("alpha-token");
        assertThat(authorizations.get(0)).isEqualTo("Basic "
                + Base64.getEncoder().encodeToString("engine:secret".getBytes(StandardCharsets.UTF_8)));

        HttpResponse<Void> status = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(baseUrl + "/v1/status"))
                .header("Authorization", "Bearer " + announcement.get("token").asText())
                .build(), HttpResponse.BodyHandlers.discarding());
        assertThat(status.statusCode()).isEqualTo(200);
    }

    @Test
    void stopsAnnouncingOnShutdown() {
        export("alpha-engine");
        await().atMost(Duration.ofSeconds(5)).until(() -> !announcements.isEmpty());

        exporter.shutdown(Deadline.of(Duration.ofSeconds(1)));

        awaitNoMoreAnnouncements();
    }

    /**
     * An announcement already sent when the engine stops may still reach the console, so the count must settle
     * rather than equal the one taken at shutdown.
     */
    private void awaitNoMoreAnnouncements() {
        AtomicInteger lastCount = new AtomicInteger(-1);
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                .until(() -> lastCount.getAndSet(announcements.size()) == announcements.size());
    }

    @Test
    void aGivenSchedulerRunsTheAnnouncementsAndOutlivesTheEngine() {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            export("alpha-engine", scheduler);
            await().atMost(Duration.ofSeconds(5)).until(() -> !announcements.isEmpty());

            exporter.shutdown(Deadline.of(Duration.ofSeconds(1)));

            assertThat(scheduler.isShutdown()).isFalse();
            awaitNoMoreAnnouncements();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void aRefusingConsoleLeavesTheApiServedAndIsRetried() {
        consoleStatus = 401;
        export("alpha-engine");

        await().atMost(Duration.ofSeconds(5)).until(() -> announcements.size() >= 3);
        assertThat(exporter.getAddress()).isNotNull();
    }

    private void theConsoleFindsTheEngineTooOld() {
        consoleAnswer = "{\"type\": \"urn:staffix-admin:engine-too-old\", \"title\": \"Unprocessable Content\", \"status\": 422, "
                + "\"detail\": \"Engine 'alpha-engine' runs staffix 0.9.3, this console needs 1.2.0 or later\", "
                + "\"minimumStaffixVersion\": \"1.2.0\"}";
        consoleStatus = 422;
    }

    private void theConsoleAcceptsTheEngine() {
        consoleAnswer = "";
        consoleStatus = 204;
    }

    private static List<String> tooOldWarnings() {
        return TestLoggerFactory.getTestLogger(Announcer.class).getAllLoggingEvents().stream()
                .map(LoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("needs 1.2.0 or later"))
                .collect(Collectors.toList());
    }

    private int askToAnnounceAgain(String token) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + exporter.getAddress().getPort() + "/engines/alpha-engine/v1/announce");
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri)
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test
    void anEngineTooOldForItsConsoleStopsAnnouncingItself() {
        theConsoleFindsTheEngineTooOld();
        export("alpha-engine");

        await().atMost(Duration.ofSeconds(5)).until(() -> !tooOldWarnings().isEmpty());
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() -> announcements.size() == 1);

        assertThat(tooOldWarnings()).singleElement().asString().contains("/engines/alpha-engine/v1/announce");
        assertThat(exporter.getAddress()).isNotNull();
    }

    @Test
    void anUnprocessableAnswerOfAnotherKindIsRetried() {
        consoleAnswer = "<html>422 Unprocessable Content</html>";
        consoleStatus = 422;
        export("alpha-engine");

        await().atMost(Duration.ofSeconds(5)).until(() -> announcements.size() >= 3);
    }

    @Test
    void anEngineToldItWasTooOldAnnouncesItselfAgainWhenAsked() throws Exception {
        theConsoleFindsTheEngineTooOld();
        export("alpha-engine");
        await().atMost(Duration.ofSeconds(5)).until(() -> tooOldWarnings().size() == 1);

        assertThat(askToAnnounceAgain("alpha-token")).isEqualTo(202);
        await().atMost(Duration.ofSeconds(5)).until(() -> tooOldWarnings().size() == 2);
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() -> announcements.size() == 2);

        theConsoleAcceptsTheEngine();
        assertThat(askToAnnounceAgain("alpha-token")).isEqualTo(202);
        await().atMost(Duration.ofSeconds(5)).until(() -> announcements.size() >= 5);
    }

    @Test
    void announcingAgainNeedsTheFullToken() throws Exception {
        theConsoleFindsTheEngineTooOld();
        export("alpha-engine");
        await().atMost(Duration.ofSeconds(5)).until(() -> tooOldWarnings().size() == 1);

        assertThat(askToAnnounceAgain("wrong-token")).isEqualTo(401);
        assertThat(askToAnnounceAgain("read-only-token")).isEqualTo(403);

        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() -> announcements.size() == 1);
    }

    @Test
    void anEngineWithoutAConsoleCannotAnnounceItself() throws Exception {
        export((HttpAdminApiSettings.AnnouncementSettings) null, "alpha-engine");

        assertThat(askToAnnounceAgain("alpha-token")).isEqualTo(409);
    }

    @Test
    void anEngineWhoseAnnouncementsFailedToStartCannotAnnounceItself() throws Exception {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.shutdown();
        export("alpha-engine", scheduler);

        assertThat(askToAnnounceAgain("alpha-token")).isEqualTo(409);
    }

    @Test
    void announcesToAnHttpsConsoleItIsToldToTrust() throws Exception {
        console.stop(0);
        HttpsServer httpsConsole = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        httpsConsole.setHttpsConfigurator(new HttpsConfigurator(TestTls.server()));
        startConsole(httpsConsole);
        String announceUrl = "https://127.0.0.1:" + console.getAddress().getPort();

        export(announcement().url(announceUrl).sslContext(TestTls.trusting()), "alpha-engine");

        await().atMost(Duration.ofSeconds(5)).until(() -> !announcements.isEmpty());
    }

    @Test
    void anHttpsConsoleNotTrustedIsNotAnnouncedTo() throws Exception {
        console.stop(0);
        HttpsServer httpsConsole = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        httpsConsole.setHttpsConfigurator(new HttpsConfigurator(TestTls.server()));
        startConsole(httpsConsole);
        String announceUrl = "https://127.0.0.1:" + console.getAddress().getPort();

        export(announcement().url(announceUrl), "alpha-engine");

        TestLogger announcerLog = TestLoggerFactory.getTestLogger(Announcer.class);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(announcerLog.getAllLoggingEvents())
                .extracting(LoggingEvent::getFormattedMessage)
                .anySatisfy(message -> assertThat(message)
                        .startsWith("Failed to announce instance alpha-engine to " + announceUrl)
                        .contains("SSLHandshakeException", "unable to find valid certification path")));
        assertThat(announcements).isEmpty();
    }

    @Test
    void urlsThatAreNotHttpAreRefused() {
        HttpAdminApiSettings.AnnouncementSettings.AnnouncementSettingsBuilder announcement = HttpAdminApiSettings.AnnouncementSettings.builder();

        assertThat(SettingsChecker.violations(HttpAdminApiSettings.builder()
                .announcement(announcement.url("console:8080").advertisedUrl("engine:8686").build()).build()))
                .satisfiesExactly(url -> assertThat(url).startsWith("announcement.url must be an http or https URL"),
                        advertisedUrl -> assertThat(advertisedUrl).startsWith("announcement.advertisedUrl must be an http or https URL"));
        assertThat(SettingsChecker.violations(HttpAdminApiSettings.builder()
                .announcement(announcement.url("http://console:8080").advertisedUrl("https://engine:8686").build()).build())).isEmpty();
    }
}
