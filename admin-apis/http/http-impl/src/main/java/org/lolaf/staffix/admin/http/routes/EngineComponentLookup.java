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
import lombok.RequiredArgsConstructor;
import org.lolaf.staffix.admin.http.EngineComponentDocuments;
import org.lolaf.staffix.admin.http.HttpProblemException;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.EngineComponent;
import org.lolaf.staffix.components.document.ComponentDocuments;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Finds a component that can change by its kind and instance id, which session plugins of different types can share: the
 * {@code type} query parameter then tells them apart.
 */
@RequiredArgsConstructor
public final class EngineComponentLookup {

    private final AdminApi adminApi;

    EngineComponent component(HttpExchange exchange, String kind, String instanceId) {
        Optional<String> type = Route.queryParameter(exchange, "type").map(value -> URLDecoder.decode(value, StandardCharsets.UTF_8));
        List<EngineComponent> found = adminApi.getComponents().stream()
                .filter(component -> isNamed(component.getSettings(), kind, instanceId))
                .filter(component -> type.isEmpty() || isOfType(component.getSettings(), type.get()))
                .collect(Collectors.toList());
        if (found.isEmpty()) {
            throw new HttpProblemException(404, "Engine " + adminApi.getInstanceId() + " has no " + kind + " '" + instanceId + "'"
                    + type.map(name -> " of type " + name).orElse("") + " that can change");
        }
        if (found.size() > 1) {
            throw new HttpProblemException(400, "Several components are " + EngineComponentDocuments.describe(found.get(0))
                    + ", name one with the query parameter type: " + found.stream()
                    .map(component -> component.getSettings().getClass().getSimpleName()).sorted().collect(Collectors.toList()));
        }
        return found.get(0);
    }

    private static boolean isNamed(InstanceProvider<?> settings, String kind, String instanceId) {
        return settings.getInstanceId().equals(instanceId) && ComponentDocuments.getKind(settings).equals(kind);
    }

    private static boolean isOfType(InstanceProvider<?> settings, String type) {
        return settings.getClass().getSimpleName().equals(type) || settings.getClass().getName().equals(type);
    }
}
