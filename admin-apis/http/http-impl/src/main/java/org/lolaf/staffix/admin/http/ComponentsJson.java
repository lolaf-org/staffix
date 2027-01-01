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
package org.lolaf.staffix.admin.http;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationConfig;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ser.BeanPropertyWriter;
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.admin.AdminApiExporterSettings;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.application.FixApplicationFactorySettings;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.components.StoredComponentDefinition;
import org.lolaf.staffix.api.ha.HaSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.metadata.Secret;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.components.document.ComponentDocuments;
import org.lolaf.staffix.components.document.SettingType;
import org.lolaf.staffix.settings.document.DocumentPlaceholders;
import org.lolaf.staffix.settings.document.SecretNames;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.temporal.Temporal;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The engine's components as JSON, by kind, for a tool to see how the engine is built, such as where sessions'
 * telemetry goes. Introspection, not a stable contract: the fields are those of each settings class. An
 * {@link ObjectRef} is the name it gives. A value that is code, such as a function or an executor, only shows its class, as
 * a {@code javaType}: calling its getters could have side effects. Each component's settings, those of a component it wraps included, carry their
 * {@code type}; a plugin also lists its {@link FixSessionsPluginSettings#getPluginTypes() pluginTypes}. A {@link Secret}
 * is masked, and so is a setting named like one, for a component that does not declare its secrets.
 *
 * <p>A component that can change while the engine runs names the {@code componentsStore} holding it and the sessions using
 * it ({@code usedBy}), and shows its {@code ${...}} placeholders rather than what they resolve to, except for its instance id,
 * which the other requests name it by. Those saying where and how telemetry is sent are also given resolved, as
 * {@code resolvedTelemetry}, for a tool to find that telemetry. A components store shows without the components it was
 * built with, which are listed by kind as they are now.
 */
public final class ComponentsJson {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .registerModule(new SimpleModule()
                    .addSerializer(File.class, ToStringSerializer.instance)
                    .addSerializer(Path.class, ToStringSerializer.instance)
                    .addSerializer(ObjectRef.class, new NameSerializer())
                    .setSerializerModifier(new SettingsOnly()))
            .addMixIn(ComponentSettings.class, Typed.class)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
            .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);

    private static final Set<String> TELEMETRY_SETTINGS = Set.of("otlpEndpointUrl", "baseTimeUnit", "step");
    private static final String COMPONENTS_STORES = "componentsStores";
    private static final Map<String, Class<?>> KINDS = kinds();

    private ComponentsJson() {
    }

    public static ObjectNode of(AdminApi adminApi) {
        ObjectNode json = MAPPER.createObjectNode();
        // read once: a component replaced between two reads would show as one that cannot change, with its placeholders resolved
        List<StoredComponentDefinition<?>> changeable = adminApi.getChangeableComponents();
        List<ComponentSettings<?>> components = adminApi.getComponentsSettings();
        KINDS.forEach((name, kind) -> {
            ArrayNode ofKind = json.putArray(name);
            if (kind.getAnnotation(ComponentKind.class).changeableAtRuntime()) {
                changeable.stream().filter(component -> kind.isInstance(component.getSettings()))
                        .forEach(component -> ofKind.add(settings(component.getSettings(), component, adminApi)));
            } else {
                components.stream().filter(kind::isInstance).forEach(settings -> ofKind.add(settings(settings, null, adminApi)));
            }
        });
        json.get(COMPONENTS_STORES).forEach(store -> ((ObjectNode) store)
                .put("persistent", adminApi.isComponentsStorePersistent(store.get("instanceId").asText())));
        return json;
    }

    private static Map<String, Class<?>> kinds() {
        Map<String, Class<?>> kinds = new LinkedHashMap<>();
        kinds.put("applicationFactories", FixApplicationFactorySettings.class);
        kinds.put("sessionsSettingsStores", FixSessionsSettingsStoreSettings.class);
        kinds.put("messagesStores", FixMessagesStoreSettings.class);
        kinds.put("messagesLoggers", FixMessagesLoggerSettings.class);
        kinds.put("messagesPipelines", MessagesPipelineSettings.class);
        kinds.put("alertsPublishers", FixAlertsPublisherSettings.class);
        kinds.put("sessionsPlugins", FixSessionsPluginSettings.class);
        kinds.put("adminApiExporters", AdminApiExporterSettings.class);
        kinds.put("highAvailability", HaSettings.class);
        kinds.put(COMPONENTS_STORES, ComponentsStoreSettings.class);
        return kinds;
    }

    private static JsonNode settings(ComponentSettings<?> settings, @Nullable StoredComponentDefinition<?> stored, AdminApi adminApi) {
        ObjectNode masked = MAPPER.valueToTree(settings);
        redact(masked);
        ObjectNode json = stored == null ? masked : withPlaceholders(masked, stored);
        if (settings instanceof FixSessionsPluginSettings) {
            ArrayNode pluginTypes = json.putArray("pluginTypes");
            ((FixSessionsPluginSettings<?>) settings).getPluginTypes().forEach(type -> pluginTypes.add(type.getSimpleName()));
        }
        if (stored != null) {
            json.put("componentsStore", stored.getComponentsStoreInstanceId());
            ArrayNode usedBy = json.putArray("usedBy");
            adminApi.getSessionsUsing(stored).forEach(session -> usedBy.addObject()
                    .put("group", session.getGroup())
                    .put("name", session.getName()));
            json.put("usedByHighAvailability", adminApi.isUsedByHighAvailability(stored));
        }
        return json;
    }

    private static ObjectNode withPlaceholders(ObjectNode masked, StoredComponentDefinition<?> stored) {
        Map<String, String> placeholders = new HashMap<>(stored.getDocument()
                .map(document -> ComponentDocuments.getPlaceholders(EngineComponentDocuments.parse(document, stored)))
                .orElse(Map.of()));
        placeholders.remove("/instanceId");
        ObjectNode json = (ObjectNode) DocumentPlaceholders.overlayMasked(masked, placeholders, ComponentDocuments.MASK);
        placeholders.keySet().stream().map(JsonPointer::compile)
                .filter(pointer -> TELEMETRY_SETTINGS.contains(pointer.last().getMatchingProperty()) && masked.at(pointer).isValueNode())
                .forEach(pointer -> ((ObjectNode) json.at(pointer.head())).withObject("/resolvedTelemetry")
                        .set(pointer.last().getMatchingProperty(), masked.at(pointer)));
        return json;
    }

    private static void redact(JsonNode json) {
        if (json instanceof ObjectNode) {
            ObjectNode object = (ObjectNode) json;
            for (Iterator<Map.Entry<String, JsonNode>> fields = object.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (SecretNames.isSecret(field.getKey(), field.getValue())) {
                    field.setValue(object.textNode(ComponentDocuments.MASK));
                } else if (SecretNames.holdsSecrets(field.getKey()) && field.getValue() instanceof ObjectNode) {
                    ObjectNode headers = (ObjectNode) field.getValue();
                    headers.fieldNames().forEachRemaining(name -> headers.put(name, ComponentDocuments.MASK));
                } else {
                    redact(field.getValue());
                }
            }
        } else if (json instanceof ArrayNode) {
            json.forEach(ComponentsJson::redact);
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    private interface Typed {
    }

    @SuppressWarnings("rawtypes")
    private static final class NameSerializer extends JsonSerializer<ObjectRef> {
        @Override
        public void serialize(ObjectRef ref, JsonGenerator json, SerializerProvider serializers) throws IOException {
            json.writeString(ref.getName());
        }
    }

    private static final class SecretSerializer extends JsonSerializer<Object> {
        @Override
        public void serialize(Object secret, JsonGenerator json, SerializerProvider serializers) throws IOException {
            if (secret instanceof Map) {
                json.writeStartObject();
                for (Object key : ((Map<?, ?>) secret).keySet()) {
                    json.writeStringField(String.valueOf(key), ComponentDocuments.MASK);
                }
                json.writeEndObject();
            } else {
                json.writeString(ComponentDocuments.MASK);
            }
        }
    }

    @RequiredArgsConstructor
    private static final class CodeSerializer extends JsonSerializer<Object> {

        private final JavaType declaredType;

        @Override
        public void serialize(Object value, JsonGenerator json, SerializerProvider serializers) throws IOException {
            if (value instanceof Map) {
                json.writeStartObject();
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                    json.writeFieldName(String.valueOf(entry.getKey()));
                    writeType(entry.getValue(), declaredType.getContentType(), json);
                }
                json.writeEndObject();
            } else if (value instanceof Collection) {
                json.writeStartArray();
                for (Object element : (Collection<?>) value) {
                    writeType(element, declaredType.getContentType(), json);
                }
                json.writeEndArray();
            } else {
                writeType(value, declaredType, json);
            }
        }

        /**
         * A lambda's own class name says nothing, so it is named by the type it was declared as.
         */
        private static void writeType(Object value, JavaType declaredType, JsonGenerator json) throws IOException {
            if (value == null) {
                json.writeNull();
                return;
            }
            Class<?> type = value.getClass().isSynthetic() && declaredType != null ? declaredType.getRawClass() : value.getClass();
            json.writeStartObject();
            json.writeStringField("javaType", type.getName());
            json.writeEndObject();
        }
    }

    private static final class SettingsOnly extends BeanSerializerModifier {
        @Override
        public List<BeanPropertyWriter> changeProperties(SerializationConfig config, BeanDescription description,
                                                         List<BeanPropertyWriter> properties) {
            properties.removeIf(property -> !isPlain(property.getType()) && !isField(property.getName(), description.getBeanClass()));
            if (ComponentsStoreSettings.class.isAssignableFrom(description.getBeanClass())) {
                properties.removeIf(property -> holdsComponents(property.getType()));
            }
            for (BeanPropertyWriter property : properties) {
                if (property.getAnnotation(Secret.class) != null) {
                    property.assignSerializer(new SecretSerializer());
                } else if (!isPlain(property.getType())) {
                    property.assignSerializer(new CodeSerializer(property.getType()));
                }
            }
            return properties;
        }

        /**
         * A getter computing its value is no setting. The case is ignored as Jackson names {@code getMBeanServer()}
         * {@code mbeanServer}.
         */
        private static boolean isField(String property, Class<?> settingsClass) {
            for (Class<?> type = settingsClass; type != null; type = type.getSuperclass()) {
                if (Stream.of(type.getDeclaredFields()).anyMatch(field -> field.getName().equalsIgnoreCase(property))) {
                    return true;
                }
            }
            return false;
        }

        private static boolean holdsComponents(JavaType type) {
            return ComponentSettings.class.isAssignableFrom(type.getRawClass())
                    || type.isContainerType() && holdsComponents(type.getContentType());
        }

        private static boolean isPlain(JavaType type) {
            if (type.isContainerType()) {
                return (type.getKeyType() == null || isPlain(type.getKeyType())) && isPlain(type.getContentType());
            }
            Class<?> raw = type.getRawClass();
            return SettingType.isScalar(raw) || raw.isPrimitive() || Number.class.isAssignableFrom(raw)
                    || CharSequence.class.isAssignableFrom(raw) || Temporal.class.isAssignableFrom(raw)
                    || raw == InetSocketAddress.class || raw == ObjectRef.class || ComponentSettings.class.isAssignableFrom(raw)
                    || raw.getSimpleName().endsWith("Settings");
        }
    }
}
