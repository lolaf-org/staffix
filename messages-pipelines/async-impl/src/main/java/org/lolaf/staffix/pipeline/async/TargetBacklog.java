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

import java.util.concurrent.atomic.AtomicLong;

/**
 * How many of the queue's entries are for one target, and how many of them it is done with. The queue's own counts
 * cannot tell: they include the other target's.
 */
final class TargetBacklog {

    private final AtomicLong offered;
    private final AtomicLong processed;

    TargetBacklog() {
        this.offered = new AtomicLong();
        this.processed = new AtomicLong();
    }

    void startFrom(long pending) {
        processed.set(0);
        offered.set(pending);
    }

    /**
     * Only called by the session's thread, so it needs no atomic increment.
     */
    void onOffered() {
        offered.lazySet(offered.get() + 1);
    }

    void onProcessed(int count) {
        processed.addAndGet(count);
    }

    long getOffered() {
        return offered.get();
    }

    boolean isProcessedUpTo(long offeredCount) {
        return processed.get() >= offeredCount;
    }

    /**
     * Never negative, though an entry can be processed just before its offer is counted.
     */
    long getPending() {
        return Math.max(0, offered.get() - processed.get());
    }
}
