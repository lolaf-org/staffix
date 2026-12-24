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
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.InstanceIdSupplier;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRegistry;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The engine's components of one kind, each with the settings it was created from.
 *
 * @param <T> the component
 * @param <S> its settings
 */
final class ComponentRegistry<T extends InstanceIdSupplier, S extends InstanceProvider<? extends T>> implements Iterable<T> {

    private final List<RegisteredComponent<T, S>> components;

    /**
     * Creates the component of each settings, in their order.
     *
     * @param objects gives the objects the settings name
     */
    ComponentRegistry(List<? extends S> settings, ObjectRegistry objects) {
        this.components = new ArrayList<>();
        settings.forEach(componentSettings -> components.add(new RegisteredComponent<>(componentSettings.instance(objects), componentSettings)));
    }

    /**
     * Adds a component the engine provides itself, which has no settings to show.
     */
    void addBuiltIn(T component) {
        components.add(new RegisteredComponent<>(component, null));
    }

    Optional<T> find(String instanceId) {
        return stream().filter(component -> component.getInstanceId().equals(instanceId)).findFirst();
    }

    S settingsOf(T component) {
        return components.stream()
                .filter(registered -> registered.getComponent() == component)
                .map(RegisteredComponent::getSettings)
                .filter(Objects::nonNull)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("The engine has no settings for " + component.getInstanceId()));
    }

    /**
     * @return the settings of the components that have some, in the order the components were added
     */
    List<S> getSettings() {
        return components.stream().map(RegisteredComponent::getSettings).filter(Objects::nonNull).collect(Collectors.toList());
    }

    String instanceIds() {
        return stream().map(InstanceIdSupplier::getInstanceId).collect(Collectors.joining(","));
    }

    boolean isEmpty() {
        return components.isEmpty();
    }

    Stream<T> stream() {
        return components.stream().map(RegisteredComponent::getComponent);
    }

    @Override
    public Iterator<T> iterator() {
        return stream().iterator();
    }

    @Value
    private static class RegisteredComponent<T, S> {

        T component;
        @Nullable
        S settings;
    }
}
