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

import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.alerting.ThresholdAlertEvaluator;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;

import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Writes the entries of one of the queue's readers to the session's store or logger. What fails stays in the queue, on
 * disk, and is written again once the resource is back. What fails again with its resource up is written one entry at a
 * time, and only given up on alone.
 */
@Slf4j
abstract class QueueToResourceWriter extends Startable.SimpleStartable<QueueToResourceWriter> {

    private static final int NO_RUN = -1;
    private static final Duration DEFAULT_CHECK_INTERVAL = FixMessagesStoreSettings.DEFAULT_RESOURCE_CHECK_INTERVAL;

    final FixSessionId fixSessionId;
    private final String name;
    private final QueueReader reader;
    private final QueueEntrySerde serde;
    @Getter(AccessLevel.PACKAGE)
    private final TargetBacklog backlog;
    private final QueueReaderThreads threads;
    private final BooleanSupplier resourceAvailable;
    private final Supplier<String> resourceDescription;
    private final boolean batching;
    private final Consumer<QueueEntry> entryConsumer;
    private final QueueReaderThreads.BatchConsumer batchConsumer;
    private final ResourceWatch resourceWatch;
    @Getter
    private final Probe backlogProbe;
    private final Object readingLock;
    /**
     * The start being read for, {@link #NO_RUN} when none: a write outlasting its stop must not touch the next run.
     */
    private volatile int run;
    private int lastRun;
    private volatile boolean retryingFailedWrite;

    /**
     * @param name                "store" or "logger", what the threads, the logs and the probes say
     * @param resourceAvailable   whether what it writes to is up
     * @param resourceDescription what it writes to
     * @param checkInterval       how often that is checked once a write failed; zero for the stores' and loggers' default
     * @param alertClearDelay     how long it must stay up before its alert clears
     */
    QueueToResourceWriter(FixSessionId fixSessionId, String name, QueueReader reader, QueueEntrySerde serde, TargetBacklog backlog,
                          QueueReaderThreads threads, AsyncReaderSettings settings, BooleanSupplier resourceAvailable,
                          Supplier<String> resourceDescription, Duration checkInterval, Duration alertClearDelay) {
        this.fixSessionId = fixSessionId;
        this.name = name;
        this.reader = reader;
        this.serde = serde;
        this.backlog = backlog;
        this.threads = threads;
        this.resourceAvailable = resourceAvailable;
        this.resourceDescription = resourceDescription;
        this.batching = settings.getEventsBatching() > 0;
        this.entryConsumer = this::onEntry;
        this.batchConsumer = this::onBatch;
        this.resourceWatch = new ResourceWatch(name, resourceAvailable, resourceDescription,
                checkInterval.isZero() ? DEFAULT_CHECK_INTERVAL : checkInterval, alertClearDelay, () -> unregister(Deadline.immediate()),
                this::onResourceBack);
        this.backlogProbe = backlogProbe(name, backlog, settings.getQueueSizeThresholds());
        this.readingLock = new Object();
        this.run = NO_RUN;
    }

    /**
     * Writes one entry.
     */
    abstract void write(QueueEntry queueEntry) throws Exception;

    /**
     * Writes entries in one go, as far as what it writes to can.
     *
     * @param entries the entries, reused once the call returns
     * @param count   how many there are
     */
    abstract void write(QueueEntry[] entries, int count) throws Exception;

    /**
     * Whether an entry that failed alone is one a previous run had written already, read again after a crash. False
     * when there is no telling, so what a crash left unconfirmed may be written twice.
     */
    boolean isAlreadyWritten(QueueEntry queueEntry) {
        return false;
    }

    /**
     * Called for an entry that failed alone with its resource up: it is not written again.
     */
    void onLost(QueueEntry queueEntry) {
    }

    private static Probe backlogProbe(String name, TargetBacklog backlog, QueueSizeThresholdsSettings thresholds) {
        return Probe.builder()
                .name("async-" + name + "-queue")
                .description("Entries of the async pipeline waiting for the " + name)
                .evaluator(ThresholdAlertEvaluator.builder()
                        .value(backlog::getPending)
                        .valueLabel("entries queued")
                        .aboveThresholds(thresholds.getThresholds())
                        .build())
                .evaluationInterval(thresholds.getEvaluationInterval())
                .onlyWhileActive(false)
                .build();
    }

    Probe getResourceProbe() {
        return resourceWatch.getProbe();
    }

    final boolean isResourceAvailable() {
        return resourceAvailable.getAsBoolean();
    }

    final String getResourceDescription() {
        return resourceDescription.get();
    }

    /**
     * Whether writes wait for the resource to come back.
     */
    final boolean isWaitingForResource() {
        return resourceWatch.isStarted();
    }

    /**
     * Counts what a previous run left for this target. Called before reading starts, on a queue just started.
     */
    final void countBacklog() {
        long pending = 0;
        QueueEntry header = new QueueEntry();
        while (reader.poll(QueueEntrySerde.HEADER_ONLY, header)) {
            if (serde.isForTarget(header)) {
                pending++;
            }
        }
        reader.returnPolled();
        backlog.startFrom(pending);
    }

    final void startReading() {
        synchronized (readingLock) {
            newRun();
            register();
        }
    }

    /**
     * Starts with the resource down: reading starts once it is back.
     */
    final void startReadingOnceAvailable() {
        synchronized (readingLock) {
            newRun();
        }
        waitForResource();
    }

    /**
     * Writes what was left from a previous run, before the session starts.
     *
     * @param delay how long to wait for it; null not to wait
     */
    final void flushPreviousRun(@Nullable Duration delay) {
        flush(delay == null ? null : Deadline.of(delay));
    }

    /**
     * Waits for what is queued to be written, then stops reading.
     */
    final void stopReading(Deadline stopDeadline) {
        flush(stopDeadline);
        synchronized (readingLock) {
            run = NO_RUN;
        }
        // before the watch stops: a write failing meanwhile may still start it
        if (!unregister(stopDeadline)) {
            log.warn("FIX session {} stops while its {} is still being written to, that write will be done again at the next start",
                    fixSessionId, name);
        }
        resourceWatch.stop(stopDeadline);
    }

    /**
     * Waits for everything queued so far to be written.
     *
     * @param deadline how long to wait; null or immediate not to wait
     */
    private void flush(@Nullable Deadline deadline) {
        if (deadline == null || deadline.isImmediate() || backlog.getPending() == 0) {
            return;
        }
        log.info("Waiting up to {} for {} entries of FIX session {} to reach its {}", deadline.getRemainingTime(), backlog.getPending(),
                fixSessionId, name);
        if (!deadline.waitAsLongAs(() -> backlog.getPending() > 0)) {
            log.warn("{} entries of FIX session {} did not reach its {} in time, they stay queued", backlog.getPending(), fixSessionId, name);
        }
    }

    private void newRun() {
        retryingFailedWrite = false;
        run = ++lastRun;
    }

    private void register() {
        if (batching) {
            threads.registerBatching(reader, batchConsumer, serde);
        } else {
            threads.register(reader, entryConsumer, serde);
        }
    }

    private boolean unregister(Deadline deadline) {
        return threads.unregister(batching ? batchConsumer : entryConsumer, deadline);
    }

    private void onResourceBack() {
        synchronized (readingLock) {
            if (run != NO_RUN) {
                register();
            }
        }
    }

    private void onEntry(QueueEntry queueEntry) {
        int writingRun = run;
        try {
            write(queueEntry);
        } catch (Exception failure) {
            if (!failsWithTheResourceUp()) {
                retryLater(writingRun, failure);
                return;
            }
            giveUp(queueEntry, failure);
        }
        done(writingRun, 1);
    }

    private void onBatch(QueueEntry[] entries, int count) {
        int writingRun = run;
        try {
            write(entries, count);
        } catch (Exception failure) {
            if (!failsWithTheResourceUp()) {
                retryLater(writingRun, failure);
                return;
            }
            writeOneByOne(entries, count);
        }
        done(writingRun, count);
    }

    /**
     * Confirmed before it is counted: a stop waiting for the count then leaves nothing to be read again.
     */
    private void done(int writingRun, int count) {
        retryingFailedWrite = false;
        if (writingRun == run) {
            reader.confirmPolled();
            backlog.onProcessed(count);
        }
    }

    /**
     * Whether a write failed again though its resource is up, so waiting will not help. Its first failure says nothing:
     * a write can fail on a connection that died in an outage just ended, while the resource reports up.
     */
    private boolean failsWithTheResourceUp() {
        return retryingFailedWrite && isResourceAvailable();
    }

    private void writeOneByOne(QueueEntry[] entries, int count) {
        for (int i = 0; i < count; i++) {
            entries[i].rewindMessage();
            try {
                write(entries[i]);
            } catch (Exception failure) {
                giveUp(entries[i], failure);
            }
        }
    }

    private void giveUp(QueueEntry queueEntry, Exception failure) {
        if (isAlreadyWritten(queueEntry)) {
            log.info("A {} entry read again for FIX session {} had already reached its {}", queueEntry.getType(), fixSessionId, name);
        } else {
            onLost(queueEntry);
            log.error("A {} entry of FIX session {} did not reach its {}, it failed alone with the resource up", queueEntry.getType(),
                    fixSessionId, name, failure);
        }
    }

    /**
     * While starting or stopping, a first failure is tried again at once rather than at the next check: it is most
     * often a write that a crash left unconfirmed, which the store refuses for good.
     */
    private void retryLater(int writingRun, Exception failure) {
        int currentRun = run;
        boolean stopped = currentRun == NO_RUN;
        if (!stopped && currentRun != writingRun) {
            return;
        }
        boolean putBack = reader.returnPolled();
        if (stopped || !putBack) {
            return;
        }
        log.warn("Failed to write to the {} of FIX session {}, the write stays queued: {}", name, fixSessionId, failure.toString());
        boolean firstFailure = !retryingFailedWrite;
        retryingFailedWrite = true;
        if (isStarted() || !firstFailure) {
            waitForResource();
        }
    }

    private void waitForResource() {
        resourceWatch.start();
    }
}
