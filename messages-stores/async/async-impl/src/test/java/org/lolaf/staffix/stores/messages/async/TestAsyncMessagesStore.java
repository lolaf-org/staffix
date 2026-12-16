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
package org.lolaf.staffix.stores.messages.async;

import com.github.valfirst.slf4jtest.TestLogger;
import com.github.valfirst.slf4jtest.TestLoggerFactory;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.AlertLevel;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.stores.core.async.AsyncStoreSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.slf4j.event.Level;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TestAsyncMessagesStore {

    private static final String TEST_MESSAGE_STORE_DESCRIPTION = "test message store description";

    private final Probes probes = mock(Probes.class);
    private final TestLogger storeLog = TestLoggerFactory.getTestLogger(AsyncMessageStore.class);

    AsyncMessagesStore asyncMessagesStore;
    AsyncMessageStore asyncMessageStore;
    FixMessagesStore.FixSessionMessagesStore messageStore;
    FixSessionId fixSessionId;
    AsyncMessagesStoreSettings asyncMessagesStoreSettings;
    ByteBuffer testMessage;
    BiPredicate<MessageType, ByteBuffer> messageFilter;

    private static FixMessagesStore.BatchingFixSessionMessagesStore getBatchingFixSessionMessagesStoreMock() {
        FixMessagesStore.BatchingFixSessionMessagesStore batchingFixSessionMessagesStore = batchingMock();
        when(batchingFixSessionMessagesStore.isUnderlyingStorageResourceAvailable()).thenReturn(true);
        return batchingFixSessionMessagesStore;
    }

    /**
     * Runs the default combined write, which a mock would otherwise skip, so the tests see the calls it makes.
     */
    private static FixMessagesStore.BatchingFixSessionMessagesStore batchingMock() {
        FixMessagesStore.BatchingFixSessionMessagesStore store = mock(FixMessagesStore.BatchingFixSessionMessagesStore.class);
        callRealCombinedWrite(store);
        return store;
    }

    private static void resetBatchingMock(FixMessagesStore.BatchingFixSessionMessagesStore store) {
        reset(store);
        callRealCombinedWrite(store);
    }

    private static void callRealCombinedWrite(FixMessagesStore.BatchingFixSessionMessagesStore store) {
        doCallRealMethod().when(store).storeSentFixMessagesAndSeqNums(any(), anyInt(), anyLong(), anyLong());
    }

    @BeforeEach
    void setup() {
        storeLog.clearAll();
        testMessage = ByteBuffer.wrap("test".getBytes());
        fixSessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "sender", "target");
        messageStore = mock(FixMessagesStore.FixSessionMessagesStore.class);
        when(messageStore.isUnderlyingStorageResourceAvailable()).thenReturn(true);
        when(messageStore.getUnderlyingStorageResourceDescription()).thenReturn(TEST_MESSAGE_STORE_DESCRIPTION);
        when(messageStore.filter(any(), any())).thenAnswer(invocation -> messageFilter.test(invocation.getArgument(0), invocation.getArgument(1)));
        messageFilter = mock(BiPredicate.class);
        when(messageFilter.test(any(), any())).thenReturn(false);
        asyncMessagesStoreSettings = AsyncMessagesStoreSettings.builder()
                .asyncStoreSettings(AsyncStoreSettings.builder()
                        .asyncQueueDirectory("./target/" + System.currentTimeMillis())
                        .build())
                .wrappedFixMessagesStoreSettings(TestingFixMessagesStoreSettings.builder()
                        .testingFixSessionMessagesStore(messageStore)
                        .messageFilter(messageFilter)
                        .build())
                .build();
        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings);
        asyncMessagesStore.start();

        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);
    }

    @Test
    void startsAndStopsTheStoreItWraps() {
        List<String> lifecycle = new CopyOnWriteArrayList<>();
        AsyncMessagesStore wrapping = new AsyncMessagesStore(asyncMessagesStoreSettings.toBuilder()
                .asyncStoreSettings(AsyncStoreSettings.builder().asyncQueueDirectory("./target/" + System.nanoTime()).build())
                .wrappedFixMessagesStoreSettings(TestingFixMessagesStoreSettings.builder()
                        .testingFixSessionMessagesStore(messageStore)
                        .onStart(() -> lifecycle.add("start"))
                        .onStop(() -> lifecycle.add("stop"))
                        .build())
                .build());

        wrapping.start();
        assertThat(lifecycle).containsExactly("start");
        wrapping.stop(Deadline.immediate());
        assertThat(lifecycle).containsExactly("start", "stop");
    }

    @Test
    void addsItsProbesToTheSession() {
        verify(probes).add(argThat(probe -> probe.getName().equals("async-store-queue")));
        verify(probes).add(argThat(probe -> probe.getName().equals("async-store-resource")));
    }

    @Test
    void registersItsMissedPagesCounterAndPassesTheMetersOn() {
        FixSessionsMonitoringContext meters = mock(FixSessionsMonitoringContext.class);
        ArgumentCaptor<LongSupplier> missedPages = ArgumentCaptor.forClass(LongSupplier.class);

        asyncMessageStore.onSessionMeters(meters);

        verify(meters).getCounter(eq("async.store.pretouch.missed.pages"), anyString(), eq(Map.of()), missedPages.capture());
        assertThat(missedPages.getValue().getAsLong()).isZero();
        verify(messageStore).onSessionMeters(meters);
    }

    @Test
    void testSequencesAreRetrievedWhenStoreIsStarted() {
        when(messageStore.getIncomingSeqNum()).thenReturn(1234L);
        when(messageStore.getOutgoingSeqNum()).thenReturn(4321L);

        assertThat(asyncMessageStore.getIncomingSeqNum()).isEqualTo(1L);
        assertThat(asyncMessageStore.getOutgoingSeqNum()).isEqualTo(1L);

        asyncMessageStore.start();

        assertThat(asyncMessageStore.getIncomingSeqNum()).isEqualTo(1234L);
        assertThat(asyncMessageStore.getOutgoingSeqNum()).isEqualTo(4321L);
    }

    @Test
    void testStartWithUnavailableUnderlyingResource() {
        when(messageStore.isUnderlyingStorageResourceAvailable()).thenReturn(false);

        assertThatThrownBy(() -> asyncMessageStore.start())
                .isInstanceOf(Startable.StartStopException.class)
                .hasMessageStartingWith("Underlying messages storage resource 'test message store description' is not available for FIX session");
    }

    @Test
    void testMessageStorageWithFailureDueToUnderlyingResourceDown() {
        asyncMessageStore.start();

        verify(messageStore).isUnderlyingStorageResourceAvailable();
        assertThat(resourceDownAlert()).isEmpty();

        asyncMessageStore.storeMessageSent(1L, testMessage);

        await().untilAsserted(() -> verify(messageStore).storeMessageSent(1L, testMessage));

        when(messageStore.isUnderlyingStorageResourceAvailable()).thenReturn(false);
        doThrow(new IllegalStateException("test exception")).when(messageStore).storeMessageSent(anyLong(), any());

        ByteBuffer testMessage2 = ByteBuffer.wrap("test2".getBytes());

        asyncMessageStore.storeMessageSent(2L, testMessage2);

        await().untilAsserted(() -> verify(messageStore).storeMessageSent(2L, testMessage2));

        // the watchdog is started from the catch around the failing storeMessageSent call, so seeing that call does
        // not mean it is up yet
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isFalse());
        assertThat(resourceDownAlert()).hasValueSatisfying(alert -> {
            assertThat(alert.getLevel()).isEqualTo(AlertLevel.MAJOR);
            assertThat(alert.getMessage()).contains(TEST_MESSAGE_STORE_DESCRIPTION);
        });

        reset(messageStore);
        when(messageStore.isUnderlyingStorageResourceAvailable()).thenReturn(true);
        await().untilAsserted(() -> verify(messageStore).storeMessageSent(2L, testMessage2));
        // and symmetrically it stops itself only after replaying, in UnderlyingResourceWatchContext
        // .checkUnderlyingResourceState, so the replay just observed does not mean it is down yet
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isTrue());
        assertThat(resourceDownAlert()).isEmpty();
    }

    @Test
    void testResourceDownDoesNotStallOtherSessionsOfTheReaderThread() {
        AsyncMessageStore otherSessionStore = (AsyncMessageStore) asyncMessagesStore.getStore(
                FixSessionId.of("other", FixRegularVersion.VERSION_44, "sender", "target"), probes);
        asyncMessageStore.start();
        otherSessionStore.start();
        try {
            when(messageStore.isUnderlyingStorageResourceAvailable()).thenReturn(false);
            doThrow(new IllegalStateException("test exception")).when(messageStore).storeMessageSent(eq(1L), any());

            asyncMessageStore.storeMessageSent(1L, testMessage);
            await().pollInterval(Duration.ofMillis(10)).untilAsserted(() -> verify(messageStore).storeMessageSent(1L, testMessage));
            otherSessionStore.storeMessageSent(2L, testMessage);

            // starting the watchdog used to hold the shared reader thread for a second
            await().atMost(Duration.ofMillis(500)).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> verify(messageStore).storeMessageSent(2L, testMessage));
        } finally {
            otherSessionStore.stop(Deadline.immediate());
        }
    }

    @Test
    void testFailedReplayIsRetried() {
        FlappingResource resource = new FlappingResource();
        when(messageStore.isUnderlyingStorageResourceAvailable()).thenAnswer(i -> resource.available.get());
        doAnswer(i -> resource.write()).when(messageStore).storeMessageSent(anyLong(), any());
        recreateStore(0);
        asyncMessageStore.start();

        asyncMessageStore.storeMessageSent(1L, testMessage);

        resource.replayFailsOnceThenSucceeds(asyncMessageStore);
        await().untilAsserted(() -> verify(messageStore, times(3)).storeMessageSent(1L, testMessage));
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isTrue());
        assertThat(asyncMessageStore.getPendingWrites()).isZero();
    }

    @Test
    void testFailedBatchReplayIsRetried() {
        FixMessagesStore.BatchingFixSessionMessagesStore batchingFixSessionMessagesStore = batchingMock();
        FlappingResource resource = new FlappingResource();
        when(batchingFixSessionMessagesStore.isUnderlyingStorageResourceAvailable()).thenAnswer(i -> resource.available.get());
        doAnswer(i -> resource.write()).when(batchingFixSessionMessagesStore).storeSentFixMessages(any(), anyInt());
        messageStore = batchingFixSessionMessagesStore;
        recreateStore(1);
        asyncMessageStore.start();

        asyncMessageStore.storeMessageSent(1L, testMessage);

        resource.replayFailsOnceThenSucceeds(asyncMessageStore);
        assertBatchingMessageProcessed(3, 1, 1, batchingFixSessionMessagesStore, testMessage);
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isTrue());
        assertThat(asyncMessageStore.getPendingWrites()).isZero();
    }

    @Test
    void testWriteFailingWithTheResourceUpIsReplayed() {
        AtomicInteger failingWrites = new AtomicInteger(1);
        doAnswer(i -> {
            if (failingWrites.getAndDecrement() > 0) {
                throw new IllegalStateException("test exception");
            }
            return null;
        }).when(messageStore).storeMessageSent(anyLong(), any());
        recreateStore(0);
        asyncMessageStore.start();

        asyncMessageStore.storeMessageSent(1L, testMessage);

        await().untilAsserted(() -> verify(messageStore, times(2)).storeMessageSent(1L, testMessage));
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isTrue());
        assertThat(asyncMessageStore.getPendingWrites()).isZero();
    }

    @Test
    void testWriteFailingAgainOnReplayWithTheResourceUpIsDropped() {
        doThrow(new IllegalStateException("test exception")).when(messageStore).storeMessageSent(eq(1L), any());
        recreateStore(0);
        asyncMessageStore.start();
        ByteBuffer testMessage2 = ByteBuffer.wrap("test2".getBytes());

        asyncMessageStore.storeMessageSent(1L, testMessage);
        await().untilAsserted(() -> verify(messageStore, times(2)).storeMessageSent(1L, testMessage));
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isTrue());
        asyncMessageStore.storeMessageSent(2L, testMessage2);

        await().untilAsserted(() -> verify(messageStore).storeMessageSent(2L, testMessage2));
        await().untilAsserted(() -> assertThat(asyncMessageStore.getPendingWrites()).isZero());
    }

    @Test
    void aWriteFailedWithTheResourceDownOutlivesAStop() {
        List<Long> stored = new CopyOnWriteArrayList<>();
        AtomicBoolean available = new AtomicBoolean(true);
        when(messageStore.isUnderlyingStorageResourceAvailable()).thenAnswer(i -> available.get());
        doAnswer(i -> {
            if (!available.get()) {
                throw new IllegalStateException("test exception");
            }
            return stored.add(i.getArgument(0));
        }).when(messageStore).storeMessageSent(anyLong(), any());
        recreateStore(0);
        asyncMessageStore.start();

        restartsThroughAnOutage(available);

        assertThat(stored).containsExactly(1L, 2L, 3L);
    }

    @Test
    void aBatchFailedWithTheResourceDownOutlivesAStop() {
        List<Long> stored = new CopyOnWriteArrayList<>();
        AtomicBoolean available = new AtomicBoolean(true);
        FixMessagesStore.BatchingFixSessionMessagesStore batching = batchingMock();
        when(batching.isUnderlyingStorageResourceAvailable()).thenAnswer(i -> available.get());
        doAnswer(i -> {
            if (!available.get()) {
                throw new IllegalStateException("test exception");
            }
            FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[] messages = i.getArgument(0);
            for (int n = 0; n < i.<Integer>getArgument(1); n++) {
                stored.add(messages[n].getSequenceNumber());
            }
            return null;
        }).when(batching).storeSentFixMessages(any(), anyInt());
        messageStore = batching;
        recreateStore(10);
        asyncMessageStore.start();

        restartsThroughAnOutage(available);

        assertThat(stored).containsExactly(1L, 2L, 3L);
    }

    private void restartsThroughAnOutage(AtomicBoolean available) {
        available.set(false);
        for (long seqNum = 1; seqNum <= 3; seqNum++) {
            asyncMessageStore.storeMessageSent(seqNum, testMessage);
        }
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isFalse());
        asyncMessageStore.stop(Deadline.immediate());
        available.set(true);
        asyncMessageStore.start();
        await().untilAsserted(() -> assertThat(asyncMessageStore.getPendingWrites()).isZero());
    }

    @Test
    void aBadMessageInABatchCostsThatMessageAlone() {
        List<Long> stored = new CopyOnWriteArrayList<>();
        FixMessagesStore.BatchingFixSessionMessagesStore batching = getBatchingFixSessionMessagesStoreMock();
        doAnswer(i -> {
            FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[] messages = i.getArgument(0);
            for (int n = 0; n < i.<Integer>getArgument(1); n++) {
                if (messages[n].getSequenceNumber() == 3) {
                    throw new IllegalStateException("test exception");
                }
            }
            for (int n = 0; n < i.<Integer>getArgument(1); n++) {
                stored.add(messages[n].getSequenceNumber());
            }
            return null;
        }).when(batching).storeSentFixMessages(any(), anyInt());
        doAnswer(i -> {
            if (i.<Long>getArgument(0) == 3) {
                throw new IllegalStateException("test exception");
            }
            return stored.add(i.getArgument(0));
        }).when(batching).storeMessageSent(anyLong(), any());
        messageStore = batching;
        recreateStore(10);
        asyncMessageStore.start();

        for (long seqNum = 1; seqNum <= 5; seqNum++) {
            asyncMessageStore.storeMessageSent(seqNum, testMessage);
        }

        await().untilAsserted(() -> assertThat(asyncMessageStore.getPendingWrites()).isZero());
        assertThat(stored).containsExactlyInAnyOrder(1L, 2L, 4L, 5L);
        assertThat(asyncMessageStore.getLostWrites()).isEqualTo(1);
    }

    @Test
    void aResetForgetsTheWritesLost() {
        doThrow(new IllegalStateException("test exception")).when(messageStore).storeMessageSent(eq(1L), any());
        recreateStore(0);
        asyncMessageStore.start();
        asyncMessageStore.storeMessageSent(1L, testMessage);
        await().untilAsserted(() -> assertThat(asyncMessageStore.getLostWrites()).isEqualTo(1));

        asyncMessageStore.resetSequenceNumbers();

        await().untilAsserted(() -> assertThat(asyncMessageStore.getLostWrites()).isZero());
    }

    private void storeRefusingMessage2ItHolds(List<Long> stored) {
        FixMessagesStore.BatchingFixSessionMessagesStore batching = getBatchingFixSessionMessagesStoreMock();
        doAnswer(i -> {
            FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[] messages = i.getArgument(0);
            for (int n = 0; n < i.<Integer>getArgument(1); n++) {
                if (messages[n].getSequenceNumber() == 2) {
                    throw new IllegalStateException("duplicate key");
                }
            }
            return null;
        }).when(batching).storeSentFixMessages(any(), anyInt());
        doAnswer(i -> {
            if (i.<Long>getArgument(0) == 2) {
                throw new IllegalStateException("duplicate key");
            }
            return stored.add(i.getArgument(0));
        }).when(batching).storeMessageSent(anyLong(), any());
        doAnswer(i -> {
            if (i.<Long>getArgument(0) == 2) {
                ((FixMessagesStore.FixSessionMessagesStore.StoreMessagesConsumer) i.getArgument(2)).onMessage(2, testMessage);
            }
            return null;
        }).when(batching).find(anyLong(), anyLong(), any());
        messageStore = batching;
        recreateStore(10);
        asyncMessageStore.start();
    }

    @Test
    void aMessageTheStoreAlreadyHoldsIsNotLost() {
        List<Long> stored = new CopyOnWriteArrayList<>();
        storeRefusingMessage2ItHolds(stored);

        for (long seqNum = 1; seqNum <= 3; seqNum++) {
            asyncMessageStore.storeMessageSent(seqNum, testMessage);
        }

        await().untilAsserted(() -> assertThat(asyncMessageStore.getPendingWrites()).isZero());
        assertThat(stored).containsExactlyInAnyOrder(1L, 3L);
        assertThat(asyncMessageStore.getLostWrites()).isZero();
    }

    @Test
    void aMessageTheStoreAlreadyHoldsIsNoErrorAndCarriesNoStackTrace() {
        storeRefusingMessage2ItHolds(new CopyOnWriteArrayList<>());

        for (long seqNum = 1; seqNum <= 3; seqNum++) {
            asyncMessageStore.storeMessageSent(seqNum, testMessage);
        }
        await().untilAsserted(() -> assertThat(asyncMessageStore.getPendingWrites()).isZero());

        assertThat(storeLog.getAllLoggingEvents())
                .anySatisfy(e -> assertThat(e.getFormattedMessage()).contains("already stored"))
                .noneMatch(e -> e.getLevel() == Level.ERROR)
                .allMatch(e -> e.getThrowable().isEmpty());
    }

    @Test
    void aLostWriteIsAnErrorWithItsStackTrace() {
        FixMessagesStore.BatchingFixSessionMessagesStore batching = getBatchingFixSessionMessagesStoreMock();
        doThrow(new IllegalStateException("test exception")).when(batching).storeSentFixMessages(any(), anyInt());
        doThrow(new IllegalStateException("test exception")).when(batching).storeMessageSent(anyLong(), any());
        messageStore = batching;
        recreateStore(10);
        asyncMessageStore.start();

        asyncMessageStore.storeMessageSent(1, testMessage);
        await().untilAsserted(() -> assertThat(asyncMessageStore.getLostWrites()).isEqualTo(1));

        assertThat(storeLog.getAllLoggingEvents()).filteredOn(e -> e.getLevel() == Level.ERROR)
                .extracting(e -> e.getThrowable().map(Throwable::getMessage).orElse(null))
                .contains("test exception");
    }

    @Test
    void aWriteInProgressWhenTheStoreStopsIsWrittenAtItsNextStart() throws InterruptedException {
        List<Long> stored = new CopyOnWriteArrayList<>();
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch writeReleased = new CountDownLatch(1);
        AtomicBoolean firstWrite = new AtomicBoolean(true);
        doAnswer(i -> {
            if (firstWrite.getAndSet(false)) {
                writeStarted.countDown();
                writeReleased.await();
                throw new IllegalStateException("test exception");
            }
            return stored.add(i.getArgument(0));
        }).when(messageStore).storeMessageSent(anyLong(), any());
        recreateStore(0);
        asyncMessageStore.start();

        asyncMessageStore.storeMessageSent(1L, testMessage);
        writeStarted.await();
        asyncMessageStore.stop(Deadline.immediate());
        writeReleased.countDown();
        asyncMessageStore.start();

        await().untilAsserted(() -> assertThat(stored).containsExactly(1L));
        assertThat(asyncMessageStore.getLostWrites()).isZero();
    }

    @Test
    void testWriteFailingAfterStopDoesNotStartAWatchdog() throws InterruptedException {
        asyncMessageStore.start();
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch writeReleased = new CountDownLatch(1);
        doAnswer(i -> {
            writeStarted.countDown();
            writeReleased.await();
            throw new IllegalStateException("test exception");
        }).when(messageStore).storeMessageSent(anyLong(), any());

        asyncMessageStore.storeMessageSent(1L, testMessage);
        writeStarted.await();
        asyncMessageStore.stop(Deadline.immediate());
        writeReleased.countDown();

        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                .until(asyncMessageStore::hasInactiveUnderlyingResourceWatchDog);
    }

    @Test
    void testStoreStartsWhileAnotherWaitsForItsReaderThreadToLeave() throws Exception {
        asyncMessageStore.start();
        CountDownLatch writeStarted = new CountDownLatch(1);
        CountDownLatch writeReleased = new CountDownLatch(1);
        doAnswer(i -> {
            writeStarted.countDown();
            writeReleased.await();
            return null;
        }).when(messageStore).storeMessageSent(anyLong(), any());
        AsyncMessageStore otherSessionStore = (AsyncMessageStore) asyncMessagesStore.getStore(
                FixSessionId.of("other", FixRegularVersion.VERSION_44, "sender", "target"), probes);
        try {
            asyncMessageStore.storeMessageSent(1L, testMessage);
            writeStarted.await();
            CompletableFuture<?> stopping = CompletableFuture.runAsync(() -> asyncMessageStore.stop(Deadline.immediate()));
            await().until(() -> !asyncMessageStore.isStarted());

            long startNanos = System.nanoTime();
            otherSessionStore.start();

            assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isLessThan(Duration.ofMillis(500));
            assertThat(stopping).isNotDone();
        } finally {
            writeReleased.countDown();
            otherSessionStore.stop(Deadline.immediate());
        }
    }

    private void recreateStore(int eventsBatching) {
        asyncMessageStore.stop(Deadline.immediate());
        asyncMessagesStore.stop(Deadline.immediate());
        asyncMessagesStoreSettings = asyncMessagesStoreSettings.toBuilder()
                .underlyingStoreResourceWatchTaskCheckDelay(Duration.ofMillis(50))
                .asyncStoreSettings(asyncMessagesStoreSettings.getAsyncStoreSettings().toBuilder()
                        .eventsBatching(eventsBatching)
                        .build())
                .wrappedFixMessagesStoreSettings(TestingFixMessagesStoreSettings.builder()
                        .testingFixSessionMessagesStore(messageStore)
                        .build())
                .build();
        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings);
        asyncMessagesStore.start();
        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);
    }

    /**
     * Fails the first two writes, each taking the resource down: the original write and the first replay.
     */
    private static class FlappingResource {
        final AtomicBoolean available = new AtomicBoolean(true);
        final AtomicInteger failingWrites = new AtomicInteger(2);

        Object write() {
            if (failingWrites.getAndDecrement() > 0) {
                available.set(false);
                throw new IllegalStateException("test exception");
            }
            return null;
        }

        void replayFailsOnceThenSucceeds(AsyncMessageStore store) {
            await().untilAsserted(() -> assertThat(store.hasInactiveUnderlyingResourceWatchDog()).isFalse());
            available.set(true);
            await().until(() -> failingWrites.get() <= 0 && !available.get());
            available.set(true);
        }
    }

    private Optional<Alert> resourceDownAlert() {
        return asyncMessageStore.getResourceDownProbe().getEvaluator().evaluate();
    }

    @Test
    void testBatchingWithFailureDueToUnderlyingResourceDown() {
        asyncMessageStore.stop(Deadline.immediate());

        FixMessagesStore.BatchingFixSessionMessagesStore batchingFixSessionMessagesStore = getBatchingFixSessionMessagesStoreMock();

        asyncMessagesStoreSettings = asyncMessagesStoreSettings.toBuilder()
                .asyncStoreSettings(asyncMessagesStoreSettings.getAsyncStoreSettings().toBuilder()
                        .eventsBatching(2)
                        .batchingFlushInterval(Duration.ofSeconds(1))
                        .build())
                .wrappedFixMessagesStoreSettings(TestingFixMessagesStoreSettings.builder()
                        .testingFixSessionMessagesStore(batchingFixSessionMessagesStore)
                        .build())
                .build();

        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings);
        asyncMessagesStore.start();
        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);
        asyncMessageStore.start();

        verify(batchingFixSessionMessagesStore).isUnderlyingStorageResourceAvailable();

        asyncMessageStore.storeMessageSent(1L, testMessage);

        assertBatchingMessageProcessed(1, 2, 1, batchingFixSessionMessagesStore, testMessage);

        resetBatchingMock(batchingFixSessionMessagesStore);
        when(batchingFixSessionMessagesStore.isUnderlyingStorageResourceAvailable()).thenReturn(false);
        Mockito.doThrow(new IllegalStateException("test exception")).when(batchingFixSessionMessagesStore).storeSentFixMessages(any(), anyInt());

        ByteBuffer testMessage2 = ByteBuffer.wrap("test message2".getBytes());
        asyncMessageStore.storeMessageSent(1L, testMessage2);

        assertBatchingMessageProcessed(1, 2, 1, batchingFixSessionMessagesStore, testMessage2);
        // the watchdog is started from the catch around the failing storeSentFixMessages call, so seeing that call
        // does not mean it is up yet
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isFalse());

        when(batchingFixSessionMessagesStore.isUnderlyingStorageResourceAvailable()).thenReturn(true);
        assertBatchingMessageProcessed(2, 2, 1, batchingFixSessionMessagesStore, testMessage2);
        // and symmetrically it stops itself only after replaying, in UnderlyingResourceWatchContext
        // .checkUnderlyingResourceState, so the replay just observed does not mean it is down yet
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isTrue());
    }

    @Test
    void testBatchingCorrectlyUpdateOutgoingSequenceNumbers() {
        asyncMessagesStore.stop(Deadline.immediate());

        FixMessagesStore.BatchingFixSessionMessagesStore batchingFixSessionMessagesStore = getBatchingFixSessionMessagesStoreMock();

        asyncMessagesStoreSettings = asyncMessagesStoreSettings.toBuilder()
                .asyncStoreSettings(asyncMessagesStoreSettings.getAsyncStoreSettings().toBuilder()
                        .eventsBatching(10)
                        .batchingFlushInterval(Duration.ofSeconds(1))
                        .build())
                .wrappedFixMessagesStoreSettings(TestingFixMessagesStoreSettings.builder()
                        .testingFixSessionMessagesStore(batchingFixSessionMessagesStore)
                        .build())
                .build();

        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings);
        asyncMessagesStore.start();
        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);
        asyncMessageStore.start();

        asyncMessageStore.storeMessageSent(1L, testMessage);
        asyncMessageStore.storeNextOutgoingSeqNum(2L);

        // storeNextOutgoingSeqNum should be used to save nextOutgoingSeqNum
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore, times(1)).storeNextOutgoingSeqNum(anyLong()));
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore).storeNextOutgoingSeqNum(2L));
        assertBatchingMessageProcessed(1, 10, 1, batchingFixSessionMessagesStore, testMessage);

        resetBatchingMock(batchingFixSessionMessagesStore);
        when(batchingFixSessionMessagesStore.isUnderlyingStorageResourceAvailable()).thenReturn(true);

        asyncMessageStore.storeNextOutgoingSeqNum(2L);
        asyncMessageStore.storeMessageSent(3L, testMessage);
        asyncMessageStore.storeMessageSent(4L, testMessage);

        // storeMessageSent should be used to save nextOutgoingSeqNum and increment OutgoingSeqNum sequence number saved by one
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore, times(1)).storeNextOutgoingSeqNum(anyLong()));
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore).storeNextOutgoingSeqNum(5L));
        assertBatchingMessageProcessed(1, 10, 2, batchingFixSessionMessagesStore, testMessage);
    }

    @Test
    void writesArePendingUntilTheyReachTheWrappedStore() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            release.await();
            return null;
        }).when(messageStore).storeMessageSent(anyLong(), any());
        asyncMessageStore.start();
        assertThat(asyncMessageStore.getPendingWrites()).isZero();

        asyncMessageStore.storeMessageSent(1L, testMessage);
        asyncMessageStore.storeMessageSent(2L, testMessage);

        assertThat(asyncMessageStore.getPendingWrites()).isEqualTo(2);
        release.countDown();
        await().until(() -> asyncMessageStore.getPendingWrites() == 0);
    }

    @Test
    void aBatchWritesNothingFromBeforeAResetAfterIt() {
        List<String> writes = batchingStoreRecording();

        asyncMessageStore.storeMessageSent(7L, testMessage);
        asyncMessageStore.storeNextIncomingSeqNum(50L);
        asyncMessageStore.resetSequenceNumbers();
        asyncMessageStore.storeMessageSent(1L, testMessage);

        await().untilAsserted(() -> {
            List<String> written = List.copyOf(writes);
            assertThat(written.subList(written.indexOf("reset") + 1, written.size())).containsExactly("message 1", "outgoing 2");
        });
    }

    @Test
    void aBatchEndingInAResetLeavesTheStoreReset() {
        List<String> writes = batchingStoreRecording();

        asyncMessageStore.storeMessageSent(7L, testMessage);
        asyncMessageStore.storeNextIncomingSeqNum(50L);
        asyncMessageStore.resetSequenceNumbers();

        await().untilAsserted(() -> assertThat(writes).contains("reset"));
        await().during(Duration.ofMillis(200)).untilAsserted(() -> assertThat(writes).endsWith("reset"));
    }

    private List<String> batchingStoreRecording() {
        asyncMessagesStore.stop(Deadline.immediate());
        List<String> writes = new CopyOnWriteArrayList<>();
        FixMessagesStore.BatchingFixSessionMessagesStore store = getBatchingFixSessionMessagesStoreMock();
        doAnswer(invocation -> {
            FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[] messages = invocation.getArgument(0);
            int count = invocation.getArgument(1);
            for (int i = 0; i < count; i++) {
                writes.add("message " + messages[i].getSequenceNumber());
            }
            return null;
        }).when(store).storeSentFixMessages(any(), anyInt());
        doAnswer(invocation -> writes.add("outgoing " + invocation.getArgument(0))).when(store).storeNextOutgoingSeqNum(anyLong());
        doAnswer(invocation -> writes.add("incoming " + invocation.getArgument(0))).when(store).storeNextIncomingSeqNum(anyLong());
        doAnswer(invocation -> writes.add("reset")).when(store).resetSequenceNumbers();
        asyncMessagesStoreSettings = asyncMessagesStoreSettings.toBuilder()
                .asyncStoreSettings(asyncMessagesStoreSettings.getAsyncStoreSettings().toBuilder()
                        .asyncQueueDirectory("./target/" + System.nanoTime())
                        .eventsBatching(10)
                        .batchingFlushInterval(Duration.ofMillis(100))
                        .build())
                .wrappedFixMessagesStoreSettings(TestingFixMessagesStoreSettings.builder()
                        .testingFixSessionMessagesStore(store)
                        .build())
                .build();
        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings);
        asyncMessagesStore.start();
        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);
        asyncMessageStore.start();
        return writes;
    }

    @Test
    void testBatching() {
        asyncMessagesStore.stop(Deadline.immediate());

        FixMessagesStore.BatchingFixSessionMessagesStore batchingFixSessionMessagesStore = getBatchingFixSessionMessagesStoreMock();

        asyncMessagesStoreSettings = asyncMessagesStoreSettings.toBuilder()
                .asyncStoreSettings(asyncMessagesStoreSettings.getAsyncStoreSettings().toBuilder()
                        .eventsBatching(10)
                        .batchingFlushInterval(Duration.ofSeconds(1))
                        .build())
                .wrappedFixMessagesStoreSettings(TestingFixMessagesStoreSettings.builder()
                        .testingFixSessionMessagesStore(batchingFixSessionMessagesStore)
                        .build())
                .build();

        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings);
        asyncMessagesStore.start();
        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);
        asyncMessageStore.start();

        asyncMessageStore.resetSequenceNumbers();
        asyncMessageStore.storeMessageSent(1L, testMessage);
        for (int i = 0; i < 5; i++) {
            asyncMessageStore.storeNextOutgoingSeqNum(i);
        }
        for (int i = 0; i < 3; i++) {
            asyncMessageStore.storeNextIncomingSeqNum(i);
        }

        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore, times(1)).storeNextOutgoingSeqNum(anyLong()));
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore).storeNextOutgoingSeqNum(4L));
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore, times(1)).storeNextIncomingSeqNum(anyLong()));
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore).storeNextIncomingSeqNum(2L));
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore).resetSequenceNumbers());
        assertBatchingMessageProcessed(1, 10, 1, batchingFixSessionMessagesStore, testMessage);

        resetBatchingMock(batchingFixSessionMessagesStore);
        for (int i = 0; i < 5; i++) {
            asyncMessageStore.storeMessageSent(i, testMessage);
        }
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore).storeSentFixMessages(any(), eq(5)));

        resetBatchingMock(batchingFixSessionMessagesStore);
        for (int i = 0; i < 14; i++) {
            asyncMessageStore.storeMessageSent(i, testMessage);
        }

        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore).storeSentFixMessages(any(), eq(10)));
        await().untilAsserted(() -> verify(batchingFixSessionMessagesStore).storeSentFixMessages(any(), eq(4)));
    }

    @Test
    void testBatchingFindAndStopSeeEveryEventOfABatchWritten() {
        asyncMessagesStore.stop(Deadline.immediate());

        FixMessagesStore.BatchingFixSessionMessagesStore batchingFixSessionMessagesStore = getBatchingFixSessionMessagesStoreMock();

        asyncMessagesStoreSettings = asyncMessagesStoreSettings.toBuilder()
                .asyncStoreSettings(asyncMessagesStoreSettings.getAsyncStoreSettings().toBuilder()
                        .eventsBatching(10)
                        .batchingFlushInterval(Duration.ofSeconds(1))
                        .build())
                .wrappedFixMessagesStoreSettings(TestingFixMessagesStoreSettings.builder()
                        .testingFixSessionMessagesStore(batchingFixSessionMessagesStore)
                        .build())
                .build();

        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings);
        asyncMessagesStore.start();
        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);
        asyncMessageStore.start();

        for (int i = 1; i <= 5; i++) {
            asyncMessageStore.storeMessageSent(i, testMessage);
        }

        asyncMessageStore.find(1, 5, (seqNum, message) -> true);
        verify(batchingFixSessionMessagesStore).storeSentFixMessages(any(), eq(5));
        verify(batchingFixSessionMessagesStore).find(eq(1L), eq(5L), any());

        asyncMessageStore.storeMessageSent(6, testMessage);
        long stopStart = System.nanoTime();
        asyncMessageStore.stop(Deadline.of(Duration.ofSeconds(30)));

        verify(batchingFixSessionMessagesStore).storeSentFixMessages(any(), eq(1));
        assertThat(Duration.ofNanos(System.nanoTime() - stopStart)).isLessThan(Duration.ofSeconds(10));
    }

    @Test
    void testRestartWithPendingMessageWillReprocessThem() {
        asyncMessageStore.start();
        for (int i = 0; i < 32 * 1024; i++) {
            asyncMessageStore.storeMessageSent(i, testMessage);
        }

        asyncMessageStore.stop(Deadline.immediate());

        assertThat(asyncMessageStore.hasEmptyQueue()).isFalse();

        asyncMessageStore.start();

        assertThat(asyncMessageStore.hasEmptyQueue()).isTrue();
    }

    @Test
    void testStartFailsWhenThePreviousRunWritesCannotBeFlushedInTime() throws InterruptedException {
        asyncMessagesStore.stop(Deadline.immediate());
        asyncMessagesStoreSettings = asyncMessagesStoreSettings.toBuilder()
                .flushPendingMessagesOnStartupDelay(Duration.ofMillis(200))
                .build();
        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings);
        asyncMessagesStore.start();
        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);

        AtomicBoolean blockWrites = new AtomicBoolean();
        CountDownLatch writeReleased = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (blockWrites.get()) {
                writeReleased.await();
            }
            return null;
        }).when(messageStore).storeMessageSent(anyLong(), any());

        asyncMessageStore.start();
        for (int i = 0; i < 32 * 1024; i++) {
            asyncMessageStore.storeMessageSent(i, testMessage);
        }
        asyncMessageStore.stop(Deadline.immediate());
        assertThat(asyncMessageStore.hasEmptyQueue()).isFalse();

        blockWrites.set(true);
        clearInvocations(messageStore);
        try {
            assertThatThrownBy(() -> asyncMessageStore.start())
                    .isInstanceOf(Startable.StartStopException.class)
                    .hasMessageContaining("writes pending from a previous run");
            assertThat(asyncMessageStore.isStarted()).isFalse();
            verify(messageStore, never()).getOutgoingSeqNum();
            verify(messageStore, never()).getIncomingSeqNum();
            verify(messageStore).stop(any());
        } finally {
            writeReleased.countDown();
        }
    }

    @Test
    void theStartIsRefusedWithASingleWriteOfThePreviousRunPending() {
        AtomicBoolean available = new AtomicBoolean(true);
        CountDownLatch writeReleased = new CountDownLatch(1);
        when(messageStore.isUnderlyingStorageResourceAvailable()).thenAnswer(i -> available.get());
        doAnswer(i -> {
            if (!available.get()) {
                throw new IllegalStateException("test exception");
            }
            return writeReleased.await(10, TimeUnit.SECONDS);
        }).when(messageStore).storeMessageSent(anyLong(), any());
        asyncMessagesStore.stop(Deadline.immediate());
        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings.toBuilder()
                .flushPendingMessagesOnStartupDelay(Duration.ofMillis(200))
                .build());
        asyncMessagesStore.start();
        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);
        asyncMessageStore.start();
        available.set(false);
        asyncMessageStore.storeMessageSent(1, testMessage);
        await().until(() -> !asyncMessageStore.hasInactiveUnderlyingResourceWatchDog());
        asyncMessageStore.stop(Deadline.immediate());
        available.set(true);

        try {
            assertThatThrownBy(() -> asyncMessageStore.start())
                    .isInstanceOf(Startable.StartStopException.class)
                    .hasMessageContaining("still has 1 writes pending from a previous run");
        } finally {
            writeReleased.countDown();
        }
    }

    @Test
    void testStopWithImmediateFlushDeadline() {
        asyncMessageStore.start();
        for (int i = 0; i < 32 * 1024; i++) {
            asyncMessageStore.storeMessageSent(i, testMessage);
        }

        asyncMessageStore.stop(Deadline.immediate());

        assertThat(asyncMessageStore.hasEmptyQueue()).isFalse();
    }

    @Test
    void testStopWithNonFlushDeadline() throws InterruptedException {
        asyncMessageStore.start();
        for (int i = 0; i < 32 * 1024; i++) {
            asyncMessageStore.storeMessageSent(i, testMessage);
        }

        asyncMessageStore.stop(Deadline.unlimited());

        assertThat(asyncMessageStore.hasEmptyQueue()).isTrue();
        assertThat(asyncMessageStore.getQueuePollsCount()).isEqualTo(32 * 1024);

        asyncMessageStore.start();
        for (int i = 0; i < 32 * 1024; i++) {
            asyncMessageStore.storeMessageSent(i, testMessage);
        }

        asyncMessageStore.stop(Deadline.of(Duration.ofSeconds(10)));

        assertThat(asyncMessageStore.hasEmptyQueue()).isTrue();
        assertThat(asyncMessageStore.getQueuePollsCount()).isEqualTo(32 * 1024);

        AtomicInteger writes = new AtomicInteger();
        CountDownLatch writeReleased = new CountDownLatch(1);
        doAnswer(invocation -> {
            if (writes.incrementAndGet() > 128) {
                writeReleased.await();
            }
            return null;
        }).when(messageStore).storeMessageSent(anyLong(), any());

        asyncMessageStore.start();
        try {
            for (int i = 0; i < 32 * 1024; i++) {
                asyncMessageStore.storeMessageSent(i, testMessage);
            }

            asyncMessageStore.stop(Deadline.of(Duration.ofMillis(50)));

            assertThat(asyncMessageStore.hasEmptyQueue()).isFalse();
            assertThat(asyncMessageStore.getQueuePollsCount()).isGreaterThan(128).isLessThan(32 * 1024);
        } finally {
            writeReleased.countDown();
        }
    }

    @Test
    void testFindFailsWhileTheUnderlyingStoreIsDown() {
        asyncMessageStore.start();
        when(messageStore.isUnderlyingStorageResourceAvailable()).thenReturn(false);
        doThrow(new IllegalStateException("test exception")).when(messageStore).storeMessageSent(anyLong(), any());
        asyncMessageStore.storeMessageSent(1L, testMessage);
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isFalse());

        assertThatThrownBy(() -> asyncMessageStore.find(1L, 1L, (seqNum, message) -> true))
                .isInstanceOf(FixMessagesStore.FixSessionMessagesStore.StoreException.class)
                .hasMessageContaining("is down");
        verify(messageStore, never()).find(anyLong(), anyLong(), any());

        doNothing().when(messageStore).storeMessageSent(anyLong(), any());
        when(messageStore.isUnderlyingStorageResourceAvailable()).thenReturn(true);
        await().untilAsserted(() -> assertThat(asyncMessageStore.hasInactiveUnderlyingResourceWatchDog()).isTrue());

        asyncMessageStore.find(1L, 1L, (seqNum, message) -> true);
        verify(messageStore).find(eq(1L), eq(1L), any());
    }

    @Test
    void testFindFailsWhenAWriteOutlastsTheTimeout() throws InterruptedException {
        restartWithFindTimeout(Duration.ofMillis(200));
        CountDownLatch writeReleased = new CountDownLatch(1);
        CountDownLatch writeStarted = new CountDownLatch(1);
        doAnswer(invocation -> {
            writeStarted.countDown();
            writeReleased.await();
            return null;
        }).when(messageStore).storeMessageSent(anyLong(), any());
        asyncMessageStore.storeMessageSent(1L, testMessage);
        writeStarted.await();

        try {
            assertThatThrownBy(() -> asyncMessageStore.find(1L, 1L, (seqNum, message) -> true))
                    .isInstanceOf(FixMessagesStore.FixSessionMessagesStore.StoreException.class)
                    .hasMessageContaining("1 writes pending");
            verify(messageStore, never()).find(anyLong(), anyLong(), any());
        } finally {
            writeReleased.countDown();
        }
    }

    /**
     * The event is already polled while it is being written, so the queue is empty: waiting on the queue alone would
     * read the wrapped store before the write lands.
     */
    @Test
    void testFindWaitsForAWriteInFlight() throws InterruptedException {
        asyncMessageStore.start();
        AtomicBoolean written = new AtomicBoolean();
        CountDownLatch writeStarted = new CountDownLatch(1);
        doAnswer(invocation -> {
            writeStarted.countDown();
            Thread.sleep(300);
            written.set(true);
            return null;
        }).when(messageStore).storeMessageSent(anyLong(), any());
        AtomicBoolean writtenWhenRead = new AtomicBoolean();
        doAnswer(invocation -> {
            writtenWhenRead.set(written.get());
            return null;
        }).when(messageStore).find(anyLong(), anyLong(), any());
        asyncMessageStore.storeMessageSent(1L, testMessage);
        writeStarted.await();

        asyncMessageStore.find(1L, 1L, (seqNum, message) -> true);

        assertThat(writtenWhenRead).isTrue();
    }

    private void restartWithFindTimeout(Duration findTimeout) {
        asyncMessagesStore.stop(Deadline.immediate());
        asyncMessagesStoreSettings = asyncMessagesStoreSettings.toBuilder()
                .findWaitForEmptyQueueTimeout(findTimeout)
                .build();
        asyncMessagesStore = new AsyncMessagesStore(asyncMessagesStoreSettings);
        asyncMessagesStore.start();
        asyncMessageStore = (AsyncMessageStore) asyncMessagesStore.getStore(fixSessionId, probes);
        asyncMessageStore.start();
    }

    private void assertBatchingMessageProcessed(int times, int sentFixMessageArraySize, int sentFixMessageCount, FixMessagesStore.BatchingFixSessionMessagesStore batchingLogger, ByteBuffer message) {
        await().untilAsserted(() -> verify(batchingLogger, times(times))
                .storeSentFixMessages(assertArg((Consumer<FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[]>) sentFixMessages -> {
                    assertThat(sentFixMessages).hasSize(sentFixMessageArraySize);
                    FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage sentFixMessage = sentFixMessages[0];
                    assertThat(sentFixMessage).isNotNull();
                    assertThat(sentFixMessage.getMessage()).isEqualTo(message);
                    assertThat(sentFixMessage.getMessage().position()).isZero();
                    for (int i = 1; i < sentFixMessageCount; i++) {
                        assertThat(sentFixMessages[i]).isNotNull();
                    }
                }), eq(sentFixMessageCount)));
    }

    @AfterEach
    void shutdown() {
        asyncMessageStore.stop(Deadline.immediate());
        asyncMessagesStore.stop(Deadline.immediate());
    }

    @Test
    void testFilterIsWorking() {
        asyncMessageStore.start();

        Assertions.assertThat(asyncMessageStore.filter(MessageType.of("A", false), ByteBuffer.allocate(1))).isFalse();

        when(messageFilter.test(any(), any())).thenReturn(true);

        Assertions.assertThat(asyncMessageStore.filter(MessageType.of("A", false), ByteBuffer.allocate(1))).isTrue();
    }

    @Test
    void testFixMessageProcessing() {
        asyncMessageStore.start();

        ByteBuffer tst = ByteBuffer.wrap("test".getBytes());

        asyncMessageStore.storeMessageSent(1, tst);

        await().untilAsserted(() -> verify(messageStore).storeMessageSent(1, tst));
    }

    @Test
    void testResetSequence() {
        asyncMessageStore.start();

        asyncMessageStore.resetSequenceNumbers();

        await().untilAsserted(() -> verify(messageStore).resetSequenceNumbers());
    }

    @Test
    void testStoreOutgoingSequenceNumber() {
        asyncMessageStore.start();

        asyncMessageStore.storeNextOutgoingSeqNum(1234L);

        await().untilAsserted(() -> verify(messageStore).storeNextOutgoingSeqNum(1234L));
    }

    @Test
    void testStoreIncomingSequenceNumber() {
        asyncMessageStore.start();

        asyncMessageStore.storeNextIncomingSeqNum(4321L);

        await().untilAsserted(() -> verify(messageStore).storeNextIncomingSeqNum(4321L));
    }


    @Test
    void settingsWithoutAQueueDirectoryAreRefusedWithWhatIsMissing() {
        String missingQueue = "Async messages store " + asyncMessagesStoreSettings.getInstanceId() + ": asyncStoreSettings "
                + "with an asyncQueueDirectory is required, the directory of the queue in front of the wrapped store";

        assertThatThrownBy(() -> new AsyncMessagesStore(asyncMessagesStoreSettings.toBuilder()
                .asyncStoreSettings(null)
                .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(missingQueue);
        assertThatThrownBy(() -> new AsyncMessagesStore(asyncMessagesStoreSettings.toBuilder()
                .asyncStoreSettings(AsyncStoreSettings.builder().build())
                .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(missingQueue);
    }

    @Test
    void settingsWithoutAWrappedStoreAreRefusedWithWhatIsMissing() {
        assertThatThrownBy(() -> new AsyncMessagesStore(asyncMessagesStoreSettings.toBuilder()
                .wrappedFixMessagesStoreSettings(null)
                .build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Async messages store: wrappedFixMessagesStoreSettings is required, the store the queue "
                        + "hands the messages to");
    }
}
