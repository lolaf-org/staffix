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

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * What a recording store and logger write to: up or down, refusing some writes, or holding the next one.
 */
class RecordingResource {

    final List<String> writes;
    volatile boolean available;
    /**
     * Whether asking if it is up fails while it is down, as a connection pool may.
     */
    volatile boolean checkFailsWhenDown;
    /**
     * Refused even with the resource up.
     */
    volatile Predicate<String> refused;
    volatile CountDownLatch writeHeld;
    volatile CountDownLatch writeReleased;
    volatile boolean heldWriteFails;
    /**
     * Writes still to fail, each taking the resource down.
     */
    volatile int failuresTakingItDown;

    RecordingResource() {
        this.writes = new CopyOnWriteArrayList<>();
        this.available = true;
        this.refused = write -> false;
    }

    boolean isAvailable() {
        if (!available && checkFailsWhenDown) {
            throw new IllegalStateException("check failed");
        }
        return available;
    }

    void holdNextWrite(boolean thenFail) {
        heldWriteFails = thenFail;
        writeReleased = new CountDownLatch(1);
        writeHeld = new CountDownLatch(1);
    }

    void awaitHeldWrite() throws InterruptedException {
        if (!writeHeld.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError("No write came");
        }
    }

    void releaseHeldWrite() {
        writeReleased.countDown();
    }

    /**
     * Records the writes of one call, all or none.
     */
    void write(List<String> newWrites) {
        CountDownLatch held = writeHeld;
        if (held != null && held.getCount() > 0) {
            held.countDown();
            awaitRelease();
            if (heldWriteFails) {
                throw new IllegalStateException("held write failed");
            }
        }
        if (failuresTakingItDown > 0) {
            failuresTakingItDown--;
            available = false;
            throw new IllegalStateException("resource went down");
        }
        if (!available) {
            throw new IllegalStateException("resource down");
        }
        if (newWrites.stream().anyMatch(refused)) {
            throw new IllegalStateException("refused " + newWrites);
        }
        writes.addAll(newWrites);
    }

    private void awaitRelease() {
        try {
            if (!writeReleased.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Held write never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
