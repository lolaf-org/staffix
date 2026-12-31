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

import java.io.IOException;
import java.util.List;

public final class NewComponentTestRoute extends ComponentTestRoute {

    private final AdminApi adminApi;
    private final EngineComponentDocuments documents;

    public NewComponentTestRoute(AdminApi adminApi, EngineComponentDocuments documents, ObjectMapper mapper) {
        super("v1/components-stores/{storeId}/components/test", adminApi, mapper);
        this.adminApi = adminApi;
        this.documents = documents;
    }

    @Override
    ComponentDefinition<?> read(HttpExchange exchange, List<String> path) throws IOException {
        return AddComponentRoute.readNew(exchange, param(path, "storeId"), adminApi, documents);
    }
}
