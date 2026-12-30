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

import lombok.experimental.SuperBuilder;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.admin.AdminApiExporter;
import org.lolaf.staffix.api.admin.AdminApiExporterSettings;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.impl.pipeline.DirectMessagesPipelines;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestingFixAlertsPublisherSettings;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;
import org.lolaf.staffix.tests.TestingFixSessionMonitoringManagerSettings;
import org.lolaf.staffix.tests.TestingHaSettings;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TestFixEngineComponentsSettings {

    private static FixEngineBuilder.FixEngineBuilderBuilder<?, ?> smallestEngine() {
        return FixEngineBuilder.builder()
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(TestingFixMessagesStoreSettings.builder()
                                .testingFixSessionMessagesStore(new TestingFixSessionMessagesStore())
                                .build())
                        .build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().build());
    }

    private static List<ComponentSettings<?>> componentsSettings(FixEngineBuilder builder) {
        return ((AdminApi) builder.instance()).getComponentsSettings();
    }

    @Test
    void listsAComponentOfEveryKind() {
        List<ComponentSettings<?>> settings = componentsSettings(smallestEngine()
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId("others")
                        .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().build())
                        .messagesPipeline(new PipelineSettings())
                        .fixAlertsPublisher(TestingFixAlertsPublisherSettings.builder().build())
                        .fixSessionsPlugin(TestingFixSessionMonitoringManagerSettings.builder()
                                .instanceId("metrics")
                                .mock(mock(FixSessionsMonitoringManager.class))
                                .build())
                        .build())
                .adminApiExporter(ExporterSettings.builder().build())
                .highAvailability(TestingHaSettings.builder().build())
                .build());

        assertThat(TestComponentKindCounts.kinds()).filteredOn(kind -> kind != ComponentsStoreSettings.class)
                .allSatisfy(kind -> assertThat(settings).filteredOn(kind::isInstance).hasSize(1));
    }

    @Test
    void leavesOutWhatTheEngineWasBuiltWithout() {
        assertThat(componentsSettings(smallestEngine().build())).hasSize(3);
    }

    private static final class PipelineSettings implements MessagesPipelineSettings {

        @Override
        public String getInstanceId() {
            return DEFAULT_INSTANCE_ID;
        }

        @Override
        public MessagesPipelines instance(ObjectRegistry objects) {
            return new DirectMessagesPipelines();
        }
    }

    @SuperBuilder
    private static class ExporterSettings extends AdminApiExporterSettings {

        @Override
        public AdminApiExporter instance(ObjectRegistry objects) {
            return mock(AdminApiExporter.class);
        }
    }
}
