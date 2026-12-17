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

import lombok.extern.slf4j.Slf4j;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.impl.StoreFileListener;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueue;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder;
import net.openhft.chronicle.queue.impl.single.ThreadLocalAppender;
import net.openhft.chronicle.wire.DocumentContext;
import net.openhft.chronicle.wire.WireType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.stores.core.async.pretoucher.Pretouchable;
import org.lolaf.staffix.stores.core.async.pretoucher.QueueMountCheck;
import org.lolaf.staffix.stores.core.async.pretoucher.QueuePretoucher;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * The queue between the FIX thread and the consumer doing the real write, backed by Chronicle Queue so it
 * survives a restart.
 *
 * <p>Durable rather than in-memory because the point of an asynchronous store is to move the write off the
 * message path, not to make it optional - an event already queued must still be written after a crash.
 *
 * <p>Each {@link QueueReader} gets every event, at its own pace. A file goes once all of them are past it, so the
 * slowest one decides how much is kept on disk.
 */
@Slf4j
public class PersistentQueue<T extends AsyncEvent> implements Pretouchable {

    private static final String SINGLE_READER = "";

    private final AtomicLong offers;
    private final FixSessionId fixSessionId;
    private final AtomicBoolean started;
    private final Map<String, QueueReader<T>> readersByName;
    private final QueueReader<T>[] readers;
    /**
     * Incremented on every {@link #start(AsyncQueueSettings, String)}, so that a {@link StoreFilesCleaner} can tell
     * whether a release notification belongs to the queue instance it was created for. Chronicle delivers those
     * notifications asynchronously on its {@code background~resource~releaser} thread, hence they can be received
     * after the queue has been stopped and restarted.
     */
    private final AtomicInteger generation;
    /**
     * Sweeps {@link #onConfirmed()} triggered on the cleaner. Only bumped when every reader has actually rolled past a
     * pending cycle, ie when a sweep can delete something, so draining a backlog behind a released-but-not-yet-deletable
     * cycle leaves it untouched. Visible for testing.
     */
    private final AtomicLong pendingDeletionSweeps;
    private final AtomicLong pretouchMissedPages;
    private SingleChronicleQueue queue;
    /**
     * Non-null when the current {@link StoreFilesCleaner} holds cycles waiting for the readers to move past them, so
     * that a reader's thread can complete the deletions Chronicle notified too early. Reading this single reference
     * is all {@link #onConfirmed()} does for the cleanup when there is nothing pending.
     */
    @SuppressWarnings("java:S3077")
    private volatile StoreFilesCleaner pendingDeletions;
    @SuppressWarnings("java:S3077")
    private volatile QueuePretoucher pretoucher;
    private long pretouchMissedPagesAtStart;

    /**
     * A queue with one reader, see {@link #getReader()}.
     */
    public PersistentQueue(FixSessionId fixSessionId) {
        this(fixSessionId, List.of(SINGLE_READER));
    }

    /**
     * A queue with one reader per name. A name is what a reader's position is stored under: one added to an existing
     * queue reads it from its oldest file, and one no longer given no longer keeps a file from being deleted.
     */
    public PersistentQueue(FixSessionId fixSessionId, Collection<String> readerNames) {
        this.offers = new AtomicLong();
        this.fixSessionId = fixSessionId;
        this.started = new AtomicBoolean();
        this.generation = new AtomicInteger();
        this.pendingDeletionSweeps = new AtomicLong();
        this.pretouchMissedPages = new AtomicLong();
        this.readersByName = new LinkedHashMap<>();
        for (String readerName : readerNames) {
            readersByName.put(readerName, new QueueReader<>(this, fixSessionId, readerName));
        }
        this.readers = readersByName.values().toArray(new QueueReader[0]);
    }

    /**
     * The reader of a queue made with a single one.
     */
    public QueueReader<T> getReader() {
        return getReader(SINGLE_READER);
    }

    public QueueReader<T> getReader(String name) {
        QueueReader<T> reader = readersByName.get(name);
        if (reader == null) {
            throw new IllegalArgumentException("No reader " + name + ", this queue has " + readersByName.keySet());
        }
        return reader;
    }

    public void start(AsyncQueueSettings settings, String type) {
        if (queue != null) {
            return;
        }

        String queueDir = settings.getAsyncQueueDirectory();
        // some configured queues may start in parallel and use the same directory
        synchronized (PersistentQueue.class) {
            File chronicleDir = new File(queueDir);
            if (!chronicleDir.exists() && !chronicleDir.mkdirs()) {
                throw new IllegalStateException("Unable to create directory " + queueDir);
            }
        }
        QueueMountCheck.INSTANCE.check(new File(queueDir).toPath(), settings.isPretouching());

        String name = type + "-" + fixSessionId.forFileName("");
        // bump the generation first, so that a cleaner of the previous generation can no longer publish itself here
        StoreFilesCleaner storeFilesCleaner = new StoreFilesCleaner(generation.incrementAndGet());
        pendingDeletions = null;
        SingleChronicleQueueBuilder builder = ChronicleQueue.singleBuilder(new File(queueDir, name))
                .wireType(WireType.FIELDLESS_BINARY)
                .storeFileListener(storeFilesCleaner)
                .rollCycle(settings.getRollCycleProvider().apply(fixSessionId));
        settings.getBuilderConfigurer().accept(fixSessionId, builder);
        queue = builder.build();
        pretouchMissedPagesAtStart = pretouchMissedPages.get();
        pretoucher = new QueuePretoucher(queue, settings.getPretouchAheadTime(),
                settings.getPretouchMinAheadBytes(), pretouchMissedPages);
        long oldestBacklog = 0;
        for (QueueReader<T> reader : readers) {
            // a single reader's position has always been stored under the queue's own name
            String positionName = reader.getName().isEmpty() ? name : name + "-" + reader.getName();
            oldestBacklog = Math.max(oldestBacklog, reader.open(queue, positionName));
        }
        offers.set(oldestBacklog);
        for (QueueReader<T> reader : readers) {
            reader.countFrom(oldestBacklog);
        }
        started.set(true);
        storeFilesCleaner.deleteConfirmedCycles();
        log.info("Persistent queue {} for FIX session {} started with unprocessed elements {} and oldest cycle in use {}",
                type, fixSessionId, unprocessedElements(), oldestConfirmedCycle());
    }

    public boolean isStarted() {
        return started.get();
    }

    public void stop() {
        if (queue == null) {
            return;
        }
        started.set(false);
        pretoucher.close();
        pretoucher = null;
        for (QueueReader<T> reader : readers) {
            reader.close();
        }
        queue.close();
        queue = null;
        log.info("Persistent queue for FIX session {} is stopped with unprocessed elements {} and {} pages the writer reached before the pretoucher",
                fixSessionId, unprocessedElements(), pretouchMissedPages.get() - pretouchMissedPagesAtStart);
    }

    public long offersCount() {
        return offers.get();
    }

    /**
     * Appends an event. One that fails to serialize leaves nothing behind for the readers.
     */
    public void offer(AsyncEventSerde<T> asyncEventSerde, T toSerialize) {
        ExcerptAppender appender = ThreadLocalAppender.acquireThreadLocalAppender(queue);
        try (DocumentContext dc = appender.writingDocument()) {
            try {
                asyncEventSerde.serialize(dc, toSerialize);
            } catch (RuntimeException | Error e) {
                dc.rollbackOnClose();
                throw e;
            }
        }
        offers.getAndIncrement();
    }

    /**
     * Takes the page faults of the next appends off {@link #offer}.
     */
    @Override
    public void pretouch() {
        QueuePretoucher localPretoucher = pretoucher;
        if (localPretoucher != null) {
            localPretoucher.pretouch();
        }
    }

    /**
     * Pages the writer reached before the pretouch thread, each a page fault on the writer's thread, since this queue
     * was created: it never goes down, a restart included. The stop log line gives the run's own share.
     */
    public long pretouchMissedPages() {
        return pretouchMissedPages.get();
    }

    /**
     * Called by a reader once it published its new {@link QueueReader#getConfirmedCycle()}, from its own thread. Two
     * readers leaving a cycle at once both call this, and the last to publish sees the other's.
     */
    void onConfirmed() {
        StoreFilesCleaner cleaner = pendingDeletions;
        // sweeping is worth its monitor only once every reader has rolled past the oldest pending cycle, otherwise
        // every event of a backlog would take the cleaner lock for nothing
        if (cleaner != null && cleaner.hasDeletableCycle(oldestConfirmedCycle())) {
            pendingDeletionSweeps.getAndIncrement();
            cleaner.deleteConfirmedCycles();
        }
    }

    /**
     * Every cycle strictly before it can be deleted. {@link Integer#MIN_VALUE}, which keeps every file, while a reader
     * has no position yet.
     */
    private int oldestConfirmedCycle() {
        int oldest = Integer.MAX_VALUE;
        for (QueueReader<T> reader : readers) {
            oldest = Math.min(oldest, reader.getConfirmedCycle());
        }
        return oldest;
    }

    private String unprocessedElements() {
        return Arrays.stream(readers)
                .map(reader -> reader.getName().isEmpty() ? String.valueOf(reader.getSize()) : reader.getName() + "=" + reader.getSize())
                .collect(Collectors.joining(", "));
    }

    /**
     * Visible for testing, see {@link #pendingDeletionSweeps}.
     */
    long pendingDeletionSweepsCount() {
        return pendingDeletionSweeps.get();
    }

    private final class StoreFilesCleaner implements StoreFileListener {
        private final int cleanerGeneration;
        /**
         * Cycles Chronicle has released but whose file cannot be deleted yet because a reader is not past them, or the
         * queue is still starting: Chronicle reports a release each time a tailer leaves a cycle, even if another one
         * is still in it or has yet to open it. They are re-evaluated at the end of the start, on every subsequent
         * release and from {@link #onConfirmed()} once the slowest reader moves on.
         */
        private final Map<Integer, File> pendingCycles = new HashMap<>();
        private final Set<Integer> deletedCycles = new HashSet<>();
        /**
         * Lowest cycle of {@link #pendingCycles}, {@link Integer#MAX_VALUE} when there is none. Read without the
         * monitor by {@link #hasDeletableCycle(int)} so a reader's thread can tell whether a sweep would delete
         * anything before paying for the lock.
         */
        private volatile int minPendingCycle = Integer.MAX_VALUE;

        private StoreFilesCleaner(int cleanerGeneration) {
            this.cleanerGeneration = cleanerGeneration;
        }

        @Override
        public void onReleased(int cycle, File file) {
            if (cleanerGeneration != generation.get()) {
                // released by a queue instance that has already been stopped and replaced by a newer one, its files
                // are not ours to delete anymore
                return;
            }
            synchronized (this) {
                // for some reason chronicle can call 2 times release for the same cycle..
                if (deletedCycles.contains(cycle)) {
                    return;
                }
                boolean newlyPending = pendingCycles.put(cycle, file) == null;
                // publish the gate before the reference, so a poller seeing the cleaner also sees its oldest cycle
                minPendingCycle = Math.min(minPendingCycle, cycle);
                if (!started.get()) {
                    // Chronicle may not notify again: start() deletes it once the readers' positions are known
                    return;
                }
                if (newlyPending && cycle >= oldestConfirmedCycle()) {
                    // logged here rather than from deleteConfirmedCycles: a cycle can stay pending for a whole roll
                    // period, especially the live one, and the sweep runs on the readers' path
                    log.debug("Deferring deletion of cycle {} queue file {} for FIX session {} until every reader is past it, oldest cycle in use is {}",
                            cycle, file.getName(), fixSessionId, oldestConfirmedCycle());
                }
                pendingDeletions = this;
            }
            deleteConfirmedCycles();
        }

        /**
         * @return whether a sweep with the slowest reader at the given cycle would delete at least one of the pending cycles.
         */
        boolean hasDeletableCycle(int oldestConfirmedCycle) {
            return oldestConfirmedCycle > minPendingCycle;
        }

        /**
         * Deletes the files of every released cycle all the readers are past. Called from Chronicle's background
         * releaser thread, from the readers' threads and at the end of the start, as a cycle can be released before a
         * reader publishes its progress.
         */
        void deleteConfirmedCycles() {
            if (cleanerGeneration != generation.get()) {
                // superseded by a restart between the read of pendingDeletions and this call, must not publish
                // ourselves back into it
                return;
            }
            int oldestConfirmedCycle = oldestConfirmedCycle();
            synchronized (this) {
                int minPending = Integer.MAX_VALUE;
                Iterator<Map.Entry<Integer, File>> pending = pendingCycles.entrySet().iterator();
                while (pending.hasNext()) {
                    Map.Entry<Integer, File> released = pending.next();
                    int cycle = released.getKey();
                    if (cycle >= oldestConfirmedCycle) {
                        // still to be read by a reader, and possibly the live cycle still being appended to: keep the
                        // file and let a later confirmation, once the slowest reader rolled past it, delete it
                        minPending = Math.min(minPending, cycle);
                        continue;
                    }
                    pending.remove();
                    delete(cycle, released.getValue());
                }
                minPendingCycle = minPending;
                pendingDeletions = pendingCycles.isEmpty() ? null : this;
            }
        }

        private void delete(int cycle, File file) {
            log.info("Deleting released cycle {} queue file {} for FIX session {}", cycle, file.getName(), fixSessionId);
            try {
                Files.deleteIfExists(file.toPath());
            } catch (IOException e) {
                log.error("Failed to delete file", e);
            }
            deletedCycles.add(cycle);
            if (deletedCycles.size() > 32) {
                // clean memory form times to times we don't want to end up with a OOME in a few thousands years :)
                deletedCycles.clear();
                deletedCycles.add(cycle);
            }
        }
    }
}