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

import com.github.valfirst.slf4jtest.LoggingEvent;
import com.github.valfirst.slf4jtest.TestLogger;
import com.github.valfirst.slf4jtest.TestLoggerFactory;
import lombok.AllArgsConstructor;
import net.openhft.chronicle.core.io.BackgroundResourceReleaser;
import net.openhft.chronicle.queue.rollcycles.TestRollCycles;
import net.openhft.chronicle.wire.DocumentContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.version.FixRegularVersion;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class TestPersistentQueue {

    private static final String READER = "reader";

    FixSessionId fixSessionId;
    AsyncQueueSettings queueSettings;
    PersistentQueue<TestingEvent> persistentQueue;
    TestingEvent testingEvent;
    AsyncEventSerde<TestingEvent> asyncEventSerde;

    private static File[] queueFiles(File fixSessionDir) {
        return fixSessionDir.listFiles(f -> !f.getName().contains("metadata"));
    }

    @BeforeEach
    void setup() {
        fixSessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "sender", "target");
        queueSettings = AsyncQueueSettings.builder()
                .asyncQueueDirectory("./target/chronicle-" + System.currentTimeMillis())
                .build();

        persistentQueue = new PersistentQueue<>(fixSessionId, List.of(READER));

        testingEvent = new TestingEvent("test");

        asyncEventSerde = new AsyncEventSerde<>() {
            TestingEvent event;

            @Override
            public void deserialize(DocumentContext documentContext, TestingEvent testingEvent) {
                testingEvent.value = documentContext.wire().getValueIn().readString();
            }

            @Override
            public void serialize(DocumentContext documentContext, TestingEvent testingEvent) {
                documentContext.wire().write().writeString(testingEvent.value);
            }
        };
    }

    @AfterEach
    void shutdown() {
        persistentQueue.stop();
    }

    @Test
    void testStoreFilesCleanupWorks() {
        File chronicleDir = new File("./target/chronicle-" + System.currentTimeMillis());
        File fixSessionDir = new File(chronicleDir, "test-" + fixSessionId.forFileName(""));

        queueSettings = AsyncQueueSettings.builder()
                .asyncQueueDirectory(chronicleDir.getPath())
                .rollCycleProvider(sid -> TestRollCycles.TEST_SECONDLY)
                .build();

        persistentQueue.start(queueSettings, "test");

        // one event per roll cycle, so each one ends up in its own queue file
        for (int i = 0; i < 5; i++) {
            persistentQueue.offer(asyncEventSerde, new TestingEvent("test-" + i));
            LockSupport.parkNanos(Duration.ofMillis(1100).toNanos());
        }

        persistentQueue.stop();

        assertThat(queueFiles(fixSessionDir)).hasSize(5);

        persistentQueue.start(queueSettings, "test");

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(5);

        // no cycle file may be deleted before the tailer polled it, every offered event must still be readable
        TestingEvent testingRead = new TestingEvent(null);
        List<String> polled = new ArrayList<>();
        while (persistentQueue.getReader(READER).poll(asyncEventSerde, testingRead)) {
            polled.add(testingRead.value);
        }
        assertThat(polled).containsExactly("test-0", "test-1", "test-2", "test-3", "test-4");
        assertThat(persistentQueue.getReader(READER).getSize()).isZero();
        persistentQueue.getReader(READER).confirmPolled();

        // everything has been polled, files should be deleted and only last one kept
        BackgroundResourceReleaser.releasePendingResources();
        assertThat(queueFiles(fixSessionDir)).hasSize(1);
        persistentQueue.stop();

        persistentQueue.start(queueSettings, "test");

        assertThat(persistentQueue.getReader(READER).getSize()).isZero();
        assertThat(persistentQueue.getReader(READER).poll(asyncEventSerde, testingRead)).isFalse();
        assertThat(queueFiles(fixSessionDir)).hasSize(1);
    }

    /**
     * Restarting on a backlog makes {@link PersistentQueue#start} probe the queue size, and Chronicle answers that with
     * a release notification for the cycle the backlog sits in, ie the live one, delivered on its background releaser
     * thread once the queue is started again. That cycle cannot be deleted, and with a roll cycle of an hour the tailer
     * will not move past it for the rest of the hour, so it stays pending: draining the backlog must not sweep the
     * cleaner once per event.
     */
    @Test
    void testReleasedLiveCycleIsNotSweptOnEveryPoll() {
        File chronicleDir = new File("./target/chronicle-" + System.currentTimeMillis());
        File fixSessionDir = new File(chronicleDir, "test-" + fixSessionId.forFileName(""));

        // the default roll cycle is hourly, so every event below lands in the live cycle and no roll can occur
        queueSettings = AsyncQueueSettings.builder()
                .asyncQueueDirectory(chronicleDir.getPath())
                .build();

        persistentQueue.start(queueSettings, "test");
        for (int i = 0; i < 500; i++) {
            persistentQueue.offer(asyncEventSerde, new TestingEvent("test-" + i));
        }
        persistentQueue.stop();

        persistentQueue = new PersistentQueue<>(fixSessionId, List.of(READER));
        persistentQueue.start(queueSettings, "test");
        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(500);

        // deliver the release of the live cycle the start-up size probe queued, as Chronicle does asynchronously
        BackgroundResourceReleaser.releasePendingResources();

        TestingEvent testingRead = new TestingEvent(null);
        int polled = 0;
        while (persistentQueue.getReader(READER).poll(asyncEventSerde, testingRead)) {
            assertThat(testingRead.value).isEqualTo("test-" + polled++);
            persistentQueue.getReader(READER).confirmPolled();
        }
        assertThat(polled).isEqualTo(500);

        // the released cycle is the live one, no poll may have swept for it and its file must still be there
        assertThat(persistentQueue.pendingDeletionSweepsCount()).isZero();
        assertThat(queueFiles(fixSessionDir)).hasSize(1);
    }

    @Test
    void testSerializationDeserializationWorks() {

        persistentQueue.start(queueSettings, "test");

        TestingEvent testingWrite = new TestingEvent("test1");
        TestingEvent testingRead = new TestingEvent(null);

        persistentQueue.offer(asyncEventSerde, testingWrite);

        assertThat(persistentQueue.getReader(READER).poll(asyncEventSerde, testingRead)).isTrue();

        assertThat(testingRead.value).isEqualTo("test1");
    }

    @Test
    void testSizeCorrectlyComputed() {

        persistentQueue.start(queueSettings, "test");

        assertThat(persistentQueue.getReader(READER).getSize()).isZero();

        persistentQueue.offer(asyncEventSerde, testingEvent);

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(1);
        assertThat(persistentQueue.getReader(READER).getSize()).isPositive();

        persistentQueue.offer(asyncEventSerde, testingEvent);
        persistentQueue.offer(asyncEventSerde, testingEvent);

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(3);


        assertThat(persistentQueue.getReader(READER).poll(asyncEventSerde, testingEvent)).isTrue();
        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(2);

        assertThat(persistentQueue.getReader(READER).poll(asyncEventSerde, testingEvent)).isTrue();
        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(1);

        assertThat(persistentQueue.getReader(READER).poll(asyncEventSerde, testingEvent)).isTrue();
        assertThat(persistentQueue.getReader(READER).getSize()).isZero();
        assertThat(persistentQueue.getReader(READER).getSize()).isZero();

        assertThat(persistentQueue.getReader(READER).poll(asyncEventSerde, testingEvent)).isFalse();
    }

    @Test
    void testSizeCorrectlyComputedOnRestartWithEmptyQueue() {

        persistentQueue.start(queueSettings, "test");
        persistentQueue.stop();

        assertThat(persistentQueue.getReader(READER).getSize()).isZero();

        persistentQueue.start(queueSettings, "test");

        assertThat(persistentQueue.getReader(READER).getSize()).isZero();
    }

    @Test
    void testSizeCorrectlyComputedOnRestartWithNotEmptyQueue() {

        persistentQueue.start(queueSettings, "test");

        persistentQueue.offer(asyncEventSerde, testingEvent);
        persistentQueue.offer(asyncEventSerde, testingEvent);

        persistentQueue.stop();

        persistentQueue.start(queueSettings, "test");

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(2);
    }

    @Test
    void aSingleEventLeftIsCountedOnRestart() {
        persistentQueue.start(queueSettings, "test");
        offer("a", "b");
        assertThat(persistentQueue.getReader(READER).poll(asyncEventSerde, testingEvent)).isTrue();
        persistentQueue.getReader(READER).confirmPolled();

        persistentQueue.stop();
        persistentQueue.start(queueSettings, "test");

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(1);
        assertThat(pollAll()).containsExactly("b");
        assertThat(persistentQueue.getReader(READER).getSize()).isZero();
    }

    @Test
    void testSizeCorrectlyComputedOnRestartWithFullyProcessedQueueQueue() {

        persistentQueue.start(queueSettings, "test");

        persistentQueue.offer(asyncEventSerde, testingEvent);
        persistentQueue.offer(asyncEventSerde, testingEvent);

        assertThat(persistentQueue.getReader(READER).poll(asyncEventSerde, testingEvent)).isTrue();
        assertThat(persistentQueue.getReader(READER).poll(asyncEventSerde, testingEvent)).isTrue();
        persistentQueue.getReader(READER).confirmPolled();
        assertThat(persistentQueue.getReader(READER).getSize()).isZero();

        persistentQueue.stop();

        persistentQueue.start(queueSettings, "test");

        assertThat(persistentQueue.getReader(READER).getSize()).isZero();
    }

    private List<String> pollAll() {
        TestingEvent read = new TestingEvent(null);
        List<String> polled = new ArrayList<>();
        while (persistentQueue.getReader(READER).poll(asyncEventSerde, read)) {
            polled.add(read.value);
        }
        return polled;
    }

    private void offer(String... values) {
        for (String value : values) {
            persistentQueue.offer(asyncEventSerde, new TestingEvent(value));
        }
    }

    @Test
    void eventsReturnedAreReadAgainInOrder() {
        persistentQueue.start(queueSettings, "test");
        offer("a", "b", "c");

        assertThat(pollAll()).containsExactly("a", "b", "c");
        persistentQueue.getReader(READER).returnPolled();

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(3);
        assertThat(pollAll()).containsExactly("a", "b", "c");
    }

    @Test
    void eventsConfirmedAreNotReturned() {
        persistentQueue.start(queueSettings, "test");
        offer("a");
        assertThat(pollAll()).containsExactly("a");
        persistentQueue.getReader(READER).confirmPolled();
        offer("b", "c");
        assertThat(pollAll()).containsExactly("b", "c");

        persistentQueue.getReader(READER).returnPolled();

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(2);
        assertThat(pollAll()).containsExactly("b", "c");
    }

    @Test
    void eventsReturnedAreReadAgainAfterARestart() {
        persistentQueue.start(queueSettings, "test");
        offer("a");
        assertThat(pollAll()).containsExactly("a");
        persistentQueue.getReader(READER).confirmPolled();
        offer("b", "c");
        assertThat(pollAll()).containsExactly("b", "c");
        persistentQueue.getReader(READER).returnPolled();

        persistentQueue.stop();
        persistentQueue.start(queueSettings, "test");

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(2);
        assertThat(pollAll()).containsExactly("b", "c");
    }

    @Test
    void eventsPolledButNotConfirmedAreReadAgainAfterARestart() {
        persistentQueue.start(queueSettings, "test");
        offer("a");
        assertThat(pollAll()).containsExactly("a");
        persistentQueue.getReader(READER).confirmPolled();
        offer("b", "c");
        assertThat(pollAll()).containsExactly("b", "c");

        persistentQueue.stop();
        persistentQueue.start(queueSettings, "test");

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(2);
        assertThat(pollAll()).containsExactly("b", "c");
    }

    @Test
    void aRestartOnAQueueFullyConfirmedReadsWhatComesNext() {
        persistentQueue.start(queueSettings, "test");
        offer("a", "b");
        assertThat(pollAll()).containsExactly("a", "b");
        persistentQueue.getReader(READER).confirmPolled();

        persistentQueue.stop();
        persistentQueue.start(queueSettings, "test");
        offer("c");

        assertThat(persistentQueue.getReader(READER).getSize()).isEqualTo(1);
        assertThat(pollAll()).containsExactly("c");
    }

    @Test
    void theConfirmedPositionCrossesFiles() {
        queueSettings = AsyncQueueSettings.builder()
                .asyncQueueDirectory("./target/chronicle-" + System.nanoTime())
                .rollCycleProvider(sid -> TestRollCycles.TEST_SECONDLY)
                .build();
        persistentQueue.start(queueSettings, "test");
        offer("a");
        LockSupport.parkNanos(Duration.ofMillis(1100).toNanos());
        offer("b");
        LockSupport.parkNanos(Duration.ofMillis(1100).toNanos());
        offer("c");
        assertThat(pollAll()).containsExactly("a", "b", "c");
        persistentQueue.getReader(READER).confirmPolled();
        offer("d");
        assertThat(pollAll()).containsExactly("d");

        persistentQueue.stop();
        persistentQueue.start(queueSettings, "test");

        assertThat(pollAll()).containsExactly("d");
    }

    @Test
    void theFilesOfEventsPolledAreKeptUntilTheyAreConfirmed() {
        File chronicleDir = new File("./target/chronicle-" + System.nanoTime());
        File fixSessionDir = new File(chronicleDir, "test-" + fixSessionId.forFileName(""));
        queueSettings = AsyncQueueSettings.builder()
                .asyncQueueDirectory(chronicleDir.getPath())
                .rollCycleProvider(sid -> TestRollCycles.TEST_SECONDLY)
                .build();
        persistentQueue.start(queueSettings, "test");
        for (int i = 0; i < 3; i++) {
            offer("test-" + i);
            LockSupport.parkNanos(Duration.ofMillis(1100).toNanos());
        }
        persistentQueue.stop();
        persistentQueue.start(queueSettings, "test");

        assertThat(pollAll()).containsExactly("test-0", "test-1", "test-2");
        BackgroundResourceReleaser.releasePendingResources();
        assertThat(queueFiles(fixSessionDir)).hasSize(3);

        persistentQueue.getReader(READER).returnPolled();
        assertThat(pollAll()).containsExactly("test-0", "test-1", "test-2");

        persistentQueue.getReader(READER).confirmPolled();
        BackgroundResourceReleaser.releasePendingResources();
        assertThat(queueFiles(fixSessionDir)).hasSize(1);
    }

    /**
     * The pretoucher holds the last cycle and is closed and recreated by each stop and start: neither may fail while
     * it runs, nor keep a polled file from being deleted.
     */
    @Test
    void restartsAndDeletesPolledFilesWhilePretouched() throws InterruptedException {
        File chronicleDir = new File("./target/chronicle-" + System.nanoTime());
        File fixSessionDir = new File(chronicleDir, "test-" + fixSessionId.forFileName(""));
        queueSettings = AsyncQueueSettings.builder()
                .asyncQueueDirectory(chronicleDir.getPath())
                .rollCycleProvider(sid -> TestRollCycles.TEST_SECONDLY)
                .build();
        persistentQueue.start(queueSettings, "test");
        AtomicBoolean pretouching = new AtomicBoolean(true);
        Thread pretoucher = new Thread(() -> {
            while (pretouching.get()) {
                persistentQueue.pretouch();
            }
        });
        pretoucher.start();

        List<String> polled = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                offer("test-" + i);
                persistentQueue.stop();
                persistentQueue.start(queueSettings, "test");
                polled.addAll(pollAll());
                persistentQueue.getReader(READER).confirmPolled();
                LockSupport.parkNanos(Duration.ofMillis(1100).toNanos());
            }
            offer("test-3");
            polled.addAll(pollAll());
            persistentQueue.getReader(READER).confirmPolled();

            assertThat(polled).containsExactly("test-0", "test-1", "test-2", "test-3");
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                BackgroundResourceReleaser.releasePendingResources();
                assertThat(queueFiles(fixSessionDir)).hasSize(1);
            });
        } finally {
            pretouching.set(false);
            pretoucher.join();
        }
    }

    /**
     * Chronicle notifies from its own thread, so a release can arrive before start() is done and is never repeated.
     */
    @Test
    void aPolledFileReleasedDuringTheStartIsDeleted() throws IOException {
        File chronicleDir = new File("./target/chronicle-" + System.nanoTime());
        queueSettings = AsyncQueueSettings.builder()
                .asyncQueueDirectory(chronicleDir.getPath())
                .build();
        persistentQueue.start(queueSettings, "test");
        offer("a");
        persistentQueue.stop();
        File polledFile = new File(chronicleDir, "polled.cq4");
        assertThat(polledFile.createNewFile()).isTrue();

        queueSettings = AsyncQueueSettings.builder()
                .asyncQueueDirectory(chronicleDir.getPath())
                .builderConfigurer((sid, builder) -> builder.storeFileListener().onReleased(1, polledFile))
                .build();
        persistentQueue.start(queueSettings, "test");

        assertThat(polledFile).doesNotExist();
        assertThat(pollAll()).containsExactly("a");
    }

    /**
     * A run's misses add to the previous runs', so a counter read from it never goes down, while the stop log line
     * keeps reporting the run's own.
     */
    @Test
    void pretouchMissedPagesAddUpAcrossRestarts() {
        TestLogger log = TestLoggerFactory.getTestLogger(PersistentQueue.class);
        persistentQueue.start(queueSettings, "test");
        long firstRun = writePastThePretoucher();
        persistentQueue.stop();
        assertThat(persistentQueue.pretouchMissedPages()).isEqualTo(firstRun);

        persistentQueue.start(queueSettings, "test");
        long secondRun = writePastThePretoucher();
        log.clear();
        persistentQueue.stop();

        assertThat(firstRun).isPositive();
        assertThat(secondRun).isPositive();
        assertThat(persistentQueue.pretouchMissedPages()).isEqualTo(firstRun + secondRun);
        assertThat(log.getLoggingEvents()).extracting(LoggingEvent::getFormattedMessage)
                .anyMatch(message -> message.endsWith(" and " + secondRun + " pages the writer reached before the pretoucher"));
    }

    private long writePastThePretoucher() {
        long missedBefore = persistentQueue.pretouchMissedPages();
        offer("first");
        persistentQueue.pretouch();
        String padding = "x".repeat(1000);
        for (int i = 0; i < 2000; i++) {
            offer(padding);
        }
        persistentQueue.pretouch();
        return persistentQueue.pretouchMissedPages() - missedBefore;
    }

    @AllArgsConstructor
    public static final class TestingEvent implements AsyncEvent {

        public String value;

        @Override
        public void release() {
            // nothing to do
        }
    }
}