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

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Map;

/**
 * Completes settings with default ones of the same class: nested settings are merged field by field, maps key by key, and
 * lists are concatenated.
 */
@UtilityClass
public class ObjectMerger {

    /**
     * Gives {@code targetInstance} the values it leaves null, changing it in place.
     *
     * @param defaultInstance the default values, left as they are
     * @param targetInstance  the settings to complete
     * @param <T>             the class of both
     * @return {@code targetInstance}
     * @throws IllegalArgumentException if either is null, or they are not of the same class
     */
    public static <T> T merge(T defaultInstance, T targetInstance) {

        if (defaultInstance == null || targetInstance == null) {
            throw new IllegalArgumentException("Both instances must be non-null");
        }

        if (!defaultInstance.getClass().equals(targetInstance.getClass())) {
            throw new IllegalArgumentException(
                    "Objects must be of the same class. Got: " +
                            defaultInstance.getClass() + " and " + targetInstance.getClass()
            );
        }

        try {
            mergeFields(defaultInstance, targetInstance, defaultInstance.getClass());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Unable to merge " + defaultInstance.getClass().getName() + " with its defaults", e);
        }
        return targetInstance;
    }

    /**
     * Recursively merges fields, including inherited fields from superclasses.
     */
    private static void mergeFields(Object defaultInstance, Object targetInstance, Class<?> clazz)
            throws IllegalAccessException {

        if (clazz == null || clazz == Object.class) {
            return;
        }
        // Process fields declared in this class
        for (Field field : clazz.getDeclaredFields()) {
            // Skip static and final fields
            if (Modifier.isStatic(field.getModifiers()) ||
                    Modifier.isFinal(field.getModifiers())) {
                continue;
            }
            field.setAccessible(true);

            Object defaultValue = field.get(defaultInstance);
            Object targetValue = field.get(targetInstance);
            // If target field is null and default field is not null, copy the value
            if (targetValue == null && defaultValue != null) {
                if (!isNestedSettings(field.getType())) {
                    field.set(targetInstance, defaultValue);
                } else {
                    // For complex objects, create a deep copy to avoid shared references
                    try {
                        Object copiedValue = deepCopy(defaultValue);
                        field.set(targetInstance, copiedValue);
                    } catch (Exception e) {
                        // If deep copy fails, fall back to direct assignment
                        field.set(targetInstance, defaultValue);
                    }
                }
            }
            // If both are non-null and the field is a map, add the default entries the target does not have
            else if (defaultValue != null && targetValue instanceof Map) {
                Map mapTarget = (Map) targetValue;
                Map<?, ?> mapDefault = (Map<?, ?>) defaultValue;
                mapDefault.forEach(mapTarget::putIfAbsent);
            }
            // If both are non-null and the field is a collection merge collection data
            else if (defaultValue != null && targetValue instanceof Collection) {
                Collection collectionTarget = (Collection) targetValue;
                Collection collectionDefault = (Collection) defaultValue;
                collectionTarget.addAll(collectionDefault);

            }
            // If both are non-null and the field is a complex object, merge recursively
            else if (targetValue != null && defaultValue != null && isNestedSettings(field.getType())) {
                mergeFields(defaultValue, targetValue, field.getType());
            }
        }
        // Process fields from superclass
        mergeFields(defaultInstance, targetInstance, clazz.getSuperclass());
    }

    /**
     * Creates a deep copy of an object using reflection.
     */
    private static Object deepCopy(Object source) throws Exception {
        if (source == null) {
            return null;
        }

        Class<?> clazz = source.getClass();
        Object copy = clazz.getDeclaredConstructor().newInstance();
        copyAllFields(source, copy, clazz);
        return copy;
    }

    /**
     * Copies all fields from source to destination, including superclass fields.
     */
    private static void copyAllFields(Object source, Object destination, Class<?> clazz)
            throws IllegalAccessException {

        if (clazz == null || clazz == Object.class) {
            return;
        }
        for (Field field : clazz.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) ||
                    Modifier.isFinal(field.getModifiers())) {
                continue;
            }

            field.setAccessible(true);
            Object value = field.get(source);
            if (value != null && isNestedSettings(field.getType())) {
                try {
                    value = deepCopy(value);
                } catch (Exception e) {
                    // If deep copy fails, use the original reference
                }
            }
            field.set(destination, value);
        }
        copyAllFields(source, destination, clazz.getSuperclass());
    }

    private static boolean isNestedSettings(Class<?> type) {
        // the JDK's own types, such as TimeZone, are values: an application's JVM does not open their fields
        return !type.isPrimitive() && !type.isEnum() && !type.isArray() && !type.getName().startsWith("java.");
    }
}
