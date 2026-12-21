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
package org.lolaf.staffix.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.Startable.State;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class TestSimpleStartable {

    private static final class Recording extends Startable.SimpleStartable<Recording> {

        final List<String> seen = new CopyOnWriteArrayList<>();
        volatile Throwable failStart;
        volatile RuntimeException failStop;
        volatile Runnable duringStart = () -> { };
        volatile Runnable duringStop = () -> { };

        @Override
        protected void startMe() {
            seen.add("startMe " + getState() + " started=" + isStarted());
            duringStart.run();
            seen.add("startMe returns");
            if (failStart instanceof Error) {
                throw (Error) failStart;
            }
            if (failStart != null) {
                throw (RuntimeException) failStart;
            }
        }

        @Override
        protected void stopMe(Deadline stopDeadline) {
            seen.add("stopMe " + getState() + " started=" + isStarted());
            duringStop.run();
            if (failStop != null) {
                throw failStop;
            }
        }
    }

    private final Recording component = new Recording();

    @Test
    void isStartedOnlyOnceStartMeReturnedAndNoLongerOnceStopping() {
        assertThat(component.getState()).isEqualTo(State.STOPPED);

        component.start();
        assertThat(component.getState()).isEqualTo(State.STARTED);
        assertThat(component.isStarted()).isTrue();

        component.stop(Deadline.unlimited());
        assertThat(component.getState()).isEqualTo(State.STOPPED);
        assertThat(component.seen).containsExactly("startMe STARTING started=false", "startMe returns", "stopMe STOPPING started=false");
    }

    @Test
    void aSecondStartOrStopDoesNothing() {
        component.stop(Deadline.unlimited());
        component.start();
        component.start();
        component.stop(Deadline.unlimited());
        component.stop(Deadline.unlimited());

        assertThat(component.seen).hasSize(3);
    }

    static List<Throwable> startFailures() {
        return List.of(new IllegalStateException("no disk"), new NoClassDefFoundError("no jar"));
    }

    @ParameterizedTest
    @MethodSource("startFailures")
    void aFailedStartLeavesItStoppedSoItCanBeRetried(Throwable failure) {
        component.failStart = failure;

        assertThatThrownBy(component::start).isSameAs(failure);
        assertThat(component.getState()).isEqualTo(State.STOPPED);

        component.failStart = null;
        component.start();
        assertThat(component.getState()).isEqualTo(State.STARTED);
    }

    @Test
    void aFailedStopStillEndsStopped() {
        component.start();
        component.failStop = new IllegalStateException("flush failed");

        assertThatThrownBy(() -> component.stop(Deadline.unlimited())).hasMessage("flush failed");
        assertThat(component.getState()).isEqualTo(State.STOPPED);
    }

    @Test
    void aStopDuringStartMeWaitsForItThenStopsIt() throws Exception {
        CountDownLatch release = blockStart();
        CompletableFuture<Recording> started = CompletableFuture.supplyAsync(component::start);
        awaitState(State.STARTING);

        CompletableFuture<Recording> stopped = CompletableFuture.supplyAsync(() -> component.stop(Deadline.unlimited()));
        assertStaysWaiting(stopped);
        release.countDown();

        stopped.get(5, TimeUnit.SECONDS);
        assertThat(started.get(5, TimeUnit.SECONDS).getState()).isEqualTo(State.STOPPED);
        assertThat(component.seen).containsExactly("startMe STARTING started=false", "startMe returns", "stopMe STOPPING started=false");
    }

    @Test
    void aStopWaitingForAStartMeThatFailsReturnsStopped() throws Exception {
        CountDownLatch release = blockStart();
        component.failStart = new IllegalStateException("no disk");
        CompletableFuture<Recording> started = CompletableFuture.supplyAsync(component::start);
        awaitState(State.STARTING);
        CompletableFuture<Recording> stopped = CompletableFuture.supplyAsync(() -> component.stop(Deadline.unlimited()));
        assertStaysWaiting(stopped);
        release.countDown();

        assertThat(started).failsWithin(Duration.ofSeconds(5)).withThrowableThat().withMessageContaining("no disk");
        assertThat(stopped.get(5, TimeUnit.SECONDS).getState()).isEqualTo(State.STOPPED);
        assertThat(component.seen).noneMatch(seen -> seen.startsWith("stopMe"));
    }

    @Test
    void aStartDuringStopMeWaitsForItThenStarts() throws Exception {
        component.start();
        CountDownLatch release = new CountDownLatch(1);
        component.duringStop = () -> awaitQuietly(release);
        CompletableFuture<Recording> stopped = CompletableFuture.supplyAsync(() -> component.stop(Deadline.unlimited()));
        awaitState(State.STOPPING);

        CompletableFuture<Recording> started = CompletableFuture.supplyAsync(component::start);
        assertStaysWaiting(started);
        release.countDown();

        stopped.get(5, TimeUnit.SECONDS);
        assertThat(started.get(5, TimeUnit.SECONDS).getState()).isEqualTo(State.STARTED);
        assertThat(component.seen).endsWith("stopMe STOPPING started=false", "startMe STARTING started=false", "startMe returns");
    }

    @Test
    void aSecondStopWaitsForTheFirst() throws Exception {
        component.start();
        CountDownLatch release = new CountDownLatch(1);
        component.duringStop = () -> awaitQuietly(release);
        CompletableFuture<Recording> first = CompletableFuture.supplyAsync(() -> component.stop(Deadline.unlimited()));
        awaitState(State.STOPPING);

        CompletableFuture<Recording> second = CompletableFuture.supplyAsync(() -> component.stop(Deadline.unlimited()));
        assertStaysWaiting(second);
        release.countDown();

        assertThat(second.get(5, TimeUnit.SECONDS).getState()).isEqualTo(State.STOPPED);
        first.get(5, TimeUnit.SECONDS);
        assertThat(component.seen).filteredOn(seen -> seen.startsWith("stopMe")).hasSize(1);
    }

    private CountDownLatch blockStart() {
        CountDownLatch release = new CountDownLatch(1);
        component.duringStart = () -> awaitQuietly(release);
        return release;
    }

    private static void assertStaysWaiting(CompletableFuture<Recording> call) {
        await().during(Duration.ofMillis(50)).until(() -> !call.isDone());
    }

    private void awaitState(State state) {
        await().atMost(Duration.ofSeconds(5)).until(component::getState, state::equals);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
