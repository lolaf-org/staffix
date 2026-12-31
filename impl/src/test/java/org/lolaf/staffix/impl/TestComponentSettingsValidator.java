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

import lombok.Builder;
import lombok.Value;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.Component;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;

import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestComponentSettingsValidator {

    private static final ObjectRegistry OBJECTS = ObjectRegistry.of(Map.of("clock", Clock.systemUTC()));

    private static BoundedSettings.BoundedSettingsBuilder valid() {
        return BoundedSettings.builder().threads(1);
    }

    @Test
    void namesEveryInvalidSettingOfEveryComponent() {
        assertThatThrownBy(() -> ComponentSettingsValidator.requireValid(List.of(
                ComponentDefinition.of(valid().threads(0).port(-1).build()),
                ComponentDefinition.of(MemoryMessageStoreSettings.builder().maxEntriesInMemory(-1).build())), OBJECTS))
                .hasMessage("Invalid component settings: BoundedSettings 'bounded': threads must be positive, got 0; "
                        + "BoundedSettings 'bounded': port must not be negative, got -1; "
                        + "MemoryMessageStoreSettings 'default': maxEntriesInMemory must not be negative, got -1");
    }

    @Test
    void acceptsRegisteredObjects() {
        assertThatCode(() -> ComponentSettingsValidator.requireValid(List.of(
                ComponentDefinition.of(valid().clock(ObjectRef.of("clock", Clock.class)).build())), OBJECTS)).doesNotThrowAnyException();
    }

    @Test
    void namesTheComponentWhoseObjectIsMissing() {
        assertThatThrownBy(() -> ComponentSettingsValidator.requireValid(List.of(
                ComponentDefinition.of(valid().clock(ObjectRef.of("unknown", Clock.class)).build())), OBJECTS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid component settings: BoundedSettings 'bounded': clock: No object is registered as 'unknown', the Clock ones are [clock]");
    }

    @Test
    void theEngineIsNotBuiltWithInvalidSettings() {
        FixEngineBuilder engine = FixEngineBuilder.builder()
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().maxEntriesInMemory(-1).build())
                        .build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().build())
                .build();

        assertThatThrownBy(engine::instance)
                .hasStackTraceContaining("MemoryMessageStoreSettings 'default': maxEntriesInMemory must not be negative, got -1");
    }

    @Value
    @Builder
    static class BoundedSettings implements ComponentSettings<Component> {

        @Positive
        int threads;
        @PositiveOrZero
        int port;
        ObjectRef<Clock> clock;

        @Override
        public String getInstanceId() {
            return "bounded";
        }

        @Override
        public Component instance(ObjectRegistry objects) {
            throw new UnsupportedOperationException();
        }
    }
}
