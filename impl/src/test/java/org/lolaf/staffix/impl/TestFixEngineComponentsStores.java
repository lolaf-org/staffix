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
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.mockito.InOrder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestFixEngineComponentsStores {

    private static final MemoryMessageStoreSettings STORE = MemoryMessageStoreSettings.builder().build();

    private static FixEngineBuilder engine(ComponentsStoreSettings... componentsStores) {
        return FixEngineBuilder.builder()
                .instanceId("engine-1")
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
                .hasMessage("Two components are messages-store 'default', held by the components stores [a, b]");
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

    @Test
    void aStoreKnowsItsEngineBeforeItLoads() {
        StoreOf settings = new StoreOf(STORE);

        engine(settings).instance();

        InOrder calls = inOrder(settings.getStore());
        calls.verify(settings.getStore()).bind("engine-1");
        calls.verify(settings.getStore()).load();
    }

    @Value
    private static class StoreOf implements ComponentsStoreSettings {

        ComponentSettings<?> component;
        ComponentsStore store;

        StoreOf(ComponentSettings<?> component) {
            this.component = component;
            this.store = mock(ComponentsStore.class);
        }

        @Override
        public String getInstanceId() {
            return DEFAULT_INSTANCE_ID;
        }

        @Override
        public ComponentsStore instance(ObjectRegistry objects) {
            when(store.load()).thenReturn(List.of(ComponentDefinition.of(component)));
            return store;
        }
    }
}
