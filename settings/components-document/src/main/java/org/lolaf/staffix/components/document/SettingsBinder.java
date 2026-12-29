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

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.session.ConfigValueResolverChain;
import org.lolaf.staffix.settings.document.SettingValuesModule;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Builds settings from a document through their builder, converting each value to the type of the field it sets.
 */
@RequiredArgsConstructor
final class SettingsBinder {

    private static final ObjectMapper SCALARS = JsonMapper.builder()
            .addModule(new JavaTimeModule())
            .addModule(new SettingValuesModule())
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
            .withCoercionConfigDefaults(config -> config.setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail))
            .build();

    private final ComponentTypes types;
    private final ConfigValueResolverChain resolvers;
    /**
     * By path, those of the placeholders not to resolve.
     */
    private final Map<String, JsonNode> heldValues;
    /**
     * The document's name, for the errors.
     */
    private final String source;

    Object bindComponent(JsonNode document, @Nullable String kind, Set<String> ignored, String path) {
        requireObject(document, path);
        JsonNode type = document.path(ComponentDocuments.TYPE);
        if (!type.isTextual()) {
            throw refused(path, ComponentDocuments.TYPE + " is required: the component's settings class, one of "
                    + types.names(kind));
        }
        Class<?> settingsClass;
        try {
            settingsClass = types.find(type.textValue(), kind);
        } catch (IllegalArgumentException e) {
            throw refused(path, e.getMessage());
        }
        Optional<JsonNode> schema = ComponentSchemas.ofSettings(settingsClass).map(JsonNode.class::cast);
        return bind(document, settingsClass, schema, schema.orElseGet(MissingNode::getInstance), ignored, path);
    }

    private Object bind(JsonNode document, Class<?> settingsClass, Optional<JsonNode> schema, JsonNode definition,
                        Set<String> ignored, String path) {
        requireObject(document, path);
        requireSet(document, definition, path);
        try {
            Method newBuilder = Setting.builderFactory(settingsClass);
            Object builder = newBuilder.invoke(null);
            Map<String, Setting> settings = Setting.of(settingsClass);
            document.fields().forEachRemaining(entry -> {
                if (!ignored.contains(entry.getKey())) {
                    set(builder, settings, entry.getKey(), entry.getValue(), schema, path);
                }
            });
            Method build = newBuilder.getReturnType().getMethod("build");
            return build.invoke(builder);
        } catch (InvocationTargetException e) {
            throw refused(path, String.valueOf(e.getCause().getMessage()));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(settingsClass.getName() + " has no usable builder", e);
        }
    }

    private void set(Object builder, Map<String, Setting> settings, String name, JsonNode value, Optional<JsonNode> schema,
                     String path) {
        String settingPath = path.isEmpty() ? name : path + "." + name;
        Setting setting = settings.get(name);
        if (setting == null) {
            throw refused(settingPath, "no such setting, there are " + new TreeSet<>(settings.keySet()));
        }
        if (value.isNull() && !setting.isNullable()) {
            throw refused(settingPath, "null is not one of its values, leave it out for its default");
        }
        Object converted = value.isNull() ? null : convert(value, setting.getType(), schema, settingPath);
        try {
            setting.set(builder, converted);
        } catch (InvocationTargetException e) {
            throw refused(settingPath, String.valueOf(e.getCause().getMessage()));
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Unable to set " + settingPath, e);
        }
    }

    private @Nullable Object convert(JsonNode value, Type type, Optional<JsonNode> schema, String path) {
        Class<?> raw = SettingType.raw(type);
        if (SettingType.isScalar(raw)) {
            return scalar(value, resolveUnlessHeld(value, path), raw, path);
        }
        if (SettingType.isReference(raw)) {
            return reference(value, SettingType.raw(SettingType.argument(type, 0)), path);
        }
        if (SettingType.isCollection(type)) {
            return collection(value, type, schema, path);
        }
        if (SettingType.isMap(type)) {
            return map(value, type, schema, path);
        }
        Optional<String> kind = ComponentTypes.kindOf(raw);
        if (kind.isPresent()) {
            return bindComponent(value, kind.get(), Set.of(ComponentDocuments.TYPE), path);
        }
        if (SettingType.isNestedSettings(raw)) {
            return bind(value, raw, schema, nestedDefinition(schema, raw), Set.of(), path);
        }
        throw refused(path, "a document cannot hold a " + raw.getSimpleName() + ", only an ObjectRef setting naming one");
    }

    private Collection<Object> collection(JsonNode value, Type type, Optional<JsonNode> schema, String path) {
        if (!value.isArray()) {
            throw refused(path, "expected a list");
        }
        Collection<Object> elements = SettingType.raw(type) == Set.class ? new LinkedHashSet<>() : new ArrayList<>();
        for (int i = 0; i < value.size(); i++) {
            elements.add(convert(value.get(i), SettingType.argument(type, 0), schema, path + "[" + i + "]"));
        }
        return elements;
    }

    private Map<Object, Object> map(JsonNode value, Type type, Optional<JsonNode> schema, String path) {
        requireObject(value, path);
        Class<?> keyType = SettingType.raw(SettingType.argument(type, 0));
        Map<Object, Object> entries = new LinkedHashMap<>();
        value.fields().forEachRemaining(entry -> {
            String entryPath = path + "." + entry.getKey();
            JsonNode key = TextNode.valueOf(entry.getKey());
            entries.put(scalar(key, resolve(key, entryPath), keyType, entryPath),
                    convert(entry.getValue(), SettingType.argument(type, 1), schema, entryPath));
        });
        return entries;
    }

    /**
     * The error shows the value as written, never what a placeholder stands for, which may be a secret.
     */
    private Object scalar(JsonNode value, JsonNode resolved, Class<?> type, String path) {
        boolean mustBeText = type == Duration.class || type == LocalTime.class;
        try {
            Object converted = !resolved.isValueNode() || mustBeText && !resolved.isTextual() ? null : SCALARS.convertValue(resolved, type);
            if (converted != null) {
                return converted;
            }
        } catch (IllegalArgumentException e) {
            // reported below, as Jackson's message shows the resolved value
        }
        throw refused(path, "expected " + expected(type) + ", got " + value);
    }

    private JsonNode resolveUnlessHeld(JsonNode value, String path) {
        JsonNode held = heldValues.get(path);
        return held == null ? resolve(value, path) : held;
    }

    private JsonNode resolve(JsonNode value, String path) {
        return value.isTextual() ? TextNode.valueOf(resolvers.resolve(value.textValue(), source + " at " + path)) : value;
    }

    private static String expected(Class<?> type) {
        if (type.isEnum()) {
            return "one of " + Stream.of(type.getEnumConstants()).map(constant -> ((Enum<?>) constant).name()).collect(Collectors.toList());
        }
        return type == Duration.class ? "an ISO-8601 duration such as PT30S" : "a value of type " + type.getSimpleName();
    }

    /**
     * The object is looked up by the engine, before it creates the component.
     */
    private ObjectRef<?> reference(JsonNode value, Class<?> type, String path) {
        String name = resolveUnlessHeld(value, path).textValue();
        if (name == null || name.isBlank()) {
            throw refused(path, "expected the name of a " + type.getSimpleName() + " registered on the engine, got " + value);
        }
        return ObjectRef.of(name, type);
    }

    private void requireObject(JsonNode value, String path) {
        if (!value.isObject()) {
            throw refused(path, "expected a mapping");
        }
    }

    private void requireSet(JsonNode document, JsonNode definition, String path) {
        List<String> missing = new ArrayList<>();
        definition.path("required").forEach(name -> {
            if (!document.hasNonNull(name.asText())) {
                missing.add(name.asText());
            }
        });
        if (!missing.isEmpty()) {
            throw refused(path, "required settings are missing: " + missing);
        }
    }

    /**
     * A nested class goes by its full name when another one of the schema has its simple name.
     */
    private static JsonNode nestedDefinition(Optional<JsonNode> schema, Class<?> settingsClass) {
        JsonNode definitions = schema.map(root -> root.path("$defs")).orElseGet(MissingNode::getInstance);
        return definitions.path(definitions.has(settingsClass.getName()) ? settingsClass.getName() : settingsClass.getSimpleName());
    }

    private IllegalArgumentException refused(String path, String reason) {
        return new IllegalArgumentException(source + (path.isEmpty() ? "" : " at " + path) + ": " + reason);
    }
}
