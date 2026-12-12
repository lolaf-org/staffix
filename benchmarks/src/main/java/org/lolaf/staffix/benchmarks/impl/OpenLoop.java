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

import lombok.Getter;
import org.HdrHistogram.Histogram;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Sends QuoteRequests round-robin over counterparty sessions at a fixed rate, whatever the answers, and takes each
 * Quote's latency from the time its request was due: a stalled engine shows as latency rather than as a lower rate.
 */
final class OpenLoop {

    private static final long DRAIN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    @Getter
    private final List<LoadSession> sessions;
    private final int ratePerSecond;
    /**
     * Of the requests sent since the last {@link #reset()}, once drained.
     */
    @Getter
    private final Histogram latency;
    @Getter
    private long sent;
    @Getter
    private long sendingNanos;

    OpenLoop(int sessions, int ratePerSecond) {
        this.sessions = IntStream.range(0, sessions).mapToObj(i -> new LoadSession()).collect(Collectors.toUnmodifiableList());
        this.ratePerSecond = ratePerSecond;
        this.latency = LoadSession.newLatencyHistogram();
    }

    boolean isConnected() {
        return sessions.stream().allMatch(LoadSession::isConnected);
    }

    void reset() {
        sessions.forEach(session -> session.getLatency().reset());
        sent = 0;
    }

    /**
     * Busy spins between two requests, each due at its own time from the start.
     */
    long sendFor(int seconds) {
        long durationNanos = TimeUnit.SECONDS.toNanos(seconds);
        LoadSession[] targets = sessions.toArray(new LoadSession[0]);
        long start = System.nanoTime();
        long sending = 0;
        while (true) {
            long due = start + sending * 1_000_000_000L / ratePerSecond;
            if (due - start >= durationNanos) {
                break;
            }
            while (System.nanoTime() < due) {
                Thread.onSpinWait();
            }
            targets[(int) (sending % targets.length)].send(due);
            sending++;
        }
        sendingNanos = System.nanoTime() - start;
        sent = sending;
        return sending;
    }

    /**
     * Waits for the answers still expected.
     *
     * @return the requests never answered
     */
    long drain() {
        long deadline = System.nanoTime() + DRAIN_TIMEOUT_NANOS;
        while (unanswered() > 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        latency.reset();
        sessions.forEach(session -> latency.add(session.getLatency()));
        return unanswered();
    }

    long achievedRate() {
        return sent * 1_000_000_000L / sendingNanos;
    }

    private long unanswered() {
        return sessions.stream().mapToLong(LoadSession::getUnanswered).sum();
    }
}
