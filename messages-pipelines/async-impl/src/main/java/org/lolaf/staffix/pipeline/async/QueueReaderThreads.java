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

import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.idling.IdleStrategy;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.pipeline.async.thread.StoppableThread;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The consumer threads draining the queues into the stores or loggers.
 */
@Slf4j
class QueueReaderThreads extends Startable.SimpleStartable<QueueReaderThreads> {

    private static final long NOT_REGISTERED = -1;
    private static final Duration MIN_UNREGISTRATION_WAIT = Duration.ofSeconds(1);

    private final QueueReaderThread[] readerThreads;
    private final AsyncReaderSettings readerSettings;
    private final Supplier<ByteBuffer> recordBuffers;
    private int nextRegisterIndex;

    /**
     * Creates {@code readerThreadsCount} reader threads, named after {@code threadNamePrefix}, which run only once started.
     *
     * @param recordBuffers what each record read into gets as its buffer
     */
    QueueReaderThreads(AsyncReaderSettings readerSettings, ThreadFactory threadFactory, String threadNamePrefix,
                       Supplier<ByteBuffer> recordBuffers) {
        this.readerSettings = readerSettings;
        this.recordBuffers = recordBuffers;
        this.readerThreads = new QueueReaderThread[readerSettings.getReaderThreadsCount()];
        for (int i = 0; i < readerThreads.length; i++) {
            readerThreads[i] = new QueueReaderThread(threadNamePrefix + "-" + i, readerSettings.getReaderThreadsIdleStrategy().get(),
                    threadFactory);
        }
    }

    @Override
    protected void startMe() throws StartStopException {
        for (QueueReaderThread readerThread : readerThreads) {
            readerThread.start();
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        for (QueueReaderThread readerThread : readerThreads) {
            readerThread.stop(stopDeadline);
        }
    }

    /**
     * Assigns the reader to the next thread in turn, for good: a write blocking there delays every reader sharing it.
     * The consumer gets up to {@code eventsBatching} records, the array null-terminated when fewer, once that many are
     * waiting or the flush interval has passed. It must release each record, which returns it to the pool. What it does
     * not return to the queue is confirmed once it returns, unless unregistered meanwhile: then it is read again.
     */
    synchronized void registerBatching(QueueReader queueReader, Consumer<PipelineRecord[]> consumer, RecordSerde serde) {
        nextThread().register(consumer, () -> new BatchingRegistration(queueReader, serde, consumer, readerSettings, recordBuffers));
    }

    /**
     * Assigns the reader to the next thread in turn, for good: a write blocking there delays every reader sharing it.
     * The record handed to the consumer is reused once it returns, so it must not be kept. What it does not return to
     * the queue is confirmed once it returns, unless unregistered meanwhile: then it is read again.
     */
    synchronized void register(QueueReader queueReader, Consumer<PipelineRecord> consumer, RecordSerde serde) {
        nextThread().register(consumer, () -> new OneByOneRegistration(queueReader, serde, consumer,
                new PipelineRecord(recordBuffers.get(), null), readerSettings.getReaderThreadMaxEventsPerSession()));
    }

    /**
     * Returns false when the reader thread is still inside {@code consumer} once {@code deadline} expires (waiting at
     * least a second): the caller must then expect a late call into it.
     */
    boolean unregister(Consumer<?> consumer, Deadline deadline) {
        QueueReaderThread owner = null;
        long operationsCountAtRemoval = NOT_REGISTERED;
        synchronized (this) {
            for (QueueReaderThread readerThread : readerThreads) {
                operationsCountAtRemoval = readerThread.unregister(consumer);
                if (operationsCountAtRemoval != NOT_REGISTERED) {
                    owner = readerThread;
                    break;
                }
            }
        }
        return owner == null || owner.awaitNextOperation(operationsCountAtRemoval, deadline);
    }

    private QueueReaderThread nextThread() {
        if (nextRegisterIndex >= readerThreads.length) {
            nextRegisterIndex = 0;
        }
        return readerThreads[nextRegisterIndex++];
    }

    private static final class QueueReaderThread implements Runnable {

        private final Map<Consumer<?>, Registration> registrations;
        private final AtomicLong threadOperationsCounter;
        private final IdleStrategy idleStrategy;
        private final StoppableThread thread;
        private volatile Registration[] registrationsArray;

        QueueReaderThread(String name, IdleStrategy idleStrategy, ThreadFactory threadFactory) {
            this.registrations = new HashMap<>();
            this.registrationsArray = new Registration[0];
            this.idleStrategy = idleStrategy;
            this.thread = new StoppableThread("Staffix-async-queue-reader-" + name, threadFactory, this);
            this.threadOperationsCounter = new AtomicLong();
        }

        void register(Consumer<?> consumer, Supplier<Registration> registration) {
            registrations.computeIfAbsent(consumer, c -> registration.get());
            registrationsArray = registrations.values().toArray(new Registration[0]);
        }

        long unregister(Consumer<?> consumer) {
            Registration registration = registrations.remove(consumer);
            if (registration == null) {
                return NOT_REGISTERED;
            }
            registration.onUnregistered();
            long operationsCount = threadOperationsCounter.get();
            registrationsArray = registrations.values().toArray(new Registration[0]);
            return operationsCount;
        }

        boolean awaitNextOperation(long operationsCountAtRemoval, Deadline deadline) {
            Thread readerThread = thread.getThread();
            // the reader thread unregisters itself when its consumer starts a watchdog: its counter cannot tick until it
            // returns, and the inactive flag already keeps it off the queue once it does
            if (readerThread == null || readerThread == Thread.currentThread() || !readerThread.isAlive()) {
                return true;
            }
            Deadline waitDeadline = deadline.getRemainingTime().compareTo(MIN_UNREGISTRATION_WAIT) < 0
                    ? Deadline.of(MIN_UNREGISTRATION_WAIT) : deadline;
            return waitDeadline.waitAsLongAs(() -> threadOperationsCounter.get() == operationsCountAtRemoval);
        }

        void start() {
            thread.start();
        }

        void stop(Deadline stopDeadline) {
            thread.stop(stopDeadline);
        }

        @Override
        public void run() {
            idleStrategy.assignToThread(Thread.currentThread());
            while (thread.isRunning()) {
                int readOperations = 0;
                long now = System.currentTimeMillis();
                for (Registration registration : registrationsArray) {
                    readOperations += registration.read(now);
                }
                threadOperationsCounter.getAndIncrement();
                idleStrategy.idle(readOperations);
            }
        }
    }

    private abstract static class Registration {
        final QueueReader queueReader;
        final RecordSerde serde;
        private final AtomicBoolean active;

        Registration(QueueReader queueReader, RecordSerde serde) {
            this.queueReader = queueReader;
            this.serde = serde;
            this.active = new AtomicBoolean(true);
        }

        /**
         * Hands what is due to the consumer.
         *
         * @param now the time in milliseconds
         * @return how many reads it took, for the idle strategy
         */
        abstract int read(long now);

        void onUnregistered() {
            active.set(false);
        }

        boolean isActive() {
            return active.get();
        }

        /**
         * Not once unregistered: the queue may have restarted, and what it polled since is not this write's.
         */
        void confirmPolled() {
            if (isActive()) {
                queueReader.confirmPolled();
            }
        }
    }

    private static final class OneByOneRegistration extends Registration {
        private final Consumer<PipelineRecord> consumer;
        private final PipelineRecord pipelineRecord;
        private final int maxRecords;

        OneByOneRegistration(QueueReader queueReader, RecordSerde serde, Consumer<PipelineRecord> consumer,
                             PipelineRecord pipelineRecord, int maxRecords) {
            super(queueReader, serde);
            this.consumer = consumer;
            this.pipelineRecord = pipelineRecord;
            this.maxRecords = maxRecords;
        }

        @Override
        int read(long now) {
            int readOperation = 0;
            while (isActive() && readOperation++ < maxRecords && queueReader.poll(serde, pipelineRecord)) {
                consumer.accept(pipelineRecord);
                pipelineRecord.release();
                confirmPolled();
            }
            return readOperation;
        }
    }

    private static final class BatchingRegistration extends Registration {
        private final Consumer<PipelineRecord[]> consumer;
        private final int batchSize;
        private final long flushIntervalMillis;
        private final Queue<PipelineRecord> freeRecords;
        private final PipelineRecord[] records;
        private long lastFlushTime;

        BatchingRegistration(QueueReader queueReader, RecordSerde serde, Consumer<PipelineRecord[]> consumer,
                             AsyncReaderSettings readerSettings, Supplier<ByteBuffer> recordBuffers) {
            super(queueReader, serde);
            this.consumer = consumer;
            this.batchSize = readerSettings.getEventsBatching();
            this.flushIntervalMillis = readerSettings.getBatchingFlushInterval().toMillis();
            this.freeRecords = new ArrayDeque<>();
            this.records = new PipelineRecord[batchSize];
            this.lastFlushTime = System.currentTimeMillis();
            for (int i = 0; i < batchSize; i++) {
                freeRecords.add(new PipelineRecord(recordBuffers.get(), this::onRecordReleased));
            }
        }

        @Override
        int read(long now) {
            int queued = queueReader.getSize();
            if (queued == 0) {
                return 0;
            }
            int toRead = 0;
            if (queued >= batchSize) {
                toRead = batchSize;
            } else if (lastFlushTime + flushIntervalMillis < now) {
                toRead = queued;
            }
            if (toRead > 0) {
                lastFlushTime = now;
                Arrays.fill(records, null);
                readRecords(toRead);
                consumer.accept(records);
                confirmPolled();
            }
            return toRead;
        }

        private void readRecords(int toRead) {
            for (int i = 0; i < toRead && isActive(); i++) {
                PipelineRecord pipelineRecord = freeRecords.poll();
                if (pipelineRecord == null) {
                    log.error("Unable to borrow a record from the pool, abnormal situation");
                    return;
                }
                if (queueReader.poll(serde, pipelineRecord)) {
                    records[i] = pipelineRecord;
                } else {
                    log.error("Unable to read a record from the queue, abnormal situation");
                    pipelineRecord.release();
                    return;
                }
            }
        }

        private void onRecordReleased(PipelineRecord pipelineRecord) {
            if (!freeRecords.offer(pipelineRecord)) {
                log.error("Unable to return a record to the full pool, abnormal situation");
            }
        }
    }
}
