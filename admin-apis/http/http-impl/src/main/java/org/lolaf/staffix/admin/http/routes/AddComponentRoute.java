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
import org.lolaf.staffix.admin.http.HttpProblemException;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;

import java.io.IOException;
import java.util.List;

@Slf4j
public final class AddComponentRoute extends BlockingRoute {

    private final AdminApi adminApi;
    private final EngineComponentDocuments documents;

    public AddComponentRoute(AdminApi adminApi, EngineComponentDocuments documents) {
        super("POST", "v1/components-stores/{storeId}/components");
        this.adminApi = adminApi;
        this.documents = documents;
    }

    @Override
    public void handle(HttpExchange exchange, List<String> path) throws IOException {
        String storeId = param(path, "storeId");
        ComponentDefinition<?> component = readNew(exchange, storeId, adminApi, documents);
        log.info("Admin API: add {} to components store {}", component.getSettings().describe(), storeId);
        adminApi.addComponent(storeId, component);
        sendCreated(exchange, resourceOf(component.getSettings()));
    }

    static ComponentDefinition<?> readNew(HttpExchange exchange, String storeId, AdminApi adminApi, EngineComponentDocuments documents)
            throws IOException {
        if (!adminApi.getComponentsStoresInstanceIds().contains(storeId)) {
            throw new HttpProblemException(404, "No components store " + storeId);
        }
        return documents.readNew(exchange.getRequestBody(), adminApi.getComponentsStoreConfigValueResolvers(storeId));
    }

    private static String resourceOf(ComponentSettings<?> settings) {
        return "components/" + encode(settings.kind()) + "/" + encode(settings.getInstanceId())
                + (settings instanceof FixSessionsPluginSettings ? "?type=" + encode(settings.getClass().getSimpleName()) : "");
    }
}
