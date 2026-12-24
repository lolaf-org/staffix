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
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.stores.FixMessagesStore.BatchingFixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class TestReplicaStore {

    private final ComponentUsageTracker usageTracker;
    private final Object component;
    private final ComponentUsageTracker.Hold componentsHold;

    TestReplicaStore() {
        this.usageTracker = new ComponentUsageTracker();
        this.component = new Object();
        this.componentsHold = usageTracker.newHold("default.session", List.of(component));
    }

    @Test
    void itUsesItsComponentsFromItsStartUntilItHasStopped() {
        FixSessionMessagesStore store = mock(FixSessionMessagesStore.class);
        FixSessionMessagesStore replica = ReplicaStore.of(store, componentsHold, () -> {
        }, () -> {
        });

        replica.start();
        assertThat(usageTracker.retire(component)).containsExactly("default.session");

        when(store.stop(any())).thenThrow(new IllegalStateException("cannot stop"));
        Deadline deadline = Deadline.unlimited();
        assertThatThrownBy(() -> replica.stop(deadline)).hasMessage("cannot stop");
        assertThat(usageTracker.retire(component)).isEmpty();
    }

    @Test
    void itDoesNotStartOnAComponentRemovedSinceItWasOpened() {
        FixSessionMessagesStore store = mock(FixSessionMessagesStore.class);
        FixSessionMessagesStore replica = ReplicaStore.of(store, componentsHold, () -> {
        }, () -> {
        });
        usageTracker.retire(component);

        assertThatThrownBy(replica::start).isInstanceOf(IllegalStateException.class).hasMessageContaining("default.session");
        verify(store, never()).start();
    }

    @Test
    void aStoreThatBatchesKeepsBatchingThroughTheReplicaStore() {
        BatchingFixSessionMessagesStore store = mock(BatchingFixSessionMessagesStore.class);
        SentFixMessage[] messages = new SentFixMessage[2];

        FixSessionMessagesStore replica = ReplicaStore.of(store, componentsHold, () -> {
        }, () -> {
        });
        ((BatchingFixSessionMessagesStore) replica).storeSentFixMessages(messages, 1);
        ((BatchingFixSessionMessagesStore) replica).storeSentFixMessagesAndSeqNums(messages, 1, 5, 6);

        verify(store).storeSentFixMessages(messages, 1);
        verify(store).storeSentFixMessagesAndSeqNums(messages, 1, 5, 6);
    }

    @Test
    void thePendingWritesAreTheWrappedStores() {
        FixSessionMessagesStore store = mock(FixSessionMessagesStore.class);
        BatchingFixSessionMessagesStore batching = mock(BatchingFixSessionMessagesStore.class);
        when(store.getPendingWrites()).thenReturn(7L);
        when(batching.getPendingWrites()).thenReturn(9L);

        assertThat(ReplicaStore.of(store, componentsHold, () -> {
        }, () -> {
        }).getPendingWrites()).isEqualTo(7);
        assertThat(ReplicaStore.of(batching, componentsHold, () -> {
        }, () -> {
        }).getPendingWrites()).isEqualTo(9);
    }

    @Test
    void aStoreThatDoesNotBatchIsNotOfferedAsOneThatDoes() {
        FixSessionMessagesStore replica = ReplicaStore.of(mock(FixSessionMessagesStore.class), componentsHold, () -> {
        }, () -> {
        });

        assertThat(replica).isNotInstanceOf(BatchingFixSessionMessagesStore.class);
    }
}
