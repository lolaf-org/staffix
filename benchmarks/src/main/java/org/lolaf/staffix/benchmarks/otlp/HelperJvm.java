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

import lombok.experimental.UtilityClass;

import java.util.ArrayList;
import java.util.List;

/**
 * A JVM running beside a benchmark's, so that what it uses stays out of the measurement.
 */
@UtilityClass
public class HelperJvm {

    /**
     * The processors the helper JVMs run on, as {@code taskset -c} takes them. Unset, they share the benchmark's. An
     * environment variable, as JMH's forks inherit it.
     */
    private static final String CPUS_VARIABLE = "BENCHMARK_HELPER_CPUS";

    /**
     * @param mainClass a class whose {@code main} calls {@link #exitWithParent()}
     * @param arguments the arguments of that {@code main}
     * @return what starts the JVM, with this one's version and class path
     */
    public static ProcessBuilder of(Class<?> mainClass, String... arguments) {
        List<String> command = new ArrayList<>();
        String cpus = System.getenv(CPUS_VARIABLE);
        if (cpus != null && !cpus.isEmpty()) {
            command.addAll(List.of("taskset", "-c", cpus));
        }
        command.addAll(List.of(
                System.getProperty("java.home") + "/bin/java",
                "-cp", System.getProperty("java.class.path"),
                mainClass.getName()));
        command.addAll(List.of(arguments));
        return new ProcessBuilder(command);
    }

    /**
     * Ends this JVM with the one that started it, as JMH closes nothing after a trial that failed.
     */
    public static void exitWithParent() {
        ProcessHandle.current().parent().ifPresent(parent -> parent.onExit().thenRun(() -> System.exit(0)));
    }
}
