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
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.search.Search;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.monitoring.FixMonitoringAttributes;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.benchmarks.otlp.StubServerProcess;
import org.lolaf.staffix.monitoring.micrometer.MeterRegistryConsumer;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.ToLongFunction;

/**
 * The monitoring of one benchmark trial: the plugin to register on the engine, and what runs beside it. Close it after
 * the engine stopped, as the engine exports one last time then.
 */
@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class RunningMonitoring implements AutoCloseable {

    /**
     * What a monitored session names in {@code fixSessionPluginsInstanceId}.
     */
    public static final String INSTANCE_ID = "metrics";

    static final ObjectRef<MeterRegistry> METERS = ObjectRef.of("meters", MeterRegistry.class);
    static final ObjectRef<MeterRegistryConsumer> STARTED_METERS = ObjectRef.of("started-meters", MeterRegistryConsumer.class);

    private static final double TOLERATED_LOSS = 0.001;
    private static final long DRAIN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Optional<FixSessionsPluginSettings<?>> pluginSettings;
    private final ObjectRegistry objects;
    /**
     * Counts the recordings of a message type, given by its code.
     */
    private final Optional<ToLongFunction<String>> recordingsCounter;
    private final Optional<MicrometrosConsumerProcess> consumer;
    private final Runnable stop;

    static RunningMonitoring none() {
        return new RunningMonitoring(Optional.empty(), ObjectRegistry.empty(), Optional.empty(), Optional.empty(), () -> { });
    }

    static RunningMonitoring uncounted(FixSessionsPluginSettings<?> pluginSettings, MeterRegistry registry) {
        return new RunningMonitoring(Optional.of(pluginSettings), ObjectRegistry.of(Map.of(METERS.getName(), registry)),
                Optional.empty(), Optional.empty(), () -> { });
    }

    static RunningMonitoring counted(FixSessionsPluginSettings<?> pluginSettings, StubServerProcess collector) {
        AtomicReference<MeterRegistry> registry = new AtomicReference<>();
        MeterRegistryConsumer startedMeters = registry::set;
        return new RunningMonitoring(Optional.of(pluginSettings), ObjectRegistry.of(Map.of(STARTED_METERS.getName(), startedMeters)),
                Optional.of(messageType -> recordings(registry.get(), messageType)), Optional.empty(), collector::close);
    }

    static RunningMonitoring consumed(FixSessionsPluginSettings<?> pluginSettings, MeterRegistry registry,
                                      MicrometrosConsumerProcess consumer, StubServerProcess collector) {
        return new RunningMonitoring(Optional.of(pluginSettings), ObjectRegistry.of(Map.of(METERS.getName(), registry)),
                Optional.of(consumer::recordings), Optional.of(consumer), () -> {
            registry.close();
            consumer.close();
            collector.close();
        });
    }

    /**
     * Empty when the engine is not monitored.
     */
    public Optional<FixSessionsPluginSettings<?>> getPluginSettings() {
        return pluginSettings;
    }

    /**
     * What the plugin's settings name, to give to the engine.
     */
    public ObjectRegistry getObjects() {
        return objects;
    }

    /**
     * The process the monitoring moves its work to, whose own cost counts too. Empty when there is none.
     */
    Optional<MicrometrosConsumerProcess> getConsumer() {
        return consumer;
    }

    /**
     * Fails when more than a few recordings were lost, as a kind that loses some looks cheaper than it is. Checks nothing
     * when no count is kept. The sessions must still exist, as their timers go with them.
     *
     * @param messageType the message type
     * @param messages    the messages of that type exchanged since the start, over every session
     */
    public void requireRecordings(MessageType messageType, long messages) {
        long deadline = System.nanoTime() + DRAIN_TIMEOUT_NANOS;
        OptionalLong recordings = recordings(messageType);
        while (recordings.isPresent() && recordings.getAsLong() < messages && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            recordings = recordings(messageType);
        }
        long lost = messages - recordings.orElse(messages);
        if (lost > messages * TOLERATED_LOSS) {
            throw new IllegalStateException(lost + " of " + messages + " recordings of " + messageType.code()
                    + " were lost: the measured cost is lower than it would be");
        }
        if (lost > 0) {
            log.warn("{} of {} recordings of {} were lost", lost, messages, messageType.code());
        }
    }

    private OptionalLong recordings(MessageType messageType) {
        return recordingsCounter.map(counter -> OptionalLong.of(counter.applyAsLong(messageType.code())))
                .orElseGet(OptionalLong::empty);
    }

    static long recordings(MeterRegistry registry, String messageType) {
        return Search.in(registry)
                .tag(FixMonitoringAttributes.FIX_MESSAGE_TYPE.getKey(), messageType)
                .timers().stream()
                .mapToLong(Timer::count)
                .sum();
    }

    @Override
    public void close() {
        stop.run();
    }
}
