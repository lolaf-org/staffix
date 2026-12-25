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
package org.lolaf.staffix.stores.components.memory;

import lombok.Getter;
import lombok.Value;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.session.ConfigValueResolver;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Holds the components an application declares in code. A change made while the engine runs is lost when it restarts.
 */
public class MemoryComponentsStore implements ComponentsStore {

    @Getter
    private final String instanceId;
    @Getter
    private final List<ConfigValueResolver> configValueResolvers;
    private final List<ComponentDefinition> components;

    protected MemoryComponentsStore(MemoryComponentsStoreSettings settings) {
        this.instanceId = settings.getInstanceId();
        this.configValueResolvers = settings.getConfigValueResolvers();
        this.components = new ArrayList<>();
        Stream.of(settings.getFixMessagesStores(), settings.getFixMessagesLoggers(), settings.getMessagesPipelines(),
                        settings.getFixAlertsPublishers(), settings.getFixSessionsPlugins())
                .flatMap(List::stream)
                .map(ComponentDeclaredInCode::new)
                .forEach(components::add);
    }

    @Override
    public synchronized List<ComponentDefinition> load() {
        return List.copyOf(components);
    }

    @Override
    public synchronized ComponentDefinition save(ComponentDefinition component) {
        for (int i = 0; i < components.size(); i++) {
            if (components.get(i).isSameComponent(component)) {
                components.set(i, component);
                return component;
            }
        }
        components.add(component);
        return component;
    }

    @Override
    public synchronized void remove(ComponentDefinition component) {
        components.removeIf(component::isSameComponent);
    }

    @Override
    public boolean isPersistent() {
        return false;
    }

    @Value
    private static class ComponentDeclaredInCode implements ComponentDefinition {

        InstanceProvider<?> settings;

        @Override
        public Optional<String> getDocument() {
            return Optional.empty();
        }
    }

    public static class MemoryComponentsStoreFactory implements ComponentsStoreSettings.ComponentsStoreFactory<MemoryComponentsStoreSettings> {

        @Override
        public ComponentsStore newInstance(MemoryComponentsStoreSettings settings, ObjectRegistry objects) {
            return new MemoryComponentsStore(settings);
        }

        @Override
        public Class<MemoryComponentsStoreSettings> getSettingsClass() {
            return MemoryComponentsStoreSettings.class;
        }
    }
}
