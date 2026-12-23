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
import org.lolaf.staffix.api.metadata.Secret;
import org.lolaf.staffix.api.metadata.SharedInstance;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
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
    private final boolean sharedInstance;
    @Getter(AccessLevel.NONE)
    private final Method setter;

    /**
     * @return the settings of a class by name, its parents' included
     */
    static Map<String, Setting> of(Class<?> settingsClass) {
        Class<?> builderClass = builderFactory(settingsClass).getReturnType();
        Map<String, Setting> settings = new LinkedHashMap<>();
        for (Class<?> type = settingsClass; type != null; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                Stream.of(builderClass.getMethods())
                        .filter(method -> method.getName().equals(field.getName()) && method.getParameterCount() == 1
                                && method.getParameterTypes()[0].isAssignableFrom(field.getType()))
                        .findFirst()
                        .ifPresent(setter -> settings.putIfAbsent(field.getName(), new Setting(field.getGenericType(),
                                field.isAnnotationPresent(Secret.class), field.isAnnotationPresent(SharedInstance.class), setter)));
            }
        }
        return settings;
    }

    static Method builderFactory(Class<?> settingsClass) {
        try {
            return settingsClass.getMethod("builder");
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(settingsClass.getName() + " has no public static builder() method", e);
        }
    }

    void set(Object builder, Object value) throws InvocationTargetException, IllegalAccessException {
        setter.invoke(builder, value);
    }
}
