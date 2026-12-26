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
package org.lolaf.staffix.impl;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestComponentUsageTracker {

    private final ComponentUsageTracker tracker;
    private final Object component;
    private final AtomicInteger retired;

    TestComponentUsageTracker() {
        this.tracker = new ComponentUsageTracker();
        this.component = new Object();
        this.retired = new AtomicInteger();
    }

    private ComponentUsageTracker.Hold holdBy(String user) {
        return tracker.newHold(user, List.of(component, new Object()));
    }

    @Test
    void anUnusedComponentIsRetiredAtOnce() {
        ComponentUsageTracker.Hold late = holdBy("late");

        tracker.retireOnceUnused(component, retired::incrementAndGet);

        assertThat(retired).hasValue(1);
        assertThatThrownBy(late::acquire).isInstanceOf(IllegalStateException.class).hasMessageContaining("late");
    }

    @Test
    void aUsedComponentIsRetiredOnceWithItsLastHold() {
        ComponentUsageTracker.Hold first = holdBy("first");
        ComponentUsageTracker.Hold second = holdBy("second");
        first.acquire();
        second.acquire();

        tracker.retireOnceUnused(component, retired::incrementAndGet);
        first.release();
        first.release();
        assertThat(retired).hasValue(0);

        second.release();
        second.release();
        assertThat(retired).hasValue(1);
        assertThatThrownBy(first::acquire).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aComponentEqualToARetiredOneIsStillUsable() {
        List<String> old = new ArrayList<>(List.of("same settings"));
        List<String> replacement = new ArrayList<>(old);
        ComponentUsageTracker.Hold hold = tracker.newHold("session", List.of(replacement));

        tracker.retireOnceUnused(old, retired::incrementAndGet);
        hold.acquire();

        assertThat(retired).hasValue(1);
        assertThat(tracker.usersOf(old)).isEmpty();
        assertThat(tracker.usersOf(replacement)).containsExactly("session");
    }

    @Test
    void aComponentWhoseRetirementIsCancelledIsUsableAgain() {
        ComponentUsageTracker.Hold hold = holdBy("session");
        assertThat(tracker.retire(component)).isEmpty();
        assertThatThrownBy(hold::acquire).isInstanceOf(IllegalStateException.class);

        tracker.cancelRetirement(component);
        hold.acquire();

        assertThat(tracker.usersOf(component)).containsExactly("session");
    }

    @Test
    void anotherComponentIsNotConcerned() {
        ComponentUsageTracker.Hold other = tracker.newHold("other", List.of(new Object()));
        ComponentUsageTracker.Hold hold = holdBy("hold");
        other.acquire();
        hold.acquire();
        tracker.retireOnceUnused(component, retired::incrementAndGet);

        other.release();

        assertThat(retired).hasValue(0);
    }
}
