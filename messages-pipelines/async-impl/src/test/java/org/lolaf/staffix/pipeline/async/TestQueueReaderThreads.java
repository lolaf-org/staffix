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

import lombok.AllArgsConstructor;
import net.openhft.chronicle.core.io.BackgroundResourceReleaser;
import net.openhft.chronicle.queue.rollcycles.TestRollCycles;
import net.openhft.chronicle.wire.DocumentContext;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.pipeline.async.pretoucher.PretouchThread;

import java.io.File;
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
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class TestQueueReaderThreads {

    private static final String READER = "reader";

    private static final String READER_THREADS = "Staffix-async-queue-reader-";
    private static final String PRETOUCH_THREAD = "Staffix-async-queue-pretoucher-test";

    FixSessionId fixSessionId;
    QueueReaderThreads<TestAsyncEvent> readerThreads;
    AsyncQueueSettings queueSettings;
    AsyncReaderSettings readerSettings;
    PersistentQueue<TestAsyncEvent> persistentQueue;
    AsyncEventSerde<TestAsyncEvent> asyncEventSerde;
    @Nullable
    PretouchThread pretouchThread;

    private static java.util.List<String> readerThreadsStillAlive() {
        return threadsStillAlive(READER_THREADS);
    }

    private static java.util.List<String> threadsStillAlive(String namePrefix) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .map(Thread::getName)
                .filter(name -> name.startsWith(namePrefix))
                .collect(java.util.stream.Collectors.toList());
    }

    private QueueReaderThreads<TestAsyncEvent> readerThreads(AsyncReaderSettings settings) {
        return new QueueReaderThreads<>(settings, Thread::new, "test", new AsyncEventInstanceProvider<>() {
            @Override
            public TestAsyncEvent instanciateAsyncEvent(Consumer<TestAsyncEvent> releaseCallback) {
                return new TestAsyncEvent(releaseCallback, null);
            }
        });
    }

    @BeforeEach
    void setup() {
        fixSessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "sender", "target");
        queueSettings = AsyncQueueSettings.builder()
                .asyncQueueDirectory("./target/chronicle-" + System.currentTimeMillis())
                .build();
        readerSettings = AsyncReaderSettings.builder()
                .readerThreadMaxEventsPerSession(10)
                .build();

        persistentQueue = new PersistentQueue<>(fixSessionId, List.of(READER));

        readerThreads = readerThreads(readerSettings);
        asyncEventSerde = new AsyncEventSerde<>() {
            @Override
            public void deserialize(DocumentContext documentContext, TestAsyncEvent deserializeTarget) {
                deserializeTarget.testString = documentContext.wire().getValueIn().readString();
            }

            @Override
            public void serialize(DocumentContext documentContext, TestAsyncEvent toSerialize) {
                documentContext.wire().getValueOut().writeString(toSerialize.testString);
            }
        };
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
        persistentQueue.start(queueSettings, "test");
        readerThreads.start();
        AtomicInteger consumed = new AtomicInteger();
        readerThreads.register(persistentQueue.getReader(READER), event -> consumed.incrementAndGet(), asyncEventSerde);

        for (int i = 0; i < 1000; i++) {
            persistentQueue.offer(asyncEventSerde, new TestAsyncEvent(null, "test"));
        }

        await().untilAsserted(() -> assertThat(consumed).hasValue(1000));
        assertThat(persistentQueue.getReader(READER).getSize()).isZero();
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

        await().untilAsserted(() -> assertThat(readerThreadsStillAlive())
                .as("reader threads left running after stop")
                .isEmpty());
    }

    /**
     * An interrupt landing while a tailer maps a new chunk would close the file channel the writer shares.
     */
    @Test
    void stopDoesNotInterruptAReaderThread() {
        persistentQueue.start(queueSettings, "test");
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
        }, asyncEventSerde);
        persistentQueue.offer(asyncEventSerde, new TestAsyncEvent(null, "test"));
        await().atMost(Duration.ofSeconds(5)).untilTrue(consuming);

        readerThreads.stop(Deadline.of(Duration.ofSeconds(5)));

        assertThat(readerThreadsStillAlive()).isEmpty();
        assertThat(interrupted).isFalse();
    }

    @Test
    void stopWakesAReaderThreadParkedForLong() {
        long tenSeconds = TimeUnit.SECONDS.toNanos(10);
        readerThreads = readerThreads(readerSettings.toBuilder()
                .readerThreadsIdleStrategy(() -> new BackoffIdleStrategy(0, 0, tenSeconds, tenSeconds))
                .build());
        readerThreads.start();
        await().atMost(Duration.ofSeconds(5)).until(() -> Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> t.getName().startsWith(READER_THREADS) && t.getState() == Thread.State.TIMED_WAITING));

        long stopStart = System.nanoTime();
        readerThreads.stop(Deadline.of(Duration.ofSeconds(30)));

        assertThat(Duration.ofNanos(System.nanoTime() - stopStart)).isLessThan(Duration.ofSeconds(5));
        assertThat(readerThreadsStillAlive()).isEmpty();
    }

    @Test
    void writingAndConsumingGoOnAcrossRollsWhilePretouched() {
        File chronicleDir = new File("./target/chronicle-" + System.nanoTime());
        File queueDir = new File(chronicleDir, "test-" + fixSessionId.forFileName(""));
        queueSettings = queueSettings.toBuilder()
                .asyncQueueDirectory(chronicleDir.getPath())
                .rollCycleProvider(sid -> TestRollCycles.TEST_SECONDLY)
                .build();
        persistentQueue.start(queueSettings, "test");
        pretouchThread = new PretouchThread("test", Thread::new, queueSettings.getPretouchInterval());
        pretouchThread.add(this, persistentQueue);
        pretouchThread.start();
        readerThreads.start();
        List<String> consumed = Collections.synchronizedList(new ArrayList<>());
        readerThreads.register(persistentQueue.getReader(READER), event -> consumed.add(event.testString), asyncEventSerde);
        await().untilAsserted(() -> assertThat(threadsStillAlive(PRETOUCH_THREAD)).hasSize(1));

        List<String> offered = new ArrayList<>();
        Set<String> cycleFiles = new HashSet<>();
        long giveUpAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (cycleFiles.size() < 4 && System.nanoTime() < giveUpAt) {
            String value = "event-" + offered.size();
            persistentQueue.offer(asyncEventSerde, new TestAsyncEvent(null, value));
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

    @AllArgsConstructor
    private static final class TestAsyncEvent implements AsyncEvent {

        private final Consumer<TestAsyncEvent> releaseCallback;

        String testString;

        @Override
        public void release() {
            if (releaseCallback != null) {
                releaseCallback.accept(this);
            }
        }
    }

}
