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

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.metadata.Secret;
import org.lolaf.staffix.settings.document.SecretNames;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * A field of a settings class that its builder sets.
 */
@Getter(AccessLevel.PACKAGE)
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
final class Setting {

    private final Type type;
    private final boolean secret;
    private final boolean nullable;
    @Getter(AccessLevel.NONE)
    private final Field field;
    @Getter(AccessLevel.NONE)
    private final Method setter;

    /**
     * @return the settings of a class by name, those of its parents first, as its schema lists them
     */
    static Map<String, Setting> of(Class<?> settingsClass) {
        Class<?> builderClass = builderFactory(settingsClass).getReturnType();
        Map<String, Setting> settings = new LinkedHashMap<>();
        Deque<Class<?>> hierarchy = new ArrayDeque<>();
        for (Class<?> type = settingsClass; type != null; type = type.getSuperclass()) {
            hierarchy.push(type);
        }
        hierarchy.stream().flatMap(type -> Stream.of(type.getDeclaredFields())).forEach(field ->
                Stream.of(builderClass.getMethods())
                        .filter(method -> method.getName().equals(field.getName()) && method.getParameterCount() == 1
                                && method.getParameterTypes()[0].isAssignableFrom(field.getType()))
                        .findFirst()
                        .ifPresent(setter -> settings.put(field.getName(), new Setting(field.getGenericType(),
                                isSecret(field),
                                field.getAnnotatedType().isAnnotationPresent(Nullable.class), field, setter))));
        return settings;
    }

    private static boolean isSecret(Field field) {
        return field.isAnnotationPresent(Secret.class)
                || field.getType() == String.class && SecretNames.looksSecret(field.getName())
                || field.getType() == Map.class && SecretNames.holdsSecrets(field.getName());
    }

    static Method builderFactory(Class<?> settingsClass) {
        try {
            return settingsClass.getMethod("builder");
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(settingsClass.getName() + " has no public static builder() method", e);
        }
    }

    /**
     * @return settings built with nothing set, null when their builder refuses it
     */
    static @Nullable Object unsetInstance(Class<?> settingsClass) {
        Method newBuilder = builderFactory(settingsClass);
        try {
            return newBuilder.getReturnType().getMethod("build").invoke(newBuilder.invoke(null));
        } catch (InvocationTargetException e) {
            return null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(settingsClass.getName() + " has no usable builder", e);
        }
    }

    /**
     * @param unset what {@link #unsetInstance} gives; without it, only the default of a Lombok builder is known
     * @return the value when it is not set, null when it has none
     */
    @Nullable Object getDefault(@Nullable Object unset) {
        if (unset != null) {
            return get(unset);
        }
        try {
            Method lombokDefault = field.getDeclaringClass().getDeclaredMethod("$default$" + field.getName());
            lombokDefault.setAccessible(true);
            return lombokDefault.invoke(null);
        } catch (NoSuchMethodException e) {
            return null;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to read the default of " + field, e);
        }
    }

    @Nullable Object get(Object settings) {
        try {
            field.setAccessible(true);
            return field.get(settings);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Unable to read " + field, e);
        }
    }

    void set(Object builder, @Nullable Object value) throws InvocationTargetException, IllegalAccessException {
        setter.invoke(builder, value);
    }
}
