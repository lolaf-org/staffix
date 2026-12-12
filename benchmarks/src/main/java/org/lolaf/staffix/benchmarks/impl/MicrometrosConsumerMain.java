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

import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.registry.otlp.OtlpConfig;
import io.micrometer.registry.otlp.OtlpMeterRegistry;
import org.lolaf.micrometros.consumer.ConsumerSettings;
import org.lolaf.micrometros.consumer.MicrometrosConsumer;
import org.lolaf.micrometros.core.session.ProducerIdentity;
import org.lolaf.staffix.benchmarks.otlp.StubServerProcess;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

/**
 * The micrometros consumer in a JVM of its own, pushing to the collector as often as staffix's OTLP plugin does. It
 * answers each {@link Request} read on its standard input with a line starting with {@link #ANSWER}.
 */
public final class MicrometrosConsumerMain {

    static final String ANSWER = "ANSWER ";

    private final List<MeterRegistry> targetRegistries;
    private final Map<String, String> otlpSettings;

    private MicrometrosConsumerMain(String collectorUrl) {
        this.targetRegistries = new CopyOnWriteArrayList<>();
        this.otlpSettings = Map.of("otlp.url", collectorUrl, "otlp.step", "10s");
    }

    /**
     * @param args the directory of the shared memory, deleted when this JVM ends, then the URL of the collector
     * @throws IOException if the requests cannot be read
     */
    public static void main(String[] args) throws IOException {
        StubServerProcess.exitWithParent();
        Path rootDirectory = Paths.get(args[0]);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> delete(rootDirectory)));
        MicrometrosConsumerMain main = new MicrometrosConsumerMain(args[1]);
        try (MicrometrosConsumer consumer = new MicrometrosConsumer(
                ConsumerSettings.builder().rootDirectory(rootDirectory).build(),
                main::newTargetRegistry, new SimpleMeterRegistry())) {
            consumer.start();
            main.answerRequests();
        }
    }

    private static void delete(Path directory) {
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(file);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private MeterRegistry newTargetRegistry(ProducerIdentity identity, Clock sampleClock) {
        MeterRegistry targetRegistry = new OtlpMeterRegistry((OtlpConfig) otlpSettings::get, sampleClock);
        targetRegistries.add(targetRegistry);
        return targetRegistry;
    }

    private void answerRequests() throws IOException {
        BufferedReader requests = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String request;
        while ((request = requests.readLine()) != null) {
            String[] kindAndArgument = request.split(" ");
            System.out.println(ANSWER + answer(Request.valueOf(kindAndArgument[0]), kindAndArgument));
        }
    }

    private long answer(Request request, String[] kindAndArgument) {
        switch (request) {
            case APPLICATIONS:
                return targetRegistries.size();
            case RECORDINGS:
                return targetRegistries.stream()
                        .mapToLong(registry -> RunningMonitoring.recordings(registry, kindAndArgument[1]))
                        .sum();
            case CPU_NANOS:
                return JvmUsage.now().getCpuNanos();
            case ALLOCATED_BYTES:
                return JvmUsage.now().getAllocatedBytes();
            case LIVE_HEAP_BYTES:
                return JvmUsage.liveHeapBytes();
            default:
                throw new IllegalArgumentException("Unknown request " + request);
        }
    }

    enum Request {
        /**
         * The applications found so far.
         */
        APPLICATIONS,
        /**
         * The recordings of the message type given as argument.
         */
        RECORDINGS,
        CPU_NANOS,
        ALLOCATED_BYTES,
        LIVE_HEAP_BYTES
    }
}
