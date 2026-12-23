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
package org.lolaf.staffix.pipeline.async;

import lombok.Builder;
import lombok.Getter;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.ringos.idling.IdleStrategy;
import org.lolaf.ringos.idling.TimerSlackAwareBackoffIdleStrategy;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The threads reading the sessions' queues for one target, and the depths at which it is reported as falling behind.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public abstract class AsyncReaderSettings {

    /**
     * How many events are handed over in one write, to a store or a logger that takes batches. Zero, the default, hands
     * them over one by one.
     */
    @PositiveOrZero
    @Builder.Default
    private int eventsBatching = 0;
    /**
     * The longest an event waits for its batch to reach {@link #eventsBatching}.
     */
    @PositiveOrZero
    @Builder.Default
    private Duration batchingFlushInterval = Duration.ofMillis(100);
    /**
     * The threads sharing the sessions between them, each session being read by one of them. Raise it when a slow write for
     * one session holds back the others.
     */
    @Positive
    @Builder.Default
    private int readerThreadsCount = 1;
    /**
     * What a thread does when it finds nothing to read.
     */
    @Builder.Default
    private Supplier<IdleStrategy> readerThreadsIdleStrategy = () -> new TimerSlackAwareBackoffIdleStrategy(
            BackoffIdleStrategy.DEFAULT_MAX_SPINS, BackoffIdleStrategy.DEFAULT_MAX_YIELDS, TimeUnit.MICROSECONDS.toNanos(100), TimeUnit.MILLISECONDS.toNanos(5));

    /**
     * The most events a thread reads from one session before it moves to the next, when they are not batched.
     */
    @Positive
    @Builder.Default
    private int readerThreadMaxEventsPerSession = 1024;

    /**
     * The depths at which the session's alert is raised and cleared.
     */
    @Builder.Default
    private QueueSizeThresholdsSettings queueSizeThresholds = QueueSizeThresholdsSettings.builder().build();

    public boolean isBatching() {
        return eventsBatching > 0;
    }
}
