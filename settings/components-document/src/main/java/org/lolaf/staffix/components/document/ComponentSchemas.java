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
import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.settings.document.SecretNames;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Turns the schema of a component's settings, which its jar holds, into the schema of their document.
 */
@UtilityClass
class ComponentSchemas {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> SCALAR_TYPES = Set.of("string", "integer", "number", "boolean");
    private static final String PLACEHOLDER_PATTERN = ".*\\$\\{[^}]+}.*";
    private static final String JAVA_TYPE = "x-staffix-javaType";
    private static final String NULLABLE = "x-staffix-nullable";
    private static final String KIND = "x-staffix-kind";
    private static final String REF = "x-staffix-ref";
    private static final String OBJECTS = "x-staffix-objects";
    private static final String DEFINITIONS = "$defs";
    private static final String PROPERTIES = "properties";
    private static final String REQUIRED = "required";
    private static final String TYPE = "type";
    private static final String WRITE_ONLY = "writeOnly";
    private static final String STRING = "string";

    /**
     * @return the schema of the settings as their builder sees them, empty for a component built without metadata
     */
    static Optional<ObjectNode> ofSettings(Class<?> settingsClass) {
        String resource = "/META-INF/staffix/components/" + settingsClass.getName() + ".v1.schema.json";
        try (InputStream schema = settingsClass.getResourceAsStream(resource)) {
            return schema == null ? Optional.empty() : Optional.of((ObjectNode) JSON.readTree(schema));
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read " + resource, e);
        }
    }

    /**
     * @param type         what a document names the component by
     * @param placeholders whether a value may also be written as a {@code ${...}} placeholder, as in a file; without, the
     *                     schema suits a form
     */
    static Optional<ObjectNode> ofDocument(Class<?> settingsClass, String type, ComponentTypes types, boolean placeholders) {
        return ofSettings(settingsClass).map(schema -> {
            schema.put("$id", "staffix:component-document:" + settingsClass.getName() + ":v" + ComponentDocuments.CURRENT_SCHEMA_VERSION);
            describeObject(schema, types, placeholders);
            schema.path(DEFINITIONS).forEach(definition -> describeObject((ObjectNode) definition, types, placeholders));
            putHeader(schema, type);
            return schema;
        });
    }

    /**
     * @param schema a schema of the class, which is modified
     */
    static ObjectNode withObjects(ObjectNode schema, Class<?> settingsClass, BiFunction<Class<?>, Class<?>, List<ObjectRef<?>>> objectRefs) {
        for (JsonNode setting : schema.findParents(REF)) {
            ArrayNode objects = ((ObjectNode) setting).putArray(OBJECTS);
            for (ObjectRef<?> ref : objectRefs.apply(referencedClass(setting.get(REF).asText(), settingsClass), settingsClass)) {
                ObjectNode object = objects.addObject().put("name", ref.getName());
                if (ref.getDescription() != null) {
                    object.put("description", ref.getDescription());
                }
            }
        }
        return schema;
    }

    /**
     * @param name as the metadata writes it: with its type arguments, and a nested class after a dot
     */
    static Class<?> referencedClass(String name, Class<?> settingsClass) {
        String binaryName = name.replaceFirst("<.*", "");
        while (true) {
            try {
                return Class.forName(binaryName, false, settingsClass.getClassLoader());
            } catch (ClassNotFoundException e) {
                int dot = binaryName.lastIndexOf('.');
                if (dot < 0) {
                    throw new IllegalStateException("The metadata of " + settingsClass.getName() + " refers to the unknown " + name, e);
                }
                binaryName = binaryName.substring(0, dot) + '$' + binaryName.substring(dot + 1);
            }
        }
    }

    private static void putHeader(ObjectNode schema, String type) {
        ObjectNode properties = JsonNodeFactory.instance.objectNode();
        properties.putObject(ComponentDocuments.SCHEMA_VERSION).put(TYPE, "integer")
                .put("const", ComponentDocuments.CURRENT_SCHEMA_VERSION)
                .put("description", "The version of the document format");
        properties.putObject(ComponentDocuments.TYPE).put(TYPE, STRING).put("const", type)
                .put("description", "The component's settings class");
        properties.setAll((ObjectNode) schema.get(PROPERTIES));
        schema.set(PROPERTIES, properties);
        schema.withArray(REQUIRED).insert(0, ComponentDocuments.TYPE).insert(0, ComponentDocuments.SCHEMA_VERSION);
    }

    private static void describeObject(ObjectNode object, ComponentTypes types, boolean placeholders) {
        ObjectNode properties = (ObjectNode) object.get(PROPERTIES);
        if (properties == null) {
            return;
        }
        List<String> names = new ArrayList<>();
        properties.fieldNames().forEachRemaining(names::add);
        for (String name : names) {
            ObjectNode setting = (ObjectNode) properties.get(name);
            if (setting.has(JAVA_TYPE) && !setting.has(KIND)) {
                properties.remove(name);
            } else {
                markSecretByName(name, setting);
                properties.set(name, setting(setting, types, placeholders));
            }
        }
        object.put("additionalProperties", false);
    }

    /**
     * As {@link Setting#isSecret()} tells for a setting without {@code @Secret}, which the metadata does not mark.
     */
    private static void markSecretByName(String name, ObjectNode setting) {
        JsonNode values = setting.path("additionalProperties");
        if (SecretNames.looksSecret(name) && isText(setting)) {
            setting.put(WRITE_ONLY, true);
        } else if (SecretNames.holdsSecrets(name) && isText(values)) {
            ((ObjectNode) values).put(WRITE_ONLY, true);
        }
    }

    private static boolean isText(JsonNode setting) {
        return setting.path(TYPE).asText().equals(STRING) && !setting.has("format") && !setting.has("enum") && !setting.has(REF);
    }

    private static ObjectNode setting(ObjectNode setting, ComponentTypes types, boolean placeholders) {
        if (setting.has(JAVA_TYPE)) {
            return nestedComponent(setting, types);
        }
        for (String nested : List.of("items", "additionalProperties")) {
            if (setting.get(nested) instanceof ObjectNode) {
                setting.set(nested, setting((ObjectNode) setting.get(nested), types, placeholders));
            }
        }
        List<ObjectNode> alternatives = new ArrayList<>();
        if (placeholders && isWidenableScalar(setting)) {
            alternatives.add(JsonNodeFactory.instance.objectNode().put(TYPE, STRING).put("pattern", PLACEHOLDER_PATTERN)
                    .put("description", "A ${...} placeholder, resolved when the document is read"));
        }
        if (setting.has(NULLABLE)) {
            alternatives.add(JsonNodeFactory.instance.objectNode().put(TYPE, "null"));
        }
        return alternatives.isEmpty() ? setting : withAlternatives(setting, alternatives);
    }

    private static ObjectNode nestedComponent(ObjectNode setting, ComponentTypes types) {
        setting.remove(JAVA_TYPE);
        setting.put(TYPE, "object");
        setting.putArray(REQUIRED).add(ComponentDocuments.TYPE);
        ObjectNode type = setting.putObject(PROPERTIES).putObject(ComponentDocuments.TYPE).put(TYPE, STRING)
                .put("description", "The settings class of the component it holds, whose settings come beside it");
        types.names(setting.get(KIND).asText()).forEach(type.putArray("enum")::add);
        return setting;
    }

    /**
     * An enum keeps its exact declaration, so an editor completes it, as in the session settings schema.
     */
    private static boolean isWidenableScalar(ObjectNode setting) {
        JsonNode type = setting.path(TYPE);
        return SCALAR_TYPES.contains(type.asText()) && !setting.has("enum");
    }

    private static ObjectNode withAlternatives(ObjectNode setting, List<ObjectNode> alternatives) {
        ObjectNode widened = JsonNodeFactory.instance.objectNode();
        for (String annotation : List.of("description", "default", WRITE_ONLY, NULLABLE)) {
            if (setting.has(annotation)) {
                widened.set(annotation, setting.remove(annotation));
            }
        }
        widened.putArray("anyOf").add(setting).addAll(alternatives);
        return widened;
    }
}
