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
package org.lolaf.staffix.tracing.otlp;

import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.fields.FixField;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class TestOtelTracingStart {

    private static List<Thread> spanThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith("BatchSpanProcessor"))
                .collect(Collectors.toList());
    }

    @Test
    void aFailingCustomizerLeavesNothingRunningAndTheNextStartWorks() {
        List<Thread> threadsBefore = spanThreads();
        AtomicReference<List<Thread>> startedThreads = new AtomicReference<>();
        AtomicBoolean failing = new AtomicBoolean(true);
        TracerProviderCustomizer customizer = builder -> {
            if (failing.get()) {
                List<Thread> started = spanThreads();
                started.removeAll(threadsBefore);
                startedThreads.set(started);
                throw new IllegalStateException("cannot customize");
            }
        };
        OtelTracing tracing = new OtelTracing(OtelTracingSettings.builder()
                .otlpEndpointType(OtelTracingSettings.OtlpEndpointType.HTTP)
                .otlpEndpointUrl("http://localhost:4318")
                .sdkTracerProviderCustomizer(ObjectRef.of("customizer", TracerProviderCustomizer.class))
                .build(), ObjectRegistry.of(Map.of("customizer", customizer)));

        assertThatThrownBy(tracing::start).hasMessage("cannot customize");

        assertThat(tracing.isStarted()).isFalse();
        assertThat(startedThreads.get()).isNotEmpty();
        await().untilAsserted(() -> assertThat(startedThreads.get()).noneMatch(Thread::isAlive));

        failing.set(false);
        tracing.start();
        assertThat(tracing.isStarted()).isTrue();
        tracing.stop(Deadline.immediate());
        assertThat(tracing.isStarted()).isFalse();
    }

    @Test
    void anEndpointThatIsNotAUrlIsRefused() {
        assertThat(SettingsChecker.violations(OtelTracingSettings.builder().otlpEndpointUrl("collector:4318").build()))
                .containsExactly("otlpEndpointUrl must be an http or https URL, got 'collector:4318'");
        assertThat(List.of("http://collector:4318", "https://collector:4318")).allSatisfy(url ->
                assertThat(SettingsChecker.violations(OtelTracingSettings.builder().otlpEndpointUrl(url).build())).isEmpty());
    }

    @Test
    void aTraceFieldThatIsNotUserDefinedIsRefused() {
        OtelTracingSettings.OtelTracingSettingsBuilder settings = OtelTracingSettings.builder().otlpEndpointUrl("http://collector:4318");

        assertThat(SettingsChecker.violations(settings.w3cTraceFieldCode(4999).build())).containsExactly("w3cTraceFieldCode must be at least 5000, got 4999");
        assertThat(SettingsChecker.violations(settings.w3cTraceFieldCode(40000).build())).containsExactly("w3cTraceFieldCode must be at most 39999, got 40000");
        assertThat(SettingsChecker.violations(settings.w3cTraceFieldCode(5000).build())).isEmpty();
        assertThat(SettingsChecker.violations(settings.w3cTraceFieldCode(39999).build())).isEmpty();
        assertThat(FixField.isUserDefined(4999)).as("the bounds are those of user defined fields").isFalse();
        assertThat(FixField.isUserDefined(40000)).as("the bounds are those of user defined fields").isFalse();
    }
}
