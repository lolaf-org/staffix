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

import net.openhft.chronicle.core.io.BackgroundResourceReleaser;
import net.openhft.chronicle.core.time.SetTimeProvider;
import net.openhft.chronicle.queue.rollcycles.TestRollCycles;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.version.FixRegularVersion;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.RECEIVED_AT;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.message;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.entry;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.entryToReadInto;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.text;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A queue with several readers, rolled to a new file by moving its clock rather than by waiting.
 */
class TestPersistentQueueReaders {

    private static final String STORE = "store";
    private static final String LOGGER = "logger";

    private Path directory;
    private SetTimeProvider time;
    private FixSessionId fixSessionId;
    private QueueEntrySerde serde;
    private PersistentQueue queue;

    @BeforeEach
    void setup() {
        directory = Paths.get("target", "chronicle-readers-" + System.nanoTime());
        time = new SetTimeProvider(System.currentTimeMillis() * 1_000_000);
        fixSessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "sender", "target");
        serde = new QueueEntrySerde.ForStore();
        queue = startedQueue(directory, STORE, LOGGER);
    }

    @AfterEach
    void shutdown() {
        queue.stop();
        BackgroundResourceReleaser.releasePendingResources();
    }

    private PersistentQueue startedQueue(Path queueDirectory, String... readerNames) {
        PersistentQueue created = new PersistentQueue(fixSessionId, List.of(readerNames));
        created.start(AsyncQueueSettings.builder()
                .directory(queueDirectory.toString())
                .rollCycleProvider(sid -> TestRollCycles.TEST_SECONDLY)
                .builderConfigurer((sid, builder) -> builder.timeProvider(time))
                .build());
        return created;
    }

    private void restartWith(String... readerNames) {
        queue.stop();
        queue = startedQueue(directory, readerNames);
    }

    private void offer(String... values) {
        for (String value : values) {
            queue.offer(entry(value));
        }
    }

    /**
     * Each value ends up in a file of its own.
     */
    private void offerOnePerFile(String... values) {
        for (String value : values) {
            offer(value);
            time.advanceMillis(1_100);
        }
    }

    private List<String> poll(String readerName, int count) {
        QueueReader reader = queue.getReader(readerName);
        List<String> polled = new ArrayList<>();
        QueueEntry event = entryToReadInto();
        while (polled.size() < count && reader.poll(serde, event)) {
            polled.add(text(event));
        }
        return polled;
    }

    private List<String> pollAll(String readerName) {
        return poll(readerName, Integer.MAX_VALUE);
    }

    private void confirm(String readerName) {
        queue.getReader(readerName).confirmPolled();
    }

    private int size(String readerName) {
        return queue.getReader(readerName).getSize();
    }

    private int files() {
        BackgroundResourceReleaser.releasePendingResources();
        File sessionDirectory = new File(directory.toFile(), "messages-" + fixSessionId.forFileName(""));
        return sessionDirectory.listFiles(f -> !f.getName().contains("metadata")).length;
    }

    @Test
    void eachReaderReadsEveryEventAtItsOwnPace() {
        offer("a", "b", "c");

        assertThat(poll(STORE, 2)).containsExactly("a", "b");
        assertThat(size(STORE)).isEqualTo(1);
        assertThat(size(LOGGER)).isEqualTo(3);

        assertThat(pollAll(LOGGER)).containsExactly("a", "b", "c");
        assertThat(pollAll(STORE)).containsExactly("c");
        assertThat(size(STORE)).isZero();
        assertThat(size(LOGGER)).isZero();
    }

    @Test
    void anEventThatFailsToSerializeLeavesNothingForTheReaders() {
        MessageType failsToSerialize = mock(MessageType.class);
        when(failsToSerialize.serialized()).thenThrow(new IllegalStateException("test exception"));
        QueueEntry failingHalfway = new QueueEntry();
        failingHalfway.setHeader(QueueEntryType.SENT_MESSAGE, QueueEntryTarget.STORE_AND_LOGGER);
        failingHalfway.setLogTime(RECEIVED_AT);
        failingHalfway.setMessage(failsToSerialize, message("b"));
        offer("a");

        assertThatThrownBy(() -> queue.offer(failingHalfway)).hasMessage("test exception");
        offer("c");

        assertThat(size(STORE)).isEqualTo(2);
        assertThat(pollAll(STORE)).containsExactly("a", "c");
        assertThat(pollAll(LOGGER)).containsExactly("a", "c");
    }

    @Test
    void aReaderPuttingItsEventsBackLeavesTheOtherWhereItIs() {
        offer("a", "b");
        assertThat(pollAll(STORE)).containsExactly("a", "b");
        assertThat(pollAll(LOGGER)).containsExactly("a", "b");
        confirm(LOGGER);

        assertThat(queue.getReader(STORE).returnPolled()).isTrue();

        assertThat(size(STORE)).isEqualTo(2);
        assertThat(size(LOGGER)).isZero();
        assertThat(pollAll(STORE)).containsExactly("a", "b");
        assertThat(pollAll(LOGGER)).isEmpty();
    }

    @Test
    void aRestartTakesEachReaderBackToWhatItConfirmed() {
        offerOnePerFile("a", "b", "c", "d");
        assertThat(poll(STORE, 3)).containsExactly("a", "b", "c");
        confirm(STORE);
        assertThat(poll(LOGGER, 1)).containsExactly("a");
        confirm(LOGGER);

        restartWith(STORE, LOGGER);

        assertThat(size(STORE)).isEqualTo(1);
        assertThat(size(LOGGER)).isEqualTo(3);
        offer("e");
        assertThat(size(STORE)).isEqualTo(2);
        assertThat(size(LOGGER)).isEqualTo(4);
        assertThat(pollAll(STORE)).containsExactly("d", "e");
        assertThat(pollAll(LOGGER)).containsExactly("b", "c", "d", "e");
        assertThat(size(STORE)).isZero();
        assertThat(size(LOGGER)).isZero();
    }

    @Test
    void aRestartWithOneReaderDoneCountsOnlyWhatTheOtherHasLeft() {
        offer("a", "b");
        assertThat(pollAll(STORE)).containsExactly("a", "b");
        confirm(STORE);

        restartWith(STORE, LOGGER);

        assertThat(size(STORE)).isZero();
        assertThat(pollAll(STORE)).isEmpty();
        assertThat(size(LOGGER)).isEqualTo(2);
        assertThat(pollAll(LOGGER)).containsExactly("a", "b");
    }

    @Test
    void aFileReleasedByTheFastestReaderIsKeptUntilTheSlowestIsPastIt() {
        offerOnePerFile("a", "b", "c");

        assertThat(pollAll(STORE)).containsExactly("a", "b", "c");
        confirm(STORE);
        assertThat(files()).isEqualTo(3);

        assertThat(poll(LOGGER, 2)).containsExactly("a", "b");
        assertThat(files()).as("polled and not confirmed").isEqualTo(3);
        confirm(LOGGER);
        assertThat(files()).as("the file the logger is still in is kept").isEqualTo(2);

        assertThat(pollAll(LOGGER)).containsExactly("c");
        confirm(LOGGER);
        assertThat(files()).isEqualTo(1);
    }

    @Test
    void eventsPutBackAcrossFilesAreReadAgain() {
        restartWith(STORE);
        offerOnePerFile("a", "b", "c");
        assertThat(pollAll(STORE)).containsExactly("a", "b", "c");

        queue.getReader(STORE).returnPolled();

        assertThat(pollAll(STORE)).containsExactly("a", "b", "c");
        assertThat(files()).isEqualTo(3);
        confirm(STORE);
        assertThat(files()).isEqualTo(1);
    }

    @Test
    void theFilesOfAReaderLeftBehindSurviveARestartAndGoOnceItCatchesUp() {
        offerOnePerFile("a", "b", "c");
        assertThat(pollAll(STORE)).containsExactly("a", "b", "c");
        confirm(STORE);

        restartWith(STORE, LOGGER);

        assertThat(files()).isEqualTo(3);
        assertThat(pollAll(LOGGER)).containsExactly("a", "b", "c");
        confirm(LOGGER);
        assertThat(files()).isEqualTo(1);
    }

    /**
     * The files are copied with the queue still open, as a crash leaves them.
     */
    @Test
    void aCrashBetweenTwoConfirmationsGivesOnlyTheUnconfirmedReaderItsEventsAgain() throws IOException {
        offerOnePerFile("a", "b", "c");
        assertThat(pollAll(STORE)).containsExactly("a", "b", "c");
        assertThat(pollAll(LOGGER)).containsExactly("a", "b", "c");
        confirm(STORE);
        Path crashed = Paths.get(directory + "-crashed");
        copy(directory, crashed, path -> true);

        queue.stop();
        queue = startedQueue(crashed, STORE, LOGGER);

        assertThat(pollAll(STORE)).isEmpty();
        assertThat(size(LOGGER)).isEqualTo(3);
        assertThat(pollAll(LOGGER)).containsExactly("a", "b", "c");
    }

    private static void copy(Path from, Path to, Predicate<Path> copied) throws IOException {
        try (Stream<Path> paths = Files.walk(from)) {
            paths.filter(Files::isRegularFile).filter(copied).forEach(path -> {
                try {
                    Path target = to.resolve(from.relativize(path));
                    Files.createDirectories(target.getParent());
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    /**
     * Chronicle reports a released file from a thread of its own, so a crash can come between the last confirmation and
     * the deletion it allows: the files are copied before the confirmations, and the positions after them. The first
     * write of the next run makes Chronicle go through the older files, so report them again.
     */
    @ParameterizedTest
    @ValueSource(ints = {3, 4})
    void filesEveryReaderIsPastButLeftByACrashAreDeletedByTheNextRun(int confirmed) throws IOException {
        offerOnePerFile("a", "b", "c", "d");
        Path crashed = Paths.get(directory + "-crashed");
        copy(directory, crashed, path -> true);
        assertThat(poll(STORE, confirmed)).hasSize(confirmed);
        confirm(STORE);
        assertThat(poll(LOGGER, confirmed)).hasSize(confirmed);
        confirm(LOGGER);
        copy(directory, crashed, path -> path.getFileName().toString().contains("metadata"));

        queue.stop();
        directory = crashed;
        queue = startedQueue(directory, STORE, LOGGER);
        assertThat(size(STORE)).isEqualTo(4 - confirmed);
        offer("e");
        pollAll(STORE);
        confirm(STORE);
        pollAll(LOGGER);
        confirm(LOGGER);

        assertThat(files()).isEqualTo(1);
    }

    @Test
    void aReaderAddedToAnExistingQueueReadsItFromItsOldestFile() {
        restartWith(STORE);
        offer("a", "b");
        assertThat(poll(STORE, 1)).containsExactly("a");
        confirm(STORE);

        restartWith(STORE, LOGGER);

        assertThat(pollAll(STORE)).containsExactly("b");
        assertThat(pollAll(LOGGER)).containsExactly("a", "b");
    }

    @Test
    void aReaderNoLongerGivenKeepsNoFile() {
        offerOnePerFile("a", "b", "c");

        restartWith(STORE);
        assertThat(pollAll(STORE)).containsExactly("a", "b", "c");
        confirm(STORE);

        assertThat(files()).isEqualTo(1);
    }

    @Test
    void askingForAReaderTheQueueDoesNotHaveIsRefused() {
        assertThatThrownBy(() -> queue.getReader("unknown")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown").hasMessageContaining(STORE).hasMessageContaining(LOGGER);
    }

    @Test
    void readersOnTheirOwnThreadsReadEverythingWhileTheQueueRollsAndLeaveOneFile() {
        int events = 3_000;
        CompletableFuture<List<String>> stored = CompletableFuture.supplyAsync(() -> readAndConfirm(STORE, events, 1));
        CompletableFuture<List<String>> logged = CompletableFuture.supplyAsync(() -> readAndConfirm(LOGGER, events, 7));
        List<String> offered = new ArrayList<>();
        for (int i = 0; i < events; i++) {
            offered.add("event-" + i);
            offer(offered.get(i));
            if (i % 100 == 99) {
                time.advanceMillis(1_100);
            }
        }

        assertThat(stored.join()).isEqualTo(offered);
        assertThat(logged.join()).isEqualTo(offered);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(files()).isEqualTo(1));
    }

    private List<String> readAndConfirm(String readerName, int count, int batch) {
        List<String> read = new ArrayList<>();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (read.size() < count && System.nanoTime() < deadline) {
            read.addAll(poll(readerName, batch));
            confirm(readerName);
        }
        return read;
    }
}
