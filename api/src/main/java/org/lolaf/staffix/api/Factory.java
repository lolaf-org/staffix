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
package org.lolaf.staffix.api;

import java.util.List;
import java.util.ServiceLoader;

/**
 * How a settings object becomes the thing it configures. Implementations are found through {@link java.util.ServiceLoader},
 * and {@link #getSettingsClass()} is what the lookup matches on, so a settings class chooses its implementation
 * without the caller naming one.
 *
 * <p>That indirection is the reason an application depends on {@code staffix-api} at compile time and on an
 * implementation module only at runtime.
 *
 * @param <T> what is built
 * @param <S> the settings that describe it
 */
public interface Factory<T, S> {

    /**
     * Builds through the first registered factory whose settings class is the settings' own.
     *
     * @param settings what to build
     * @param spiClass the kind of factory to look for
     * @param objects  gives the objects the settings name with an {@link ObjectRef}
     * @param <T>      what is built
     * @param <S>      the settings that describe it
     * @param <F>      the kind of factory
     * @return the new instance
     * @throws IllegalStateException if no implementation on the classpath serves these settings
     */
    static <T, S, F extends Factory<T, S>> T build(S settings, Class<F> spiClass, ObjectRegistry objects) {
        for (ServiceLoader<F> loader : List.of(ServiceLoader.load(spiClass), ServiceLoader.load(spiClass, spiClass.getClassLoader()))) {
            for (F factory : loader) {
                if (factory.getSettingsClass().equals(settings.getClass())) {
                    return factory.newInstance(settings, objects);
                }
            }
        }
        throw new IllegalStateException("Unable to find any SPI instance for target settings class " + settings.getClass());
    }

    /**
     * The settings class this factory builds from. The lookup matches it exactly, so a subclass of it needs a factory
     * of its own.
     */
    Class<S> getSettingsClass();

    /**
     * Builds a new instance from the settings.
     *
     * @param settings what to build
     * @param objects  gives the objects the settings name with an {@link ObjectRef}
     * @return the new instance
     */
    T newInstance(S settings, ObjectRegistry objects);
}
