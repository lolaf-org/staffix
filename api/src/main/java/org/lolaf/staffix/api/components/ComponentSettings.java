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
package org.lolaf.staffix.api.components;

import org.lolaf.staffix.api.Factory;
import org.lolaf.staffix.api.InstanceIdSupplier;
import org.lolaf.staffix.api.ObjectRegistry;

import java.util.List;
import java.util.ServiceLoader;

/**
 * Describes a {@link Component} and builds it.
 *
 * <p>{@link #getSpiInstance(Object, Class, ObjectRegistry)} is the lookup every settings class goes through: it walks the
 * {@link java.util.ServiceLoader} for the given {@link Factory} SPI and takes the one whose settings class matches,
 * which is what lets an implementation be swapped on the runtime classpath alone.
 *
 * @param <T> the component
 */
public interface ComponentSettings<T extends Component> extends InstanceIdSupplier {

    /**
     * The instance id a component gets when its configuration names none.
     */
    String DEFAULT_INSTANCE_ID = "default";

    /**
     * Builds the component the settings describe, through the first factory of the SPI whose settings class matches.
     *
     * @throws IllegalStateException if no implementation on the classpath serves these settings
     */
    static <I, F extends Factory<I, S>, S> I getSpiInstance(S settings, Class<F> spiClass, ObjectRegistry objects) {
        for (ServiceLoader<F> loader : List.of(ServiceLoader.load(spiClass), ServiceLoader.load(spiClass, spiClass.getClassLoader()))) {
            for (F instance : loader) {
                if (instance.getSettingsClass().equals(settings.getClass())) {
                    return instance.newInstance(settings, objects);
                }
            }
        }
        throw new IllegalStateException("Unable to find any SPI instance for target settings class " + settings.getClass());
    }

    /**
     * Builds the component these settings describe.
     *
     * @param objects gives the objects the settings name; settings wrapping others pass it on to them
     * @return the new component
     * @throws IllegalArgumentException if a setting names an object that is not registered, or one of another type
     */
    T instance(ObjectRegistry objects);

    /**
     * Builds the component of settings that name no object.
     *
     * @return the new component
     * @throws IllegalArgumentException if a setting names an object
     */
    default T instance() {
        return instance(ObjectRegistry.empty());
    }
}