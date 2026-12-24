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

import lombok.extern.slf4j.Slf4j;
import org.HdrHistogram.Histogram;
import org.lolaf.betty.api.io.IOWorkersGroup;
import org.lolaf.betty.api.settings.IOWorkersGroupSettings;
import org.lolaf.betty.api.ss.WakeupSelectStrategy;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixAcceptorBuilder;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.FixInitiatorBuilder;
import org.lolaf.staffix.api.FixInitiatorTarget;
import org.lolaf.staffix.api.codec.FixMessageDecoder;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.benchmarks.fix44.msg.MessageTypes;
import org.lolaf.staffix.benchmarks.impl.MicrometrosConsumerMain.Request;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.lolaf.staffix.benchmarks.impl.HaPair.*;

/**
 * A monitored engine answering {@link #sessions} counterparty sessions at a fixed rate, and what its JVM uses meanwhile.
 * The counterparty and the generator run in the same JVM, unmonitored: they weigh on every kind alike, so only the
 * difference with {@code NO_MONITORING} says what monitoring costs. {@code cpu.background} is the Java threads' other
 * than the sessions' and the generator's: the async consumer's and the exports'. {@code consumer.*} is all that the
 * other JVM uses when a kind moves its work to one. Each iteration spans three exports.
 */
@Slf4j
@State(Scope.Benchmark)
public class MonitoringLoad {

    private static final String APPLICATION = "app";
    private static final String IO_THREADS_PREFIX = "IO-worker-";
    private static final int SENDING_SECONDS = 30;
    private static final double MEBIBYTE = 1 << 20;
    private static final double KIBIBYTE = 1 << 10;

    @Param({"NO_MONITORING", "MICROMETER_NOOP", "MICROMETER_OTLP", "MICROMETER_OTLP_ASYNC", "MICROMETROS",
            "MICROMETROS_CACHED_CLOCK"})
    MonitoringKind monitoring;
    @Param({"BUCKETS"})
    TimerKind timers;
    @Param({"SESSIONS_1", "SESSIONS_16"})
    HaParams.Sessions sessions;
    /**
     * QuoteRequests a second, over every session.
     */
    @Param({"RATE_10000_PER_S"})
    HaParams.Rate rate;

    private final List<Runnable> stops;
    private RunningMonitoring runningMonitoring;
    private OpenLoop load;
    private JvmUsage usage;
    private long generatorCpuNanos;
    private long backgroundCpuNanos;
    private long consumerCpuNanos;
    private long consumerAllocatedBytes;
    private long answeredSinceStart;

    public MonitoringLoad() {
        this.stops = new ArrayList<>();
    }

    @Setup(Level.Trial)
    public void setup() throws IOException {
        runningMonitoring = monitoring.start(timers);
        stops.add(runningMonitoring::close);
        int port = freePort();
        startMonitoredEngine(port);
        startCounterparty(port);
        await("logon", load::isConnected);
    }

    private void startMonitoredEngine(int port) {
        MemorySessionsSettingsStoreSettings.MemorySessionsSettingsStoreSettingsBuilder acceptors = MemorySessionsSettingsStoreSettings.builder();
        for (int i = 0; i < sessions.getCount(); i++) {
            acceptors.fixSessionSetting(monitored(session(acceptorId(name(i)), FixSession.FixSessionType.ACCEPTOR, APPLICATION, ReplicationMode.NONE)));
        }
        FixEngineBuilder.FixEngineBuilderBuilder<?, ?> builder = engine("monitored", MemoryMessageStoreSettings.builder().maxEntriesInMemory(0).build(),
                runningMonitoring.getPluginSettings().stream().toArray(FixSessionsPluginSettings<?>[]::new))
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().instanceId(APPLICATION)
                        .application(APPLICATION, new DeclaringAcceptorApplication()).build())
                .fixSessionsSettingsStore(acceptors.build());
        builder.objectRegistry(runningMonitoring.getObjects());
        start(builder).newAcceptor(FixAcceptorBuilder.builder().bindAddress(new InetSocketAddress("localhost", port))
                .ioWorkersGroup(stockIo()).build()).start();
    }

    private FixSessionSettings monitored(FixSessionSettings settings) {
        if (runningMonitoring.getPluginSettings().isEmpty()) {
            return settings;
        }
        return settings.toBuilder()
                .fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, RunningMonitoring.INSTANCE_ID)
                .build();
    }

    private void startCounterparty(int port) {
        load = new OpenLoop(sessions.getCount(), rate.getPerSecond());
        SimpleApplicationFactorySettings.SimpleApplicationFactorySettingsBuilder applications =
                SimpleApplicationFactorySettings.builder().instanceId(APPLICATION);
        MemorySessionsSettingsStoreSettings.MemorySessionsSettingsStoreSettingsBuilder initiators = MemorySessionsSettingsStoreSettings.builder();
        for (int i = 0; i < sessions.getCount(); i++) {
            applications.application(name(i), load.getSessions().get(i));
            initiators.fixSessionSetting(session(initiatorId(name(i)), FixSession.FixSessionType.INITIATOR, name(i), ReplicationMode.NONE));
        }
        FixEngine counterparty = start(engine("counterparty", MemoryMessageStoreSettings.builder().maxEntriesInMemory(0).build())
                .fixApplicationFactory(applications.build())
                .fixSessionsSettingsStore(initiators.build()));
        IOWorkersGroup io = stockIo();
        for (int i = 0; i < sessions.getCount(); i++) {
            counterparty.newInitiator(FixInitiatorBuilder.builder().instanceId(name(i)).ioWorkersGroup(io)
                    .mainTarget(FixInitiatorTarget.builder().fixSessionId(initiatorId(name(i)))
                            .connectAddress(new InetSocketAddress("localhost", port)).build())
                    .build()).start();
        }
    }

    private FixEngine start(FixEngineBuilder.FixEngineBuilderBuilder<?, ?> builder) {
        FixEngine engine = builder.build().instance();
        engine.start();
        stops.add(() -> engine.stop(Deadline.of(Duration.ofSeconds(5))));
        return engine;
    }

    private static IOWorkersGroup stockIo() {
        return IOWorkersGroupSettings.builder()
                .ioThreadGroup(IOWorkersGroupSettings.IOThreadGroup.builder().selectStrategy(new WakeupSelectStrategy(1)).build())
                .build().newInstance();
    }

    private static String name(int session) {
        return "S" + session;
    }

    @Setup(Level.Iteration)
    public void startIteration() {
        load.reset();
    }

    /**
     * @return the requests sent
     */
    public long run() {
        long consumerCpuAtStart = askConsumer(Request.CPU_NANOS);
        long consumerAllocatedAtStart = askConsumer(Request.ALLOCATED_BYTES);
        JvmUsage start = JvmUsage.now();
        long sent = load.sendFor(SENDING_SECONDS);
        usage = JvmUsage.now().since(start);
        consumerCpuNanos = askConsumer(Request.CPU_NANOS) - consumerCpuAtStart;
        consumerAllocatedBytes = askConsumer(Request.ALLOCATED_BYTES) - consumerAllocatedAtStart;
        String generator = Thread.currentThread().getName();
        generatorCpuNanos = usage.getCpuNanosByThread().get(generator);
        backgroundCpuNanos = usage.getCpuNanosByThread().entrySet().stream()
                .filter(thread -> !thread.getKey().equals(generator) && !thread.getKey().startsWith(IO_THREADS_PREFIX))
                .mapToLong(Map.Entry::getValue)
                .sum();
        return sent;
    }

    @TearDown(Level.Iteration)
    public void endIteration() {
        long unanswered = load.drain();
        if (unanswered > 0) {
            throw new IllegalStateException(unanswered + " requests were not answered");
        }
        answeredSinceStart += load.getSent();
        runningMonitoring.requireRecordings(MessageTypes.QuoteRequest, answeredSinceStart);
        runningMonitoring.requireRecordings(MessageTypes.Quote, answeredSinceStart);

        Histogram latency = load.getLatency();
        report("cpu", millisPerSecond(usage.getCpuNanos() - generatorCpuNanos), "ms/s");
        report("cpu.background", millisPerSecond(backgroundCpuNanos), "ms/s");
        report("allocated", perSecond(usage.getAllocatedBytes()) / KIBIBYTE, "KiB/s");
        report("collections", usage.getCollections(), "count");
        report("heap.live", JvmUsage.liveHeapBytes() / MEBIBYTE, "MiB");
        if (runningMonitoring.getConsumer().isPresent()) {
            report("consumer.cpu", millisPerSecond(consumerCpuNanos), "ms/s");
            report("consumer.allocated", perSecond(consumerAllocatedBytes) / KIBIBYTE, "KiB/s");
            report("consumer.heap.live", askConsumer(Request.LIVE_HEAP_BYTES) / MEBIBYTE, "MiB");
        }
        report("latency.p50", latency.getValueAtPercentile(50) / 1e3, "us");
        report("latency.p99", latency.getValueAtPercentile(99) / 1e3, "us");
        report("latency.p99.9", latency.getValueAtPercentile(99.9) / 1e3, "us");
        log.info("CPU ms/s by thread: {}", usage.getCpuNanosByThread().entrySet().stream()
                .filter(thread -> millisPerSecond(thread.getValue()) >= 0.01)
                .map(thread -> String.format("%s %.2f", thread.getKey(), millisPerSecond(thread.getValue())))
                .collect(Collectors.joining(", ")));
    }

    private long askConsumer(Request request) {
        return runningMonitoring.getConsumer().map(consumer -> consumer.ask(request)).orElse(0L);
    }

    private static void report(String name, double value, String unit) {
        log.info("{} {} {}", name, String.format("%.2f", value), unit);
        LoadCostsProfiler.report(name, value, unit);
    }

    private double perSecond(long amount) {
        return (double) amount * TimeUnit.SECONDS.toNanos(1) / usage.getTimeNanos();
    }

    private double millisPerSecond(long nanos) {
        return perSecond(nanos) / TimeUnit.MILLISECONDS.toNanos(1);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        for (int i = stops.size() - 1; i >= 0; i--) {
            stops.get(i).run();
        }
    }

    /**
     * Declares every message type of the dictionary, each getting its timers: an application exchanges more types than
     * the two of this load, and the heap and the exports grow with them.
     */
    private static final class DeclaringAcceptorApplication extends StaffixEngine.AcceptorApplication {

        @Override
        public List<FixMessageDecoder> setup(FixSessionSettings fixSessionSettings, FixSession fixSession, Set<MessageType> encodedMessagesTypes) {
            encodedMessagesTypes.addAll(List.of(MessageTypes.values()));
            return super.setup(fixSessionSettings, fixSession, encodedMessagesTypes);
        }
    }
}
