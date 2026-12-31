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
package org.lolaf.staffix.alerting.alertmanager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.AlertLabel;
import org.lolaf.staffix.settings.constraints.SettingsChecker;
import org.lolaf.staffix.tests.TestPorts;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.lolaf.staffix.alerting.alertmanager.TestAlertmanagerAlerts.event;
import static org.lolaf.staffix.api.alerting.AlertEvent.Type.CLEARED;
import static org.lolaf.staffix.api.alerting.AlertEvent.Type.RAISED;

class TestAlertmanagerAlertsPublisher {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final List<JsonNode> posts = new CopyOnWriteArrayList<>();
    private volatile int status = 200;
    private final HttpServer alertmanager = stubAlertmanager();
    private AlertmanagerAlertsPublisher publisher;

    private HttpServer stubAlertmanager() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.createContext("/prefix/api/v2/alerts", this::record);
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private void record(HttpExchange exchange) throws IOException {
        posts.add(MAPPER.readTree(exchange.getRequestBody()));
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private URI alertmanagerUrl() {
        return URI.create("http://localhost:" + alertmanager.getAddress().getPort() + "/prefix/");
    }

    private void start(AlertmanagerAlertsPublisherSettings settings) {
        publisher = new AlertmanagerAlertsPublisher(settings, ObjectRegistry.empty());
        publisher.start();
    }

    @AfterEach
    void stop() {
        if (publisher != null) {
            publisher.stop(Deadline.unlimited());
        }
        alertmanager.stop(0);
    }

    @Test
    void refusesNoUrlAndAResendIntervalThatIsNotPositive() {
        assertThat(SettingsChecker.violations(AlertmanagerAlertsPublisherSettings.builder().resendInterval(Duration.ZERO).build()))
                .containsExactlyInAnyOrder("alertmanagerUrls must hold at least one element, got []", "resendInterval must be positive, got PT0S");
    }

    @Test
    void refusesAUrlThatIsNotHttp() {
        assertThat(SettingsChecker.violations(AlertmanagerAlertsPublisherSettings.builder()
                .alertmanagerUrl(alertmanagerUrl())
                .alertmanagerUrl(URI.create("alertmanager:9093"))
                .alertmanagerUrl(URI.create("http:/alertmanager"))
                .build()))
                .containsExactly("alertmanagerUrls[1] must be an http or https URL, got alertmanager:9093",
                        "alertmanagerUrls[2] must be an http or https URL, got http:/alertmanager");
    }

    @Test
    void postsARaiseAtOnceThenResendsItUntilCleared() {
        start(AlertmanagerAlertsPublisherSettings.builder()
                .alertmanagerUrl(alertmanagerUrl())
                .resendInterval(Duration.ofMillis(200))
                .build());

        publisher.publish(event(RAISED, Alert.major("down"), Instant.now()));
        await().atMost(Duration.ofSeconds(5)).until(() -> posts.size() >= 3);
        assertThat(posts).allSatisfy(post -> assertThat(post).singleElement()
                .satisfies(alert -> assertThat(alert.get("labels").get(AlertLabel.SEVERITY.getLabelName()).asText()).isEqualTo("major")));

        Instant clearedAt = Instant.now();
        publisher.publish(event(CLEARED, Alert.major("down"), clearedAt));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(posts.get(posts.size() - 1)).singleElement()
                .satisfies(alert -> assertThat(alert.get("endsAt").asText()).isEqualTo(clearedAt.toString())));
    }

    @Test
    void keepsPostingToTheReachableAlertmanagerWhenAnotherIsDown() throws IOException {
        int closedPort = TestPorts.findFree();
        start(AlertmanagerAlertsPublisherSettings.builder()
                .alertmanagerUrl(URI.create("http://localhost:" + closedPort))
                .alertmanagerUrl(alertmanagerUrl())
                .resendInterval(Duration.ofMillis(200))
                .build());

        publisher.publish(event(RAISED, Alert.major("down"), Instant.now()));

        await().atMost(Duration.ofSeconds(5)).until(() -> posts.size() >= 2);
    }

    @Test
    void retriesAtTheNextResendAfterAnAlertmanagerError() {
        status = 500;
        start(AlertmanagerAlertsPublisherSettings.builder()
                .alertmanagerUrl(alertmanagerUrl())
                .resendInterval(Duration.ofMillis(200))
                .build());

        publisher.publish(event(RAISED, Alert.major("down"), Instant.now()));
        await().atMost(Duration.ofSeconds(5)).until(() -> posts.size() >= 2);
        status = 200;
        int failedPosts = posts.size();

        await().atMost(Duration.ofSeconds(5)).until(() -> posts.size() > failedPosts);
        assertThat(posts.get(posts.size() - 1)).hasSize(1);
    }

    @Test
    void theTestPostsNoAlertToEveryAlertmanager() throws IOException {
        AlertmanagerAlertsPublisher tested = notStarted(alertmanagerUrl(), alertmanagerUrl());

        assertThat(tested.test(Deadline.of(Duration.ofSeconds(30)))).contains("Every Alertmanager accepts alerts, none was sent");

        assertThat(posts).hasSize(2).allSatisfy(post -> assertThat(post.isArray()).isTrue()).allSatisfy(post -> assertThat(post).isEmpty());
    }

    @Test
    void theTestNamesEveryAlertmanagerThatFails() throws IOException {
        AlertmanagerAlertsPublisher tested = notStarted(URI.create("http://localhost:" + TestPorts.findFree()), alertmanagerUrl(),
                URI.create("http://localhost:" + alertmanager.getAddress().getPort() + "/wrong"));

        assertThatThrownBy(() -> tested.test(Deadline.of(Duration.ofSeconds(30)))).isInstanceOf(IOException.class)
                .hasMessageContainingAll("alertmanagerUrls[0]: ", "alertmanagerUrls[2]: ", "HTTP 404")
                .hasMessageNotContaining("alertmanagerUrls[1]");
    }

    @Test
    void alertmanagersThatHangLeaveTheirShareOfTheTimeToTheOthers() throws IOException {
        try (ServerSocket neverAnswering = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            URI hanging = URI.create("http://localhost:" + neverAnswering.getLocalPort());
            AlertmanagerAlertsPublisher tested = notStarted(hanging, hanging, alertmanagerUrl());
            Deadline deadline = Deadline.of(Duration.ofSeconds(2));

            assertThatThrownBy(() -> tested.test(deadline)).isInstanceOf(IOException.class)
                    .hasMessageContainingAll("alertmanagerUrls[0]: ", "alertmanagerUrls[1]: ")
                    .hasMessageNotContaining("alertmanagerUrls[2]");
            assertThat(deadline.isExpired()).isFalse();
        }
    }

    private static AlertmanagerAlertsPublisher notStarted(URI... urls) {
        return new AlertmanagerAlertsPublisher(AlertmanagerAlertsPublisherSettings.builder().alertmanagerUrls(List.of(urls)).build(),
                ObjectRegistry.empty());
    }
}
