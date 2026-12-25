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

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import org.lolaf.staffix.admin.http.HttpProblemException;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.components.document.ComponentDocuments;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

public final class ComponentSchemaRoute extends Route {

    private final AdminApi adminApi;
    private final ComponentDocuments documents;

    public ComponentSchemaRoute(AdminApi adminApi, ComponentDocuments documents) {
        super("GET", "v1/schemas/components/{type}");
        this.adminApi = adminApi;
        this.documents = documents;
    }

    @Override
    public void handle(HttpExchange exchange, List<String> path) throws IOException {
        send(exchange, 200, "application/schema+json", schemaOf(param(path, "type")).toString().getBytes(StandardCharsets.UTF_8));
    }

    private ObjectNode schemaOf(String type) {
        try {
            return documents.getFormSchema(type, adminApi::getObjectsNames).orElseThrow(() -> new HttpProblemException(404,
                    type + " does not describe its settings: build it with staffix-component-metadata-maven-plugin"));
        } catch (IllegalArgumentException e) {
            throw new HttpProblemException(404, e.getMessage());
        }
    }
}
