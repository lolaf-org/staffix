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
package org.lolaf.staffix.admin.http.routes;

import com.sun.net.httpserver.HttpExchange;
import lombok.Getter;
import org.lolaf.staffix.admin.http.AdminApiHandler;
import org.lolaf.staffix.admin.http.HttpProblemException;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.ha.HaAdmin;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * One endpoint under an engine's path. A template segment in braces matches any value, read back with
 * {@link #param}.
 */
public abstract class Route {

    @Getter
    private final String method;
    private final List<String> template;

    protected Route(String method, String template) {
        this.method = method;
        this.template = template.isEmpty() ? List.of() : List.of(template.split("/"));
    }

    public abstract void handle(HttpExchange exchange, List<String> path) throws IOException;

    /**
     * Whether it can block for seconds, as a {@link BlockingRoute} does: it then runs on another thread than the other
     * routes, so it must not share a {@link JsonResponseBuffer} with them.
     */
    public boolean isBlocking() {
        return false;
    }

    public boolean matches(List<String> path) {
        if (path.size() != template.size()) {
            return false;
        }
        for (int i = 0; i < path.size(); i++) {
            if (!template.get(i).startsWith("{") && !template.get(i).equals(path.get(i))) {
                return false;
            }
        }
        return true;
    }

    protected String param(List<String> path, String name) {
        for (int i = 0; i < template.size(); i++) {
            String segment = template.get(i);
            if (segment.length() == name.length() + 2 && segment.startsWith("{") && segment.startsWith(name, 1)) {
                return path.get(i);
            }
        }
        throw new IllegalStateException("No {" + name + "} in " + this);
    }

    /**
     * @throws HttpProblemException 400 when it is missing, or neither {@code true} nor {@code false}
     */
    protected static boolean requiredBooleanQueryParameter(HttpExchange exchange, String name) {
        String value = queryParameter(exchange, name)
                .orElseThrow(() -> new HttpProblemException(400, "Missing query parameter " + name + ", true or false"));
        if (!value.equals("true") && !value.equals("false")) {
            throw new HttpProblemException(400, "Query parameter " + name + " must be true or false, not " + value);
        }
        return Boolean.parseBoolean(value);
    }

    protected static String encode(String pathSegment) {
        return URLEncoder.encode(pathSegment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    protected static Optional<String> queryParameter(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return Optional.empty();
        }
        String prefix = name + "=";
        return Arrays.stream(query.split("&"))
                .filter(pair -> pair.startsWith(prefix))
                .map(pair -> URLDecoder.decode(pair.substring(prefix.length()), StandardCharsets.UTF_8))
                .findFirst();
    }

    /**
     * Sets the ETag, and answers 304 when the client already holds this version.
     */
    protected static boolean notModified(HttpExchange exchange, String version) throws IOException {
        String etag = "\"" + version + "\"";
        exchange.getResponseHeaders().set("ETag", etag);
        if (etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
            exchange.sendResponseHeaders(304, -1);
            return true;
        }
        return false;
    }

    public static void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    protected static HaAdmin haAdmin(AdminApi adminApi) {
        return adminApi.getHa().orElseThrow(() -> new HttpProblemException(404, "This engine has no high availability"));
    }

    /**
     * @param resource what was created, as its path under the API version
     */
    protected static void sendCreated(HttpExchange exchange, String resource) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String engine = path.substring(0, path.indexOf('/', "/engines/".length()));
        exchange.getResponseHeaders().set("Location", engine + "/" + AdminApiHandler.API_VERSION + "/" + resource);
        exchange.sendResponseHeaders(201, -1);
    }

    protected static void sendNoContent(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(204, -1);
    }

    @Override
    public String toString() {
        return method + " /" + String.join("/", template);
    }
}
