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

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.With;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * Calls an exported {@link HttpAdminApi}.
 */
@AllArgsConstructor(access = AccessLevel.PRIVATE)
final class TestingAdminClient {

    private final HttpClient client;
    private final String baseUrl;
    @With
    private final String token;

    /**
     * @param root  what the paths called start with
     * @param token null to send none
     */
    TestingAdminClient(HttpAdminApi exporter, String root, String token) {
        this(HttpClient.newHttpClient(), "http://127.0.0.1:" + exporter.getAddress().getPort() + root, token);
    }

    /**
     * @param body null to send none
     */
    HttpResponse<String> call(String method, String path, String body) throws IOException, InterruptedException {
        return client.send(request(method, path, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    CompletableFuture<HttpResponse<String>> callAsync(String method, String path, String body) {
        return client.sendAsync(request(method, path, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> getUnlessUnchanged(String path, String etag) throws IOException, InterruptedException {
        return client.send(request("GET", path, null).header("If-None-Match", etag).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String method, String path, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }
}
