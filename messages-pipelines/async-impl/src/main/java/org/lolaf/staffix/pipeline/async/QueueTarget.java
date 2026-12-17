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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.stores.core.async.AsyncEventSerde;
import org.lolaf.staffix.stores.core.async.AsyncReaderSettings;
import org.lolaf.staffix.stores.core.async.AsyncStoreThreads;
import org.lolaf.staffix.stores.core.async.QueueReader;
import org.lolaf.staffix.stores.core.async.QueueSizeEvaluator;
import org.lolaf.staffix.stores.core.async.UnderlyingResourceWatchContext;

import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What one of the queue's readers writes to. What fails stays in the queue, on disk, and is written again once the
 * resource is back. What fails again with its resource up is written one record at a time, and only given up on alone.
 */
@Slf4j
abstract class QueueTarget extends Startable.SimpleStartable<QueueTarget> {

    private static final int NO_RUN = -1;

    final FixSessionId fixSessionId;
    private final String name;
    private final QueueReader<PipelineRecord> reader;
    private final RecordSerde serde;
    private final TargetBacklog backlog;
    private final AsyncStoreThreads<PipelineRecord> threads;
    private final BooleanSupplier resourceAvailable;
    private final Supplier<String> resourceDescription;
    private final Consumer<PipelineRecord> recordConsumer;
    private final Consumer<PipelineRecord[]> batchConsumer;
    /**
     * The batch being written, without the records of the other target; null when records are written one by one.
     */
    @Nullable
    private final PipelineRecord[] batch;
    private final UnderlyingResourceWatchContext<PipelineRecord> resourceWatch;
    @Getter
    private final Probe backlogProbe;
    @Getter
    private final Probe resourceProbe;
    private final Object readingLock;
    /**
     * The start being read for, {@link #NO_RUN} when none: a write outlasting its stop must not touch the next run.
     */
    private volatile int run;
    private int lastRun;
    private volatile boolean retryingFailedWrite;
    private Exception lastWriteFailure;

    /**
     * @param name                "store" or "logger", what the threads, the logs and the probes say
     * @param resourceAvailable   whether what it writes to is up
     * @param resourceDescription what it writes to
     * @param checkInterval       how often that is checked once a write failed; zero for the engine's default
     * @param alertClearDelay     how long it must stay up before its alert clears
     */
    QueueTarget(FixSessionId fixSessionId, String name, QueueReader<PipelineRecord> reader, RecordSerde serde, TargetBacklog backlog,
                AsyncStoreThreads<PipelineRecord> threads, AsyncReaderSettings settings, BooleanSupplier resourceAvailable,
                Supplier<String> resourceDescription, Duration checkInterval, Duration alertClearDelay) {
        this.fixSessionId = fixSessionId;
        this.name = name;
        this.reader = reader;
        this.serde = serde;
        this.backlog = backlog;
        this.threads = threads;
        this.resourceAvailable = resourceAvailable;
        this.resourceDescription = resourceDescription;
        this.recordConsumer = this::onRecord;
        this.batchConsumer = this::onBatch;
        this.batch = settings.getEventsBatching() > 0 ? new PipelineRecord[settings.getEventsBatching()] : null;
        this.resourceWatch = new UnderlyingResourceWatchContext<>(resourceAvailable, "async " + name, checkInterval,
                () -> unregister(Deadline.immediate()), this::onResourceBack, "async-" + name + "-resource",
                "Availability of what the async pipeline's " + name + " writes to");
        Probe watched = resourceWatch.getResourceDownProbe();
        this.resourceProbe = Probe.builder().name(watched.getName()).description(watched.getDescription())
                .evaluator(watched.getEvaluator().withClearDelay(alertClearDelay)).onlyWhileActive(false).build();
        this.backlogProbe = QueueSizeEvaluator.probe("async-" + name + "-queue", "Records of the async pipeline waiting for the " + name,
                () -> (int) Math.min(Integer.MAX_VALUE, backlog.getPending()), settings.getQueueSizeThresholdsSettings());
        this.readingLock = new Object();
        this.run = NO_RUN;
    }

    /**
     * Writes one record.
     */
    abstract void write(PipelineRecord pipelineRecord) throws Exception;

    /**
     * Writes records in one go, as far as what it writes to can.
     *
     * @param records the records, reused once the call returns
     * @param count   how many there are
     */
    abstract void write(PipelineRecord[] records, int count) throws Exception;

    /**
     * Whether a record that failed alone is one a previous run had written already, read again after a crash.
     */
    abstract boolean isAlreadyWritten(PipelineRecord pipelineRecord);

    /**
     * Called for a record that failed alone with its resource up: it is not written again.
     */
    abstract void onLost(PipelineRecord pipelineRecord, Exception failure);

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
        PipelineRecord header = new PipelineRecord();
        AsyncEventSerde<PipelineRecord> headerSerde = serde.headerOnly();
        while (reader.poll(headerSerde, header)) {
            if (serde.isForTarget(header)) {
                pending++;
            }
        }
        reader.returnPolled();
        backlog.startFrom(pending);
    }

    final void startReading() {
        synchronized (readingLock) {
            retryingFailedWrite = false;
            run = ++lastRun;
            register();
        }
    }

    /**
     * Starts with the resource down: reading starts once it is back.
     */
    final void startReadingOnceAvailable() {
        synchronized (readingLock) {
            retryingFailedWrite = false;
            run = ++lastRun;
        }
        waitForResource();
    }

    final void stopReading(Deadline stopDeadline) {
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
    final void flush(@Nullable Deadline deadline) {
        if (deadline == null || deadline.isImmediate() || backlog.getPending() == 0) {
            return;
        }
        log.info("Waiting up to {} for {} records of FIX session {} to reach its {}", deadline.getRemainingTime(), backlog.getPending(),
                fixSessionId, name);
        if (!deadline.waitAsLongAs(() -> backlog.getPending() > 0)) {
            log.warn("{} records of FIX session {} did not reach its {} in time, they stay queued", backlog.getPending(), fixSessionId, name);
        }
    }

    private void register() {
        if (batch != null) {
            threads.registerBatching(reader, batchConsumer, serde, PipelineRecord.class);
        } else {
            threads.register(reader, recordConsumer, serde);
        }
    }

    private boolean unregister(Deadline deadline) {
        return batch != null ? threads.unregisterBatching(batchConsumer, deadline) : threads.unregister(recordConsumer, deadline);
    }

    private void onResourceBack() {
        synchronized (readingLock) {
            if (run != NO_RUN) {
                register();
            }
        }
    }

    private void onRecord(PipelineRecord pipelineRecord) {
        if (!serde.isForTarget(pipelineRecord)) {
            return;
        }
        int writingRun = run;
        if (isWritten(pipelineRecord)) {
            retryingFailedWrite = false;
            confirm(writingRun, 1);
        } else if (failsWithTheResourceUp()) {
            logAlreadyWritten(giveUpOn(pipelineRecord) ? 1 : 0);
            confirm(writingRun, 1);
        } else {
            retryLater(writingRun);
        }
    }

    private void onBatch(PipelineRecord[] read) {
        int writingRun = run;
        int count = 0;
        for (PipelineRecord pipelineRecord : read) {
            if (pipelineRecord == null) {
                break;
            }
            if (serde.isForTarget(pipelineRecord)) {
                batch[count++] = pipelineRecord;
            }
        }
        try {
            if (count == 0) {
                return;
            }
            if (isWritten(batch, count)) {
                retryingFailedWrite = false;
                confirm(writingRun, count);
            } else if (failsWithTheResourceUp()) {
                writeOneByOne(count);
                confirm(writingRun, count);
            } else {
                retryLater(writingRun);
            }
        } finally {
            release(read);
        }
    }

    private static void release(PipelineRecord[] records) {
        for (PipelineRecord pipelineRecord : records) {
            if (pipelineRecord == null) {
                break;
            }
            pipelineRecord.release();
        }
    }

    private boolean isWritten(PipelineRecord pipelineRecord) {
        try {
            write(pipelineRecord);
            return true;
        } catch (Exception ex) {
            lastWriteFailure = ex;
            return false;
        }
    }

    private boolean isWritten(PipelineRecord[] records, int count) {
        try {
            write(records, count);
            return true;
        } catch (Exception ex) {
            lastWriteFailure = ex;
            return false;
        }
    }

    /**
     * Confirmed before it is counted: a stop waiting for the count then leaves nothing to be read again.
     */
    private void confirm(int writingRun, int count) {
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
        if (retryingFailedWrite && isResourceAvailable()) {
            retryingFailedWrite = false;
            return true;
        }
        return false;
    }

    private void writeOneByOne(int count) {
        int alreadyWritten = 0;
        for (int i = 0; i < count; i++) {
            batch[i].rewindMessage();
            if (!isWritten(batch[i]) && giveUpOn(batch[i])) {
                alreadyWritten++;
            }
        }
        logAlreadyWritten(alreadyWritten);
    }

    /**
     * @return whether the record was written already, rather than lost
     */
    private boolean giveUpOn(PipelineRecord pipelineRecord) {
        Exception failure = lastWriteFailure;
        if (isAlreadyWritten(pipelineRecord)) {
            return true;
        }
        onLost(pipelineRecord, failure);
        return false;
    }

    private void logAlreadyWritten(int count) {
        if (count > 0) {
            log.info("{} records read again for FIX session {} had already reached its {}", count, fixSessionId, name);
        }
    }

    /**
     * While starting or stopping, a first failure is tried again at once rather than at the next check: it is most
     * often a write that a crash left unconfirmed, which the store refuses for good.
     */
    private void retryLater(int writingRun) {
        int currentRun = run;
        boolean outlastedByAnotherRun = currentRun != NO_RUN && currentRun != writingRun;
        if (outlastedByAnotherRun || !reader.returnPolled() || currentRun == NO_RUN) {
            return;
        }
        log.warn("Failed to write to the {} of FIX session {}, the write stays queued: {}", name, fixSessionId, lastWriteFailure.toString());
        boolean firstFailure = !retryingFailedWrite;
        retryingFailedWrite = true;
        if (isStarted() || !firstFailure) {
            waitForResource();
        }
    }

    private void waitForResource() {
        resourceWatch.startWatchDog(getResourceDescription());
    }
}
