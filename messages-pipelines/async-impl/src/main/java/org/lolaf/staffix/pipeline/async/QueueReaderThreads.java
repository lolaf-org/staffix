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
import java.util.*;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * The consumer threads draining the queues into the stores or loggers.
 */
@Slf4j
class QueueReaderThreads extends Startable.SimpleStartable<QueueReaderThreads> {

    private final QueueReaderThread[] readerThreads;
    private final AsyncReaderSettings readerSettings;
    private int nextRegisterIndex;

    /**
     * Creates {@code readerThreadsCount} reader threads, named after {@code threadNamePrefix}, which run only once started.
     */
    QueueReaderThreads(AsyncReaderSettings readerSettings, ThreadFactory threadFactory, String threadNamePrefix,
                      Supplier<ByteBuffer> recordBuffers) {
        this.readerSettings = readerSettings;
        this.readerThreads = new QueueReaderThread[readerSettings.getReaderThreadsCount()];
        for (int i = 0; i < readerSettings.getReaderThreadsCount(); i++) {
            readerThreads[i] = new QueueReaderThread(threadNamePrefix, i, readerSettings.getReaderThreadsIdleStrategy().get(),
                    readerSettings.getReaderThreadMaxEventsPerSession(), recordBuffers, threadFactory);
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
        if (nextRegisterIndex >= readerThreads.length) {
            nextRegisterIndex = 0;
        }
        readerThreads[nextRegisterIndex++].registerBatching(readerSettings, queueReader, consumer, serde);
    }

    /**
     * Returns false when the reader thread is still inside {@code consumer} once {@code deadline} expires (waiting
     * at least a second): the caller must then expect a late call into it.
     */
    boolean unregisterBatching(Consumer<PipelineRecord[]> consumer, Deadline deadline) {
        return removeAndAwait(consumer, t -> t.unRegisterBatching(consumer), deadline);
    }

    /**
     * Assigns the reader to the next thread in turn, for good: a write blocking there delays every reader sharing it.
     * The record handed to the consumer is reused once it returns, so it must not be kept. What it does not return to
     * the queue is confirmed once it returns, unless unregistered meanwhile: then it is read again.
     */
    synchronized void register(QueueReader queueReader, Consumer<PipelineRecord> consumer, RecordSerde serde) {
        if (nextRegisterIndex >= readerThreads.length) {
            nextRegisterIndex = 0;
        }
        readerThreads[nextRegisterIndex++].register(queueReader, consumer, serde);
    }

    /**
     * Returns false when the reader thread is still inside {@code consumer} once {@code deadline} expires (waiting
     * at least a second): the caller must then expect a late call into it.
     */
    boolean unregister(Consumer<PipelineRecord> consumer, Deadline deadline) {
        return removeAndAwait(consumer, t -> t.unRegister(consumer), deadline);
    }

    private boolean removeAndAwait(Object consumer, ToLongFunction<QueueReaderThread> unRegister, Deadline deadline) {
        QueueReaderThread owner = null;
        long operationsCountAtRemoval = NOT_REGISTERED;
        synchronized (this) {
            for (QueueReaderThread readerThread : readerThreads) {
                operationsCountAtRemoval = unRegister.applyAsLong(readerThread);
                if (operationsCountAtRemoval != NOT_REGISTERED) {
                    owner = readerThread;
                    break;
                }
            }
        }
        return owner == null || owner.awaitNextOperation(operationsCountAtRemoval, deadline);
    }

    private static final long NOT_REGISTERED = -1;
    private static final Duration MIN_UNREGISTRATION_WAIT = Duration.ofSeconds(1);

    private static class QueueReaderThread implements Runnable {

        private final Map<Consumer<PipelineRecord>, Registration> registrations;
        private final Map<Consumer<PipelineRecord[]>, BatchingRegistration> batchingRegistrations;
        private final int maxEventsPerSession;
        private final Supplier<ByteBuffer> recordBuffers;
        private final AtomicLong threadOperationsCounter;
        private final IdleStrategy idleStrategy;
        private final StoppableThread thread;
        private volatile Registration[] registrationsArray;
        private volatile BatchingRegistration[] batchingRegistrationsArray;

        QueueReaderThread(String threadNamePrefix, int instance, IdleStrategy idleStrategy,
                                int maxEventsPerSession, Supplier<ByteBuffer> recordBuffers,
                                ThreadFactory threadFactory) {
            this.registrations = new HashMap<>();
            this.batchingRegistrations = new HashMap<>();
            this.batchingRegistrationsArray = new BatchingRegistration[0];
            this.registrationsArray = new Registration[0];
            this.maxEventsPerSession = maxEventsPerSession;
            this.recordBuffers = recordBuffers;
            this.idleStrategy = idleStrategy;
            this.thread = new StoppableThread("Staffix-async-queue-reader-" + threadNamePrefix + "-" + instance, threadFactory,
                    this);
            this.threadOperationsCounter = new AtomicLong();
        }

        private void register(QueueReader queueReader, Consumer<PipelineRecord> consumer,
                              RecordSerde serde) {
            registrations.computeIfAbsent(consumer,
                    c -> new Registration(queueReader, c,
                            new PipelineRecord(recordBuffers.get(), null), serde));
            registrationsArray = registrations.values().toArray(new Registration[0]);
        }

        long unRegister(Consumer<PipelineRecord> consumer) {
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

        private void registerBatching(AsyncReaderSettings readerSettings, QueueReader queueReader, Consumer<PipelineRecord[]> consumer,
                                      RecordSerde serde) {
            batchingRegistrations.computeIfAbsent(consumer,
                    c -> new BatchingRegistration(readerSettings, queueReader, c, recordBuffers, serde));
            batchingRegistrationsArray = batchingRegistrations.values().toArray(new BatchingRegistration[0]);
        }

        long unRegisterBatching(Consumer<PipelineRecord[]> consumer) {
            BatchingRegistration registration = batchingRegistrations.remove(consumer);
            if (registration == null) {
                return NOT_REGISTERED;
            }
            registration.onUnregistered();
            long operationsCount = threadOperationsCounter.get();
            batchingRegistrationsArray = batchingRegistrations.values().toArray(new BatchingRegistration[0]);
            return operationsCount;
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
                Registration[] localRegistrationsArray = registrationsArray;
                for (Registration r : localRegistrationsArray) {
                    readOperations += r.readAndNotify(maxEventsPerSession);
                }
                BatchingRegistration[] localBatchingRegistrationsArray = batchingRegistrationsArray;
                for (BatchingRegistration r : localBatchingRegistrationsArray) {
                    readOperations += r.readAndNotifyBatch(now);
                }
                threadOperationsCounter.getAndIncrement();
                idleStrategy.idle(readOperations);
            }
        }

        private static class AbstractRegistration {
            final QueueReader queueReader;
            private final AtomicBoolean activeRegistration;

            AbstractRegistration(QueueReader queueReader) {
                this.queueReader = queueReader;
                this.activeRegistration = new AtomicBoolean(true);
            }

            void onUnregistered() {
                activeRegistration.set(false);
            }

            boolean isActiveRegistration() {
                return activeRegistration.get();
            }

            /**
             * Not once unregistered: the queue may have restarted, and what it polled since is not this write's.
             */
            void confirmPolled() {
                if (isActiveRegistration()) {
                    queueReader.confirmPolled();
                }
            }
        }

        private static class Registration extends AbstractRegistration {
            private final Consumer<PipelineRecord> consumer;
            private final RecordSerde serde;
            private final PipelineRecord pipelineRecord;

            Registration(QueueReader queueReader, Consumer<PipelineRecord> consumer,
                                PipelineRecord pipelineRecord, RecordSerde serde) {
                super(queueReader);
                this.consumer = consumer;
                this.serde = serde;
                this.pipelineRecord = pipelineRecord;
            }

            int readAndNotify(int maxRecords) {
                int readOperation = 0;
                while (isActiveRegistration() && readOperation++ < maxRecords && queueReader.poll(serde, pipelineRecord)) {
                    consumer.accept(pipelineRecord);
                    pipelineRecord.release();
                    confirmPolled();
                }
                return readOperation;
            }
        }

        @Slf4j
        private static class BatchingRegistration extends AbstractRegistration {
            private final Consumer<PipelineRecord[]> consumer;
            private final int eventsBatchingCount;
            private final long batchingFlushIntervalInMillis;
            private final Queue<PipelineRecord> freeRecords;
            private final PipelineRecord[] records;
            private final RecordSerde serde;
            private long lastFlushTimeStamp;

            BatchingRegistration(AsyncReaderSettings readerSettings,
                                        QueueReader queueReader, Consumer<PipelineRecord[]> consumer, Supplier<ByteBuffer> recordBuffers,
                                        RecordSerde serde) {
                super(queueReader);
                this.consumer = consumer;
                this.eventsBatchingCount = readerSettings.getEventsBatching();
                this.batchingFlushIntervalInMillis = readerSettings.getBatchingFlushInterval().toMillis();
                this.freeRecords = new ArrayDeque<>();
                this.records = new PipelineRecord[eventsBatchingCount];
                this.lastFlushTimeStamp = System.currentTimeMillis();
                for (int i = 0; i < eventsBatchingCount; i++) {
                    this.freeRecords.add(new PipelineRecord(recordBuffers.get(), this::onRecordReleased));
                }
                this.serde = serde;
            }

            void onRecordReleased(PipelineRecord pipelineRecord) {
                if (!freeRecords.offer(pipelineRecord)) {
                    log.error("Unable to return a record to the full pool, abnormal situation");
                }
            }

            private boolean requiresFlush(long now) {
                return lastFlushTimeStamp + batchingFlushIntervalInMillis < now;
            }

            int readAndNotifyBatch(long now) {
                int elementsInQueue = queueReader.getSize();
                if (elementsInQueue == 0) {
                    return 0;
                }
                int elementsToRead = 0;
                if (elementsInQueue >= eventsBatchingCount) {
                    elementsToRead = eventsBatchingCount;
                } else if (requiresFlush(now)) {
                    elementsToRead = elementsInQueue;
                }

                if (elementsToRead > 0) {
                    lastFlushTimeStamp = now;
                    Arrays.fill(records, null);
                    readEvents(elementsToRead);
                    consumer.accept(records);
                    confirmPolled();
                }
                return elementsToRead;
            }

            private void readEvents(int elementsToRead) {
                for (int i = 0; i < elementsToRead && isActiveRegistration(); i++) {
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
        }
    }
}