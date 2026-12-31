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
import lombok.extern.slf4j.Slf4j;
import org.lolaf.staffix.admin.http.EngineComponentDocuments;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.StoredComponentDefinition;

import java.io.IOException;
import java.util.List;

@Slf4j
public final class ReplaceComponentRoute extends BlockingRoute {

    private final AdminApi adminApi;
    private final ChangeableComponentLookup components;
    private final EngineComponentDocuments documents;

    public ReplaceComponentRoute(AdminApi adminApi, ChangeableComponentLookup components, EngineComponentDocuments documents) {
        super("PUT", "v1/components/{kind}/{id}");
        this.adminApi = adminApi;
        this.components = components;
        this.documents = documents;
    }

    @Override
    public void handle(HttpExchange exchange, List<String> path) throws IOException {
        boolean restart = requiredBooleanQueryParameter(exchange, "restart");
        boolean acceptMessagesLoss = queryParameter(exchange, "acceptMessagesLoss").isPresent()
                && requiredBooleanQueryParameter(exchange, "acceptMessagesLoss");
        StoredComponentDefinition<?> current = components.component(exchange, param(path, "kind"), param(path, "id"));
        ComponentDefinition<?> replacement = readReplacement(exchange, current, adminApi, documents);
        log.info("Admin API: replace {}, restart={}, acceptMessagesLoss={}", current.getSettings().describe(), restart, acceptMessagesLoss);
        adminApi.replaceComponent(replacement, restart, acceptMessagesLoss);
        sendNoContent(exchange);
    }

    static ComponentDefinition<?> readReplacement(HttpExchange exchange, StoredComponentDefinition<?> current, AdminApi adminApi,
                                                  EngineComponentDocuments documents) throws IOException {
        return documents.readReplacement(exchange.getRequestBody(), current,
                adminApi.getComponentsStoreConfigValueResolvers(current.getComponentsStoreInstanceId()));
    }
}
