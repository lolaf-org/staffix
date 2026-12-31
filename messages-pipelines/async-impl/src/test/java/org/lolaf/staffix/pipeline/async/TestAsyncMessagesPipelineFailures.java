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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.pipeline.SessionPipeline;
import org.lolaf.staffix.api.Startable.StartStopException;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.AlertLevel;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore.StoreException;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.settings.constraints.SettingsChecker;
import org.slf4j.event.Level;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.batching;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.ORDER;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.message;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Resources that go down, writes that fail, and what a stop leaves for the next start.
 */
class TestAsyncMessagesPipelineFailures {

    private static final UTCTime NOW = Clock.VoidClock.getInstance().now();

    private TestLogger storeLog;
    private TestLogger writerLog;
    private TestLogger loggerLog;
    private PipelineFixture fixture;

    @BeforeEach
    void setup() {
        storeLog = TestLoggerFactory.getTestLogger(QueueToStoreWriter.class);
        writerLog = TestLoggerFactory.getTestLogger(QueueToResourceWriter.class);
        loggerLog = TestLoggerFactory.getTestLogger(QueueToLoggerWriter.class);
        storeLog.clearAll();
        writerLog.clearAll();
        loggerLog.clearAll();
        fixture = new PipelineFixture();
    }

    @AfterEach
    void shutdown() {
        fixture.close();
    }

    private void start(int batch) {
        fixture.start(batch > 0 ? batching(fixture.settings(), batch).build() : fixture.settings().build());
    }

    private void send(long firstSeqNum, long lastSeqNum) {
        for (long seqNum = firstSeqNum; seqNum <= lastSeqNum; seqNum++) {
            fixture.pipeline.getOutgoing().afterWrite(ORDER, seqNum, message("m" + seqNum));
        }
    }

    private void awaitAllStored() {
        await().untilAsserted(() -> assertThat(fixture.pendingStoreWrites()).isZero());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aStoreThatIsDownHoldsNothingBackButItself(int batch) {
        start(batch);
        fixture.store.resource.available = false;

        send(1, 3);

        fixture.assertLogged("OUT m1", "OUT m2", "OUT m3");
        await().untilAsserted(() -> assertThat(fixture.alert("async-store-resource")).hasValueSatisfying(alert -> {
            assertThat(alert.getLevel()).isEqualTo(AlertLevel.MAJOR);
            assertThat(alert.getMessage()).contains("recording store");
        }));
        assertThat(fixture.alert("async-logger-resource")).isEmpty();
        assertThat(fixture.pendingStoreWrites()).isEqualTo(3);

        fixture.store.resource.available = true;
        awaitAllStored();
        assertThat(fixture.store.messages).containsExactly(Map.entry(1L, "m1"), Map.entry(2L, "m2"), Map.entry(3L, "m3"));
        await().untilAsserted(() -> assertThat(fixture.alert("async-store-resource")).isEmpty());
        assertThat(fixture.lostStoreWrites()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aLoggerThatIsDownHoldsNothingBackButItself(int batch) {
        start(batch);
        fixture.logger.resource.available = false;

        send(1, 2);
        fixture.pipeline.getSession().logEvent(NOW, "event");

        awaitAllStored();
        assertThat(fixture.store.messages).containsOnlyKeys(1L, 2L);
        await().untilAsserted(() -> assertThat(fixture.alert("async-logger-resource")).isPresent());
        assertThat(fixture.alert("async-store-resource")).isEmpty();
        List<Long> found = new CopyOnWriteArrayList<>();
        fixture.pipeline.getSession().find(1, 2, (seqNum, message) -> found.add(seqNum));
        assertThat(found).containsExactly(1L, 2L);

        fixture.logger.resource.available = true;
        fixture.assertLogged("OUT m1", "OUT m2", "EVENT event");
    }

    @Test
    void aSessionWhoseStoreIsDownDoesNotHoldBackTheOthersOfItsThread() {
        start(0);
        PipelineFixture other = fixture.otherSession();
        other.pipeline.getSession().start();
        try (other) {
            fixture.store.resource.available = false;
            send(1, 1);
            await().untilAsserted(() -> assertThat(fixture.alert("async-store-resource")).isPresent());

            other.pipeline.getOutgoing().afterWrite(ORDER, 1, message("other"));

            await().untilAsserted(() -> assertThat(other.store.messages).containsEntry(1L, "other"));
        }
    }

    @Test
    void aSlowWriteDoesNotHoldBackTheSessionsOfAnotherThread() throws InterruptedException {
        fixture.start(fixture.settings().storeReader(StoreReaderSettings.builder().readerThreadsCount(2).build()).build());
        PipelineFixture other = fixture.otherSession();
        other.pipeline.getSession().start();
        fixture.store.resource.holdNextWrite(false);
        try (other) {
            send(1, 1);
            fixture.store.resource.awaitHeldWrite();

            other.pipeline.getOutgoing().afterWrite(ORDER, 1, message("other"));

            other.assertStored("1:other");
            assertThat(fixture.pendingStoreWrites()).isEqualTo(1);
        } finally {
            fixture.store.resource.releaseHeldWrite();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aWriteThatFailsOnceWithTheResourceUpIsWrittenAgainWhole(int batch) throws InterruptedException {
        start(batch);
        fixture.store.resource.holdNextWrite(true);
        fixture.logger.resource.holdNextWrite(true);

        send(1, 1);
        fixture.store.resource.awaitHeldWrite();
        fixture.logger.resource.awaitHeldWrite();
        fixture.store.resource.releaseHeldWrite();
        fixture.logger.resource.releaseHeldWrite();

        awaitAllStored();
        assertThat(fixture.store.messages).containsExactly(Map.entry(1L, "m1"));
        fixture.assertLogged("OUT m1");
        assertThat(fixture.lostStoreWrites()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aReplayFailingAgainIsTriedOnceMoreWhenTheResourceIsBack(int batch) {
        start(batch);
        fixture.store.resource.failuresTakingItDown = 2;
        fixture.logger.resource.failuresTakingItDown = 2;

        send(1, 1);
        for (RecordingResource resource : List.of(fixture.store.resource, fixture.logger.resource)) {
            await().until(() -> resource.failuresTakingItDown == 1);
            resource.available = true;
            await().until(() -> resource.failuresTakingItDown == 0 && !resource.available);
            resource.available = true;
        }

        awaitAllStored();
        assertThat(fixture.store.messages).containsExactly(Map.entry(1L, "m1"));
        fixture.assertLogged("OUT m1");
        assertThat(fixture.lostStoreWrites()).isZero();
    }

    /**
     * Message 2 is refused whatever happens, so the batch is written one by one, and the store goes down at message 4.
     */
    @Test
    void anOutageWhileABatchIsWrittenOneByOneCostsOnlyWhatWasRefused() {
        AtomicBoolean wentDown = new AtomicBoolean();
        fixture.store.resource.refused = write -> {
            if (write.startsWith("4:") && fixture.store.messages.containsKey(3L) && wentDown.compareAndSet(false, true)) {
                fixture.store.resource.available = false;
                return true;
            }
            return write.startsWith("2:");
        };
        start(10);

        send(1, 8);

        await().untilTrue(wentDown);
        await().untilAsserted(() -> assertThat(fixture.alert("async-store-resource")).isPresent());
        assertThat(fixture.lostStoreWrites()).isZero();
        fixture.store.resource.available = true;
        awaitAllStored();
        assertThat(fixture.store.messages).containsOnlyKeys(1L, 3L, 4L, 5L, 6L, 7L, 8L);
        assertThat(fixture.lostStoreWrites()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aResourceCheckThatFailsIsTakenAsDown(int batch) {
        fixture.store.resource.checkFailsWhenDown = true;
        start(batch);
        fixture.store.resource.available = false;

        send(1, 1);

        await().untilAsserted(() -> assertThat(writerLog.getAllLoggingEvents())
                .anySatisfy(e -> assertThat(e.getFormattedMessage()).contains("taken as down")));
        fixture.store.resource.available = true;
        awaitAllStored();
        assertThat(fixture.store.messages).containsOnlyKeys(1L);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aStoreFailingWithAnErrorIsWrittenAgainAndDoesNotStopTheOthersOfItsThread(int batch) {
        AtomicBoolean failed = new AtomicBoolean();
        fixture.store.resource.refused = write -> {
            if (failed.compareAndSet(false, true)) {
                throw new NoClassDefFoundError("driver");
            }
            return false;
        };
        start(batch);
        PipelineFixture other = fixture.otherSession();
        other.pipeline.getSession().start();
        try (other) {
            send(1, 1);
            await().untilTrue(failed);
            other.pipeline.getOutgoing().afterWrite(ORDER, 1, message("other"));

            await().untilAsserted(() -> assertThat(other.store.messages).containsEntry(1L, "other"));
            awaitAllStored();
            assertThat(fixture.store.messages).containsOnlyKeys(1L);
            assertThat(fixture.lostStoreWrites()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aMessageTheStoreRefusesCostsThatMessageAlone(int batch) {
        fixture.store.resource.refused = write -> write.startsWith("3:");
        start(batch);

        send(1, 5);

        awaitAllStored();
        assertThat(fixture.store.messages).containsExactly(Map.entry(1L, "m1"), Map.entry(2L, "m2"), Map.entry(4L, "m4"), Map.entry(5L, "m5"));
        assertThat(fixture.lostStoreWrites()).isEqualTo(1);
        assertThat(writerLog.getAllLoggingEvents()).filteredOn(e -> e.getLevel() == Level.ERROR)
                .singleElement().satisfies(e -> assertThat(e.getThrowable()).isPresent());

        fixture.pipeline.getSession().resetSequenceNumbers();
        awaitAllStored();
        assertThat(fixture.lostStoreWrites()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aMessageTheLoggerRefusesCostsThatMessageAlone(int batch) {
        fixture.logger.resource.refused = write -> write.equals("OUT m2");
        start(batch);

        send(1, 3);

        fixture.assertLogged("OUT m1", "OUT m3");
        awaitAllStored();
        assertThat(fixture.lostStoreWrites()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aMessageTheStoreAlreadyHoldsIsNotLost(int batch) {
        fixture.store.resource.refused = write -> write.startsWith("2:");
        fixture.store.messages.put(2L, "m2");
        start(batch);

        send(1, 3);

        awaitAllStored();
        assertThat(fixture.store.messages).containsOnlyKeys(1L, 2L, 3L);
        assertThat(fixture.lostStoreWrites()).isZero();
        assertThat(writerLog.getAllLoggingEvents()).noneMatch(e -> e.getLevel() == Level.ERROR);
        assertThat(writerLog.getAllLoggingEvents()).anySatisfy(e -> assertThat(e.getFormattedMessage()).contains("had already reached its store"))
                .allMatch(e -> e.getThrowable().isEmpty());
        assertThat(storeLog.getAllLoggingEvents()).allMatch(e -> e.getThrowable().isEmpty());
    }

    @Test
    void aBatchWritesNothingFromBeforeAReset() throws InterruptedException {
        start(10);
        fixture.store.resource.holdNextWrite(false);
        send(1, 1);
        fixture.store.resource.awaitHeldWrite();
        send(2, 3);
        fixture.pipeline.getSession().resetSequenceNumbers();
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("after"));
        fixture.store.resource.releaseHeldWrite();

        awaitAllStored();

        assertThat(fixture.store.messages).containsExactly(Map.entry(1L, "after"));
        assertThat(fixture.store.getOutgoingSeqNum()).isEqualTo(2);
        assertThat(fixture.store.getIncomingSeqNum()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void whatIsFailedWithTheResourceDownOutlivesAStop(int batch) {
        start(batch);
        fixture.store.resource.available = false;
        fixture.logger.resource.available = false;
        send(1, 3);
        await().untilAsserted(() -> assertThat(fixture.alert("async-store-resource")).isPresent());
        await().untilAsserted(() -> assertThat(fixture.alert("async-logger-resource")).isPresent());

        fixture.stop(Deadline.immediate());
        fixture.store.resource.available = true;
        fixture.logger.resource.available = true;
        fixture.pipeline.getSession().start();

        awaitAllStored();
        assertThat(fixture.store.messages).containsOnlyKeys(1L, 2L, 3L);
        assertThat(fixture.pipeline.getSession().getOutgoingSeqNum()).isEqualTo(4);
        fixture.assertLogged("OUT m1", "OUT m2", "OUT m3");
    }

    @Test
    void aStartDoesNotWaitForAResourceCheckToFindAWriteAlreadyStored() {
        fixture.start(fixture.settings().storeReader(StoreReaderSettings.builder()
                .flushPendingMessagesOnStartupDelay(Duration.ofSeconds(5)).build()).build());
        fixture.store.resource.available = false;
        send(1, 1);
        fixture.stop(Deadline.immediate());
        fixture.store.resource.available = true;
        fixture.store.messages.put(1L, "m1");
        fixture.store.resource.refused = write -> write.startsWith("1:");
        when(fixture.context.getStoreSettings().getResourceCheckInterval()).thenReturn(Duration.ofMinutes(1));
        fixture.pipeline = fixture.pipelines.newPipeline(fixture.context);

        fixture.pipeline.getSession().start();

        assertThat(fixture.pendingStoreWrites()).isZero();
        assertThat(fixture.lostStoreWrites()).isZero();
        assertThat(fixture.alert("async-store-resource")).isEmpty();
    }

    @Test
    void aWriteOutlastingAStopIsWrittenAtTheNextStart() throws InterruptedException {
        start(0);
        fixture.store.resource.holdNextWrite(true);
        send(1, 1);
        fixture.store.resource.awaitHeldWrite();

        fixture.stop(Deadline.immediate());
        fixture.store.resource.releaseHeldWrite();
        fixture.pipeline.getSession().start();

        awaitAllStored();
        assertThat(fixture.store.messages).containsExactly(Map.entry(1L, "m1"));
        assertThat(fixture.lostStoreWrites()).isZero();
    }

    @Test
    void aStopLeavesQueuedWhatItsDeadlineHasNoTimeFor() throws InterruptedException {
        start(0);
        fixture.store.resource.holdNextWrite(false);
        send(1, 3);
        fixture.store.resource.awaitHeldWrite();

        fixture.stop(Deadline.of(Duration.ofMillis(100)));
        fixture.store.resource.releaseHeldWrite();
        assertThat(writerLog.getAllLoggingEvents()).anySatisfy(e -> assertThat(e.getFormattedMessage()).contains("did not reach its store in time"));
        fixture.pipeline.getSession().start();

        awaitAllStored();
        assertThat(fixture.store.messages).containsOnlyKeys(1L, 2L, 3L);
        assertThat(fixture.lostStoreWrites()).isZero();
    }

    @Test
    void aWriteFailingAfterTheStopStartsNoWatch() throws InterruptedException {
        start(0);
        fixture.store.resource.holdNextWrite(true);
        fixture.logger.resource.holdNextWrite(true);
        send(1, 1);
        fixture.store.resource.awaitHeldWrite();
        fixture.logger.resource.awaitHeldWrite();

        fixture.stop(Deadline.immediate());
        fixture.store.resource.releaseHeldWrite();
        fixture.logger.resource.releaseHeldWrite();

        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(fixture.alert("async-store-resource")).isEmpty();
            assertThat(fixture.alert("async-logger-resource")).isEmpty();
        });
    }

    @Test
    void aSessionStartsWhileAnotherOfItsThreadStopsOnAWriteInProgress() throws InterruptedException {
        start(0);
        PipelineFixture other = fixture.otherSession();
        fixture.store.resource.holdNextWrite(false);
        send(1, 1);
        fixture.store.resource.awaitHeldWrite();
        CompletableFuture<Void> stopping = CompletableFuture.runAsync(() -> fixture.stop(Deadline.immediate()));
        try (other) {
            await().during(Duration.ofMillis(50)).until(() -> !stopping.isDone());

            other.pipeline.getSession().start();

            assertThat(stopping).isNotDone();
        } finally {
            fixture.store.resource.releaseHeldWrite();
            stopping.join();
        }
    }

    static Stream<Duration> shortDelayOrNone() {
        return Stream.of(Duration.ofMillis(100), null);
    }

    @ParameterizedTest
    @MethodSource("shortDelayOrNone")
    void theStoreStartsOnlyOnceThePreviousRunsWritesReachedIt(Duration startupDelay) {
        start(0);
        fixture.store.resource.available = false;
        send(1, 1);
        await().untilAsserted(() -> assertThat(fixture.alert("async-store-resource")).isPresent());
        fixture.stop(Deadline.immediate());
        fixture.store.resource.available = true;
        fixture.store.resource.holdNextWrite(false);
        fixture.lifecycle.clear();
        fixture.create(fixture.settings().storeReader(StoreReaderSettings.builder()
                .flushPendingMessagesOnStartupDelay(startupDelay).build()).build());
        SessionPipeline session = fixture.pipeline.getSession();

        assertThatThrownBy(session::start).isInstanceOf(StartStopException.class)
                .hasMessageContaining("still has 1 writes pending from a previous run");

        assertThat(session.isStarted()).isFalse();
        assertThat(fixture.lifecycle).containsExactly("logger started", "store started", "store stopped", "logger stopped");
        fixture.store.resource.releaseHeldWrite();
    }

    @Test
    void aLoggerThatIsDownAtTheStartLogsOnceItIsBack() {
        fixture.logger.resource.available = false;
        start(0);

        send(1, 1);

        awaitAllStored();
        await().untilAsserted(() -> assertThat(fixture.alert("async-logger-resource")).isPresent());
        assertThat(fixture.logger.resource.writes).isEmpty();
        fixture.logger.resource.available = true;
        fixture.assertLogged("OUT m1");
    }

    @Test
    void pendingLogsOfThePreviousRunDoNotPreventAStart() {
        start(0);
        fixture.logger.resource.available = false;
        send(1, 2);
        awaitAllStored();
        await().untilAsserted(() -> assertThat(fixture.alert("async-logger-resource")).isPresent());
        fixture.stop(Deadline.immediate());

        fixture.pipeline.getSession().start();
        send(3, 3);
        fixture.logger.resource.available = true;

        fixture.assertLogged("OUT m1", "OUT m2", "OUT m3");
    }

    @Test
    void aStoreThatIsDownRefusesTheStart() {
        fixture.store.resource.available = false;
        fixture.create(fixture.settings().build());
        SessionPipeline session = fixture.pipeline.getSession();

        assertThatThrownBy(session::start).isInstanceOf(StartStopException.class)
                .hasMessageContaining("'recording store' is not available for FIX session");

        fixture.store.resource.available = true;
        session.start();
        send(1, 1);
        awaitAllStored();
        assertThat(fixture.store.messages).containsOnlyKeys(1L);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void aStopWritesWhatIsQueuedWithinItsDeadline(int batch) {
        start(batch);
        send(1, 10_000);

        fixture.stop(Deadline.of(Duration.ofSeconds(30)));

        assertThat(fixture.store.messages).hasSize(10_000);
        assertThat(fixture.logger.resource.writes).hasSize(10_000);
        assertThat(fixture.lifecycle).containsExactly("logger started", "store started", "store stopped", "logger stopped");
    }

    @Test
    void theSeqNumsComeFromTheStoreAtEachStart() {
        fixture.store.storeNextIncomingSeqNum(1234);
        fixture.store.storeNextOutgoingSeqNum(4321);

        start(0);

        SessionPipeline session = fixture.pipeline.getSession();
        assertThat(session.getIncomingSeqNum()).isEqualTo(1234);
        assertThat(session.takeNextOutgoingSeqNum()).isEqualTo(4321);
        assertThat(session.getOutgoingSeqNum()).isEqualTo(4322);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void readingBackWaitsForAWriteInProgress(int batch) throws InterruptedException {
        start(batch);
        fixture.store.resource.holdNextWrite(false);
        send(1, 1);
        fixture.store.resource.awaitHeldWrite();
        List<Long> found = new CopyOnWriteArrayList<>();
        Thread reader = new Thread(() -> fixture.pipeline.getSession().find(1, 1, (seqNum, message) -> found.add(seqNum)));

        reader.start();
        await().during(Duration.ofMillis(200)).until(reader::isAlive);
        fixture.store.resource.releaseHeldWrite();
        reader.join(5_000);

        assertThat(found).containsExactly(1L);
    }

    @Test
    void readingBackFailsRatherThanMissAMessage() throws InterruptedException {
        fixture.start(fixture.settings().storeReader(StoreReaderSettings.builder()
                .findWaitTimeout(Duration.ofMillis(100)).build()).build());
        SessionPipeline session = fixture.pipeline.getSession();
        fixture.store.resource.holdNextWrite(false);
        send(1, 1);
        fixture.store.resource.awaitHeldWrite();
        assertThatThrownBy(() -> session.find(1, 1, (seqNum, message) -> true)).isInstanceOf(StoreException.class)
                .hasMessageContaining("still has 1 writes pending");
        fixture.store.resource.releaseHeldWrite();
        awaitAllStored();

        fixture.store.resource.available = false;
        send(2, 2);
        await().untilAsserted(() -> assertThat(fixture.alert("async-store-resource")).isPresent());
        assertThatThrownBy(() -> session.find(1, 2, (seqNum, message) -> true)).isInstanceOf(StoreException.class)
                .hasMessageContaining("is down");
    }

    /**
     * An {@link InternalError} is what a write to a mapped file fails with once its tmpfs is full.
     */
    static Stream<Throwable> queueFailures() {
        return Stream.of(new IllegalStateException("cannot be queued"), new InternalError("cannot be queued"));
    }

    @ParameterizedTest
    @MethodSource("queueFailures")
    void anEntryTheQueueRefusesIsReportedAndNeverReachesTheSession(Throwable failure) {
        start(0);
        MessageType broken = mock(MessageType.class);
        when(broken.isStorable()).thenReturn(true);
        when(broken.serialized()).thenThrow(failure);

        fixture.pipeline.getOutgoing().afterWrite(broken, 1, message("broken"));

        assertThat(fixture.alert("async-queue")).hasValueSatisfying(alert -> assertThat(alert.getMessage()).contains("cannot be queued"));
        assertThat(fixture.lostStoreWrites()).isEqualTo(1);
        assertThat(fixture.pendingStoreWrites()).isZero();

        send(2, 2);
        fixture.assertLogged("OUT m2");
        awaitAllStored();
        assertThat(fixture.store.messages).containsOnlyKeys(2L);
        assertThat(fixture.alert("async-queue")).isEmpty();
    }

    @Test
    void aTargetFallingBehindRaisesItsOwnQueueAlertAtItsThresholds() {
        QueueSizeThresholdsSettings thresholds = QueueSizeThresholdsSettings.builder()
                .thresholds(Map.of(AlertLevel.WARNING, 10, AlertLevel.CRITICAL, 30))
                .evaluationInterval(Duration.ofSeconds(5))
                .build();
        fixture.start(fixture.settings()
                .storeReader(StoreReaderSettings.builder().queueSizeThresholds(thresholds).build())
                .loggerReader(LoggerReaderSettings.builder().queueSizeThresholds(thresholds).build())
                .build());
        fixture.logger.resource.available = false;

        for (int i = 0; i < 20; i++) {
            fixture.pipeline.getIncoming().log(ORDER, NOW, message("logged only"));
        }

        await().untilAsserted(() -> assertThat(fixture.alert("async-logger-queue")).map(Alert::getMessage)
                .contains("20 entries queued, WARNING from 10"));
        assertThat(fixture.alert("async-store-queue")).isEmpty();
        assertThat(fixture.probes.get("async-logger-queue").getEvaluationInterval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(fixture.probes).containsOnlyKeys("async-queue", "async-store-queue", "async-store-resource",
                "async-logger-queue", "async-logger-resource");
    }

    @Test
    void theSessionsMetersReachTheStoreAndTheLoggerWithTheMissedPagesCounter() {
        start(0);
        FixSessionsMonitoringContext meters = mock(FixSessionsMonitoringContext.class);

        fixture.pipeline.getSession().onSessionMeters(meters);

        assertThat(fixture.store.meters).isSameAs(meters);
        assertThat(fixture.logger.meters).isSameAs(meters);
        verify(meters).getCounter(eq("async.queue.pretouch.missed.pages"), anyString(), eq(Map.of()), any());
    }

    @Test
    void whatCannotWorkIsRefusedWithWhatIsWrong() {
        AsyncMessagesPipelineSettings noQueue = AsyncMessagesPipelineSettings.builder().build();
        AsyncMessagesPipelineSettings noDirectory = AsyncMessagesPipelineSettings.builder().queue(AsyncQueueSettings.builder().build()).build();
        assertThat(SettingsChecker.violations(noQueue)).containsExactly("queue must be set");
        assertThat(SettingsChecker.violations(noDirectory)).containsExactly("queue.directory must be set");
        assertThat(SettingsChecker.violations(StoreReaderSettings.builder()
                .queueSizeThresholds(QueueSizeThresholdsSettings.builder().thresholds(Map.of()).build()).build()))
                .containsExactly("queueSizeThresholds.thresholds must hold at least one element, got {}");

        fixture.create(batching(fixture.settings(), 10).build());
        fixture.context.setStore(mock(FixSessionMessagesStore.class));
        assertThatThrownBy(() -> fixture.pipelines.newPipeline(fixture.context)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not a").hasMessageContaining("BatchingFixSessionMessagesStore");
    }

    @Test
    void aBatchingStoreAndLoggerWrittenOneByOneAreToldAbout() {
        start(0);

        assertThat(eventsBatchingHints(storeLog)).singleElement().satisfies(m -> assertThat(m).contains("store reader"));
        assertThat(eventsBatchingHints(loggerLog)).singleElement().satisfies(m -> assertThat(m).contains("logger reader"));
    }

    @Test
    void aBatchingStoreAndLoggerWrittenInBatchesAreNotToldAbout() {
        start(10);

        assertThat(eventsBatchingHints(storeLog)).isEmpty();
        assertThat(eventsBatchingHints(loggerLog)).isEmpty();
    }

    private static List<String> eventsBatchingHints(TestLogger log) {
        return log.getAllLoggingEvents().stream()
                .filter(e -> e.getLevel() == Level.INFO)
                .map(LoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("set eventsBatching"))
                .collect(Collectors.toList());
    }
}
