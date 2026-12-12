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

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.Value;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.Map;
import java.util.TreeMap;

/**
 * What this JVM has used since it started: the difference of two snapshots is what it used between them.
 */
@Value
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
class JvmUsage {

    private static final int COLLECTIONS_FOR_LIVE_HEAP = 3;

    long timeNanos;
    long cpuNanos;
    /**
     * By the threads alive at the snapshot.
     */
    long allocatedBytes;
    long collections;
    /**
     * By name, the threads sharing one added up.
     */
    Map<String, Long> cpuNanosByThread;

    static JvmUsage now() {
        ThreadMXBean threads = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        long[] ids = threads.getAllThreadIds();
        long allocated = 0;
        for (long threadAllocated : threads.getThreadAllocatedBytes(ids)) {
            allocated += Math.max(0, threadAllocated);
        }
        Map<String, Long> cpuByThread = new TreeMap<>();
        for (ThreadInfo thread : threads.getThreadInfo(ids)) {
            if (thread != null) {
                cpuByThread.merge(thread.getThreadName(), Math.max(0, threads.getThreadCpuTime(thread.getThreadId())), Long::sum);
            }
        }
        return new JvmUsage(System.nanoTime(),
                ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class).getProcessCpuTime(),
                allocated,
                ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(GarbageCollectorMXBean::getCollectionCount).sum(),
                cpuByThread);
    }

    JvmUsage since(JvmUsage start) {
        Map<String, Long> cpuByThread = new TreeMap<>();
        cpuNanosByThread.forEach((thread, cpu) -> cpuByThread.put(thread, cpu - start.cpuNanosByThread.getOrDefault(thread, 0L)));
        return new JvmUsage(timeNanos - start.timeNanos, cpuNanos - start.cpuNanos, allocatedBytes - start.allocatedBytes,
                collections - start.collections, cpuByThread);
    }

    /**
     * Collects the garbage first, which no snapshot should span.
     */
    static long liveHeapBytes() {
        for (int i = 0; i < COLLECTIONS_FOR_LIVE_HEAP; i++) {
            System.gc();
        }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }
}
