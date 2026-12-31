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
package org.lolaf.staffix.buildtools.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.metadata.*;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Writes the constraint annotations of a setting as JSON Schema keywords, or as {@code x-staffix-} ones where JSON Schema
 * has none: a bound on a duration, a power of two.
 */
@UtilityClass
public class ConstraintKeywords {

    public static final String DURATION_MINIMUM = "x-staffix-minimum";
    public static final String DURATION_EXCLUSIVE_MINIMUM = "x-staffix-exclusiveMinimum";
    public static final String POWER_OF_TWO = "x-staffix-powerOfTwo";

    private static final String EXCLUSIVE_MINIMUM = "exclusiveMinimum";
    private static final String MINIMUM = "minimum";
    private static final String ENUM = "enum";
    private static final String NOT_BLANK = "\\S";
    private static final String HTTP_URL = "^https?://[^\\s/]\\S*$";
    private static final List<String> KEYWORDS = List.of(MINIMUM, EXCLUSIVE_MINIMUM, "maximum", "minLength", "minItems",
            "minProperties", "multipleOf", ENUM, DURATION_MINIMUM, DURATION_EXCLUSIVE_MINIMUM, POWER_OF_TWO);

    /**
     * @param property the setting's schema, which gets the keywords
     * @param field    the setting
     */
    public static void put(ObjectNode property, Field field) {
        for (Annotation annotation : field.getAnnotations()) {
            put(property, field, annotation);
        }
    }

    private static void put(ObjectNode property, Field field, Annotation annotation) {
        if (isA(annotation, Positive.class)) {
            putZeroBound(property, field, EXCLUSIVE_MINIMUM, DURATION_EXCLUSIVE_MINIMUM);
        } else if (isA(annotation, PositiveOrZero.class)) {
            putZeroBound(property, field, MINIMUM, DURATION_MINIMUM);
        } else if (isA(annotation, Min.class)) {
            property.put(MINIMUM, (Long) value(annotation, "value"));
        } else if (isA(annotation, Max.class)) {
            property.put("maximum", (Long) value(annotation, "value"));
        } else if (isA(annotation, PowerOfTwo.class)) {
            property.put(POWER_OF_TWO, true);
        } else if (isA(annotation, MultipleOf.class)) {
            property.put("multipleOf", (Long) value(annotation, "value"));
        } else if (isA(annotation, OneOf.class)) {
            putConstants(property, field, (String[]) value(annotation, "value"));
        } else if (isA(annotation, NotBlank.class)) {
            property.put("minLength", 1).put("pattern", NOT_BLANK);
        } else if (isA(annotation, NotEmpty.class)) {
            property.put("array".equals(property.path("type").asText()) ? "minItems" : "minProperties", 1);
        } else if (isA(annotation, Pattern.class)) {
            property.put("pattern", "^(?:" + value(annotation, "regexp") + ")$");
        } else if (isA(annotation, HttpUrl.class)) {
            (property.has("items") ? (ObjectNode) property.get("items") : property).put("pattern", HTTP_URL);
        }
    }

    private static boolean isA(Annotation annotation, Class<? extends Annotation> type) {
        return annotation.annotationType().getName().equals(type.getName());
    }

    private static void putZeroBound(ObjectNode property, Field field, String keyword, String durationKeyword) {
        if (field.getType() == Duration.class) {
            property.put(durationKeyword, Duration.ZERO.toString());
        } else {
            property.put(keyword, 0);
        }
    }

    private static void putConstants(ObjectNode property, Field field, String[] accepted) {
        Set<String> constants = Stream.of(field.getType().getEnumConstants()).map(constant -> ((Enum<?>) constant).name())
                .collect(Collectors.toSet());
        ArrayNode names = property.putArray(ENUM);
        for (String name : accepted) {
            if (!constants.contains(name)) {
                throw new IllegalStateException("@OneOf names " + name + " on " + field + ", which is no constant of its enum");
            }
            names.add(name);
        }
    }

    /**
     * Copies the constraints of the setting a property fills, which has its name, so they are declared once. A name the
     * component gives to settings with different constraints copies none.
     */
    public static void copyFromSetting(ObjectNode property, String settingName, JsonNode componentSchema) {
        List<ObjectNode> settings = new ArrayList<>();
        Stream.concat(Stream.of(componentSchema), stream(componentSchema.path("$defs")))
                .map(object -> object.path("properties").path(settingName))
                .filter(JsonNode::isObject)
                .filter(setting -> setting.path("type").equals(property.path("type"))
                        && setting.path("format").equals(property.path("format"))
                        && hasConstantsOf(property, setting))
                .map(setting -> constraints((ObjectNode) setting))
                .distinct()
                .forEach(settings::add);
        if (settings.size() == 1) {
            property.setAll(settings.get(0));
        }
    }

    private static boolean hasConstantsOf(ObjectNode property, JsonNode setting) {
        Set<JsonNode> constants = stream(property.path(ENUM)).collect(Collectors.toSet());
        return stream(setting.path(ENUM)).allMatch(constants::contains);
    }

    private static ObjectNode constraints(ObjectNode setting) {
        ObjectNode constraints = JsonNodeFactory.instance.objectNode();
        KEYWORDS.stream().filter(setting::has).forEach(keyword -> constraints.set(keyword, setting.get(keyword)));
        if (!setting.has("format") && setting.has("pattern")) {
            constraints.set("pattern", setting.get("pattern"));
        }
        return constraints;
    }

    private static Stream<JsonNode> stream(JsonNode object) {
        List<JsonNode> values = new ArrayList<>();
        object.forEach(values::add);
        return values.stream();
    }

    private static Object value(Annotation annotation, String attribute) {
        try {
            return annotation.annotationType().getMethod(attribute).invoke(annotation);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to read " + attribute + " of " + annotation, e);
        }
    }
}
