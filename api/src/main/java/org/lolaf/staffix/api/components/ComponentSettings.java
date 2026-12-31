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
import java.util.stream.Stream;

/**
 * Describes a {@link Component} and builds it.
 *
 * <p>The {@link ComponentFactory} registered for the settings class builds it, which is what lets an implementation be
 * swapped on the runtime classpath alone.
 *
 * @param <T> the component
 */
public interface ComponentSettings<T extends Component> extends InstanceIdSupplier {

    /**
     * The instance id a component gets when its configuration names none.
     */
    String DEFAULT_INSTANCE_ID = "default";

    /**
     * Tells what is wrong with these settings beyond what the annotations of {@code org.lolaf.staffix.api.metadata} can
     * say, such as two settings that exclude each other. The engine calls it before it creates any component, and only
     * when no annotation is broken, on the settings nested in these included. What needs the disk, the network or a
     * registered object is for the component to check.
     *
     * @return one message per problem, starting with the name of the setting and quoting no value that could be a secret,
     * as one from a placeholder could; empty, the default, when nothing is wrong
     */
    default List<String> validate() {
        return List.of();
    }

    /**
     * Builds the component these settings describe, without checking them: the engine does before it builds any.
     *
     * @param objects gives the objects the settings name; settings wrapping others pass it on to them
     * @return the new component
     * @throws IllegalArgumentException if a setting names an object that is not registered, or one of another type
     * @throws IllegalStateException    if no {@link ComponentFactory} on the classpath serves these settings
     */
    @SuppressWarnings("unchecked")
    default T instance(ObjectRegistry objects) {
        return (T) Factory.build(this, ComponentFactory.class, objects);
    }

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
