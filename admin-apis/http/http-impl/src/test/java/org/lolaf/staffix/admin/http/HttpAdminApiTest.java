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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.admin.AdminApiExporterSettings;
import org.lolaf.staffix.api.ha.HaAdmin;
import org.lolaf.staffix.api.ha.SwitchoverOutcome;
import org.mockito.stubbing.Answer;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HttpAdminApiTest {

    private final HttpClient client = HttpClient.newHttpClient();
    private final HttpAdminApi exporter = new HttpAdminApi(HttpAdminApiSettings.builder().bindAddress("127.0.0.1").port(0).build());

    private static AdminApi adminApi() {
        AdminApi adminApi = mock(AdminApi.class);
        when(adminApi.getInstanceId()).thenReturn("alpha-engine");
        return adminApi;
    }

    private int get(InetSocketAddress address) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + address.getPort() + "/"))
                .timeout(Duration.ofSeconds(5))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @AfterEach
    void tearDown() {
        exporter.shutdown(Deadline.of(Duration.ofSeconds(1)));
    }

    @Test
    void servesOnExportAndStopsOnShutdown() throws Exception {
        exporter.export(adminApi());
        InetSocketAddress address = exporter.getAddress();

        assertThat(address.getPort()).isPositive();
        assertThat(get(address)).isEqualTo(404);

        exporter.shutdown(Deadline.of(Duration.ofSeconds(1)));

        assertThat(exporter.getAddress()).isNull();
        assertThatThrownBy(() -> get(address)).isInstanceOf(ConnectException.class);
    }

    @Test
    void servesHttpsWithAnSslContext() throws Exception {
        HttpAdminApi https = new HttpAdminApi(HttpAdminApiSettings.builder()
                .bindAddress("127.0.0.1")
                .port(0)
                .sslContext(TestTls.server())
                .build());
        https.export(adminApi());
        try {
            HttpClient trustingClient = HttpClient.newBuilder().sslContext(TestTls.trusting()).build();
            URI openApi = URI.create("https://127.0.0.1:" + https.getAddress().getPort() + HttpAdminServer.OPENAPI_PATH);

            HttpResponse<Void> response = trustingClient.send(HttpRequest.newBuilder(openApi).build(),
                    HttpResponse.BodyHandlers.discarding());

            assertThat(response.statusCode()).isEqualTo(200);
        } finally {
            https.shutdown(Deadline.of(Duration.ofSeconds(1)));
        }
    }

    /**
     * The JDK's limit on a request's time is lowered to 2 s by the module's POM. Asked again as a request waiting behind
     * the unfinished one can reach the limit too.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRequestNeverFinishedDoesNotHoldTheOthersForGood(boolean tls) throws Exception {
        HttpAdminApi stalled = new HttpAdminApi(HttpAdminApiSettings.builder()
                .bindAddress("127.0.0.1").port(0).sslContext(tls ? TestTls.server() : null).build());
        stalled.export(adminApi());
        int port = stalled.getAddress().getPort();
        HttpClient trustingClient = HttpClient.newBuilder().sslContext(TestTls.trusting()).build();
        try (Socket neverFinishing = new Socket(InetAddress.getLoopbackAddress(), port)) {
            neverFinishing.getOutputStream().write(tls ? new byte[]{0x16, 0x03, 0x01} : "GET".getBytes(StandardCharsets.US_ASCII));

            HttpRequest request = HttpRequest.newBuilder(
                            URI.create((tls ? "https" : "http") + "://127.0.0.1:" + port + HttpAdminServer.OPENAPI_PATH))
                    .timeout(Duration.ofSeconds(5)).build();

            await().atMost(Duration.ofSeconds(20)).ignoreExceptions().untilAsserted(() ->
                    assertThat(trustingClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200));
        } finally {
            stalled.shutdown(Deadline.of(Duration.ofSeconds(1)));
        }
    }

    @ParameterizedTest
    @CsvSource({"ha/switchover, '', 200", "ha/electable, '{\"electable\":false}', 204"})
    void theOtherRequestsAreAnsweredDuringASwitchover(String action, String body, int expectedStatus) throws Exception {
        AdminApi adminApi = adminApi();
        HaAdmin ha = mock(HaAdmin.class);
        CountDownLatch switching = new CountDownLatch(1);
        CountDownLatch switched = new CountDownLatch(1);
        Answer<SwitchoverOutcome> longSwitchover = invocation -> {
            switching.countDown();
            switched.await();
            return SwitchoverOutcome.TRANSFERRED;
        };
        when(adminApi.getHa()).thenReturn(Optional.of(ha));
        when(ha.switchover()).then(longSwitchover);
        doAnswer(longSwitchover).when(ha).setElectable(false);
        exporter.export(adminApi);

        CompletableFuture<HttpResponse<Void>> switchover = client.sendAsync(engineRequest(action)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding());
        try {
            assertThat(switching.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(client.send(engineRequest("ha/sessions").build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
            assertThat(switchover).isNotDone();
        } finally {
            switched.countDown();
        }
        assertThat(switchover.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(expectedStatus);
    }

    private HttpRequest.Builder engineRequest(String resource) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + exporter.getAddress().getPort() + "/engines/alpha-engine/v1/" + resource))
                .header("Authorization", "Bearer " + exporter.getApiToken())
                .timeout(Duration.ofSeconds(5));
    }

    @Test
    void anOperationLongerThanTheRequestTimeLimitIsAnswered() throws Exception {
        AdminApi adminApi = adminApi();
        HaAdmin ha = mock(HaAdmin.class);
        when(adminApi.getHa()).thenReturn(Optional.of(ha));
        when(ha.switchover()).then(invocation -> {
            Thread.sleep(4_000);
            return SwitchoverOutcome.TRANSFERRED;
        });
        exporter.export(adminApi);

        HttpResponse<Void> response = client.send(engineRequest("ha/switchover")
                .timeout(Duration.ofSeconds(20))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.discarding());

        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void aPortInUseLeavesTheEngineRunningWithoutTheApi() throws IOException {
        try (ServerSocket taken = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            HttpAdminApi clashing = new HttpAdminApi(HttpAdminApiSettings.builder()
                    .bindAddress("127.0.0.1")
                    .port(taken.getLocalPort())
                    .build());

            clashing.export(adminApi());

            assertThat(clashing.getAddress()).isNull();
        }
    }

    @Test
    void theFactoryIsFoundThroughTheSpi() {
        AdminApiExporterSettings settings = HttpAdminApiSettings.builder().port(0).build();

        assertThat(settings.instance()).isInstanceOf(HttpAdminApi.class);
    }
}
