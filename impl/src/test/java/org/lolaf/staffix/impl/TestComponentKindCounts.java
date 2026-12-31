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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.application.FixApplicationFactory;
import org.lolaf.staffix.api.application.FixApplicationFactorySettings;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.metadata.ComponentKind.Cardinality;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;

import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * Pins each kind's {@link ComponentKind#cardinality()}, which the component metadata publishes, to what the engine does.
 */
class TestComponentKindCounts {

    @Test
    void everyKindIsFoundOnTheBuilders() {
        assertThat(kinds()).hasSize(10);
    }

    @ParameterizedTest
    @MethodSource("kinds")
    void eachKindDeclaresHowManyComponentsTheEngineTakes(Class<?> kind) {
        assertThat(kind.getAnnotation(ComponentKind.class).cardinality()).isEqualTo(observedCount(kind));
    }

    @ParameterizedTest
    @MethodSource("kinds")
    void aComponentsStoreHoldsTheChangeableKinds(Class<?> kind) {
        assertThat(kind.getAnnotation(ComponentKind.class).changeableAtRuntime())
                .isEqualTo(builderField(kind).getDeclaringClass() == MemoryComponentsStoreSettings.class);
    }

    @Test
    void nothingIsCreatedWhenAKindIsMissing() {
        AtomicBoolean created = new AtomicBoolean();
        FixApplicationFactorySettings factory = new FixApplicationFactorySettings() {

            @Override
            public String getInstanceId() {
                return "tracked";
            }

            @Override
            public FixApplicationFactory instance(ObjectRegistry objects) {
                created.set(true);
                return mock(FixApplicationFactory.class);
            }
        };
        FixEngineBuilder withoutStore = engineWithout(FixMessagesStoreSettings.class).toBuilder().fixApplicationFactory(factory).build();

        assertThatThrownBy(withoutStore::instance).isInstanceOf(IllegalStateException.class);
        assertThat(created).isFalse();
    }

    private static Cardinality observedCount(Class<?> kind) {
        if (builderField(kind).getType() == kind) {
            return Cardinality.AT_MOST_ONE;
        }
        try {
            engineWithout(kind).instance();
            return Cardinality.ANY;
        } catch (IllegalStateException e) {
            assertThat(e).hasMessage("Provide at least one " + kind.getSimpleName());
            return Cardinality.AT_LEAST_ONE;
        }
    }

    /**
     * The smallest engine the builder accepts, less any component of {@code kind}.
     */
    private static FixEngineBuilder engineWithout(Class<?> kind) {
        FixEngineBuilder.FixEngineBuilderBuilder<?, ?> builder = FixEngineBuilder.builder();
        MemoryComponentsStoreSettings.MemoryComponentsStoreSettingsBuilder components = MemoryComponentsStoreSettings.builder();
        if (kind != FixMessagesStoreSettings.class) {
            components.fixMessagesStore(TestingFixMessagesStoreSettings.builder()
                    .testingFixSessionMessagesStore(new TestingFixSessionMessagesStore())
                    .build());
        }
        if (kind != ComponentsStoreSettings.class) {
            builder.componentsStore(components.build());
        }
        if (kind != FixApplicationFactorySettings.class) {
            builder.fixApplicationFactory(SimpleApplicationFactorySettings.builder().build());
        }
        if (kind != FixSessionsSettingsStoreSettings.class) {
            builder.fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().build());
        }
        return builder.build();
    }

    static List<Class<?>> kinds() {
        return builderFields()
                .map(TestComponentKindCounts::componentType)
                .filter(type -> type.isAnnotationPresent(ComponentKind.class))
                .collect(Collectors.toList());
    }

    private static Field builderField(Class<?> kind) {
        return builderFields()
                .filter(field -> componentType(field) == kind)
                .findFirst()
                .orElseThrow();
    }

    private static Stream<Field> builderFields() {
        return Stream.of(FixEngineBuilder.class, MemoryComponentsStoreSettings.class).flatMap(type -> Stream.of(type.getDeclaredFields()));
    }

    /**
     * The field's type, or the element type of a list.
     */
    private static Class<?> componentType(Field field) {
        Type type = field.getGenericType();
        if (field.getType() == List.class && type instanceof ParameterizedType) {
            type = ((ParameterizedType) type).getActualTypeArguments()[0];
        }
        if (type instanceof ParameterizedType) {
            type = ((ParameterizedType) type).getRawType();
        }
        return type instanceof Class ? (Class<?>) type : Object.class;
    }
}
