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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import lombok.RequiredArgsConstructor;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.session.ConfigValueResolverChain;

import java.lang.reflect.Type;
import java.net.InetAddress;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;

/**
 * Writes settings as the document {@link SettingsBinder} builds equal ones from, leaving out what has its default value.
 */
@RequiredArgsConstructor
final class SettingsWriter {

    private static final ObjectMapper SCALARS = new ObjectMapper();

    private final ComponentTypes types;
    /**
     * The component's name, for the errors.
     */
    private final String source;
    /**
     * Whether to write the defaults and refuse nothing, to compare settings rather than to save them.
     */
    private final boolean complete;

    void writeComponent(ObjectNode document, Object settings, String path) {
        try {
            document.put(ComponentDocuments.TYPE, types.nameOf(settings.getClass()));
        } catch (IllegalArgumentException e) {
            throw refused(path, e.getMessage());
        }
        write(document, settings, path);
    }

    private void write(ObjectNode document, Object settings, String path) {
        if (complete) {
            writeAll(document, settings, path);
            return;
        }
        Object unset = Setting.unsetInstance(settings.getClass());
        Setting.of(settings.getClass()).forEach((name, setting) -> {
            Object value = setting.get(settings);
            Object defaultValue = setting.getDefault(unset);
            if (Objects.equals(value, defaultValue)) {
                return;
            }
            String settingPath = path.isEmpty() ? name : path + "." + name;
            if (value == null) {
                if (!setting.isNullable()) {
                    throw refused(settingPath, "null is not one of its values");
                }
                document.putNull(name);
                return;
            }
            JsonNode written = convert(value, setting.getType(), settingPath);
            if (defaultValue == null || !written.equals(convert(defaultValue, setting.getType(), settingPath))) {
                document.set(name, written);
            }
        });
    }

    private void writeAll(ObjectNode document, Object settings, String path) {
        Setting.of(settings.getClass()).forEach((name, setting) -> {
            Object value = setting.get(settings);
            if (value != null) {
                document.set(name, convert(value, setting.getType(), path.isEmpty() ? name : path + "." + name));
            } else if (setting.isNullable()) {
                document.putNull(name);
            }
        });
    }

    private JsonNode convert(Object value, Type type, String path) {
        Class<?> raw = SettingType.raw(type);
        if (SettingType.isScalar(raw)) {
            return scalar(value, path);
        }
        if (SettingType.isReference(raw)) {
            return text(((ObjectRef<?>) value).getName(), path);
        }
        if (SettingType.isCollection(type)) {
            ArrayNode elements = JsonNodeFactory.instance.arrayNode();
            ((Collection<?>) value).forEach(element ->
                    elements.add(convert(element, SettingType.argument(type, 0), path + "[" + elements.size() + "]")));
            return elements;
        }
        ObjectNode object = JsonNodeFactory.instance.objectNode();
        if (SettingType.isMap(type)) {
            ((Map<?, ?>) value).forEach((key, element) -> {
                String name = scalar(key, path).textValue();
                object.set(name, convert(element, SettingType.argument(type, 1), path + "." + name));
            });
        } else if (ComponentTypes.kindOf(raw).isPresent()) {
            writeComponent(object, value, path);
        } else if (SettingType.isNestedSettings(raw) && value.getClass() == raw) {
            write(object, value, path);
        } else if (complete) {
            return TextNode.valueOf(value.toString());
        } else {
            throw refused(path, "a document cannot hold a " + value.getClass().getName());
        }
        return object;
    }

    private JsonNode scalar(Object value, String path) {
        if (value instanceof Number || value instanceof Boolean || value instanceof InetAddress) {
            return SCALARS.valueToTree(value);
        }
        if (value instanceof Enum) {
            return TextNode.valueOf(((Enum<?>) value).name());
        }
        return text(value instanceof TimeZone ? ((TimeZone) value).getID() : value.toString(), path);
    }

    /**
     * Nothing escapes a placeholder, so reading would resolve what is plain text here. The value may be a secret.
     */
    private JsonNode text(String value, String path) {
        if (!complete && ConfigValueResolverChain.holdsPlaceholder(value)) {
            throw refused(path, "its value holds ${, which a document would take for a placeholder");
        }
        return TextNode.valueOf(value);
    }

    private IllegalArgumentException refused(String path, String reason) {
        return new IllegalArgumentException(source + (path.isEmpty() ? "" : " at " + path) + ": " + reason);
    }
}
