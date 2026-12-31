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

import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable.StartStopException;
import org.lolaf.staffix.api.components.Component;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.StoredComponentDefinition;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionProbeScope;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.impl.ComponentRegistry.RegisteredComponent;
import org.lolaf.staffix.impl.alerting.ProbesImpl;
import org.lolaf.staffix.impl.alerting.ProbesManager;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Adds components to a running engine, replaces and removes them, in the engine and in the store that holds each. The
 * caller keeps the settings of the sessions from changing meanwhile, and moves the sessions to a new component.
 */
@Slf4j
final class ComponentChanges {

    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    private final List<ComponentsStore> stores;
    private final List<ComponentRegistry<?, ?>> registries;
    private final ComponentUsageTracker usageTracker;
    private final ObjectRegistry objects;
    private final ComponentTester tester;
    private final ProbesManager probesManager;
    /**
     * Throws once the engine stops.
     */
    private final Runnable requireEngineStarted;

    ComponentChanges(List<ComponentsStore> stores, List<ComponentRegistry<?, ?>> registries, ComponentUsageTracker usageTracker,
                     ObjectRegistry objects, ProbesManager probesManager, Runnable requireEngineStarted) {
        this.stores = stores;
        this.registries = registries;
        this.usageTracker = usageTracker;
        this.objects = objects;
        this.tester = new ComponentTester(objects);
        this.probesManager = probesManager;
        this.requireEngineStarted = requireEngineStarted;
    }

    /**
     * Whether a session naming one could mean the other: also two plugins of different types serving a same plugin type.
     */
    static boolean isNamedAlike(ComponentSettings<?> one, ComponentSettings<?> other) {
        if (one.isSameComponent(other)) {
            return true;
        }
        return one instanceof FixSessionsPluginSettings && other instanceof FixSessionsPluginSettings
                && one.getInstanceId().equals(other.getInstanceId())
                && !Collections.disjoint(((FixSessionsPluginSettings<?>) one).getPluginTypes(),
                ((FixSessionsPluginSettings<?>) other).getPluginTypes());
    }

    List<StoredComponentDefinition<?>> getChangeableComponents() {
        return registries.stream().flatMap(registry -> registry.getDefinitions().stream()).collect(Collectors.toUnmodifiableList());
    }

    List<FixSessionId> sessionsUsing(ComponentDefinition<?> definition, Collection<FixSessionSettings> sessions) {
        return sessionsUsing(registryOf(definition), definition, sessions);
    }

    private static <T extends Component> List<FixSessionId> sessionsUsing(
            ComponentRegistry<T, ?> registry, ComponentDefinition<?> definition, Collection<FixSessionSettings> sessions) {
        return registry.find(definition).map(registered -> registry.sessionsNaming(registered.getComponent(), sessions)).orElse(List.of()).stream()
                .map(FixSessionSettings::getFixSessionId)
                .distinct()
                .sorted(Comparator.comparing(FixSessionId::getQualifiedName))
                .collect(Collectors.toUnmodifiableList());
    }

    boolean isUsedByHighAvailability(ComponentDefinition<?> definition) {
        return isUsedByHighAvailability(registryOf(definition), definition);
    }

    private static <T extends Component> boolean isUsedByHighAvailability(ComponentRegistry<T, ?> registry, ComponentDefinition<?> definition) {
        return registry.find(definition).filter(registered -> !registry.engineUsersOf(registered.getComponent()).isEmpty()).isPresent();
    }

    ComponentsStore componentsStore(String instanceId) {
        return stores.stream()
                .filter(store -> store.getInstanceId().equals(instanceId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No components store '" + instanceId + "' within "
                        + stores.stream().map(ComponentsStore::getInstanceId).collect(Collectors.toList())));
    }

    Optional<String> test(ComponentDefinition<?> definition, Duration timeout) {
        registryOf(definition);
        return tester.test(definition, timeout);
    }

    /**
     * @return the sessions to move to the new component: those naming it, which ran without one or on the engine's own
     */
    List<FixSessionSettings> add(String storeInstanceId, ComponentDefinition<?> definition, Collection<FixSessionSettings> sessions) {
        ComponentsStore store = componentsStore(storeInstanceId);
        ComponentRegistry<?, ?> registry = registryOf(definition);
        ComponentSettingsValidator.requireValid(List.of(definition), objects);
        if (registry.getDefinitions().stream().anyMatch(existing -> isNamedAlike(existing.getSettings(), definition.getSettings()))) {
            throw new IllegalStateException("The engine already has " + definition.getSettings().describe());
        }
        List<FixSessionSettings> toMove = add(registry, store, definition, sessions);
        log.info("Added {} to components store '{}'", definition.getSettings().describe(), storeInstanceId);
        return toMove;
    }

    private <T extends Component, S extends ComponentSettings<? extends T>> List<FixSessionSettings> add(
            ComponentRegistry<T, S> registry, ComponentsStore store, ComponentDefinition<?> added, Collection<FixSessionSettings> sessions) {
        ComponentDefinition<S> definition = registry.typed(added);
        String name = definition.getSettings().describe();
        T component = starting(name, () -> definition.getSettings().instance(objects));
        if (registry.isEmpty()) {
            requireEveryChoiceIs(component, registry, definition, sessions);
        }
        ComponentDefinition<S> saved = startAndSave(name, component, store, definition, () -> {
        });
        registry.add(component, new StoredComponentDefinitionImpl<>(saved, store.getInstanceId()));
        return registry.sessionsNaming(component, sessions);
    }

    /**
     * Started before it is saved, so one that does not work is neither in the engine nor in its store.
     */
    private <S extends ComponentSettings<?>> ComponentDefinition<S> startAndSave(String name, Component component, ComponentsStore store,
                                                                                ComponentDefinition<S> definition, Runnable checkOnceStarted) {
        starting(name, () -> ComponentRegistry.start(component));
        try {
            requireEngineStarted.run();
            starting(name, checkOnceStarted);
            return storing(() -> store.save(definition));
        } catch (RuntimeException | Error notSaved) {
            try {
                ComponentRegistry.stop(component, Deadline.of(STOP_TIMEOUT));
            } catch (RuntimeException | Error notStopped) {
                notSaved.addSuppressed(notStopped);
            }
            throw notSaved;
        }
    }

    private static void starting(String name, Runnable step) {
        starting(name, () -> {
            step.run();
            return name;
        });
    }

    /**
     * Whoever asked for the change is only told why it is refused by these two types.
     */
    private static <V> V starting(String name, Supplier<V> step) {
        try {
            return step.get();
        } catch (IllegalArgumentException | IllegalStateException refused) {
            throw refused;
        } catch (RuntimeException | Error failure) {
            log.error("The {} failed to start", name, failure);
            throw new IllegalStateException("The " + name + " failed to start, so the engine keeps what it had: "
                    + (failure instanceof StartStopException ? failure.getMessage() : failure), failure);
        }
    }

    private static <V> V storing(Supplier<V> step) {
        try {
            return step.get();
        } catch (UncheckedIOException failure) {
            log.error("The components store failed to keep a change", failure);
            throw new IllegalStateException(failure.getMessage() + ", so the engine keeps what it had: " + failure.getCause().getMessage(), failure);
        }
    }

    /**
     * Swaps a component for a new one of the same type and id. The sessions keep the old one until they are moved.
     *
     * @param acceptMessagesLoss whether a message store may be replaced by one storing elsewhere
     * @param runsSessions       false on a follower, whose replicas would go on in the old store until opened again; asked once
     *                           the new component has started, as the engine may stop leading meanwhile
     */
    Replacement replace(ComponentDefinition<?> definition, boolean acceptMessagesLoss, BooleanSupplier runsSessions, Collection<FixSessionSettings> sessions) {
        ComponentRegistry<?, ?> registry = registryOf(definition);
        ComponentSettingsValidator.requireValid(List.of(definition), objects);
        return replace(registry, definition, acceptMessagesLoss, runsSessions, sessions);
    }

    private <T extends Component, S extends ComponentSettings<? extends T>> Replacement replace(
            ComponentRegistry<T, S> registry, ComponentDefinition<?> replacement, boolean acceptMessagesLoss, BooleanSupplier runsSessions,
            Collection<FixSessionSettings> sessions) {
        ComponentDefinition<S> definition = registry.typed(replacement);
        String name = definition.getSettings().describe();
        RegisteredComponent<T, S> current = require(registry, definition);
        requireSameType(current.getSettings(), definition.getSettings(), name);
        T old = current.getComponent();
        List<String> engineParts = registry.engineUsersOf(old);
        if (!engineParts.isEmpty()) {
            throw new IllegalStateException("Cannot replace " + name + " while the engine runs, which these use until it stops: " + engineParts);
        }
        List<FixSessionSettings> toMove = registry.sessionsNaming(old, sessions);
        ComponentsStore store = storeOf(current);
        T component = starting(name, () -> definition.getSettings().instance(objects));
        ComponentDefinition<S> saved = startAndSave(name, component, store, definition, () -> {
            if (old instanceof FixMessagesStore && !toMove.isEmpty()) {
                List<String> replicas = runsSessions.getAsBoolean() ? List.of() : usageTracker.usersOf(old);
                requireMessagesKept((FixMessagesStore) old, (FixMessagesStore) component, name, toMove, replicas, acceptMessagesLoss);
            }
        });
        registry.replace(old, component, new StoredComponentDefinitionImpl<>(saved, store.getInstanceId()));
        log.info("Replaced {}", name);
        return new Replacement(toMove, () -> usageTracker.retireOnceUnused(old, () -> stopInBackground(registry, old, name)));
    }

    private static void requireSameType(ComponentSettings<?> current, ComponentSettings<?> replacement, String name) {
        Class<?> type = current.getClass();
        Class<?> newType = replacement.getClass();
        if (type != newType) {
            throw new IllegalArgumentException("Cannot replace " + name + ", a " + type.getSimpleName() + ", by a "
                    + newType.getSimpleName() + ": add it under another instance id, for sessions to name");
        }
    }

    private static void requireMessagesKept(FixMessagesStore old, FixMessagesStore replacement, String name, List<FixSessionSettings> sessions,
                                            List<String> replicas, boolean acceptMessagesLoss) {
        boolean lossAccepted = acceptMessagesLoss && replicas.isEmpty();
        if (lossAccepted || isSameStorage(old, replacement, sessions.get(0).getFixSessionId())) {
            return;
        }
        if (replicas.isEmpty()) {
            throw new IllegalStateException("Replacing " + name + " may lose the stored messages and sequence numbers of its sessions, as the"
                    + " new one does not store in a place known to be the same. Accept the loss to replace it all the same. Its sessions: "
                    + sessions.stream().map(session -> session.getFixSessionId().getQualifiedName()).sorted().collect(Collectors.toList()));
        }
        throw new IllegalStateException("Cannot replace " + name + " by one that does not store in a place known to be the same while"
                + " this node follows: the leader's messages would still go to the old one, and a failover would run these sessions"
                + " without them: " + replicas);
    }

    private static boolean isSameStorage(FixMessagesStore old, FixMessagesStore replacement, FixSessionId anySession) {
        Optional<String> storage = storageOf(old, anySession);
        return storage.isPresent() && storage.equals(storageOf(replacement, anySession)) && replacement.isSameStorageAs(old);
    }

    private static Optional<String> storageOf(FixMessagesStore store, FixSessionId fixSessionId) {
        return store.getStore(fixSessionId, new ProbesImpl(FixSessionProbeScope.of(fixSessionId))).getStorageIdentity();
    }

    /**
     * Not on the thread ending the last use, which may be an IO thread. The probes thread first, as it may still have an
     * alert to clear with the component.
     */
    private <T extends Component> void stopInBackground(ComponentRegistry<T, ?> registry, T old, String name) {
        Thread stopping = new Thread(() -> {
            Deadline deadline = Deadline.of(STOP_TIMEOUT);
            probesManager.awaitQueuedTasks(deadline);
            try {
                registry.stopReplaced(old, deadline);
                log.info("Stopped the {} that was replaced, as no session uses it any more", name);
            } catch (RuntimeException | Error e) {
                log.error("The {} that was replaced failed to stop", name, e);
            }
        }, "staffix-stop-replaced-" + old.getInstanceId());
        stopping.setDaemon(true);
        stopping.start();
    }

    private static <T extends Component, S extends ComponentSettings<? extends T>> RegisteredComponent<T, S> require(
            ComponentRegistry<T, S> registry, ComponentDefinition<?> definition) {
        return registry.find(definition).orElseThrow(() -> new IllegalArgumentException("The engine has no " + definition.getSettings().describe()));
    }

    /**
     * Without any component of a kind, what a session names of it is ignored. With one, a name that is not found stops
     * the session from being built.
     */
    private static <T extends Component> void requireEveryChoiceIs(
            T component, ComponentRegistry<T, ?> registry, ComponentDefinition<?> definition, Collection<FixSessionSettings> sessions) {
        List<String> namingAnother = registry.namingAnother(component, sessions);
        if (!namingAnother.isEmpty()) {
            throw new IllegalStateException(definition.getSettings().describe() + " would be the engine's first " + registry.getKind()
                    + ", and these name another one, ignored until now: " + namingAnother);
        }
    }

    void remove(ComponentDefinition<?> definition, Collection<FixSessionSettings> sessions) {
        remove(registryOf(definition), definition, sessions);
    }

    private <T extends Component, S extends ComponentSettings<? extends T>> void remove(
            ComponentRegistry<T, S> registry, ComponentDefinition<?> definition, Collection<FixSessionSettings> sessions) {
        String name = definition.getSettings().describe();
        RegisteredComponent<T, S> current = require(registry, definition);
        T component = current.getComponent();
        List<String> namedBy = registry.namedBy(component, sessions);
        if (!namedBy.isEmpty()) {
            throw new IllegalStateException("Cannot remove " + name + ", which these name: " + namedBy);
        }
        if (registry.isLastRequired()) {
            throw new IllegalStateException("Cannot remove " + name + ": the engine does not start without a " + registry.getKind());
        }
        List<String> users = usageTracker.retire(component);
        if (!users.isEmpty()) {
            throw new IllegalStateException("Cannot remove " + name + ", which these sessions still run on, although their"
                    + " settings no longer name it: " + users);
        }
        try {
            storing(() -> {
                storeOf(current).remove(definition);
                return name;
            });
        } catch (RuntimeException | Error notRemoved) {
            usageTracker.cancelRetirement(component);
            throw notRemoved;
        }
        registry.remove(component);
        stopRemoved(component, name);
    }

    private ComponentsStore storeOf(RegisteredComponent<?, ?> component) {
        return componentsStore(component.getDefinition().getComponentsStoreInstanceId());
    }

    private void stopRemoved(Component component, String name) {
        Deadline deadline = Deadline.of(STOP_TIMEOUT);
        probesManager.awaitQueuedTasks(deadline);
        try {
            ComponentRegistry.stop(component, deadline);
            log.info("Removed {}", name);
        } catch (RuntimeException | Error e) {
            log.error("Removed {}, which failed to stop", name, e);
        }
    }

    private ComponentRegistry<?, ?> registryOf(ComponentDefinition<?> definition) {
        return registries.stream()
                .filter(registry -> registry.holds(definition))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("A components store cannot hold "
                        + definition.getSettings().getClass().getName()));
    }

    /**
     * What is left to do once a component is swapped.
     */
    @Value
    static class Replacement {

        /**
         * The sessions to move to the new component.
         */
        List<FixSessionSettings> sessions;
        /**
         * Run once each session was told to move, when none can start on the old one any more.
         */
        Runnable stopOldOnceUnused;
    }
}
