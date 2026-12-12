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

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.lolaf.staffix.benchmarks.impl.MicrometrosConsumerMain.Request;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * A {@link MicrometrosConsumerMain} and the shared memory it reads, a directory of its own so that no other consumer of
 * the machine takes the benchmark's samples.
 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
final class MicrometrosConsumerProcess implements AutoCloseable {

    private static final Path SHARED_MEMORY = Paths.get("/dev/shm");
    private static final long DISCOVERY_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long STOP_TIMEOUT_SECONDS = 10;

    private final Process process;
    private final BufferedReader answers;
    private final PrintStream requests;
    @Getter
    private final Path rootDirectory;

    static MicrometrosConsumerProcess start(String collectorUrl) throws IOException {
        Path rootDirectory = Files.isDirectory(SHARED_MEMORY)
                ? Files.createTempDirectory(SHARED_MEMORY, "staffix-benchmark-")
                : Files.createTempDirectory("staffix-benchmark-");
        Process process = new ProcessBuilder(
                System.getProperty("java.home") + "/bin/java",
                "-cp", System.getProperty("java.class.path"),
                MicrometrosConsumerMain.class.getName(), rootDirectory.toString(), collectorUrl)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        return new MicrometrosConsumerProcess(process,
                new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)),
                new PrintStream(process.getOutputStream(), true, StandardCharsets.UTF_8),
                rootDirectory);
    }

    /**
     * Returns once the consumer reads the application's shared memory: what is recorded before may be lost.
     */
    void awaitApplication() {
        long deadline = System.nanoTime() + DISCOVERY_TIMEOUT_NANOS;
        while (ask(Request.APPLICATIONS) == 0) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("The micrometros consumer found no application in " + rootDirectory);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    long recordings(String messageType) {
        return ask(Request.RECORDINGS + " " + messageType);
    }

    long ask(Request request) {
        return ask(request.name());
    }

    private long ask(String request) {
        requests.println(request);
        try {
            String line;
            while ((line = answers.readLine()) != null) {
                if (line.startsWith(MicrometrosConsumerMain.ANSWER)) {
                    return Long.parseLong(line.substring(MicrometrosConsumerMain.ANSWER.length()));
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        throw new IllegalStateException("The micrometros consumer stopped");
    }

    @Override
    public void close() {
        requests.close();
        try {
            if (!process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
