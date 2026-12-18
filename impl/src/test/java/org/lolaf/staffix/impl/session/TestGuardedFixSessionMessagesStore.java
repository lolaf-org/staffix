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
package org.lolaf.staffix.impl.session;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.AlertLevel;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestGuardedFixSessionMessagesStore {

    private static final Duration CHECK_INTERVAL = Duration.ofMillis(50);
    private static final Duration BLOCKED_CALL = Duration.ofMillis(300);
    private static final ByteBuffer MESSAGE = ByteBuffer.allocate(8);

    private final UnderlyingResourceChecker checker = new UnderlyingResourceChecker("test-engine");
    private final FixSessionMessagesStore store = mock(FixSessionMessagesStore.class);
    private final AtomicBoolean available = new AtomicBoolean(true);

    @BeforeEach
    void stubTheStore() {
        when(store.isUnderlyingStorageResourceAvailable()).thenAnswer(invocation -> available.get());
        when(store.getShortName()).thenReturn("test store");
        when(store.getUnderlyingStorageResourceDescription()).thenReturn("test resource");
    }

    @AfterEach
    void stopChecker() {
        checker.stop();
    }

    private GuardedFixSessionMessagesStore guarded(Duration checkInterval) {
        FixMessagesStoreSettings settings = mock(FixMessagesStoreSettings.class);
        when(settings.getResourceCheckInterval()).thenReturn(checkInterval);
        when(settings.getAlertClearDelay()).thenReturn(Duration.ZERO);
        GuardedFixSessionMessagesStore guarded = new GuardedFixSessionMessagesStore(store,
                FixSessionId.of("main", FixRegularVersion.VERSION_44, "SENDER", "TARGET"), settings, checker);
        guarded.start();
        return guarded;
    }

    private GuardedFixSessionMessagesStore notStarted() {
        FixMessagesStoreSettings settings = mock(FixMessagesStoreSettings.class);
        when(settings.getResourceCheckInterval()).thenReturn(CHECK_INTERVAL);
        when(settings.getAlertClearDelay()).thenReturn(Duration.ZERO);
        return new GuardedFixSessionMessagesStore(store, FixSessionId.of("main", FixRegularVersion.VERSION_44, "SENDER", "TARGET"),
                settings, checker);
    }

    private void storeBlocksThenFails() {
        doAnswer(invocation -> {
            Thread.sleep(BLOCKED_CALL.toMillis());
            throw new FixSessionMessagesStore.StoreException("connection timeout");
        }).when(store).storeMessageSent(anyLong(), any());
    }

    private static Optional<AlertLevel> alertLevel(GuardedFixSessionMessagesStore guarded) {
        return guarded.getProbe().getEvaluator().evaluate().map(Alert::getLevel);
    }

    @Test
    void aMessageThatFailedOrWasSkippedCountsAsLostUntilAReset() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        storeBlocksThenFails();
        available.set(false);

        guarded.storeMessageSent(1, MESSAGE);
        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));
        guarded.storeMessageSent(2, MESSAGE);
        assertThat(guarded.getLostWrites()).isEqualTo(2);

        guarded.resetSequenceNumbers();
        assertThat(guarded.getLostWrites()).isZero();
    }

    @Test
    void theWritesTheStoreLostCountToo() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        when(store.getLostWrites()).thenReturn(3L);

        assertThat(guarded.getLostWrites()).isEqualTo(3);
    }

    @Test
    void theLostWritesAlertStaysUntilClearedAndComesBackOnTheNextLoss() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        doThrow(new FixSessionMessagesStore.StoreException("refused")).when(store).storeMessageSent(eq(1L), any());
        guarded.storeMessageSent(1, MESSAGE);
        guarded.storeMessageSent(2, MESSAGE);

        assertThat(guarded.getLostWritesProbe().getEvaluator().evaluate()).hasValueSatisfying(alert -> {
            assertThat(alert.getLevel()).isEqualTo(AlertLevel.MAJOR);
            assertThat(alert.getMessage()).contains("1 message");
        });

        assertThat(guarded.getLostWritesProbe().getEvaluator().clear()).isTrue();
        assertThat(guarded.getLostWritesProbe().getEvaluator().evaluate()).isEmpty();

        guarded.storeMessageSent(1, MESSAGE);
        assertThat(guarded.getLostWritesProbe().getEvaluator().evaluate()).isPresent();
    }

    @Test
    void clearingTheLostWritesAlertAcknowledgesWhatTheCountSaid() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        when(store.getLostWrites()).thenReturn(3L);
        doThrow(new FixSessionMessagesStore.StoreException("refused")).when(store).storeMessageSent(eq(1L), any());
        guarded.storeMessageSent(1, MESSAGE);
        assertThat(guarded.getLostWrites()).isEqualTo(4);

        guarded.getLostWritesProbe().getEvaluator().clear();
        assertThat(guarded.getLostWrites()).isZero();

        guarded.storeMessageSent(1, MESSAGE);
        assertThat(guarded.getLostWrites()).isEqualTo(1);
    }

    @Test
    void aStoreCountingLessAfterItsResetLeavesNothingAcknowledged() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        when(store.getLostWrites()).thenReturn(3L);
        guarded.getLostWritesProbe().getEvaluator().clear();

        when(store.getLostWrites()).thenReturn(0L);
        assertThat(guarded.getLostWrites()).isZero();
        when(store.getLostWrites()).thenReturn(1L);

        assertThat(guarded.getLostWrites()).isEqualTo(1);
    }

    @Test
    void messageWritesAreSkippedAtOnceWhileTheResourceIsDown() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        storeBlocksThenFails();
        available.set(false);

        guarded.storeMessageSent(1, MESSAGE);
        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));

        long start = System.nanoTime();
        guarded.storeMessageSent(2, MESSAGE);
        guarded.storeMessageSent(3, MESSAGE);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(BLOCKED_CALL.dividedBy(10));
        verify(store, times(1)).storeMessageSent(anyLong(), any());
    }

    @Test
    void sequenceNumberWritesReachTheStoreWhileTheResourceIsDown() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        storeBlocksThenFails();
        available.set(false);
        guarded.storeMessageSent(1, MESSAGE);
        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));

        guarded.storeNextIncomingSeqNum(3);
        guarded.storeNextOutgoingSeqNum(3);
        guarded.resetSequenceNumbers();

        verify(store).storeNextIncomingSeqNum(3);
        verify(store).storeNextOutgoingSeqNum(3);
        verify(store).resetSequenceNumbers();
    }

    @Test
    void findFailsAtOnceWhileTheResourceIsDown() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        storeBlocksThenFails();
        available.set(false);
        guarded.storeMessageSent(1, MESSAGE);
        await().until(() -> alertLevel(guarded).isPresent() && alertLevel(guarded).get() == AlertLevel.MAJOR);

        assertThatThrownBy(() -> guarded.find(1, 2, (seqNum, message) -> true))
                .isInstanceOf(FixSessionMessagesStore.StoreException.class)
                .hasMessageContaining("is down");
        verify(store, never()).find(anyLong(), anyLong(), any());
    }

    /**
     * A store that queues its writes, as behind the async pipeline, still stores them later when a read finds it down.
     */
    @Test
    void theAlertOfAReadFindingTheResourceDownDoesNotSayMessagesAreLost() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        doThrow(new FixSessionMessagesStore.StoreException("refusing to read")).when(store).find(anyLong(), anyLong(), any());
        available.set(false);

        assertThatThrownBy(() -> guarded.find(1, 2, (seqNum, message) -> true))
                .isInstanceOf(FixSessionMessagesStore.StoreException.class);

        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));
        assertThat(guarded.getProbe().getEvaluator().evaluate()).hasValueSatisfying(alert -> assertThat(alert.getMessage())
                .startsWith("'test resource' is down, find() failed").contains("refusing to read").doesNotContain("not stored"));
        assertThat(guarded.getLostWrites()).isZero();
    }

    @Test
    void theProbeAndAFailedReadNameTheStoreByItsShortName() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        doThrow(new IllegalStateException("corrupted")).when(store).find(anyLong(), anyLong(), any());

        assertThat(guarded.getShortName()).isEqualTo("test store");
        assertThat(guarded.getProbe().getDescription()).isEqualTo("test store messages store");
        assertThatThrownBy(() -> guarded.find(1, 2, (seqNum, message) -> true))
                .isInstanceOf(FixSessionMessagesStore.StoreException.class)
                .hasMessageStartingWith("Failed to call find() on messages store 'test store' of FIX session ");
    }

    private void readsFail() {
        doThrow(new FixSessionMessagesStore.StoreException("refusing to read")).when(store).find(anyLong(), anyLong(), any());
    }

    private static void readExpectingAFailure(GuardedFixSessionMessagesStore guarded) {
        assertThatThrownBy(() -> guarded.find(1, 2, (seqNum, message) -> true))
                .isInstanceOf(FixSessionMessagesStore.StoreException.class);
    }

    /**
     * Behind the async pipeline nothing but a read may ever be called again, so no later call is there to clear it.
     */
    @Test
    void theAlertOfAFailedReadIsReportedThenEndsWithoutAnotherCall() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        readsFail();

        readExpectingAFailure(guarded);

        assertThat(alertLevel(guarded)).contains(AlertLevel.WARNING);
        assertThat(alertLevel(guarded)).isEmpty();
    }

    @Test
    void theAlertOfAReadFindingTheResourceDownEndsOnceItIsBackWithoutAnotherCall() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        readsFail();
        available.set(false);
        readExpectingAFailure(guarded);
        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));
        await().pollDelay(CHECK_INTERVAL.multipliedBy(3)).until(() -> true);
        assertThat(alertLevel(guarded)).as("still down").contains(AlertLevel.MAJOR);

        available.set(true);

        await().untilAsserted(() -> assertThat(alertLevel(guarded)).isEmpty());
    }

    @Test
    void aFailedReadDoesNotEndTheAlertOfAFailedWrite() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        readsFail();
        doThrow(new FixSessionMessagesStore.StoreException("refused")).when(store).storeMessageSent(anyLong(), any());

        guarded.storeMessageSent(1, MESSAGE);
        readExpectingAFailure(guarded);

        assertThat(alertLevel(guarded)).contains(AlertLevel.WARNING);
        assertThat(alertLevel(guarded)).contains(AlertLevel.WARNING);
    }

    @Test
    void aSequenceNumberWriteFailingWhileTheResourceIsDownKeepsTheMajorAlert() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        storeBlocksThenFails();
        doThrow(new FixSessionMessagesStore.StoreException("connection refused")).when(store).storeNextIncomingSeqNum(3);
        available.set(false);
        guarded.storeMessageSent(1, MESSAGE);
        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));

        guarded.storeNextIncomingSeqNum(3);

        assertThat(alertLevel(guarded)).contains(AlertLevel.MAJOR);
    }

    @Test
    void aStartEndsTheAlertTheLastRunLeft() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        readsFail();
        available.set(false);
        readExpectingAFailure(guarded);
        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));

        guarded.stop(Deadline.immediate());
        guarded.start();

        assertThat(alertLevel(guarded)).isEmpty();
    }

    @Test
    void theResourceComingBackLetsWritesThroughAndClearsTheAlert() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        storeBlocksThenFails();
        available.set(false);
        guarded.storeMessageSent(1, MESSAGE);
        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));

        reset(store);
        doNothing().when(store).storeMessageSent(anyLong(), any());
        when(store.isUnderlyingStorageResourceAvailable()).thenReturn(true);
        await().untilAsserted(() -> {
            guarded.storeMessageSent(2, MESSAGE);
            verify(store).storeMessageSent(2, MESSAGE);
        });

        assertThat(alertLevel(guarded)).isEmpty();
    }

    @Test
    void aFailureOnAnAvailableResourceRaisesAWarningAndSkipsNothing() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        doThrow(new FixSessionMessagesStore.StoreException("constraint violation")).when(store).storeNextIncomingSeqNum(2);

        guarded.storeNextIncomingSeqNum(2);

        assertThat(alertLevel(guarded)).contains(AlertLevel.WARNING);
        await().pollDelay(CHECK_INTERVAL.multipliedBy(3)).until(() -> true);
        guarded.storeNextIncomingSeqNum(3);
        verify(store).storeNextIncomingSeqNum(3);
        assertThat(alertLevel(guarded)).isEmpty();
    }

    /**
     * A busy session: a call succeeds between the failure and the check finding the resource down, which clears the
     * warning before the breaker raises its major alert. That alert must still clear once the resource is back.
     */
    @Test
    void theAlertRaisedWhenTheResourceIsFoundDownClearsOnceItIsBack() throws Exception {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        CountDownLatch checkStarted = new CountDownLatch(1);
        CountDownLatch checkAnswers = new CountDownLatch(1);
        available.set(false);
        when(store.isUnderlyingStorageResourceAvailable()).thenAnswer(invocation -> {
            checkStarted.countDown();
            checkAnswers.await();
            return available.get();
        });
        doThrow(new FixSessionMessagesStore.StoreException("connection timeout")).doNothing()
                .when(store).storeMessageSent(anyLong(), any());

        guarded.storeMessageSent(1, MESSAGE);
        checkStarted.await();
        guarded.storeMessageSent(2, MESSAGE);
        checkAnswers.countDown();
        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));

        available.set(true);
        await().untilAsserted(() -> {
            guarded.storeMessageSent(3, MESSAGE);
            verify(store).storeMessageSent(3, MESSAGE);
        });
        assertThat(alertLevel(guarded)).isEmpty();
    }

    @Test
    void aZeroCheckIntervalSendsEveryCallToTheStore() {
        GuardedFixSessionMessagesStore guarded = guarded(Duration.ZERO);
        doThrow(new FixSessionMessagesStore.StoreException("down")).when(store).storeMessageSent(anyLong(), any());
        available.set(false);

        guarded.storeMessageSent(1, MESSAGE);
        await().pollDelay(CHECK_INTERVAL.multipliedBy(3)).until(() -> true);
        guarded.storeMessageSent(2, MESSAGE);

        verify(store, times(2)).storeMessageSent(anyLong(), any());
        verify(store, never()).isUnderlyingStorageResourceAvailable();
        assertThat(alertLevel(guarded)).contains(AlertLevel.WARNING);
    }

    @Test
    void stoppingEndsTheChecks() {
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        storeBlocksThenFails();
        available.set(false);
        guarded.storeMessageSent(1, MESSAGE);
        await().until(() -> alertLevel(guarded).equals(Optional.of(AlertLevel.MAJOR)));

        guarded.stop(Deadline.immediate());
        reset(store);
        await().pollDelay(CHECK_INTERVAL.multipliedBy(3)).until(() -> true);

        verify(store, never()).isUnderlyingStorageResourceAvailable();
    }

    @Test
    void aFindIsRefusedBeforeTheStoreStartsAndAfterItStopsWithoutReachingIt() {
        GuardedFixSessionMessagesStore guarded = notStarted();

        assertThatThrownBy(() -> guarded.find(1, 2, (seqNum, message) -> true))
                .isInstanceOf(FixSessionMessagesStore.StoreException.class)
                .hasMessageContaining("is not started");
        guarded.start();
        guarded.find(1, 2, (seqNum, message) -> true);
        guarded.stop(Deadline.unlimited());
        assertThatThrownBy(() -> guarded.find(1, 2, (seqNum, message) -> true))
                .isInstanceOf(FixSessionMessagesStore.StoreException.class)
                .hasMessageContaining("is not started");

        verify(store, times(1)).find(anyLong(), anyLong(), any());
        assertThat(alertLevel(guarded)).as("not a store failure").isEmpty();
    }

    @Test
    void aStopWaitsForTheFindInProgressBeforeStoppingTheStoreEvenPastItsDeadline() throws Exception {
        when(store.isStarted()).thenReturn(true);
        GuardedFixSessionMessagesStore guarded = guarded(CHECK_INTERVAL);
        assertThat(guarded.isStarted()).isTrue();
        CountDownLatch finding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            finding.countDown();
            release.await();
            return null;
        }).when(store).find(anyLong(), anyLong(), any());
        Thread reader = new Thread(() -> guarded.find(1, 2, (seqNum, message) -> true));
        reader.start();
        finding.await();

        Thread stopper = new Thread(() -> guarded.stop(Deadline.immediate()));
        stopper.start();
        Thread.sleep(BLOCKED_CALL.toMillis());
        verify(store, never()).stop(any());
        assertThatThrownBy(() -> guarded.find(1, 2, (seqNum, message) -> true))
                .as("no new find once stopping").hasMessageContaining("is not started");
        assertThat(guarded.isStarted()).as("stopping, the store underneath not yet").isFalse();

        release.countDown();
        stopper.join();
        reader.join();
        verify(store).stop(any());
    }

    @Test
    void thePendingWritesAreTheWrappedStores() {
        when(store.getPendingWrites()).thenReturn(7L);

        assertThat(guarded(Duration.ofSeconds(1)).getPendingWrites()).isEqualTo(7);
    }

    @Test
    void theStorageIdentityIsTheWrappedStores() {
        when(store.getStorageIdentity()).thenReturn(Optional.of("shared-database"));

        assertThat(guarded(Duration.ofSeconds(1)).getStorageIdentity()).contains("shared-database");
    }
}
