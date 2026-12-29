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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.staffix.admin.http.dto.EngineInfo;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Announces the engine to the staffix admin console, then again on every interval so a restarted console finds
 * it. A failure is logged once until the next success and never affects the engine. A console that says the engine is
 * too old for it ends the announcements, until {@link #announceAgain()}.
 */
@Slf4j
class Announcer {

    static final String ANNOUNCE_PATH = "/api/engines/announce";
    /**
     * The {@code type} of the problem a console answers an engine too old for it.
     */
    static final String ENGINE_TOO_OLD = "urn:staffix-admin:engine-too-old";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final String instanceId;
    private final URI announceUri;
    private final URI baseUrl;
    private final String authorization;
    private final byte[] announcement;
    private final Duration interval;
    private final HttpClient client;
    private final ScheduledExecutorService scheduler;
    private final boolean ownsScheduler;
    private ScheduledFuture<?> announcing;
    private boolean announced;
    private boolean failing;

    Announcer(HttpAdminApiSettings.AnnouncementSettings settings, String instanceId, URI baseUrl, String apiToken) throws IOException {
        this.instanceId = instanceId;
        this.baseUrl = baseUrl;
        this.announceUri = URI.create(withoutTrailingSlashes(settings.getUrl()) + ANNOUNCE_PATH);
        if (!"https".equalsIgnoreCase(announceUri.getScheme())) {
            log.warn("Instance {} announces to {} without TLS: its API token and the console password travel in clear",
                    instanceId, announceUri);
        }
        this.authorization = settings.getUsername() == null ? null : "Basic " + Base64.getEncoder().encodeToString(
                (settings.getUsername() + ":" + settings.getPassword()).getBytes(StandardCharsets.UTF_8));
        Map<String, String> body = new LinkedHashMap<>();
        body.put("engineId", instanceId);
        body.put("baseUrl", baseUrl.toString());
        body.put("token", apiToken);
        body.put("staffixVersion", EngineInfo.STAFFIX_VERSION);
        this.announcement = MAPPER.writeValueAsBytes(body);
        this.interval = settings.getInterval();
        HttpClient.Builder client = HttpClient.newBuilder().connectTimeout(TIMEOUT);
        if (settings.getSslContext() != null) {
            client.sslContext(settings.getSslContext());
        }
        this.client = client.build();
        this.ownsScheduler = settings.getScheduler() == null;
        this.scheduler = ownsScheduler
                ? Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "staffix-admin-announce-" + instanceId);
                    thread.setDaemon(true);
                    return thread;
                })
                : settings.getScheduler();
    }

    private static String withoutTrailingSlashes(String url) {
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        return url.substring(0, end);
    }

    synchronized void start() {
        announcing = scheduler.scheduleWithFixedDelay(this::announce, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Announces the engine now, then on every interval again, even after a console found it too old.
     */
    synchronized void announceAgain() {
        announcing.cancel(false);
        announced = false;
        failing = false;
        start();
    }

    synchronized void stop() {
        announcing.cancel(true);
        if (ownsScheduler) {
            scheduler.shutdownNow();
        }
    }

    private void announce() {
        HttpRequest.Builder request = HttpRequest.newBuilder(announceUri)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(announcement));
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        try {
            HttpResponse<String> response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 == 2) {
                succeeded();
                return;
            }
            JsonNode problem = problem(response.body());
            if (ENGINE_TOO_OLD.equals(problem.path("type").asText())) {
                refusedAsTooOld(problem);
            } else {
                failed("HTTP " + response.statusCode() + " " + response.body(), null);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            failed(e.toString(), null);
        } catch (RuntimeException e) {
            failed(e.toString(), e);
        }
    }

    private static JsonNode problem(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (JsonProcessingException notAProblem) {
            return MissingNode.getInstance();
        }
    }

    private synchronized void refusedAsTooOld(JsonNode problem) {
        announcing.cancel(false);
        log.warn("The staffix admin console at {} refused instance {}: it runs staffix {} and the console needs {} or later."
                        + " It is not announced again until it restarts, or until asked to with a POST to {}/v1/announce",
                announceUri, instanceId, EngineInfo.STAFFIX_VERSION, problem.path("minimumStaffixVersion").asText(), baseUrl);
    }

    private synchronized void succeeded() {
        if (!announced || failing) {
            log.info("Announced instance {} to {}", instanceId, announceUri);
        }
        announced = true;
        failing = false;
    }

    private synchronized void failed(String reason, Exception cause) {
        if (!failing) {
            log.warn("Failed to announce instance {} to {}, retrying every {}: {}", instanceId, announceUri, interval, reason, cause);
        }
        failing = true;
    }
}
