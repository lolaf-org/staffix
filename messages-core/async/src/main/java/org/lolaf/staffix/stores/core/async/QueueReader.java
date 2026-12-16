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

import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueue;
import net.openhft.chronicle.wire.DocumentContext;
import org.lolaf.staffix.api.session.FixSessionId;

import java.util.concurrent.atomic.AtomicLong;

/**
 * One consumer's position in a {@link PersistentQueue}, independent of the queue's other readers. Not thread safe: one
 * thread at a time polls it, then confirms or puts back what it polled.
 */
@Slf4j
public final class QueueReader<T extends AsyncEvent> {

    @Getter(AccessLevel.PACKAGE)
    private final PersistentQueue<T> queue;
    private final FixSessionId fixSessionId;
    @Getter(AccessLevel.PACKAGE)
    private final String name;
    private final AtomicLong polls;
    /**
     * Named, so its position outlives the process: it only ever moves past what was confirmed, so a crash reads again
     * what was polled and not confirmed.
     */
    private ExcerptTailer confirmedTailer;
    private ExcerptTailer tailer;
    private int unconfirmedPolls;
    private long firstUnconfirmedIndex;
    private long backlogAtStart;
    /**
     * The oldest cycle this reader may still need, {@link Integer#MIN_VALUE} until it has a position.
     */
    @Getter(AccessLevel.PACKAGE)
    private volatile int confirmedCycle;

    QueueReader(PersistentQueue<T> queue, FixSessionId fixSessionId, String name) {
        this.queue = queue;
        this.fixSessionId = fixSessionId;
        this.name = name;
        this.polls = new AtomicLong();
        this.confirmedCycle = Integer.MIN_VALUE;
    }

    /**
     * Takes back the position stored under {@code positionName}, and returns how many events follow it.
     */
    long open(SingleChronicleQueue chronicleQueue, String positionName) {
        confirmedTailer = chronicleQueue.createTailer(positionName);
        confirmedTailer.singleThreadedCheckDisabled(true);
        tailer = chronicleQueue.createTailer();
        tailer.singleThreadedCheckDisabled(true);
        unconfirmedPolls = 0;
        backlogAtStart = 0;
        try (DocumentContext dc = confirmedTailer.readingDocument()) {
            if (dc.isPresent()) {
                tailer.moveToIndex(dc.index());
                long lastQueueWriteIndex = chronicleQueue.lastIndex();
                long lastQueueReadIndex = confirmedTailer.lastReadIndex();
                log.debug("Reader {} of FIX session {} is at index {}, the last one written is {}", positionName, fixSessionId,
                        lastQueueReadIndex, lastQueueWriteIndex);
                backlogAtStart = chronicleQueue.countExcerpts(lastQueueReadIndex, lastQueueWriteIndex) + 1;
                dc.rollbackOnClose();
            } else {
                tailer.toEnd();
            }
        }
        confirmedCycle = confirmedTailer.cycle();
        return backlogAtStart;
    }

    /**
     * Counts as polled already what this reader is ahead of the slowest one, whose backlog is {@code offersAtStart}.
     */
    void countFrom(long offersAtStart) {
        polls.set(offersAtStart - backlogAtStart);
    }

    void close() {
        unconfirmedPolls = 0;
        tailer.close();
        tailer = null;
        confirmedTailer.close();
        confirmedTailer = null;
    }

    /**
     * How many of the queue's {@link PersistentQueue#offersCount()} this reader is past.
     */
    public long pollsCount() {
        return polls.get();
    }

    public int getSize() {
        return (int) (queue.offersCount() - polls.get());
    }

    public boolean isEmpty() {
        return getSize() == 0;
    }

    public boolean poll(AsyncEventSerde<T> asyncEventSerde, T target) {
        ExcerptTailer localTailer = tailer;
        if (localTailer == null) {
            // the queue has been stopped while a reader thread was still polling it
            return false;
        }
        try (DocumentContext dc = localTailer.readingDocument()) {
            if (dc.isPresent()) {
                if (unconfirmedPolls++ == 0) {
                    firstUnconfirmedIndex = dc.index();
                }
                asyncEventSerde.deserialize(dc, target);
                polls.getAndIncrement();
                return true;
            }
        }
        return false;
    }

    /**
     * The events polled since the last confirmation are stored: this reader will not be given them again, and files
     * holding nothing else may go once every other reader is past them too.
     */
    public void confirmPolled() {
        ExcerptTailer localTailer = confirmedTailer;
        if (unconfirmedPolls == 0 || localTailer == null) {
            return;
        }
        for (; unconfirmedPolls > 0; unconfirmedPolls--) {
            try (DocumentContext dc = localTailer.readingDocument()) {
                if (!dc.isPresent()) {
                    log.error("Unable to confirm a polled event of FIX session {}, abnormal situation", fixSessionId);
                    break;
                }
            }
        }
        unconfirmedPolls = 0;
        confirmedCycle = localTailer.cycle();
        queue.onConfirmed();
    }

    /**
     * Puts back the events polled since the last confirmation, so the next poll reads them again.
     *
     * @return false when the queue is stopped: they are read again at its next start
     */
    public boolean returnPolled() {
        ExcerptTailer localTailer = tailer;
        if (localTailer == null) {
            return false;
        }
        if (unconfirmedPolls > 0) {
            if (!localTailer.moveToIndex(firstUnconfirmedIndex)) {
                return false;
            }
            polls.addAndGet(-unconfirmedPolls);
            unconfirmedPolls = 0;
        }
        return true;
    }
}
