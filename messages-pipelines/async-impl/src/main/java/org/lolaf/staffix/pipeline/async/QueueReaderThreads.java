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
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.ringos.idling.IdleStrategy;
import org.lolaf.ringos.idling.TimerSlackAwareBackoffIdleStrategy;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.executor.IdleStrategyFactory;
import org.lolaf.staffix.pipeline.async.thread.StoppableThread;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The consumer threads draining the queues into the stores or loggers.
 */
@Slf4j
class QueueReaderThreads extends Startable.SimpleStartable<QueueReaderThreads> {

    static final IdleStrategyFactory DEFAULT_IDLE_STRATEGIES = () -> new TimerSlackAwareBackoffIdleStrategy(
            BackoffIdleStrategy.DEFAULT_MAX_SPINS, BackoffIdleStrategy.DEFAULT_MAX_YIELDS, TimeUnit.MICROSECONDS.toNanos(100),
            TimeUnit.MILLISECONDS.toNanos(5));

    private static final long NOT_REGISTERED = -1;
    private static final Duration MIN_UNREGISTRATION_WAIT = Duration.ofSeconds(1);

    private final QueueReaderThread[] readerThreads;
    private final AsyncReaderSettings readerSettings;
    private final Supplier<ByteBuffer> entryBuffers;
    private int nextRegisterIndex;

    /**
     * Creates {@code readerThreadsCount} reader threads, named after {@code threadNamePrefix}, which run only once started.
     *
     * @param idleStrategies what each thread does when it finds nothing to read
     * @param entryBuffers   what each entry read into gets as its buffer
     */
    QueueReaderThreads(AsyncReaderSettings readerSettings, ThreadFactory threadFactory, IdleStrategyFactory idleStrategies,
                       String threadNamePrefix, Supplier<ByteBuffer> entryBuffers) {
        this.readerSettings = readerSettings;
        this.entryBuffers = entryBuffers;
        this.readerThreads = new QueueReaderThread[readerSettings.getReaderThreadsCount()];
        for (int i = 0; i < readerThreads.length; i++) {
            readerThreads[i] = new QueueReaderThread(threadNamePrefix + "-" + i, idleStrategies.newIdleStrategy(), threadFactory);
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
     * Assigns the reader to the next thread in turn, until unregistered: a write blocking there delays every reader
     * sharing it. The consumer gets the entries for the serde's target among up to {@code eventsBatching} read, once that
     * many are waiting or the flush interval has passed. What it does not return to the queue is confirmed once it
     * returns, unless unregistered meanwhile: then it is read again.
     */
    synchronized void registerBatching(QueueReader queueReader, BatchConsumer consumer, QueueEntrySerde serde) {
        nextThread().register(queueReader, () -> new BatchingRegistration(queueReader, serde, consumer, readerSettings, entryBuffers));
    }

    /**
     * Assigns the reader to the next thread in turn, until unregistered: a write blocking there delays every reader
     * sharing it. The consumer gets each entry for the serde's target, reused once it returns, so it must not be kept.
     * What it does not return to the queue is confirmed once it returns, unless unregistered meanwhile: then it is read
     * again.
     */
    synchronized void register(QueueReader queueReader, Consumer<QueueEntry> consumer, QueueEntrySerde serde) {
        nextThread().register(queueReader, () -> new OneByOneRegistration(queueReader, serde, consumer,
                new QueueEntry(entryBuffers.get()), readerSettings.getReaderThreadMaxEventsPerSession()));
    }

    /**
     * Returns false when the thread is still inside the reader's consumer once {@code deadline} expires (waiting at least
     * a second): the caller must then expect a late call into it.
     */
    boolean unregister(QueueReader queueReader, Deadline deadline) {
        QueueReaderThread owner = null;
        long operationsCountAtRemoval = NOT_REGISTERED;
        synchronized (this) {
            for (QueueReaderThread readerThread : readerThreads) {
                operationsCountAtRemoval = readerThread.unregister(queueReader);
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

        private final Map<QueueReader, Registration> registrations;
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

        void register(QueueReader queueReader, Supplier<Registration> registration) {
            registrations.computeIfAbsent(queueReader, reader -> registration.get());
            registrationsArray = registrations.values().toArray(new Registration[0]);
        }

        long unregister(QueueReader queueReader) {
            Registration registration = registrations.remove(queueReader);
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
                long nowInNanos = System.nanoTime();
                for (Registration registration : registrationsArray) {
                    readOperations += registration.readIfActive(nowInNanos);
                }
                threadOperationsCounter.getAndIncrement();
                idleStrategy.idle(readOperations);
            }
        }
    }

    private abstract static class Registration {
        final QueueReader queueReader;
        final QueueEntrySerde serde;
        private final AtomicBoolean active;
        private boolean failing;

        Registration(QueueReader queueReader, QueueEntrySerde serde) {
            this.queueReader = queueReader;
            this.serde = serde;
            this.active = new AtomicBoolean(true);
        }

        /**
         * What fails here, such as an entry that cannot be read, stays in the queue and is read again each time, so that
         * neither the thread nor its other readers stop with it.
         */
        final int readIfActive(long nowInNanos) {
            if (!isActive()) {
                return 0;
            }
            try {
                if (failing && !queueReader.returnPolled()) {
                    return 0;
                }
                int reads = read(nowInNanos);
                if (reads > 0) {
                    failing = false;
                }
                return reads;
            } catch (Throwable ex) {
                if (!failing) {
                    log.error("Unable to read the queue of FIX session {} for its {}, retrying", queueReader.getFixSessionId(),
                            queueReader.getName(), ex);
                    failing = true;
                }
                return 0;
            }
        }

        /**
         * Hands what is due to the consumer.
         *
         * @param nowInNanos {@link System#nanoTime()}
         * @return how many reads it took, for the idle strategy
         */
        abstract int read(long nowInNanos);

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
        private final Consumer<QueueEntry> consumer;
        private final QueueEntry queueEntry;
        private final int maxEntries;

        OneByOneRegistration(QueueReader queueReader, QueueEntrySerde serde, Consumer<QueueEntry> consumer,
                             QueueEntry queueEntry, int maxEntries) {
            super(queueReader, serde);
            this.consumer = consumer;
            this.queueEntry = queueEntry;
            this.maxEntries = maxEntries;
        }

        @Override
        int read(long nowInNanos) {
            int reads = 0;
            while (isActive() && reads < maxEntries && queueReader.poll(serde, queueEntry)) {
                reads++;
                if (serde.isForTarget(queueEntry)) {
                    consumer.accept(queueEntry);
                }
                confirmPolled();
            }
            return reads;
        }
    }

    private static final class BatchingRegistration extends Registration {
        private final BatchConsumer consumer;
        private final int batchSize;
        private final long flushIntervalNanos;
        private final QueueEntry[] entries;
        private long lastFlushTime;

        BatchingRegistration(QueueReader queueReader, QueueEntrySerde serde, BatchConsumer consumer,
                             AsyncReaderSettings readerSettings, Supplier<ByteBuffer> entryBuffers) {
            super(queueReader, serde);
            this.consumer = consumer;
            this.batchSize = readerSettings.getEventsBatching();
            this.flushIntervalNanos = readerSettings.getBatchingFlushInterval().toNanos();
            this.entries = new QueueEntry[batchSize];
            this.lastFlushTime = System.nanoTime();
            for (int i = 0; i < batchSize; i++) {
                entries[i] = new QueueEntry(entryBuffers.get());
            }
        }

        @Override
        int read(long nowInNanos) {
            int queued = queueReader.getSize();
            if (queued == 0) {
                return 0;
            }
            int toRead = 0;
            if (queued >= batchSize) {
                toRead = batchSize;
            } else if (nowInNanos - lastFlushTime > flushIntervalNanos) {
                toRead = queued;
            }
            if (toRead > 0) {
                lastFlushTime = nowInNanos;
                int count = readEntries(toRead);
                if (count > 0) {
                    consumer.accept(entries, count);
                }
                confirmPolled();
            }
            return toRead;
        }

        /**
         * @return how many of them are for the serde's target, at the start of {@link #entries}
         */
        private int readEntries(int toRead) {
            int count = 0;
            for (int i = 0; i < toRead && isActive(); i++) {
                if (!queueReader.poll(serde, entries[count])) {
                    log.error("Unable to read an entry from the queue, abnormal situation");
                    break;
                }
                if (serde.isForTarget(entries[count])) {
                    count++;
                }
            }
            return count;
        }
    }

    /**
     * What a batching reader hands its entries to.
     */
    @FunctionalInterface
    interface BatchConsumer {

        /**
         * @param entries the entries, reused once the call returns
         * @param count   how many there are, from the first
         */
        void accept(QueueEntry[] entries, int count);
    }
}
