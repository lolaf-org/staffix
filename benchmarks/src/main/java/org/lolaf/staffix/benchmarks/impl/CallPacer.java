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

import java.util.concurrent.TimeUnit;

/**
 * Spaces a benchmark's calls at a steady rate, outside the timed call, so that work done behind the call, such as a
 * consumer draining a queue, keeps up as it would in production.
 */
public final class CallPacer {

    private final long callInterval;
    private long nextCallDue;

    /**
     * @param callsPerSecond 0 does not pace
     */
    public CallPacer(int callsPerSecond) {
        this.callInterval = callsPerSecond == 0 ? 0 : TimeUnit.SECONDS.toNanos(1) / callsPerSecond;
        this.nextCallDue = System.nanoTime();
    }

    /**
     * A call that took longer than the interval makes the next ones due at once, as a session's backlog would.
     */
    public void awaitCallDue() {
        if (callInterval > 0) {
            nextCallDue += callInterval;
            while (System.nanoTime() < nextCallDue) {
                Thread.onSpinWait();
            }
        }
    }
}
