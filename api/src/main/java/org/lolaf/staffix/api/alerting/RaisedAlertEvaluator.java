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
package org.lolaf.staffix.api.alerting;

import lombok.NonNull;
import lombok.Value;
import lombok.With;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * An evaluator the application drives itself, for a problem it learns about as it happens (a caught exception, a
 * rejected request) rather than one it can poll.
 *
 * <p>{@link #raise} and {@link #clear} may be called from any thread, the session's included: neither takes a lock, and
 * a clear with nothing raised allocates nothing. Raising again replaces the alert, even with a lower level; the probe
 * keeps its {@code since}. A raise is reported at least once, even when it is cleared or expires before the next
 * evaluation.
 */
public final class RaisedAlertEvaluator implements ProbeEvaluator {

    private static final long NO_EXPIRY = Long.MAX_VALUE;

    private final LongSupplier nanoClock;
    private final AtomicReference<RaisedAlert> raisedAlert;

    public RaisedAlertEvaluator() {
        this(System::nanoTime);
    }

    RaisedAlertEvaluator(LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
        this.raisedAlert = new AtomicReference<>();
    }

    /**
     * Raises an alert that lasts until {@link #clear() cleared} or replaced.
     */
    public void raise(Alert alert) {
        raise(alert, NO_EXPIRY);
    }

    /**
     * Raises an alert that ends on its own after {@code expiry} unless raised again, for a problem the application
     * cannot tell has gone, such as errors that simply stop.
     */
    public void raise(Alert alert, Duration expiry) {
        raise(alert, nanoClock.getAsLong() + expiry.toNanos());
    }

    private void raise(Alert alert, long expiresAtNanos) {
        raisedAlert.set(new RaisedAlert(alert, expiresAtNanos, false, false));
    }

    /**
     * Whether an alert is raised and has not expired. One already cleared is not, even before its raise is reported.
     */
    public boolean isRaised() {
        RaisedAlert current = raisedAlert.get();
        return current != null && !current.isOver(nanoClock.getAsLong());
    }

    @Override
    public boolean clear() {
        raisedAlert.updateAndGet(RaisedAlert::onceCleared);
        return true;
    }

    /**
     * Drops the raised alert and a raise not reported yet.
     */
    @Override
    public void reset() {
        raisedAlert.set(null);
    }

    @Override
    public Optional<Alert> evaluate() {
        long now = nanoClock.getAsLong();
        RaisedAlert evaluated = raisedAlert.getAndUpdate(current -> RaisedAlert.onceEvaluated(current, now));
        return evaluated == null || evaluated.isReported() && evaluated.isOver(now)
                ? Optional.empty() : Optional.of(evaluated.getAlert());
    }

    @Value
    private static class RaisedAlert {

        @NonNull
        Alert alert;
        long expiresAtNanos;
        @With
        boolean cleared;
        @With
        boolean reported;

        static RaisedAlert onceCleared(RaisedAlert current) {
            return current == null || current.reported ? null : current.withCleared(true);
        }

        static RaisedAlert onceEvaluated(RaisedAlert current, long now) {
            return current == null || current.isOver(now) ? null : current.withReported(true);
        }

        boolean isOver(long now) {
            return cleared || expiresAtNanos != NO_EXPIRY && expiresAtNanos - now <= 0;
        }
    }
}
