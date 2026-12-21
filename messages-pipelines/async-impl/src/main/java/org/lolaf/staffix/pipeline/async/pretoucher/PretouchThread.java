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
package org.lolaf.staffix.pipeline.async.pretoucher;

import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.pipeline.async.thread.StoppableThread;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.locks.LockSupport;

/**
 * Pretouches every added queue on a fixed interval.
 *
 * <p>A thread of its own rather than a reader's: a reader can spend a long time inside a slow store, and the
 * pages ahead of a busy writer would run out meanwhile.
 */
public final class PretouchThread implements Runnable {

    private final long intervalNanos;
    private final StoppableThread thread;
    private final Set<Pretouchable> queues;

    public PretouchThread(String instanceId, ThreadFactory threadFactory, Duration interval) {
        this.intervalNanos = interval.toNanos();
        this.thread = new StoppableThread("Staffix-async-queue-pretoucher-" + instanceId, threadFactory, this);
        this.queues = new CopyOnWriteArraySet<>();
    }

    public void add(Pretouchable queue) {
        queues.add(queue);
    }

    public void remove(Pretouchable queue) {
        queues.remove(queue);
    }

    public void start() {
        thread.start();
    }

    public void stop(Deadline stopDeadline) {
        thread.stop(stopDeadline);
    }

    @Override
    public void run() {
        while (thread.isRunning()) {
            for (Pretouchable queue : queues) {
                queue.pretouch();
            }
            LockSupport.parkNanos(intervalNanos);
        }
    }
}
