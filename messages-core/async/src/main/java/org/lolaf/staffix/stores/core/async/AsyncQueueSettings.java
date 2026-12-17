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
package org.lolaf.staffix.stores.core.async;

import lombok.Builder;
import lombok.Getter;
import lombok.experimental.SuperBuilder;
import net.openhft.chronicle.queue.RollCycle;
import net.openhft.chronicle.queue.RollCycles;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder;
import org.jspecify.annotations.NullMarked;
import org.lolaf.staffix.api.session.FixSessionId;

import java.time.Duration;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Where each session's queue is, how its files roll, and how its pages are readied ahead of the writer.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public class AsyncQueueSettings {

    /**
     * Directory holding each session's Chronicle queue, which keeps queued work across a restart.
     */
    private String asyncQueueDirectory;
    /**
     * A configurable {@link Function} that determines the {@link RollCycle} to be used
     * for a given {@link FixSessionId}. The roll cycle defines how data should roll over
     * (e.g., based on time or size) in the underlying queue or store.
     * <p>
     * This variable is initialized with a default implementation that maps each session ID
     * to {@link RollCycles#FAST_HOURLY}, which rolls data hourly for high-throughput scenarios.
     * <p>
     * Can be customized to provide different roll cycle behavior per session as needed.
     */
    @Builder.Default
    private Function<FixSessionId, RollCycle> rollCycleProvider = sid -> RollCycles.FAST_HOURLY;
    /**
     * Consumer to allow custom chronicle queue builder tuning for a given fix session, called when its queue is started
     */
    @Builder.Default
    private BiConsumer<FixSessionId, SingleChronicleQueueBuilder> builderConfigurer = (sid, builder) -> {
        // nothing to do by default
    };
    /**
     * How often a thread of its own touches the pages ahead of each queue's writer, so that an append does not take a
     * page fault. {@link Duration#ZERO} turns pretouching off and saves the thread; appends then fault on every new
     * page.
     */
    @Builder.Default
    private Duration pretouchInterval = Duration.ofMillis(1);

    /**
     * How far ahead of each queue's writer the pages are touched, as the time the writer takes to reach them at its
     * recent rate. It must outlast the pretouch thread's longest stall, which can be far longer than
     * {@link #pretouchInterval}: raise it if a session's {@code async.*.pretouch.missed.pages} counter keeps rising.
     * {@link Duration#ZERO} keeps the distance at {@link #pretouchMinAheadBytes}.
     */
    @Builder.Default
    private Duration pretouchAheadTime = Duration.ofMillis(40);

    /**
     * The least distance ahead of each queue's writer, which covers a burst from idle before the measured rate catches
     * up. The distance is capped at half the queue file's chunk size, since past a chunk the writer has not reached
     * yet the touched pages could be unmapped before it gets there.
     */
    @Builder.Default
    private long pretouchMinAheadBytes = 1 << 20;

    public boolean isPretouching() {
        return pretouchInterval.toNanos() > 0;
    }
}
