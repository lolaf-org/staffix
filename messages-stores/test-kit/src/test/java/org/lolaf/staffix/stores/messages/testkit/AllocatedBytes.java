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
package org.lolaf.staffix.stores.messages.testkit;

import lombok.experimental.UtilityClass;

import java.lang.management.ManagementFactory;

/**
 * Counts what the calling thread allocates, to test that a warmed up path allocates nothing.
 */
@UtilityClass
public class AllocatedBytes {

    private static final com.sun.management.ThreadMXBean THREADS = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final int ATTEMPTS = 20;

    /**
     * Measures several times and keeps the fewest, so only what every attempt allocates counts.
     *
     * @param warmUp   how many calls to make before measuring
     * @param measured how many calls each measure makes
     * @return the fewest bytes {@code task} allocated over {@code measured} calls
     */
    public static long fewestPerMeasure(Runnable task, int warmUp, int measured) {
        repeat(task, warmUp);
        long fewest = Long.MAX_VALUE;
        for (int attempt = 0; attempt < ATTEMPTS && fewest > 0; attempt++) {
            long start = allocatedByThisThread();
            long measuringCost = allocatedByThisThread() - start;
            long before = allocatedByThisThread();
            repeat(task, measured);
            fewest = Math.min(fewest, allocatedByThisThread() - before - measuringCost);
        }
        return fewest;
    }

    private static void repeat(Runnable task, int times) {
        for (int i = 0; i < times; i++) {
            task.run();
        }
    }

    private static long allocatedByThisThread() {
        return THREADS.getThreadAllocatedBytes(Thread.currentThread().getId());
    }
}
