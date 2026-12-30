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
import org.lolaf.staffix.api.metadata.ComponentKind;

import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.stream.Stream;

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

    /**
     * Finds the kind of component a type holds the settings of, which one of its supertypes declares.
     *
     * @param type a settings class, or any other type
     * @return the kind, empty when the type holds no component's settings
     */
    static Optional<ComponentKind> kindOf(Class<?> type) {
        ComponentKind kind = type.getAnnotation(ComponentKind.class);
        if (kind != null) {
            return Optional.of(kind);
        }
        return Stream.concat(Stream.ofNullable(type.getSuperclass()), Stream.of(type.getInterfaces()))
                .map(ComponentSettings::kindOf)
                .flatMap(Optional::stream)
                .findFirst();
    }

    /**
     * Gives the kind of the component, such as {@code messages-store}.
     *
     * @throws IllegalArgumentException when no supertype declares one
     */
    default String kind() {
        return kindOf(getClass()).map(ComponentKind::value).orElseThrow(() ->
                new IllegalArgumentException(getClass().getName() + " is not the settings class of a component"));
    }

    /**
     * Names the component for a log or an error, such as {@code messages-store 'default'}.
     *
     * @throws IllegalArgumentException as for {@link #kind()}
     */
    default String describe() {
        return kind() + " '" + getInstanceId() + "'";
    }

    /**
     * Tells whether both describe the same component, one replacing the other.
     *
     * @param other the settings to compare these with
     * @return true when both have the same kind and instance id
     */
    default boolean isSameComponent(ComponentSettings<?> other) {
        return getInstanceId().equals(other.getInstanceId()) && kindOf(getClass()).equals(kindOf(other.getClass()));
    }
}
