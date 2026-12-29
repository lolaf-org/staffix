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

import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The objects that components' settings name with an {@link ObjectRef}: those registered on the engine, or an application
 * context's beans.
 */
public interface ObjectRegistry {

    /**
     * Holds nothing, for settings that name no object.
     *
     * @return an empty registry
     */
    static ObjectRegistry empty() {
        return of(Map.of());
    }

    /**
     * Holds the objects of a map, which any component's settings may name.
     *
     * @param objects the objects by name, copied
     * @return a registry of these objects only
     */
    static ObjectRegistry of(Map<String, ?> objects) {
        return ofRefs(objects.entrySet().stream()
                .collect(Collectors.toMap(entry -> ObjectRef.of(entry.getKey(), Object.class), Map.Entry::getValue)));
    }

    /**
     * Holds the objects of a map, with their descriptions and the components they are for.
     *
     * @param objects the objects by reference, copied
     * @return a registry of these objects only
     * @throws IllegalArgumentException if two references have the same name
     */
    static ObjectRegistry ofRefs(Map<? extends ObjectRef<?>, ?> objects) {
        Map<String, ObjectRef<?>> refs = new HashMap<>();
        Map<String, Object> byName = new HashMap<>();
        objects.forEach((ref, object) -> {
            if (refs.put(ref.getName(), ref) != null) {
                throw new IllegalArgumentException("Two objects are registered as '" + ref.getName() + "'");
            }
            byName.put(ref.getName(), Objects.requireNonNull(object, ref.getName()));
        });
        return new ObjectRegistry() {

            @Override
            public Optional<Object> find(String name) {
                return Optional.ofNullable(byName.get(name));
            }

            @Override
            public Set<String> getNames(Class<?> type) {
                return byName.entrySet().stream()
                        .filter(entry -> type.isInstance(entry.getValue()))
                        .map(Map.Entry::getKey)
                        .collect(Collectors.toSet());
            }

            @Override
            public <T> ObjectRef<T> describe(ObjectRef<T> ref) {
                ObjectRef<?> registered = refs.get(ref.getName());
                return registered == null ? ref : ref.describedLike(registered);
            }
        };
    }

    /**
     * Looks an object up by its name only.
     *
     * @param name the name it is registered by
     * @return the object, empty when nothing has that name
     */
    Optional<Object> find(String name);

    /**
     * Lists what a setting may name, for a form or an error message.
     *
     * @param type the type the setting needs
     * @return the names of the objects of that type
     */
    Set<String> getNames(Class<?> type);

    /**
     * Completes a reference read from settings, which only has a name, with what was said when the object was registered.
     *
     * @param ref what a setting names
     * @return the reference with the object's description and the components it is for, or as it is when the registry knows
     * neither
     */
    default <T> ObjectRef<T> describe(ObjectRef<T> ref) {
        return ref;
    }

    /**
     * Lists what a component's setting may name.
     *
     * @param type          the type the setting needs
     * @param settingsClass the component's settings class
     * @return the described references of the objects of that type which are for that component, by name
     */
    default List<ObjectRef<?>> getRefs(Class<?> type, Class<?> settingsClass) {
        return new TreeSet<>(getNames(type)).stream()
                .map(name -> describe(ObjectRef.of(name, type)))
                .filter(ref -> ref.isFor(settingsClass))
                .collect(Collectors.toList());
    }

    /**
     * Gets the object of a required setting.
     *
     * @param ref what the setting names
     * @return the object
     * @throws IllegalArgumentException if nothing has that name, or if the object is of another type
     */
    default <T> T get(ObjectRef<T> ref) {
        Object object = find(ref.getName()).orElseThrow(() -> new IllegalArgumentException("No object is registered as '"
                + ref.getName() + "', the " + ref.getType().getSimpleName() + " ones are " + new TreeSet<>(getNames(ref.getType()))));
        if (!ref.getType().isInstance(object)) {
            throw new IllegalArgumentException("'" + ref.getName() + "' is a " + object.getClass().getName() + ", not a "
                    + ref.getType().getName());
        }
        return ref.getType().cast(object);
    }

    /**
     * Gets the object of an optional setting. Naming an object that is not registered still fails.
     *
     * @param ref what the setting names, null when it is not set
     * @return the object, empty when the setting is not set
     * @throws IllegalArgumentException as {@link #get} does
     */
    default <T> Optional<T> getOptional(@Nullable ObjectRef<T> ref) {
        return Optional.ofNullable(ref).map(this::get);
    }

    /**
     * Adds a second source of objects to this one.
     *
     * @param others asked for the names this registry does not hold
     * @return a registry of both
     */
    default ObjectRegistry orElse(ObjectRegistry others) {
        ObjectRegistry first = this;
        return new ObjectRegistry() {

            @Override
            public Optional<Object> find(String name) {
                return first.find(name).or(() -> others.find(name));
            }

            @Override
            public Set<String> getNames(Class<?> type) {
                Set<String> names = new TreeSet<>(others.getNames(type));
                names.removeIf(name -> first.find(name).isPresent());
                names.addAll(first.getNames(type));
                return names;
            }

            @Override
            public <T> ObjectRef<T> describe(ObjectRef<T> ref) {
                return first.find(ref.getName()).isPresent() ? first.describe(ref) : others.describe(ref);
            }
        };
    }
}
