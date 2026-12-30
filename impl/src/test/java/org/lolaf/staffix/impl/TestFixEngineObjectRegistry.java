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
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.alerting.FixAlertsPublisher;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.stores.StoredMessageFilter;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.FixSessionSettingsDefaults;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;

class TestFixEngineObjectRegistry {

    private static final ObjectRef<String> PREFIX = ObjectRef.of("prefix", String.class);

    private static FixEngineBuilder.FixEngineBuilderBuilder<?, ?> engine(PublisherSettings publisherSettings) {
        return FixEngineBuilder.builder()
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().build())
                        .fixAlertsPublisher(publisherSettings)
                        .build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().build());
    }

    @Test
    void theAdminApiListsTheObjectsAComponentCanName() {
        AdminApi adminApi = (AdminApi) engine(new PublisherSettings()).registerObject(PREFIX.describedAs("Starts each alert"), "registered")
                .registerObject(ObjectRef.of("other", Integer.class), 1)
                .registerObject(ObjectRef.of("stores-only", String.class).forComponents(FixMessagesStoreSettings.class), "elsewhere")
                .build().instance();

        assertThat(adminApi.getObjectRefs(String.class, PublisherSettings.class))
                .extracting(ObjectRef::getName, ObjectRef::getDescription).containsExactly(tuple("prefix", "Starts each alert"));
        assertThat(adminApi.getObjectRefs(String.class, MemoryMessageStoreSettings.class))
                .extracting(ObjectRef::getName).containsExactly("prefix", "stores-only");
    }

    @Test
    void anObjectForOtherComponentsFailsTheEngine() {
        ObjectRef<StoredMessageFilter> filter = ObjectRef.of("filter", StoredMessageFilter.class);
        FixEngineBuilder builder = FixEngineBuilder.builder()
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().messageFilter(filter).build()).build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().build())
                .registerObject(filter.forComponents(TestingFixMessagesStoreSettings.class, FixAlertsPublisherSettings.class), StoredMessageFilter.NONE)
                .registerObject(ObjectRef.of("usable", StoredMessageFilter.class).forComponents(FixMessagesStoreSettings.class), StoredMessageFilter.NONE)
                .build();

        assertThatThrownBy(builder::instance).hasStackTraceContaining("MemoryMessageStoreSettings 'default': messageFilter: 'filter' is registered for "
                + "FixAlertsPublisherSettings, TestingFixMessagesStoreSettings, not for MemoryMessageStoreSettings, which can name [usable]");
    }

    @Test
    void anObjectForOtherComponentsIsRefusedToTheOnesSetWhenTheEngineIsBuiltToo() {
        ObjectRef<FixSessionSettingsDefaults> defaults = ObjectRef.of("defaults", FixSessionSettingsDefaults.class);
        FixEngineBuilder builder = engine(new PublisherSettings()).registerObject(PREFIX, "registered")
                .registerObject(defaults.forComponents(FixMessagesStoreSettings.class), FixSessionSettingsDefaults.NONE)
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().instanceId("other").defaultFixSessionSettings(defaults).build())
                .build();

        assertThatThrownBy(builder::instance).hasStackTraceContaining("MemorySessionsSettingsStoreSettings 'other': defaultFixSessionSettings: "
                + "'defaults' is registered for FixMessagesStoreSettings, not for MemorySessionsSettingsStoreSettings, which can name []");
    }

    @Test
    void aComponentGetsTheObjectItsSettingsName() {
        PublisherSettings settings = new PublisherSettings();

        engine(settings).registerObject(PREFIX, "registered").build().instance();

        assertThat(settings.prefix).isEqualTo("registered");
    }

    @Test
    void anObjectThatIsNotRegisteredComesFromTheRegistryOfTheBuilder() {
        PublisherSettings settings = new PublisherSettings();

        engine(settings).registerObject(ObjectRef.of("other", Integer.class), 1)
                .objectRegistry(ObjectRegistry.of(Map.of("prefix", "from the registry")))
                .build().instance();

        assertThat(settings.prefix).isEqualTo("from the registry");
    }

    @Test
    void aCopyOfTheBuilderKeepsTheObjectsAndLeavesTheOriginalAlone() {
        FixEngineBuilder original = engine(new PublisherSettings()).registerObject(PREFIX, "registered").build();
        FixEngineBuilder copy = original.toBuilder().registerObject(ObjectRef.of("other", String.class), "added").build();

        assertThat(copy.getObjectRegistry().getNames(String.class)).containsExactlyInAnyOrder("prefix", "other");
        assertThat(original.getObjectRegistry().getNames(String.class)).containsExactly("prefix");
    }

    @Test
    void anObjectThatIsMissingFailsTheEngine() {
        FixEngineBuilder builder = engine(new PublisherSettings()).build();

        assertThatThrownBy(builder::instance)
                .hasStackTraceContaining("No object is registered as 'prefix', the String ones are []");
    }

    @Test
    void twoObjectsCannotShareAName() {
        FixEngineBuilder.FixEngineBuilderBuilder<?, ?> builder = FixEngineBuilder.builder().registerObject(PREFIX, "first");
        ObjectRef<Integer> sameName = ObjectRef.of("prefix", Integer.class);

        assertThatThrownBy(() -> builder.registerObject(sameName, 1)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Two objects are registered as 'prefix'");
    }

    private static final class PublisherSettings implements FixAlertsPublisherSettings {

        private String prefix;

        @Override
        public String getInstanceId() {
            return ComponentSettings.DEFAULT_INSTANCE_ID;
        }

        @Override
        public FixAlertsPublisher instance(ObjectRegistry objects) {
            this.prefix = objects.get(PREFIX);
            return mock(FixAlertsPublisher.class);
        }
    }
}
