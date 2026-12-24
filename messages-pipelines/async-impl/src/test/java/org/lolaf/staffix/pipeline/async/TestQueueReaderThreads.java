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

import com.github.valfirst.slf4jtest.TestLogger;
import com.github.valfirst.slf4jtest.TestLoggerFactory;
import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.core.io.BackgroundResourceReleaser;
import net.openhft.chronicle.queue.rollcycles.TestRollCycles;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.staffix.api.executor.IdleStrategyFactory;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.pipeline.async.pretoucher.PretouchThread;

import java.io.File;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.greaterThan;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.entry;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.text;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.threadsNamed;

class TestQueueReaderThreads {

    private static final String READER = "reader";

    private static final String READER_THREADS = "Staffix-async-queue-reader-";
    private static final String PRETOUCH_THREAD = "Staffix-async-queue-pretoucher-test";

    FixSessionId fixSessionId;
    QueueReaderThreads readerThreads;
    AsyncQueueSettings queueSettings;
    LoggerReaderSettings readerSettings;
    PersistentQueue persistentQueue;
    QueueEntrySerde serde;
    @Nullable
    PretouchThread pretouchThread;

    private QueueReaderThreads readerThreads(AsyncReaderSettings settings) {
        return readerThreads(settings, QueueReaderThreads.DEFAULT_IDLE_STRATEGIES);
    }

    private QueueReaderThreads readerThreads(AsyncReaderSettings settings, IdleStrategyFactory idleStrategies) {
        return new QueueReaderThreads(settings, Thread::new, idleStrategies, "test", () -> ByteBuffer.allocate(64));
    }

    @BeforeEach
    void setup() {
        fixSessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "sender", "target");
        queueSettings = AsyncQueueSettings.builder()
                .directory("./target/chronicle-" + System.currentTimeMillis())
                .build();
        readerSettings = LoggerReaderSettings.builder()
                .readerThreadMaxEventsPerSession(10)
                .build();

        persistentQueue = new PersistentQueue(fixSessionId, List.of(READER));

        readerThreads = readerThreads(readerSettings);
        serde = new QueueEntrySerde.ForStore();
    }

    @AfterEach
    void shutdown() {
        // reader threads must be stopped before the queue they are polling
        readerThreads.stop(Deadline.of(Duration.ofSeconds(5)));
        if (pretouchThread != null) {
            pretouchThread.stop(Deadline.of(Duration.ofSeconds(5)));
        }
        persistentQueue.stop();
    }

    @Test
    void aRegisteredQueueIsDrainedIntoItsConsumer() {
        persistentQueue.start(queueSettings, QueueConfigurer.NONE);
        readerThreads.start();
        AtomicInteger consumed = new AtomicInteger();
        readerThreads.register(persistentQueue.getReader(READER), event -> consumed.incrementAndGet(), serde);

        for (int i = 0; i < 1000; i++) {
            persistentQueue.offer(entry("test"));
        }

        await().untilAsserted(() -> assertThat(consumed).hasValue(1000));
        assertThat(persistentQueue.getReader(READER).getSize()).isZero();
    }

    /**
     * It fails while {@code unreadable}, as on an entry of a later version, or for as long as a tmpfs is full.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEntryThatCannotBeReadIsKeptAndDoesNotStopTheOthersOfItsThread(boolean batching) {
        TestLogger log = TestLoggerFactory.getTestLogger(QueueReaderThreads.class);
        log.clearAll();
        AtomicBoolean unreadable = new AtomicBoolean(true);
        AtomicInteger failures = new AtomicInteger();
        QueueEntrySerde failingSerde = new QueueEntrySerde() {
            @Override
            boolean isForTarget(QueueEntry queueEntry) {
                return true;
            }

            @Override
            void readBody(Bytes<?> bytes, QueueEntry queueEntry) {
                if (unreadable.get()) {
                    failures.incrementAndGet();
                    throw new InternalError("cannot be read");
                }
                serde.readBody(bytes, queueEntry);
            }
        };
        readerThreads = readerThreads(LoggerReaderSettings.builder().eventsBatching(batching ? 10 : 0)
                .batchingFlushInterval(Duration.ofMillis(5)).build());
        PersistentQueue other = new PersistentQueue(FixSessionId.of("other", FixRegularVersion.VERSION_44, "sender", "target"), List.of(READER));
        List<String> read = Collections.synchronizedList(new ArrayList<>());
        List<String> otherRead = Collections.synchronizedList(new ArrayList<>());
        persistentQueue.start(queueSettings, QueueConfigurer.NONE);
        other.start(queueSettings, QueueConfigurer.NONE);
        try {
            readerThreads.start();
            register(batching, persistentQueue, read, failingSerde);
            register(batching, other, otherRead, serde);
            persistentQueue.offer(entry("a"));
            persistentQueue.offer(entry("b"));
            await().untilAtomic(failures, greaterThan(3));

            other.offer(entry("other"));

            await().untilAsserted(() -> assertThat(otherRead).containsExactly("other"));
            assertThat(read).isEmpty();
            assertThat(log.getAllLoggingEvents()).hasSize(1);
            unreadable.set(false);
            await().untilAsserted(() -> assertThat(read).containsExactly("a", "b"));
            await().untilAsserted(() -> assertThat(persistentQueue.getReader(READER).getSize()).isZero());
        } finally {
            readerThreads.stop(Deadline.of(Duration.ofSeconds(5)));
            other.stop();
        }
    }

    private void register(boolean batching, PersistentQueue queue, List<String> read, QueueEntrySerde queueSerde) {
        if (batching) {
            readerThreads.registerBatching(queue.getReader(READER), (entries, count) -> {
                for (int i = 0; i < count; i++) {
                    read.add(text(entries[i]));
                }
            }, queueSerde);
        } else {
            readerThreads.register(queue.getReader(READER), queueEntry -> read.add(text(queueEntry)), queueSerde);
        }
    }

    @Test
    void stoppingRightAfterStartLeavesNoThreadBehind() {
        // start() returning does not mean the thread has been scheduled yet, and a stop() landing in that window used
        // to be undone by run() raising the running flag itself. What that leaves behind depends on the deadline: with
        // the unlimited one a store test kit uses, stop() joins for ever a thread looping on a flag nobody clears
        // again, which is how it wedged a full build; here, with a bounded deadline, the join gives up, the thread
        // reference is dropped, and the still raised flag makes the next start() a no-op so the following stop()
        // throws on a null thread. Either way this loop fails without the fix rather than passing quietly.
        for (int i = 0; i < 200; i++) {
            readerThreads.start();
            readerThreads.stop(Deadline.of(Duration.ofSeconds(5)));
        }

        await().untilAsserted(() -> assertThat(threadsNamed(READER_THREADS))
                .as("reader threads left running after stop")
                .isEmpty());
    }

    /**
     * An interrupt landing while a tailer maps a new chunk would close the file channel the writer shares.
     */
    @Test
    void stopDoesNotInterruptAReaderThread() {
        persistentQueue.start(queueSettings, QueueConfigurer.NONE);
        readerThreads.start();
        AtomicBoolean consuming = new AtomicBoolean();
        AtomicBoolean interrupted = new AtomicBoolean();
        readerThreads.register(persistentQueue.getReader(READER), event -> {
            consuming.set(true);
            long end = System.nanoTime() + Duration.ofMillis(200).toNanos();
            while (System.nanoTime() < end) {
                if (Thread.currentThread().isInterrupted()) {
                    interrupted.set(true);
                }
            }
        }, serde);
        persistentQueue.offer(entry("test"));
        await().atMost(Duration.ofSeconds(5)).untilTrue(consuming);

        readerThreads.stop(Deadline.of(Duration.ofSeconds(5)));

        assertThat(threadsNamed(READER_THREADS)).isEmpty();
        assertThat(interrupted).isFalse();
    }

    private void createReaderThreadsParkingForLong() {
        long tenSeconds = TimeUnit.SECONDS.toNanos(10);
        readerThreads = readerThreads(readerSettings, () -> new BackoffIdleStrategy(0, 0, tenSeconds, tenSeconds));
    }

    private static void awaitAParkedReaderThread() {
        await().atMost(Duration.ofSeconds(5)).until(() -> Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.getName().startsWith(READER_THREADS) && t.getState() == Thread.State.TIMED_WAITING));
    }

    @Test
    void aReaderThreadParksOnAnEmptyQueue() {
        createReaderThreadsParkingForLong();
        persistentQueue.start(queueSettings, QueueConfigurer.NONE);
        readerThreads.register(persistentQueue.getReader(READER), event -> {
        }, serde);

        readerThreads.start();

        awaitAParkedReaderThread();
    }

    @Test
    void stopWakesAReaderThreadParkedForLong() {
        createReaderThreadsParkingForLong();
        readerThreads.start();
        awaitAParkedReaderThread();

        long stopStart = System.nanoTime();
        readerThreads.stop(Deadline.of(Duration.ofSeconds(30)));

        assertThat(Duration.ofNanos(System.nanoTime() - stopStart)).isLessThan(Duration.ofSeconds(5));
        assertThat(threadsNamed(READER_THREADS)).isEmpty();
    }

    @Test
    void writingAndConsumingGoOnAcrossRollsWhilePretouched() {
        File chronicleDir = new File("./target/chronicle-" + System.nanoTime());
        File queueDir = new File(chronicleDir, "messages-" + fixSessionId.forFileName(""));
        queueSettings = queueSettings.toBuilder()
                .directory(chronicleDir.getPath())
                .build();
        persistentQueue.start(queueSettings, (sid, builder) -> builder.rollCycle(TestRollCycles.TEST_SECONDLY));
        pretouchThread = new PretouchThread("test", Thread::new, queueSettings.getPretouchInterval());
        pretouchThread.add(persistentQueue);
        pretouchThread.start();
        readerThreads.start();
        List<String> consumed = Collections.synchronizedList(new ArrayList<>());
        readerThreads.register(persistentQueue.getReader(READER), event -> consumed.add(text(event)), serde);
        await().untilAsserted(() -> assertThat(threadsNamed(PRETOUCH_THREAD)).hasSize(1));

        List<String> offered = new ArrayList<>();
        Set<String> cycleFiles = new HashSet<>();
        long giveUpAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (cycleFiles.size() < 4 && System.nanoTime() < giveUpAt) {
            String value = "event-" + offered.size();
            persistentQueue.offer(entry(value));
            offered.add(value);
            if (offered.size() % 100 == 0) {
                cycleFiles.addAll(List.of(cycleFiles(queueDir)));
            }
            LockSupport.parkNanos(20_000);
        }

        assertThat(cycleFiles).as("cycle files written").hasSizeGreaterThanOrEqualTo(4);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(consumed).hasSameSizeAs(offered));
        assertThat(consumed).containsExactlyElementsOf(offered);
        assertThat(persistentQueue.getReader(READER).getSize()).isZero();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            BackgroundResourceReleaser.releasePendingResources();
            assertThat(cycleFiles(queueDir)).as("cycle files left once all is consumed").hasSize(1);
        });
    }

    private static String[] cycleFiles(File queueDir) {
        return queueDir.list((dir, name) -> name.endsWith(".cq4"));
    }

}
