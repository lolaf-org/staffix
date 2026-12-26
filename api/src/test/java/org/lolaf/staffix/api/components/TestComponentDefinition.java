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
package org.lolaf.staffix.api.components;

import lombok.Value;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.monitoring.FixSessionMonitoringManagerSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestComponentDefinition {

    private interface FileStoreSettings extends FixMessagesStoreSettings {
    }

    private interface JdbcStoreSettings extends FixMessagesStoreSettings {
    }

    @SuppressWarnings("rawtypes")
    private static Definition definition(Class<? extends InstanceProvider> settingsClass, String instanceId) {
        InstanceProvider<?> settings = mock(settingsClass);
        when(settings.getInstanceId()).thenReturn(instanceId);
        return new Definition(settings, Optional.empty());
    }

    @Test
    void theKindIsDeclaredByASupertype() {
        assertThat(ComponentDefinition.kindOf(FileStoreSettings.class)).map(ComponentKind::value).contains("messages-store");
        assertThat(ComponentDefinition.kindOf(FixSessionMonitoringManagerSettings.class)).map(ComponentKind::value).contains("session-plugin");
        assertThat(ComponentDefinition.kindOf(String.class)).isEmpty();
    }

    @Test
    void aComponentIsReplacedByAnotherTypeOfItsKind() {
        ComponentDefinition file = definition(FileStoreSettings.class, "main");

        assertThat(file.isSameComponent(definition(JdbcStoreSettings.class, "main"))).isTrue();
        assertThat(file.isSameComponent(definition(JdbcStoreSettings.class, "backup"))).isFalse();
        assertThat(file.isSameComponent(definition(FixMessagesLoggerSettings.class, "main"))).isFalse();
    }

    @Test
    void pluginsOfDifferentTypesMayShareAnId() {
        ComponentDefinition plugin = definition(FixSessionsPluginSettings.class, "main");

        assertThat(plugin.isSameComponent(definition(FixSessionsPluginSettings.class, "main"))).isTrue();
        assertThat(plugin.isSameComponent(definition(FixSessionMonitoringManagerSettings.class, "main"))).isFalse();
    }

    @Value
    private static class Definition implements ComponentDefinition {
        InstanceProvider<?> settings;
        Optional<String> document;
    }
}
