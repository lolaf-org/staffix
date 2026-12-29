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
package org.lolaf.staffix.tracing.otlp.sender;

import lombok.experimental.UtilityClass;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.ObjectRef;

import java.util.Map;
import java.util.Optional;

/**
 * What the HTTP and gRPC sender providers share. Public only for the gRPC one, which is in a module of its own.
 */
@UtilityClass
public class SenderFactories {

    /**
     * Instantiates the sender factory a system property names.
     *
     * @param property the property holding the name of a class with a public no-argument constructor
     * @param type     what the class must be
     * @return empty when the property is not set
     * @throws IllegalStateException if the property names something else
     */
    public static <F> Optional<F> namedBy(String property, Class<F> type) {
        String className = System.getProperty(property);
        if (className == null || className.isBlank()) {
            return Optional.empty();
        }
        Object factory;
        try {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            factory = Class.forName(className.trim(), true, loader == null ? SenderFactories.class.getClassLoader() : loader)
                    .getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException(property + " names " + className
                    + ", which could not be instantiated. It must be on the classpath and have a public"
                    + " no-argument constructor.", e);
        }
        if (!type.isInstance(factory)) {
            throw new IllegalStateException(property + " names " + className + ", which is a "
                    + factory.getClass().getName() + " rather than a " + type.getName());
        }
        return Optional.of(type.cast(factory));
    }

    /**
     * Registers an object the exporter was given, for the sender's settings to name it.
     *
     * @param objects where to register it
     * @param name    the name to give it
     * @param type    what the setting needs it to be
     * @param object  null when the exporter was given none
     * @return the setting's value, null without an object
     */
    public static <T> @Nullable ObjectRef<T> register(Map<String, Object> objects, String name, Class<T> type, @Nullable T object) {
        if (object == null) {
            return null;
        }
        objects.put(name, object);
        return ObjectRef.of(name, type);
    }
}
