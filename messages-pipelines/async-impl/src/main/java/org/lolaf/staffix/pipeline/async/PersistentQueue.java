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
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueue;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder;
import net.openhft.chronicle.queue.impl.single.ThreadLocalAppender;
import net.openhft.chronicle.wire.DocumentContext;
import net.openhft.chronicle.wire.WireType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.pipeline.async.pretoucher.Pretouchable;
import org.lolaf.staffix.pipeline.async.pretoucher.QueueMountCheck;
import org.lolaf.staffix.pipeline.async.pretoucher.QueuePretoucher;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * A session's queue, between its thread and the readers writing to its store and its logger, backed by Chronicle Queue
 * so it survives a restart: an entry queued is still written after a crash.
 *
 * <p>Each {@link QueueReader} gets every entry, at its own pace. A file goes once all of them are past it, so the
 * slowest one decides how much is kept on disk.
 */
@Slf4j
class PersistentQueue implements Pretouchable {

    private final AtomicLong offers;
    private final FixSessionId fixSessionId;
    private final Map<String, QueueReader> readersByName;
    private final Map<Integer, File> releasedFiles;
    private final AtomicLong pretouchMissedPages;
    private SingleChronicleQueue queue;
    @SuppressWarnings("java:S3077")
    private volatile QueuePretoucher pretoucher;
    private long pretouchMissedPagesAtStart;

    /**
     * A queue with one reader per name. A name is what a reader's position is stored under: one added to an existing
     * queue reads it from its oldest file, and one no longer given no longer keeps a file from being deleted.
     */
    PersistentQueue(FixSessionId fixSessionId, Collection<String> readerNames) {
        this.offers = new AtomicLong();
        this.fixSessionId = fixSessionId;
        this.releasedFiles = new ConcurrentHashMap<>();
        this.pretouchMissedPages = new AtomicLong();
        this.readersByName = new LinkedHashMap<>();
        for (String readerName : readerNames) {
            readersByName.put(readerName, new QueueReader(this, fixSessionId, readerName));
        }
    }

    QueueReader getReader(String name) {
        QueueReader reader = readersByName.get(name);
        if (reader == null) {
            throw new IllegalArgumentException("No reader " + name + ", this queue has " + readersByName.keySet());
        }
        return reader;
    }

    void start(AsyncQueueSettings settings) {
        if (queue != null) {
            return;
        }

        String queueDir = settings.getDirectory();
        // some configured queues may start in parallel and use the same directory
        synchronized (PersistentQueue.class) {
            File chronicleDir = new File(queueDir);
            if (!chronicleDir.exists() && !chronicleDir.mkdirs()) {
                throw new IllegalStateException("Unable to create directory " + queueDir);
            }
        }
        QueueMountCheck.INSTANCE.check(new File(queueDir).toPath(), settings.isPretouching());

        String name = "messages-" + fixSessionId.forFileName("");
        SingleChronicleQueueBuilder builder = ChronicleQueue.singleBuilder(new File(queueDir, name))
                .wireType(WireType.FIELDLESS_BINARY)
                .storeFileListener(this::onFileReleased)
                .rollCycle(settings.getRollCycleProvider().apply(fixSessionId));
        settings.getBuilderConfigurer().accept(fixSessionId, builder);
        queue = builder.build();
        try {
            pretouchMissedPagesAtStart = pretouchMissedPages.get();
            pretoucher = new QueuePretoucher(queue, settings.getPretouchAheadTime(),
                    settings.getPretouchMinAheadBytes(), pretouchMissedPages);
            long oldestBacklog = 0;
            for (QueueReader reader : readersByName.values()) {
                oldestBacklog = Math.max(oldestBacklog, reader.open(queue, name + "-" + reader.getName()));
            }
            offers.set(oldestBacklog);
            for (QueueReader reader : readersByName.values()) {
                reader.countFrom(oldestBacklog);
            }
        } catch (Throwable ex) {
            close();
            throw ex;
        }
        deleteFilesEveryReaderIsPast();
        log.info("Persistent queue for FIX session {} started with unprocessed elements {} and oldest cycle in use {}",
                fixSessionId, unprocessedElements(), slowestReaderCycle());
    }

    void stop() {
        if (queue == null) {
            return;
        }
        close();
        log.info("Persistent queue for FIX session {} is stopped with unprocessed elements {} and {} pages the writer reached before the pretoucher",
                fixSessionId, unprocessedElements(), pretouchMissedPages.get() - pretouchMissedPagesAtStart);
    }

    private void close() {
        if (pretoucher != null) {
            pretoucher.close();
            pretoucher = null;
        }
        for (QueueReader reader : readersByName.values()) {
            reader.close();
        }
        queue.close();
        queue = null;
    }

    long offersCount() {
        return offers.get();
    }

    /**
     * Appends an entry. One that fails to serialize leaves nothing behind for the readers.
     */
    void offer(QueueEntry queueEntry) {
        ExcerptAppender appender = ThreadLocalAppender.acquireThreadLocalAppender(queue);
        try (DocumentContext dc = appender.writingDocument()) {
            try {
                QueueEntrySerde.serialize(dc, queueEntry);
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
    long pretouchMissedPages() {
        return pretouchMissedPages.get();
    }

    /**
     * The cycle of the reader furthest behind: the files before it are no longer needed. {@link Integer#MIN_VALUE},
     * which keeps every file, while a reader has no position yet.
     */
    private int slowestReaderCycle() {
        return readersByName.values().stream().mapToInt(QueueReader::getConfirmedCycle).min().orElse(Integer.MIN_VALUE);
    }

    private String unprocessedElements() {
        return readersByName.values().stream()
                .map(reader -> reader.getName() + "=" + reader.getSize())
                .collect(Collectors.joining(", "));
    }

    private void onFileReleased(int cycle, File file) {
        releasedFiles.put(cycle, file);
        deleteFilesEveryReaderIsPast();
    }

    /**
     * Called when a file is released and when a reader moves to another file, each once it is recorded: whichever comes
     * last deletes the file.
     */
    void deleteFilesEveryReaderIsPast() {
        int slowestReaderCycle = slowestReaderCycle();
        releasedFiles.forEach((cycle, file) -> {
            if (cycle < slowestReaderCycle) {
                releasedFiles.remove(cycle);
                delete(cycle, file);
            }
        });
    }

    private void delete(int cycle, File file) {
        try {
            if (Files.deleteIfExists(file.toPath())) {
                log.info("Deleted cycle {} queue file {} of FIX session {}", cycle, file.getName(), fixSessionId);
            }
        } catch (IOException e) {
            log.error("Failed to delete queue file {} of FIX session {}", file, fixSessionId, e);
        }
    }
}
