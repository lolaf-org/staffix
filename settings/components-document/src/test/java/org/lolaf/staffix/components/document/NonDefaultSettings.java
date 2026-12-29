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

import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManagerSettings;
import org.lolaf.staffix.stores.loggers.slf4j.Slf4jMessagesLoggerSettings;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Builds settings with every setting away from its default, so that a round trip shows any that is lost.
 */
@UtilityClass
class NonDefaultSettings {

    private static final Map<String, Class<?>> NESTED_COMPONENTS = Map.of("session-plugin", MicrometerMonitoringManagerSettings.class,
            "messages-logger", Slf4jMessagesLoggerSettings.class);

    static Object of(Class<?> settingsClass) {
        Object unset = Setting.unsetInstance(settingsClass);
        Method newBuilder = Setting.builderFactory(settingsClass);
        try {
            Object builder = newBuilder.invoke(null);
            for (Setting setting : Setting.of(settingsClass).values()) {
                setting.set(builder, otherThan(setting.getDefault(unset), setting.getType()));
            }
            return newBuilder.getReturnType().getMethod("build").invoke(builder);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException(settingsClass.getName(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(settingsClass.getName(), e);
        }
    }

    private static Object otherThan(Object value, Type type) {
        Class<?> raw = SettingType.raw(type);
        if (SettingType.isReference(raw)) {
            return ObjectRef.of("other", SettingType.raw(SettingType.argument(type, 0)));
        }
        if (SettingType.isCollection(type)) {
            Object element = otherThan(null, SettingType.argument(type, 0));
            return raw == Set.class ? Set.of(element) : List.of(element);
        }
        if (SettingType.isMap(type)) {
            return Map.of(otherThan(null, SettingType.argument(type, 0)), otherThan(null, SettingType.argument(type, 1)));
        }
        if (ComponentTypes.kindOf(raw).isPresent()) {
            return of(NESTED_COMPONENTS.get(ComponentTypes.kindOf(raw).get()));
        }
        return SettingType.isNestedSettings(raw) ? of(raw) : otherScalar(value, raw);
    }

    private static Object otherScalar(Object value, Class<?> type) {
        if (type.isEnum()) {
            return Stream.of(type.getEnumConstants()).filter(constant -> constant != value).findFirst().orElseThrow();
        }
        if (type == boolean.class) {
            return !(boolean) value;
        }
        if (type == int.class || type == Integer.class) {
            return value == null ? 7 : (int) value + 1;
        }
        if (type == long.class) {
            return (long) value + 1;
        }
        Map<Class<?>, Object> others = Map.of(String.class, "other", Character.class, '~', Double.class, 0.42,
                Duration.class, Duration.ofMillis(1234), URI.class, URI.create("http://other:9093/path"));
        if (!others.containsKey(type)) {
            throw new IllegalArgumentException("Add another value of a " + type);
        }
        return others.get(type);
    }
}
