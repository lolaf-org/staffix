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
import org.lolaf.staffix.admin.http.EngineComponentDocuments;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.StoredComponentDefinition;

import java.io.IOException;
import java.util.List;

public final class ReplacementTestRoute extends ComponentTestRoute {

    private final AdminApi adminApi;
    private final ChangeableComponentLookup components;
    private final EngineComponentDocuments documents;

    public ReplacementTestRoute(AdminApi adminApi, ChangeableComponentLookup components, EngineComponentDocuments documents, ObjectMapper mapper) {
        super("v1/components/{kind}/{id}/test", adminApi, mapper);
        this.adminApi = adminApi;
        this.components = components;
        this.documents = documents;
    }

    @Override
    ComponentDefinition<?> read(HttpExchange exchange, List<String> path) throws IOException {
        StoredComponentDefinition<?> current = components.component(exchange, param(path, "kind"), param(path, "id"));
        return ReplaceComponentRoute.readReplacement(exchange, current, adminApi, documents);
    }
}
