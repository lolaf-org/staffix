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
package org.lolaf.staffix.impl;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.components.Component;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.StoredComponentDefinition;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.session.FixSessionSettings;

import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The engine's components of one kind, each with the definition it was created from. Sessions look components up while
 * others are added or removed.
 *
 * @param <T> the component
 * @param <S> its settings
 */
final class ComponentRegistry<T extends Component, S extends ComponentSettings<? extends T>> implements Iterable<T> {

    private final Class<? super S> kind;
    private final Function<FixSessionSettings, List<Predicate<T>>> sessionChoices;
    private final Map<String, Predicate<T>> engineChoices;
    private final List<RegisteredComponent<T, S>> components;
    private final List<RegisteredComponent<T, S>> replaced;
    private volatile @Nullable T builtIn;

    /**
     * Creates the components of this kind, in their order.
     *
     * @param kind           the interface of their settings
     * @param definitions    components of any kind
     * @param objects        gives the objects the settings name
     * @param sessionChoices what a session names of this kind, each choice accepting the components it can mean
     */
    ComponentRegistry(Class<? super S> kind, Collection<? extends StoredComponentDefinition<?>> definitions, ObjectRegistry objects,
                      Function<FixSessionSettings, List<Predicate<T>>> sessionChoices) {
        this.kind = kind;
        this.sessionChoices = sessionChoices;
        this.engineChoices = new ConcurrentHashMap<>();
        this.components = new CopyOnWriteArrayList<>();
        this.replaced = new CopyOnWriteArrayList<>();
        definitions.stream().filter(this::holds).map(this::typed)
                .forEach(definition -> add(definition.getSettings().instance(objects), definition));
    }

    static <T extends Component> Predicate<T> named(String instanceId) {
        return component -> component.getInstanceId().equals(instanceId);
    }

    boolean holds(ComponentDefinition<?> definition) {
        return kind.isInstance(definition.getSettings());
    }

    void add(T component, StoredComponentDefinition<S> definition) {
        components.add(new RegisteredComponent<>(component, definition));
    }

    void remove(T component) {
        components.removeIf(registered -> registered.getComponent() == component);
    }

    /**
     * Gives a new component the place of the one it replaces, which its last sessions may still use.
     */
    void replace(T old, T component, StoredComponentDefinition<S> definition) {
        for (int i = 0; i < components.size(); i++) {
            RegisteredComponent<T, S> registered = components.get(i);
            if (registered.getComponent() == old) {
                replaced.add(registered);
                components.set(i, new RegisteredComponent<>(component, definition));
                return;
            }
        }
        throw new IllegalArgumentException("The engine does not have the " + getKind() + " to replace, " + old.getInstanceId());
    }

    /**
     * Stops a replaced component, unless the engine did as it stopped.
     */
    void stopReplaced(T old, Deadline deadline) {
        replaced.stream().filter(registered -> registered.getComponent() == old).forEach(registered -> stopReplaced(registered, deadline));
    }

    private void stopReplaced(RegisteredComponent<T, S> old, Deadline deadline) {
        try {
            old.stopOnce(deadline);
        } finally {
            replaced.remove(old);
        }
    }

    /**
     * Gives the component the engine provides itself, which has no settings to show, for as long as none has its id.
     */
    void setBuiltIn(T component) {
        builtIn = component;
    }

    /**
     * Records that a part of the engine, rather than a session, names a component of this kind.
     */
    void addEngineChoice(String enginePart, Predicate<T> choice) {
        engineChoices.put(enginePart, choice);
    }

    Optional<T> find(String instanceId) {
        return stream().filter(named(instanceId)).findFirst();
    }

    /**
     * @throws IllegalArgumentException if there is none, naming those there are
     */
    T require(String instanceId) {
        return require(instanceId, "'" + instanceId + "'");
    }

    /**
     * @param described the instance id as the error is to show it
     * @throws IllegalArgumentException if there is none, naming those there are
     */
    T require(String instanceId, String described) {
        return find(instanceId).orElseThrow(() -> new IllegalArgumentException(
                "The engine has no " + getKind() + " " + described + " within: '" + instanceIds() + "'"));
    }

    Optional<RegisteredComponent<T, S>> find(ComponentDefinition<?> definition) {
        return components.stream()
                .filter(registered -> registered.getSettings().isSameComponent(definition.getSettings()))
                .findFirst();
    }

    /**
     * @return the parts of the engine naming the component, for as long as the engine runs
     */
    List<String> engineUsersOf(T component) {
        return namedBy(component, List.of());
    }

    List<FixSessionSettings> sessionsNaming(T component, Collection<FixSessionSettings> sessions) {
        return sessions.stream()
                .filter(session -> sessionChoices.apply(session).stream().anyMatch(choice -> choice.test(component)))
                .collect(Collectors.toList());
    }

    /**
     * @return the sessions and engine parts naming the component, by name
     */
    List<String> namedBy(T component, Collection<FixSessionSettings> sessions) {
        return choosers(sessions, choices -> choices.stream().anyMatch(choice -> choice.test(component)));
    }

    /**
     * @return the sessions and engine parts naming anything of this kind but the component, by name
     */
    List<String> namingAnother(T component, Collection<FixSessionSettings> sessions) {
        return choosers(sessions, choices -> !choices.stream().allMatch(choice -> choice.test(component)));
    }

    private List<String> choosers(Collection<FixSessionSettings> sessions, Predicate<List<Predicate<T>>> matching) {
        return Stream.concat(
                        sessions.stream().filter(session -> matching.test(sessionChoices.apply(session)))
                                .map(session -> session.getFixSessionId().getQualifiedName()),
                        engineChoices.entrySet().stream().filter(choice -> matching.test(List.of(choice.getValue())))
                                .map(Map.Entry::getKey))
                .distinct()
                .sorted()
                .collect(Collectors.toList());
    }

    S settingsOf(T component) {
        return Stream.concat(components.stream(), replaced.stream())
                .filter(registered -> registered.getComponent() == component)
                .map(RegisteredComponent::getSettings)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("The engine has no settings for " + component.getInstanceId()));
    }

    /**
     * @return the settings of the components that have some, in the order the components were added
     */
    List<S> getSettings() {
        return components.stream().map(RegisteredComponent::getSettings).collect(Collectors.toList());
    }

    /**
     * @return the definitions of the components that have one, in the order the components were added
     */
    List<StoredComponentDefinition<S>> getDefinitions() {
        return components.stream().map(RegisteredComponent::getDefinition).collect(Collectors.toList());
    }

    String instanceIds() {
        return stream().map(Component::getInstanceId).collect(Collectors.joining(","));
    }

    boolean isEmpty() {
        return stream().findAny().isEmpty();
    }

    /**
     * Whether removing a component would leave the engine without one it cannot start without.
     */
    boolean isLastRequired() {
        return components.size() == 1 && componentKind().cardinality() == ComponentKind.Cardinality.AT_LEAST_ONE;
    }

    /**
     * @return the kind as the component metadata names it, such as {@code messages-store}
     */
    String getKind() {
        return componentKind().value();
    }

    private ComponentKind componentKind() {
        return kind.getAnnotation(ComponentKind.class);
    }

    void start() {
        forEach(ComponentRegistry::start);
    }

    void stop(Deadline deadline) {
        replaced.forEach(old -> stopReplaced(old, deadline));
        forEach(component -> stop(component, deadline));
    }

    static void start(Component component) {
        if (component instanceof Startable) {
            ((Startable<?>) component).start();
        }
    }

    static void stop(Component component, Deadline deadline) {
        if (component instanceof Startable) {
            ((Startable<?>) component).stop(deadline);
        }
    }

    Stream<T> stream() {
        T fallback = builtIn;
        List<T> registered = components.stream().map(RegisteredComponent::getComponent).collect(Collectors.toList());
        return fallback == null || registered.stream().anyMatch(named(fallback.getInstanceId()))
                ? registered.stream() : Stream.concat(registered.stream(), Stream.of(fallback));
    }

    @Override
    public Iterator<T> iterator() {
        return stream().iterator();
    }

    /**
     * @throws ClassCastException if it is of another kind
     */
    @SuppressWarnings("unchecked")
    ComponentDefinition<S> typed(ComponentDefinition<?> definition) {
        kind.cast(definition.getSettings());
        return (ComponentDefinition<S>) definition;
    }

    @SuppressWarnings("unchecked")
    private StoredComponentDefinition<S> typed(StoredComponentDefinition<?> definition) {
        return (StoredComponentDefinition<S>) typed((ComponentDefinition<?>) definition);
    }

    @Getter
    @RequiredArgsConstructor
    static class RegisteredComponent<T extends Component, S extends ComponentSettings<? extends T>> {

        private final T component;
        private final StoredComponentDefinition<S> definition;
        @Getter(AccessLevel.NONE)
        private boolean stopped;

        S getSettings() {
            return definition.getSettings();
        }

        /**
         * A second caller waits for the first to have stopped it.
         */
        synchronized void stopOnce(Deadline deadline) {
            if (!stopped) {
                stopped = true;
                stop(component, deadline);
            }
        }
    }
}
