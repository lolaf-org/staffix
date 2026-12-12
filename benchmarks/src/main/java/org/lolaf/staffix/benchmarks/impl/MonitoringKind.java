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
package org.lolaf.staffix.benchmarks.impl;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.lolaf.micrometros.registry.MicrometrosMeterRegistry;
import org.lolaf.micrometros.registry.MicrometrosSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.benchmarks.otlp.StubOtlpServer;
import org.lolaf.staffix.benchmarks.otlp.StubServerProcess;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManagerSettings;
import org.lolaf.staffix.monitoring.micrometer.otlp.OtlpMicrometerMonitoringManagerSettings;
import org.lolaf.staffix.plugins.async.AsyncFixSessionsPluginSettings;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * How a benchmarked engine is monitored, every setting left at its default but the one a kind is named after.
 */
public enum MonitoringKind {

    NO_MONITORING {
        @Override
        public RunningMonitoring start(TimerKind timerKind) {
            return RunningMonitoring.none();
        }
    },
    /**
     * The real plugin on a registry that denies every meter, so what remains is staffix's part of the cost.
     */
    MICROMETER_NOOP {
        @Override
        public RunningMonitoring start(TimerKind timerKind) {
            return RunningMonitoring.uncounted(noop(timerKind));
        }
    },
    /**
     * {@link #MICROMETER_NOOP} behind the async wrapper: against it, what the wrapper itself costs the session's thread.
     */
    MICROMETER_NOOP_ASYNC {
        @Override
        public RunningMonitoring start(TimerKind timerKind) {
            return RunningMonitoring.uncounted(async(noop(timerKind)));
        }
    },
    /**
     * Pushes to a collector in a JVM of its own.
     */
    MICROMETER_OTLP {
        @Override
        public RunningMonitoring start(TimerKind timerKind) throws IOException {
            return startOtlp(timerKind, UnaryOperator.identity());
        }
    },
    /**
     * {@link #MICROMETER_OTLP} behind the async wrapper: against it, what the wrapper saves the session's thread.
     */
    MICROMETER_OTLP_ASYNC {
        @Override
        public RunningMonitoring start(TimerKind timerKind) throws IOException {
            return startOtlp(timerKind, MonitoringKind::async);
        }
    },
    /**
     * Records into shared memory, and a consumer in a JVM of its own pushes to the same collector.
     */
    MICROMETROS {
        @Override
        public RunningMonitoring start(TimerKind timerKind) throws IOException {
            return startMicrometros(timerKind, false);
        }
    },
    /**
     * {@link #MICROMETROS} with its cached clock: a recording no longer reads the clock, and a thread of the engine's JVM
     * wakes up to read it instead.
     */
    MICROMETROS_CACHED_CLOCK {
        @Override
        public RunningMonitoring start(TimerKind timerKind) throws IOException {
            return startMicrometros(timerKind, true);
        }
    };

    private static FixSessionsPluginSettings<?> noop(TimerKind timerKind) {
        MeterRegistry registry = new SimpleMeterRegistry();
        registry.config().meterFilter(MeterFilter.deny());
        return plugin(registry, timerKind);
    }

    private static FixSessionsPluginSettings<?> plugin(MeterRegistry registry, TimerKind timerKind) {
        return MicrometerMonitoringManagerSettings.builder()
                .instanceId(RunningMonitoring.INSTANCE_ID)
                .meterRegistrySupplier(() -> registry)
                .defaultTimersSettings(timerKind.getSettings())
                .build();
    }

    private static FixSessionsPluginSettings<?> async(FixSessionsPluginSettings<?> delegate) {
        return AsyncFixSessionsPluginSettings.builder().delegateSettings(delegate).build();
    }

    private static RunningMonitoring startOtlp(TimerKind timerKind, UnaryOperator<FixSessionsPluginSettings<?>> wrapper)
            throws IOException {
        StubServerProcess collector = StubServerProcess.start(StubOtlpServer.class, "http");
        AtomicReference<MeterRegistry> registry = new AtomicReference<>();
        FixSessionsPluginSettings<?> otlp = OtlpMicrometerMonitoringManagerSettings.builder()
                .instanceId(RunningMonitoring.INSTANCE_ID)
                .otlpEndpointUrl("http://127.0.0.1:" + collector.getPort())
                .startedMeterRegistryConsumer(registry::set)
                .defaultTimersSettings(timerKind.getSettings())
                .build();
        return RunningMonitoring.counted(wrapper.apply(otlp), registry::get, collector);
    }

    private static RunningMonitoring startMicrometros(TimerKind timerKind, boolean cachedClock) throws IOException {
        StubServerProcess collector = StubServerProcess.start(StubOtlpServer.class, "http");
        MicrometrosConsumerProcess consumer =
                MicrometrosConsumerProcess.start("http://127.0.0.1:" + collector.getPort() + StubOtlpServer.PATH);
        MeterRegistry registry = new MicrometrosMeterRegistry(MicrometrosSettings.builder()
                .applicationName("staffix-benchmark")
                .rootDirectory(consumer.getRootDirectory())
                .cachedClock(cachedClock)
                .build());
        consumer.awaitApplication();
        return RunningMonitoring.consumed(plugin(registry, timerKind), registry, consumer, collector);
    }

    /**
     * Starts what this needs beside the engine, such as a collector. The engine starts the plugin itself.
     *
     * @param timerKind what the engine's timers keep
     * @throws IOException if a process beside the engine cannot be started
     */
    public abstract RunningMonitoring start(TimerKind timerKind) throws IOException;
}
