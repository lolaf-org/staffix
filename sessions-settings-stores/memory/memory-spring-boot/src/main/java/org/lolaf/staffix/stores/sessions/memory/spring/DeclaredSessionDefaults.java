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
package org.lolaf.staffix.stores.sessions.memory.spring;

import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.FixSessionSettingsBuilder;
import org.lolaf.staffix.spring.boot.spi.ForComponents;
import org.lolaf.staffix.stores.sessions.memory.FixSessionSettingsDefaults;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.springframework.beans.BeanWrapper;
import org.springframework.beans.PropertyAccessorFactory;
import org.springframework.context.annotation.Description;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The {@code defaults} properties of one store, registered as a bean for the store's settings to name.
 *
 * <p>The sessions declared in properties are left as they are: they were given the defaults before their settings were built.
 * Built settings no longer tell what was set from what was not, so any other session gets a default wherever it holds the
 * engine's own, and the entries its maps lack.
 */
@Description("The defaults declared in the application's properties")
@ForComponents(MemorySessionsSettingsStoreSettings.class)
class DeclaredSessionDefaults implements FixSessionSettingsDefaults {

    private final FixSessionSettingsProps defaults;
    private final List<FixSessionSettings> declaredInProperties;

    DeclaredSessionDefaults(FixSessionSettingsProps defaults, List<FixSessionSettings> declaredInProperties) {
        this.defaults = defaults;
        this.declaredInProperties = declaredInProperties;
    }

    @Override
    public FixSessionSettingsBuilder<?, ?> apply(FixSessionSettings declared, FixSessionSettingsBuilder<?, ?> builder) {
        if (declaredInProperties.stream().anyMatch(session -> isSameSession(session, declared))) {
            return builder;
        }
        BeanWrapper own = PropertyAccessorFactory.forBeanPropertyAccess(declared);
        BeanWrapper engineDefaults = PropertyAccessorFactory.forBeanPropertyAccess(unsetSession(declared).build());
        BeanWrapper storeDefaults = PropertyAccessorFactory.forBeanPropertyAccess(FixSessionSettingsMapper.applyTo(defaults, unsetSession(declared)).build());
        Arrays.stream(FixSessionSettingsBuilder.class.getMethods())
                .filter(setter -> setter.getParameterCount() == 1 && own.isReadableProperty(setter.getName()))
                .filter(setter -> !isSameValue(setter, storeDefaults, engineDefaults))
                .forEach(setter -> {
                    Object storeDefault = storeDefaults.getPropertyValue(setter.getName());
                    if (storeDefault instanceof Map) {
                        ReflectionUtils.invokeMethod(setter, builder, completed((Map<?, ?>) own.getPropertyValue(setter.getName()), (Map<?, ?>) storeDefault));
                    } else if (isSameValue(setter, own, engineDefaults)) {
                        ReflectionUtils.invokeMethod(setter, builder, storeDefault);
                    }
                });
        return builder;
    }

    private static Map<Object, Object> completed(Map<?, ?> own, Map<?, ?> defaults) {
        Map<Object, Object> completed = new LinkedHashMap<>(defaults);
        completed.putAll(own);
        return completed;
    }

    private static boolean isSameSession(FixSessionSettings one, FixSessionSettings other) {
        return one.getFixSessionId().equals(other.getFixSessionId()) && one.getFixSessionType() == other.getFixSessionType();
    }

    private static FixSessionSettingsBuilder<?, ?> unsetSession(FixSessionSettings session) {
        return FixSessionSettings.builder().fixSessionId(session.getFixSessionId()).fixSessionType(session.getFixSessionType());
    }

    private static boolean isSameValue(Method setter, BeanWrapper one, BeanWrapper other) {
        return Objects.equals(one.getPropertyValue(setter.getName()), other.getPropertyValue(setter.getName()));
    }
}
