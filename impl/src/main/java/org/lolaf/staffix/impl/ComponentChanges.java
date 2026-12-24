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

import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.InstanceIdSupplier;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.EngineComponent;
import org.lolaf.staffix.api.session.FixSessionSettings;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Adds components to a running engine and removes them, in the engine and in the store that holds each. The caller keeps
 * the settings of the sessions from changing meanwhile.
 */
@Slf4j
final class ComponentChanges {

    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    private final List<ComponentsStore> stores;
    private final List<ComponentRegistry<?, ?>> registries;
    private final ComponentUsageTracker usageTracker;
    private final ObjectRegistry objects;

    ComponentChanges(List<ComponentsStore> stores, List<ComponentRegistry<?, ?>> registries, ComponentUsageTracker usageTracker, ObjectRegistry objects) {
        this.stores = stores;
        this.registries = registries;
        this.usageTracker = usageTracker;
        this.objects = objects;
    }

    private static String describe(ComponentRegistry<?, ?> registry, ComponentDefinition definition) {
        return registry.getKind() + " '" + definition.getSettings().getInstanceId() + "'";
    }

    List<EngineComponent> getComponents() {
        return registries.stream().flatMap(registry -> registry.getDefinitions().stream()).collect(Collectors.toUnmodifiableList());
    }

    ComponentsStore store(String instanceId) {
        return stores.stream()
                .filter(store -> store.getInstanceId().equals(instanceId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No components store '" + instanceId + "' within "
                        + stores.stream().map(ComponentsStore::getInstanceId).collect(Collectors.toList())));
    }

    void add(String storeInstanceId, ComponentDefinition definition, Collection<FixSessionSettings> sessions) {
        ComponentsStore store = store(storeInstanceId);
        ComponentRegistry<?, ?> registry = registryOf(definition);
        ComponentsSettingsValidator.validate(List.of(definition.getSettings()), objects);
        requireUnused(registry, definition);
        add(registry, store, definition, sessions);
        log.info("Added {} to components store '{}'", describe(registry, definition), storeInstanceId);
    }

    /**
     * Started before it is saved, so one that does not work is neither in the engine nor in its store.
     */
    private <T extends InstanceIdSupplier, S extends InstanceProvider<? extends T>> void add(
            ComponentRegistry<T, S> registry, ComponentsStore store, ComponentDefinition definition, Collection<FixSessionSettings> sessions) {
        T component = registry.create(definition, objects);
        if (registry.isEmpty()) {
            requireEveryChoiceIs(component, registry, definition, sessions);
        }
        ComponentRegistry.start(component);
        try {
            store.save(definition);
        } catch (RuntimeException notSaved) {
            ComponentRegistry.stop(component, Deadline.of(STOP_TIMEOUT));
            throw notSaved;
        }
        registry.add(component, new StoredComponent(definition, store.getInstanceId()));
    }

    private static void requireUnused(ComponentRegistry<?, ?> registry, ComponentDefinition definition) {
        if (registry.find(definition).isPresent()) {
            throw new IllegalStateException("The engine already has " + describe(registry, definition));
        }
        if (registry.isBuiltIn(definition.getSettings().getInstanceId())) {
            throw new IllegalStateException("The engine provides " + describe(registry, definition)
                    + " itself: give the new one another id");
        }
    }

    /**
     * Without any component of a kind, what a session names of it is ignored. With one, a name that is not found stops
     * the session from being built.
     */
    private static <T extends InstanceIdSupplier> void requireEveryChoiceIs(
            T component, ComponentRegistry<T, ?> registry, ComponentDefinition definition, Collection<FixSessionSettings> sessions) {
        List<String> namingAnother = registry.namingAnother(component, sessions);
        if (!namingAnother.isEmpty()) {
            throw new IllegalStateException(describe(registry, definition) + " would be the engine's first " + registry.getKind()
                    + ", and these name another one, ignored until now: " + namingAnother);
        }
    }

    void remove(ComponentDefinition definition, Collection<FixSessionSettings> sessions) {
        remove(registryOf(definition), definition, sessions);
    }

    private <T extends InstanceIdSupplier> void remove(ComponentRegistry<T, ?> registry, ComponentDefinition definition,
                                                       Collection<FixSessionSettings> sessions) {
        String name = describe(registry, definition);
        T component = registry.find(definition).orElseThrow(() -> new IllegalArgumentException("The engine has no " + name));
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
            storeOf(registry, definition).remove(definition);
        } catch (RuntimeException notRemoved) {
            usageTracker.cancelRetirement(component);
            throw notRemoved;
        }
        registry.remove(component);
        stopRemoved(component, name);
    }

    private ComponentsStore storeOf(ComponentRegistry<?, ?> registry, ComponentDefinition definition) {
        return registry.getDefinitions().stream()
                .filter(definition::isSameComponent)
                .findFirst()
                .map(EngineComponent::getComponentsStoreInstanceId)
                .map(this::store)
                .orElseThrow();
    }

    private static void stopRemoved(InstanceIdSupplier component, String name) {
        try {
            ComponentRegistry.stop(component, Deadline.of(STOP_TIMEOUT));
            log.info("Removed {}", name);
        } catch (RuntimeException e) {
            log.error("Removed {}, which failed to stop", name, e);
        }
    }

    private ComponentRegistry<?, ?> registryOf(ComponentDefinition definition) {
        return registries.stream()
                .filter(registry -> registry.holds(definition))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("A components store cannot hold "
                        + definition.getSettings().getClass().getName()));
    }
}
