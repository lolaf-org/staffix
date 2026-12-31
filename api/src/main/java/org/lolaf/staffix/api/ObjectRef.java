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

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.components.ComponentSettings;

import java.util.Set;

/**
 * Names an object that a component's settings cannot hold as data, such as a {@code DataSource} or an executor. The
 * object itself is registered on the engine, and the component's {@link Factory} gets it from the
 * {@link ObjectRegistry}.
 *
 * <p>Two references are equal when they have the same name and type: a description and target components are only known to
 * the registry, as settings read from a document hold the name alone. See {@link ObjectRegistry#describe}.
 *
 * @param <T> the type of the object
 */
@Value
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class ObjectRef<T> {

    String name;
    Class<T> type;
    /**
     * Tells an operator what the object is, null when only its name does.
     */
    @EqualsAndHashCode.Exclude
    @Nullable String description;
    /**
     * The settings classes of the components whose settings may name the object, empty for all of them.
     */
    @EqualsAndHashCode.Exclude
    Set<Class<?>> components;

    /**
     * @param name the name the object is registered by, unique among all of the engine's objects whatever their type
     * @param type what the setting needs the object to be; the object may be of a subtype
     * @throws IllegalArgumentException if the name is blank
     */
    public static <T> ObjectRef<T> of(String name, Class<T> type) {
        if (name.isBlank()) {
            throw new IllegalArgumentException("The name of a " + type.getSimpleName() + " must not be blank");
        }
        return new ObjectRef<>(name, type, null, Set.of());
    }

    /**
     * Tells what the object is, for a tool to show beside its name.
     *
     * @param description a few words, such as the database a data source connects to
     * @return a copy of this reference with that description
     */
    public ObjectRef<T> describedAs(String description) {
        return new ObjectRef<>(name, type, description, components);
    }

    /**
     * Keeps the object for some components: the engine refuses the settings of another one that name it. Without this, any
     * component's settings may.
     *
     * @param settingsClasses the components' settings classes, or an interface of theirs for every component of a kind, such
     *                        as {@code FixMessagesStoreSettings}
     * @return a copy of this reference for these components only
     * @throws IllegalArgumentException if one is not the settings class of a component
     */
    public ObjectRef<T> forComponents(Class<?>... settingsClasses) {
        for (Class<?> settingsClass : settingsClasses) {
            if (!ComponentSettings.class.isAssignableFrom(settingsClass)) {
                throw new IllegalArgumentException("'" + name + "' cannot be for " + settingsClass.getName()
                        + ", which is not the settings class of a component");
            }
        }
        return new ObjectRef<>(name, type, description, Set.of(settingsClasses));
    }

    /**
     * Whether a component's settings may name the object.
     *
     * @param settingsClass the component's settings class
     * @return true if the object is for that component, or for all of them
     */
    public boolean isFor(Class<?> settingsClass) {
        return components.isEmpty() || components.stream().anyMatch(component -> component.isAssignableFrom(settingsClass));
    }

    ObjectRef<T> describedLike(ObjectRef<?> registered) {
        return new ObjectRef<>(name, type, registered.description, registered.components);
    }
}
