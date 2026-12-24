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
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestFixEngineComponentsStores {

    private static final MemoryMessageStoreSettings STORE = MemoryMessageStoreSettings.builder().build();

    private static FixEngineBuilder engine(ComponentsStoreSettings... componentsStores) {
        return FixEngineBuilder.builder()
                .componentsStores(List.of(componentsStores))
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().build())
                .build();
    }

    private static MemoryComponentsStoreSettings.MemoryComponentsStoreSettingsBuilder memory(String instanceId) {
        return MemoryComponentsStoreSettings.builder().instanceId(instanceId);
    }

    @Test
    void anEngineHasTheComponentsOfAllItsStores() {
        TestingFixMessagesLoggerSettings logger = TestingFixMessagesLoggerSettings.builder().build();
        MemoryMessageStoreSettings other = MemoryMessageStoreSettings.builder().instanceId("other").build();

        AdminApi admin = (AdminApi) engine(memory("a").fixMessagesStore(STORE).build(),
                memory("b").fixMessagesLogger(logger).fixMessagesStore(other).build()).instance();

        assertThat(admin.getComponentsSettings()).contains(STORE, other, logger);
    }

    @Test
    void anIdIsUniqueAcrossTheStores() {
        FixEngineBuilder builder = engine(memory("a").fixMessagesStore(STORE).build(), memory("b").fixMessagesStore(STORE).build());

        assertThatThrownBy(builder::instance).isInstanceOf(IllegalStateException.class)
                .hasMessage("Provided FixMessagesStores have multiple instance with the same id:[default]");
    }

    @Test
    void theStoresHaveIdsOfTheirOwn() {
        FixEngineBuilder builder = engine(memory("a").fixMessagesStore(STORE).build(), memory("a").build());

        assertThatThrownBy(builder::instance).isInstanceOf(IllegalStateException.class)
                .hasMessage("Provided ComponentsStores have multiple instance with the same id:[a]");
    }

    @Test
    void aComponentThatCannotChangeAtRuntimeIsRefused() {
        FixEngineBuilder builder = engine(new StoreOf(SimpleApplicationFactorySettings.builder().build()));

        assertThatThrownBy(builder::instance).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A components store cannot hold " + SimpleApplicationFactorySettings.class.getName());
    }

    @Value
    private static class StoreOf implements ComponentsStoreSettings {

        InstanceProvider<?> component;

        @Override
        public String getInstanceId() {
            return DEFAULT_INSTANCE_ID;
        }

        @Override
        public ComponentsStore instance(ObjectRegistry objects) {
            ComponentsStore store = mock(ComponentsStore.class);
            when(store.load()).thenReturn(List.of(new Definition(component, Optional.empty())));
            return store;
        }
    }

    @Value
    private static class Definition implements ComponentDefinition {
        InstanceProvider<?> settings;
        Optional<String> document;
    }
}
