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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.staffix.admin.http.dto.ComponentTestResult;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

/**
 * Tries the component sent, which changes nothing in the engine.
 */
@Slf4j
abstract class ComponentTestRoute extends BlockingRoute {

    /**
     * Short, as the changes to the engine wait for the test under way.
     */
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final AdminApi adminApi;
    private final ObjectMapper mapper;

    ComponentTestRoute(String template, AdminApi adminApi, ObjectMapper mapper) {
        super("POST", template);
        this.adminApi = adminApi;
        this.mapper = mapper;
    }

    abstract ComponentDefinition<?> read(HttpExchange exchange, List<String> path) throws IOException;

    @Override
    public final void handle(HttpExchange exchange, List<String> path) throws IOException {
        ComponentDefinition<?> component = read(exchange, path);
        log.info("Admin API: test {}", component.getSettings().describe());
        ComponentTestResult result = new ComponentTestResult(adminApi.testComponent(component, TIMEOUT).orElse(null));
        send(exchange, 200, "application/json", mapper.writeValueAsBytes(result));
    }
}
