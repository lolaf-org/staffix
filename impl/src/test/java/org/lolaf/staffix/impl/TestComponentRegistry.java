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
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestComponentRegistry {

    private final MessagesPipelineSettings first;
    private final MessagesPipelineSettings second;
    private final ComponentRegistry<MessagesPipelines, MessagesPipelineSettings> components;

    TestComponentRegistry() {
        this.first = settingsOf(pipelines("first"));
        this.second = settingsOf(pipelines("second"));
        this.components = new ComponentRegistry<>(MessagesPipelineSettings.class, List.of(stored(first), stored(second)),
                ObjectRegistry.empty(), session -> List.of(ComponentRegistry.named(session.getFixMessagesPipelineInstanceId())));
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

    private static StoredComponent stored(MessagesPipelineSettings settings) {
        ComponentDefinition definition = mock(ComponentDefinition.class);
        doReturn(settings).when(definition).getSettings();
        return new StoredComponent(definition, "store");
    }

    @Test
    void aBuiltInComponentGivesWayToOneOfItsId() {
        MessagesPipelines builtIn = pipelines("third");
        components.setBuiltIn(builtIn);
        MessagesPipelines third = pipelines("third");

        components.add(third, stored(settingsOf(third)));
        assertThat(components.find("third")).containsSame(third);

        components.remove(third);
        assertThat(components.find("third")).containsSame(builtIn);
    }

    @Test
    void aBuiltInComponentHasNoSettings() {
        MessagesPipelines builtIn = pipelines("built-in");
        components.setBuiltIn(builtIn);

        assertThat(components).hasSize(3).contains(builtIn);
        assertThat(components.getSettings()).containsExactly(first, second);
        assertThatThrownBy(() -> components.settingsOf(builtIn))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("built-in");
    }

    @Test
    void anEngineStoppingWaitsForAReplacedComponentBeingStopped() throws InterruptedException {
        MessagesPipelines old = components.find("first").orElseThrow();
        MessagesPipelines replacement = pipelines("first");
        components.replace(old, replacement, stored(settingsOf(replacement)));
        CountDownLatch stopping = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        doAnswer(invocation -> {
            stopping.countDown();
            stopped.await();
            return null;
        }).when(old).stop(any());
        Deadline deadline = Deadline.of(Duration.ofSeconds(10));
        Thread lastUseEnded = new Thread(() -> components.stopReplaced(old, deadline));
        Thread engineStopping = new Thread(() -> components.stop(deadline));

        lastUseEnded.start();
        stopping.await();
        engineStopping.start();
        await().until(() -> engineStopping.getState() == Thread.State.BLOCKED);
        verify(replacement, never()).stop(any());
        stopped.countDown();
        lastUseEnded.join();
        engineStopping.join();

        verify(old).stop(any());
        verify(replacement).stop(any());
    }
}
