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
package org.lolaf.staffix.components.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.metadata.Secret;
import org.lolaf.staffix.api.session.ConfigValueResolverChain;
import org.lolaf.staffix.settings.document.SecretNames;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Finds the secrets of a document, nested ones included, to hide them or to put them back: the values of {@link Secret}
 * settings, texts whose name {@linkplain SecretNames looks like one}, and every header.
 */
@RequiredArgsConstructor
final class DocumentSecrets {

    private final ComponentTypes types;

    /**
     * @return the path of each secret, such as {@code list[0].name}
     */
    Set<String> find(JsonNode document) {
        Set<String> paths = new HashSet<>();
        visitComponent(document.deepCopy(), MissingNode.getInstance(), null, "", (value, stored, path) -> {
            paths.add(path);
            return value;
        });
        return paths;
    }

    ObjectNode mask(JsonNode document) {
        ObjectNode masked = document.deepCopy();
        visitComponent(masked, MissingNode.getInstance(), null, "", (value, stored, path) ->
                value.isTextual() && ConfigValueResolverChain.isLoneAndWithoutDefault(value.textValue()) ? value : TextNode.valueOf(ComponentDocuments.MASK));
        return masked;
    }

    ObjectNode restore(JsonNode document, JsonNode stored, String source) {
        ObjectNode restored = document.deepCopy();
        List<String> unknown = new ArrayList<>();
        visitComponent(restored, stored, null, "", (value, storedValue, path) -> {
            if (!value.asText().equals(ComponentDocuments.MASK)) {
                return value;
            }
            if (!storedValue.isValueNode() || storedValue.isNull()) {
                unknown.add(path);
                return value;
            }
            return storedValue;
        });
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException(source + ": no secret is stored to keep, give the value of " + unknown);
        }
        return restored;
    }

    private void visitComponent(JsonNode document, JsonNode stored, @Nullable String kind, String path, SecretVisitor visitor) {
        Class<?> settingsClass = types.find(document.path(ComponentDocuments.TYPE).asText(), kind);
        boolean sameComponent = stored.path(ComponentDocuments.TYPE).equals(document.path(ComponentDocuments.TYPE));
        visitSettings(document, sameComponent ? stored : MissingNode.getInstance(), settingsClass, path, visitor);
    }

    private void visitSettings(JsonNode document, JsonNode stored, Class<?> settingsClass, String path, SecretVisitor visitor) {
        if (!(document instanceof ObjectNode)) {
            return;
        }
        Map<String, Setting> settings = Setting.of(settingsClass);
        for (Map.Entry<String, JsonNode> entry : document.properties()) {
            Setting setting = settings.get(entry.getKey());
            if (setting != null) {
                String settingPath = path.isEmpty() ? entry.getKey() : path + "." + entry.getKey();
                JsonNode storedValue = stored.path(entry.getKey());
                if (setting.isSecret()) {
                    entry.setValue(visitSecret(entry.getValue(), storedValue, settingPath, visitor));
                } else {
                    visitValue(entry.getValue(), storedValue, setting.getType(), settingPath, visitor);
                }
            }
        }
    }

    private static JsonNode visitSecret(JsonNode secret, JsonNode stored, String path, SecretVisitor visitor) {
        if (secret instanceof ObjectNode) {
            for (Map.Entry<String, JsonNode> entry : secret.properties()) {
                entry.setValue(visitSecret(entry.getValue(), stored.path(entry.getKey()), path + "." + entry.getKey(), visitor));
            }
            return secret;
        }
        if (secret instanceof ArrayNode) {
            ArrayNode elements = (ArrayNode) secret;
            for (int i = 0; i < elements.size(); i++) {
                elements.set(i, visitSecret(elements.get(i), MissingNode.getInstance(), path + "[" + i + "]", visitor));
            }
            return secret;
        }
        return secret.isNull() ? secret : visitor.visit(secret, stored, path);
    }

    private void visitEntry(Map.Entry<String, JsonNode> entry, JsonNode stored, Type type, String path, SecretVisitor visitor) {
        if (SecretNames.isSecret(entry.getKey(), entry.getValue())) {
            entry.setValue(visitSecret(entry.getValue(), stored, path, visitor));
        } else {
            visitValue(entry.getValue(), stored, type, path, visitor);
        }
    }

    /**
     * An element of a list has no identity to find its stored value by, so a masked one is never restored.
     */
    private void visitValue(JsonNode value, JsonNode stored, Type type, String path, SecretVisitor visitor) {
        Class<?> raw = SettingType.raw(type);
        Optional<String> kind = ComponentTypes.kindOf(raw);
        if (SettingType.isScalar(raw) || value.isNull()) {
            return;
        }
        if (SettingType.isCollection(type)) {
            for (int i = 0; i < value.size(); i++) {
                visitValue(value.path(i), MissingNode.getInstance(), SettingType.argument(type, 0), path + "[" + i + "]", visitor);
            }
        } else if (SettingType.isMap(type)) {
            value.properties().forEach(entry -> visitEntry(entry, stored.path(entry.getKey()), SettingType.argument(type, 1),
                    path + "." + entry.getKey(), visitor));
        } else if (kind.isPresent()) {
            visitComponent(value, stored, kind.get(), path, visitor);
        } else if (SettingType.isNestedSettings(raw)) {
            visitSettings(value, stored, raw, path, visitor);
        }
    }

    @FunctionalInterface
    private interface SecretVisitor {

        JsonNode visit(JsonNode value, JsonNode stored, String path);
    }
}
