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
package org.lolaf.staffix.settings.constraints;

import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.metadata.Max;
import org.lolaf.staffix.api.metadata.Min;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.NotEmpty;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.metadata.Pattern;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.api.metadata.PowerOfTwo;
import org.lolaf.staffix.api.metadata.Secret;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Checks settings, and the settings nested in them, against the constraints of {@code org.lolaf.staffix.api.metadata} their
 * fields declare.
 */
@UtilityClass
public class SettingsConstraints {

    /**
     * @param settings an object with a builder, of a component or of a session
     * @return what breaks a constraint, one message per setting naming it by its path; empty when nothing does
     */
    public static List<String> violations(Object settings) {
        List<String> violations = new ArrayList<>();
        checkFields(settings, "", Collections.newSetFromMap(new IdentityHashMap<>()), violations);
        return violations;
    }

    private static void checkFields(Object settings, String path, Set<Object> visited, List<String> violations) {
        if (!visited.add(settings)) {
            return;
        }
        for (Class<?> type = settings.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !field.trySetAccessible()) {
                    continue;
                }
                Object value = read(field, settings);
                String name = path + field.getName();
                String broken = brokenConstraint(field, value);
                if (broken != null) {
                    violations.add(name + " must " + broken
                            + (value == null || field.isAnnotationPresent(Secret.class) ? "" : ", got " + describe(value)));
                }
                nestedSettings(value, name).forEach((nestedName, nested) -> checkFields(nested, nestedName + ".", visited, violations));
            }
        }
    }

    private static Object read(Field field, Object settings) {
        try {
            return field.get(settings);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Unable to read " + field, e);
        }
    }

    private static Map<String, Object> nestedSettings(Object value, String name) {
        Map<String, Object> nested = new LinkedHashMap<>();
        if (value instanceof Collection) {
            int index = 0;
            for (Object element : (Collection<?>) value) {
                nested.put(name + "[" + index++ + "]", element);
            }
        } else if (value instanceof Map) {
            ((Map<?, ?>) value).forEach((key, element) -> nested.put(name + "." + key, element));
        } else {
            nested.put(name, value);
        }
        nested.values().removeIf(element -> !isSettings(element));
        return nested;
    }

    /**
     * What a component is given that is not settings, such as a data source, is never looked into.
     */
    private static boolean isSettings(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof InstanceProvider) {
            return true;
        }
        try {
            return Modifier.isStatic(value.getClass().getMethod("builder").getModifiers());
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static String brokenConstraint(Field field, Object value) {
        if (field.isAnnotationPresent(NotNull.class) && value == null) {
            return "be set";
        }
        if (field.isAnnotationPresent(NotBlank.class) && (value == null || value.toString().isBlank())) {
            return "be set";
        }
        if (field.isAnnotationPresent(NotEmpty.class) && isEmpty(value)) {
            return "hold at least one element";
        }
        if (value == null) {
            return null;
        }
        if (field.isAnnotationPresent(Positive.class) && sign(field, value) <= 0) {
            return "be positive";
        }
        if (field.isAnnotationPresent(PositiveOrZero.class) && sign(field, value) < 0) {
            return "not be negative";
        }
        Min min = field.getAnnotation(Min.class);
        if (min != null && integer(field, value) < min.value()) {
            return "be at least " + min.value();
        }
        Max max = field.getAnnotation(Max.class);
        if (max != null && integer(field, value) > max.value()) {
            return "be at most " + max.value();
        }
        if (field.isAnnotationPresent(PowerOfTwo.class)
                && (integer(field, value) < 1 || Long.bitCount(integer(field, value)) != 1)) {
            return "be a power of two";
        }
        Pattern pattern = field.getAnnotation(Pattern.class);
        if (pattern != null && !value.toString().matches(pattern.regexp())) {
            return "match " + pattern.regexp();
        }
        return null;
    }

    private static boolean isEmpty(Object value) {
        return value == null || (value instanceof Map ? ((Map<?, ?>) value).isEmpty() : ((Collection<?>) value).isEmpty());
    }

    private static int sign(Field field, Object value) {
        if (value instanceof Duration) {
            Duration duration = (Duration) value;
            return duration.isZero() ? 0 : duration.isNegative() ? -1 : 1;
        }
        if (value instanceof Double || value instanceof Float) {
            return (int) Math.signum(((Number) value).doubleValue());
        }
        return Long.signum(integer(field, value));
    }

    private static long integer(Field field, Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        throw new IllegalStateException("A numeric constraint is declared on " + field + ", which is not a number");
    }

    private static String describe(Object value) {
        return value instanceof String ? "'" + value + "'" : String.valueOf(value);
    }
}
