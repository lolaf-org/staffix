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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.staffix.admin.http.dto.Problem;
import org.lolaf.staffix.admin.http.routes.*;
import org.lolaf.staffix.admin.http.routes.AddComponentRoute;
import org.lolaf.staffix.admin.http.routes.ComponentRoute;
import org.lolaf.staffix.admin.http.routes.EngineComponentLookup;
import org.lolaf.staffix.admin.http.routes.RemoveComponentRoute;
import org.lolaf.staffix.admin.http.routes.ReplaceComponentRoute;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.components.document.ComponentDocuments;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Routes one engine's requests, under {@code /engines/{instanceId}/}, to its {@link AdminApi}. Every request
 * must carry the engine's bearer token, or its read-only one for a {@code GET}.
 */
@Slf4j
public class AdminApiHandler implements HttpHandler {

    public static final String API_VERSION = "v1";
    private static final int ENGINE_SEGMENTS = 3;
    private static final Pattern VERSION_SEGMENT = Pattern.compile("v[0-9]+");

    private final byte[] fullAuthorization;
    private final byte[] readOnlyAuthorization;
    @Getter
    private final ProbesDocuments probesDocuments;
    private final ObjectMapper mapper;
    private final JsonResponseBuffer json;
    private final Route[] routes;
    private final Executor blockingExecutor;

    AdminApiHandler(AdminApi adminApi, String apiToken, String readOnlyApiToken, Runnable announceAgain,
                    Executor blockingExecutor) {
        this.fullAuthorization = bearer(apiToken);
        this.readOnlyAuthorization = readOnlyApiToken == null ? null : bearer(readOnlyApiToken);
        this.mapper = newObjectMapper();
        this.blockingExecutor = blockingExecutor;
        this.probesDocuments = new ProbesDocuments(adminApi, mapper);
        this.json = new JsonResponseBuffer(mapper);
        this.routes = routes(adminApi, mapper, probesDocuments, json, announceAgain);
    }

    static ObjectMapper newObjectMapper() {
        return new ObjectMapper()
                .setDefaultPropertyInclusion(JsonInclude.Include.NON_NULL)
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);
    }

    static void sendProblem(HttpExchange exchange, JsonResponseBuffer json, HttpProblemException problem) throws IOException {
        json.send(exchange, problem.getStatus(), "application/problem+json", new Problem(problem.getStatus(), problem.getMessage()));
    }

    private static Route[] routes(AdminApi adminApi, ObjectMapper mapper, ProbesDocuments probes, JsonResponseBuffer json,
                                  Runnable announceAgain) {
        SessionLookup sessions = new SessionLookup(adminApi);
        ComponentLookup components = new ComponentLookup(adminApi);
        SessionsDocumentCache documents = new SessionsDocumentCache(adminApi, mapper);
        ComponentDocuments componentDocuments = new ComponentDocuments(List.of());
        EngineComponentLookup engineComponents = new EngineComponentLookup(adminApi);
        EngineComponentDocuments engineComponentDocuments = new EngineComponentDocuments(componentDocuments);
        return new Route[]{
                new EngineInfoRoute(adminApi, json),
                new SessionsRoute(documents),
                new StatusRoute(adminApi, documents, probes, json),
                new AlertsRoute(adminApi, probes, json),
                new HaStatusRoute(adminApi, json),
                new HaSessionsRoute(adminApi, json),
                new ComponentsRoute(adminApi, json),
                new ComponentRoute(engineComponents, engineComponentDocuments),
                new ReplaceComponentRoute(adminApi, engineComponents, engineComponentDocuments),
                new RemoveComponentRoute(adminApi, engineComponents),
                new AddComponentRoute(adminApi, engineComponentDocuments),
                new SessionComponentsRoute(adminApi, json),
                new SessionsMetersRoute(adminApi, json),
                new EngineMetersRoute(adminApi, json),
                new SessionMetersRoute(adminApi, sessions, json),
                new SessionProbesRoute(probes, sessions),
                new SessionProbeStatesRoute(adminApi, sessions, json),
                new ComponentProbesRoute(probes, components),
                new ComponentProbeStatesRoute(adminApi, components, json),
                new SessionSettingsSchemaRoute(),
                new ComponentTypesRoute(componentDocuments, json),
                new ComponentSchemaRoute(adminApi, componentDocuments),
                new SessionSettingsStoresRoute(adminApi, json),
                new AddSessionRoute(adminApi),
                new ReloadSessionSettingsStoreRoute(adminApi),
                new DictionaryRoute(),
                new SessionSettingsRoute(sessions),
                new UpdateSessionSettingsRoute(adminApi, sessions),
                new RemoveSessionRoute(adminApi, sessions),
                new ApplicationSettingsRoute(adminApi, sessions, json),
                new LogonRoute(adminApi, sessions),
                new LogoutRoute(adminApi, sessions),
                new ClearAlertRoute(adminApi, sessions),
                new ComponentClearAlertRoute(adminApi, components),
                new ResetRoute(adminApi, sessions, mapper),
                new SeqNumsRoute(adminApi, sessions, mapper),
                new SendMessagesRoute(adminApi, sessions, mapper),
                new ActivateRoute(adminApi, sessions, mapper),
                new HaElectableRoute(adminApi, mapper),
                new HaResyncRoute(adminApi),
                new HaSessionResyncRoute(adminApi),
                new HaSwitchoverRoute(adminApi, mapper),
                new AnnounceRoute(announceAgain)
        };
    }

    private static byte[] bearer(String token) {
        return ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> pathAfterEngine(HttpExchange exchange) {
        String[] segments = exchange.getRequestURI().getRawPath().split("/");
        return Arrays.stream(segments, Math.min(ENGINE_SEGMENTS, segments.length), segments.length)
                .map(segment -> URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8))
                .collect(Collectors.toList());
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        answer(exchange, json, () -> {
            Access access = access(exchange);
            if (access == Access.NONE) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                throw new HttpProblemException(401, "Missing or wrong bearer token");
            }
            return route(exchange, pathAfterEngine(exchange), access);
        });
    }

    private void handleBlocking(Route route, HttpExchange exchange, List<String> path) {
        try {
            answer(exchange, new JsonResponseBuffer(mapper), () -> {
                route.handle(exchange, path);
                return true;
            });
        } catch (IOException e) {
            log.warn("Admin API request {} {} ended without its answer reaching the client", exchange.getRequestMethod(),
                    exchange.getRequestURI(), e);
        }
    }

    private static void answer(HttpExchange exchange, JsonResponseBuffer json, Request request) throws IOException {
        boolean answered = true;
        try {
            answered = request.serve();
        } catch (HttpProblemException e) {
            sendProblem(exchange, json, e);
        } catch (JacksonException e) {
            sendProblem(exchange, json, new HttpProblemException(400, "Invalid request body: " + e.getOriginalMessage()));
        } catch (IllegalArgumentException e) {
            sendProblem(exchange, json, new HttpProblemException(400, e.getMessage()));
        } catch (IllegalStateException e) {
            sendProblem(exchange, json, new HttpProblemException(409, e.getMessage()));
        } catch (RuntimeException e) {
            log.error("Admin API request {} {} failed", exchange.getRequestMethod(), exchange.getRequestURI(), e);
            sendProblem(exchange, json, new HttpProblemException(500, "The engine failed to serve the request; see its log"));
        } finally {
            if (answered) {
                exchange.close();
            }
        }
    }

    /**
     * The routes as {@code METHOD /template}, in the OpenAPI document's path syntax.
     */
    List<String> routeTemplates() {
        return Arrays.stream(routes).map(Route::toString).collect(Collectors.toList());
    }

    private Access access(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null) {
            return Access.NONE;
        }
        byte[] authorization = header.getBytes(StandardCharsets.UTF_8);
        if (MessageDigest.isEqual(fullAuthorization, authorization)) {
            return Access.FULL;
        }
        return readOnlyAuthorization != null && MessageDigest.isEqual(readOnlyAuthorization, authorization)
                ? Access.READ_ONLY : Access.NONE;
    }

    private boolean route(HttpExchange exchange, List<String> path, Access access) throws IOException {
        Route route = null;
        boolean pathMatched = false;
        for (Route candidate : routes) {
            if (candidate.matches(path)) {
                pathMatched = true;
                if (candidate.getMethod().equals(exchange.getRequestMethod())) {
                    route = candidate;
                    break;
                }
            }
        }
        if (route == null) {
            if (pathMatched) {
                throw methodNotAllowed(exchange, path);
            }
            if (!path.isEmpty() && VERSION_SEGMENT.matcher(path.get(0)).matches() && !path.get(0).equals(API_VERSION)) {
                throw new HttpProblemException(404, "API version " + path.get(0) + " is not served, this engine serves " + API_VERSION);
            }
            throw new HttpProblemException(404, "No resource " + exchange.getRequestURI().getPath());
        }
        if (access == Access.READ_ONLY && !route.getMethod().equals("GET")) {
            throw new HttpProblemException(403, "The read-only token cannot " + route.getMethod() + " " + exchange.getRequestURI().getPath());
        }
        if (!route.getMethod().equals("GET")) {
            readWholeBody(exchange);
        }
        if (route.isBlocking()) {
            Route blockingRoute = route;
            blockingExecutor.execute(() -> handleBlocking(blockingRoute, exchange, path));
            return false;
        }
        route.handle(exchange, path);
        return true;
    }

    /**
     * The JDK server's request time limit runs until the body is read to its end, so it would cut off a route that
     * leaves some of it unread and takes long, such as a switchover.
     */
    private static void readWholeBody(HttpExchange exchange) throws IOException {
        exchange.setStreams(new ByteArrayInputStream(exchange.getRequestBody().readAllBytes()), null);
    }

    private HttpProblemException methodNotAllowed(HttpExchange exchange, List<String> path) {
        String allowed = Arrays.stream(routes).filter(route -> route.matches(path)).map(Route::getMethod).collect(Collectors.joining(", "));
        exchange.getResponseHeaders().set("Allow", allowed);
        return new HttpProblemException(405, exchange.getRequestMethod() + " is not allowed here, use " + allowed);
    }

    @FunctionalInterface
    private interface Request {

        /**
         * @return false when another thread answers the request
         */
        boolean serve() throws IOException;
    }

    private enum Access {
        NONE,
        READ_ONLY,
        FULL
    }
}
