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
package org.lolaf.staffix.ha;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.monitoring.Timer;
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.mockito.stubbing.Answer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Over a real replication: a mock of its class would make the allocation test of {@link TestFixSessionReplication} fail,
 * as Mockito instruments a mocked class for the whole JVM.
 */
class TestReplicatedStore {

    private RecordingStreamWriters writers;
    private FixSessionMessagesStore store;
    private List<String> events;
    private FixSessionMessagesStore replicatedStore;

    @BeforeEach
    void setup() {
        writers = new RecordingStreamWriters(1024);
        store = mock(FixSessionMessagesStore.class);
        events = new ArrayList<>();
        ReplicatedSession session = new ReplicatedSessions(writers::register).register(FixSessionSettings.builder()
                .fixSessionId(FixSessionId.of("main", FixRegularVersion.VERSION_44, "SENDER", "TARGET"))
                .fixSessionType(FixSessionType.INITIATOR)
                .highAvailability(HaSessionSettings.builder().replicationMode(ReplicationMode.ASYNC).build())
                .build(), store);
        replicatedStore = new FixSessionReplication(session.getRegistered().writer(), session, Timer.VoidTimer.getInstance(),
                Timer.VoidTimer.getInstance(), started -> events.add("replication started")).getStore();
    }

    /**
     * Records the call with what was replicated before it.
     */
    private Answer<Object> stored(String write) {
        return call -> {
            events.add(write + " stored after " + writers.count() + " replicated");
            return null;
        };
    }

    @Test
    void eachWriteIsReplicatedOnceStored() {
        doAnswer(stored("message")).when(store).storeMessageSent(anyLong(), any());
        doAnswer(stored("incoming")).when(store).storeNextIncomingSeqNum(8);
        doAnswer(stored("outgoing")).when(store).storeNextOutgoingSeqNum(7);
        doAnswer(stored("reset")).when(store).resetSequenceNumbers();

        replicatedStore.storeMessageSent(5, ByteBuffer.wrap("order".getBytes(StandardCharsets.US_ASCII)));
        replicatedStore.storeNextIncomingSeqNum(8);
        replicatedStore.storeNextOutgoingSeqNum(7);
        replicatedStore.resetSequenceNumbers();

        assertThat(events).containsExactly("message stored after 0 replicated", "incoming stored after 1 replicated",
                "outgoing stored after 2 replicated", "reset stored after 3 replicated");
        assertThat(List.of(writers.next(), writers.next(), writers.next(), writers.next(), writers.next()))
                .containsExactly("0 0 5 order", "0 1 8 ", "0 2 7 ", "0 3 0 ", "none");
    }

    @Test
    void theReplicationStartsAfterTheStoreAndStopsBeforeIt() {
        when(store.start()).then(start -> {
            events.add("store started");
            return store;
        });
        when(store.stop(any())).then(stop -> {
            events.add("store stopped with " + writers.getOpenWriters() + " replication open");
            return store;
        });

        assertThat(replicatedStore.start()).isSameAs(replicatedStore);
        assertThat(writers.getOpenWriters()).isEqualTo(1);
        assertThat(replicatedStore.stop(Deadline.immediate())).isSameAs(replicatedStore);

        assertThat(events).containsExactly("store started", "replication started", "store stopped with 0 replication open");
    }

    @Test
    void theStoreGetsTheSessionsMeters() {
        FixSessionsMonitoringContext meters = mock(FixSessionsMonitoringContext.class);

        replicatedStore.onSessionMeters(meters);

        verify(store).onSessionMeters(meters);
    }

    @Test
    void theReplicationGetsTheMessageAsItCameThoughTheStoreConsumedIt() {
        doAnswer(stored -> stored.<ByteBuffer>getArgument(1).clear().position(10)).when(store).storeMessageSent(anyLong(), any());

        replicatedStore.storeMessageSent(5, ByteBuffer.wrap("...order..".getBytes(StandardCharsets.US_ASCII)).position(3).limit(8));

        assertThat(writers.next()).isEqualTo("0 0 5 order");
    }

    @Test
    void whatItDoesNotReplicateComesFromTheStore() {
        when(store.getPendingWrites()).thenReturn(4L);
        when(store.getLostWrites()).thenReturn(2L);
        when(store.getNextOutgoingSeqNum()).thenReturn(9L);

        assertThat(replicatedStore.getPendingWrites()).isEqualTo(4);
        assertThat(replicatedStore.getLostWrites()).isEqualTo(2);
        assertThat(replicatedStore.getNextOutgoingSeqNum()).isEqualTo(9);
    }
}
