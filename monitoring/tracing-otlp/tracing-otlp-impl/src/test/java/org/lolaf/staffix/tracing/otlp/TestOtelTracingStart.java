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
}
