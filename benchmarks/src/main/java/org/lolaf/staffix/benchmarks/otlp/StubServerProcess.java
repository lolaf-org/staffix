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
package org.lolaf.staffix.benchmarks.otlp;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A stub OTLP receiver running in a JVM of its own, so that what it allocates stays out of the benchmark's.
 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class StubServerProcess implements AutoCloseable {

    private static final String PORT_ANNOUNCEMENT = "PORT ";

    private final Process process;
    @Getter
    private final int port;

    /**
     * Returns once the server listens.
     *
     * @param serverClass a class whose {@code main} calls {@link #exitWithParent()} and prints {@code PORT <n>} once
     *                    listening
     * @param arguments   the arguments of that {@code main}
     * @throws IOException if the process cannot be started
     */
    public static StubServerProcess start(Class<?> serverClass, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of(
                System.getProperty("java.home") + "/bin/java",
                "-cp", System.getProperty("java.class.path"),
                serverClass.getName()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        return new StubServerProcess(process, announcedPort(process, serverClass));
    }

    /**
     * Ends this JVM with the one that started it, as JMH closes nothing after a trial that failed.
     */
    public static void exitWithParent() {
        ProcessHandle.current().parent().ifPresent(parent -> parent.onExit().thenRun(() -> System.exit(0)));
    }

    private static int announcedPort(Process process, Class<?> serverClass) throws IOException {
        BufferedReader out = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = out.readLine()) != null) {
            if (line.startsWith(PORT_ANNOUNCEMENT)) {
                return Integer.parseInt(line.substring(PORT_ANNOUNCEMENT.length()).trim());
            }
        }
        throw new IllegalStateException(serverClass.getSimpleName() + " stopped without announcing its port");
    }

    @Override
    public void close() {
        process.destroy();
    }
}
