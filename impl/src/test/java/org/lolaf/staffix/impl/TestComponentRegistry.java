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
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestComponentRegistry {

    private final MessagesPipelineSettings first;
    private final MessagesPipelineSettings second;
    private final ComponentRegistry<MessagesPipelines, MessagesPipelineSettings> components;

    TestComponentRegistry() {
        this.first = settingsOf(pipelines("first"));
        this.second = settingsOf(pipelines("second"));
        this.components = new ComponentRegistry<>(List.of(first, second), ObjectRegistry.empty());
    }

    private static MessagesPipelines pipelines(String instanceId) {
        MessagesPipelines pipelines = mock(MessagesPipelines.class);
        when(pipelines.getInstanceId()).thenReturn(instanceId);
        return pipelines;
    }

    private static MessagesPipelineSettings settingsOf(MessagesPipelines pipelines) {
        MessagesPipelineSettings settings = mock(MessagesPipelineSettings.class);
        when(settings.instance(any())).thenReturn(pipelines);
        return settings;
    }

    @Test
    void aComponentIsFoundWithTheSettingsItWasCreatedFrom() {
        MessagesPipelines found = components.find("second").orElseThrow();

        assertThat(components.settingsOf(found)).isSameAs(second);
        assertThat(components.find("third")).isEmpty();
        assertThat(components.instanceIds()).isEqualTo("first,second");
    }

    @Test
    void aBuiltInComponentHasNoSettings() {
        MessagesPipelines builtIn = pipelines("built-in");
        components.addBuiltIn(builtIn);

        assertThat(components).hasSize(3).contains(builtIn);
        assertThat(components.getSettings()).containsExactly(first, second);
        assertThatThrownBy(() -> components.settingsOf(builtIn))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("built-in");
    }
}
