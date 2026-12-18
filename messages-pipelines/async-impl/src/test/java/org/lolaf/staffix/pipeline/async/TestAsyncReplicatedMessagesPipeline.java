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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.mockito.InOrder;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.HEARTBEAT;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.ORDER;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.RECEIVED_AT;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.message;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class TestAsyncReplicatedMessagesPipeline {

    private PipelineFixture fixture;
    private SessionReplication replication;
    private FixSessionMessagesStore replicatedStore;

    @BeforeEach
    void setup() {
        fixture = new PipelineFixture();
        when(fixture.context.getMessageTypeRegistry().find(ORDER.codeHash())).thenReturn(ORDER);
        replication = mock(SessionReplication.class);
        when(replication.getStore()).thenAnswer(made -> {
            replicatedStore = mock(FixSessionMessagesStore.class, delegatesTo(fixture.context.getReadByReplication()));
            return replicatedStore;
        });
        fixture.context.setSessionReplication(replication);
    }

    @AfterEach
    void shutdown() {
        fixture.close();
    }

    private OutgoingMessagesPipeline start(ReplicationMode replicationMode) {
        fixture.context.setReplicationMode(replicationMode);
        fixture.start();
        clearInvocations(replication);
        return fixture.pipeline.getOutgoing();
    }

    @Test
    void asyncReplicationQueuesThenReplicatesOnceTheMessageIsOnTheSocket() {
        OutgoingMessagesPipeline outgoing = start(ReplicationMode.ASYNC);
        List<Boolean> queuedWhenReplicated = new ArrayList<>();
        doAnswer(replicated -> queuedWhenReplicated.add(fixture.pendingStoreWrites() > 0 || fixture.store.messages.containsKey(1L)))
                .when(replication).messageStored(any(), anyLong(), any());

        outgoing.beforeWrite(ORDER, 1, message("order"));
        outgoing.awaitReplicated();
        verifyNoInteractions(replication);
        outgoing.afterWrite(ORDER, 1, message("order"));

        verify(replication).messageStored(ORDER, 1, message("order"));
        verifyNoMoreInteractions(replication);
        assertThat(queuedWhenReplicated).containsExactly(true);
        fixture.assertStored("1:order");
        fixture.assertLogged("OUT order");
    }

    @Test
    void syncReplicationQueuesLogsAndReplicatesEachMessageThenWaitsOnceBeforeTheSocket() {
        OutgoingMessagesPipeline outgoing = start(ReplicationMode.SYNC_RECEIVED);

        outgoing.beforeWrite(ORDER, 1, message("first"));
        outgoing.beforeWrite(ORDER, 2, message("second"));
        outgoing.awaitReplicated();
        fixture.assertLogged("OUT first", "OUT second");
        outgoing.afterWrite(ORDER, 1, message("first"));
        outgoing.afterWrite(ORDER, 2, message("second"));

        InOrder inOrder = inOrder(replication);
        inOrder.verify(replication).messageStored(ORDER, 1, message("first"));
        inOrder.verify(replication).messageStored(ORDER, 2, message("second"));
        inOrder.verify(replication).awaitReplicated();
        verifyNoMoreInteractions(replication);
        fixture.assertStored("1:first", "2:second");
        fixture.assertLogged("OUT first", "OUT second");
    }

    @Test
    void aSyncMessageWhoseWriteFailedIsInTheLogBeforeTheFailure() {
        OutgoingMessagesPipeline outgoing = start(ReplicationMode.SYNC_RECEIVED);

        outgoing.beforeWrite(ORDER, 1, message("order"));
        outgoing.awaitReplicated();
        outgoing.afterFailedWrite(ORDER, 1, message("order"));
        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "write failed");

        verify(replication).messageStored(ORDER, 1, message("order"));
        fixture.assertStored("1:order");
        fixture.assertLogged("OUT order", "EVENT write failed");
    }

    @Test
    void anAsyncMessageWhoseWriteFailedIsStoredAndReplicatedNotLogged() {
        OutgoingMessagesPipeline outgoing = start(ReplicationMode.ASYNC);

        outgoing.afterFailedWrite(ORDER, 1, message("order"));
        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "write failed");

        verify(replication).messageStored(ORDER, 1, message("order"));
        fixture.assertStored("1:order");
        fixture.assertLogged("EVENT write failed");
    }

    @Test
    void withoutAConnectionNeitherWaitsForTheFollower() {
        for (ReplicationMode replicationMode : List.of(ReplicationMode.ASYNC, ReplicationMode.SYNC_RECEIVED)) {
            PipelineFixture previous = fixture;
            fixture = new PipelineFixture();
            fixture.context.setSessionReplication(replication);
            previous.close();
            OutgoingMessagesPipeline outgoing = start(replicationMode);

            outgoing.withoutConnection(ORDER, 1, message("offline"));

            verify(replication).messageStored(ORDER, 1, message("offline"));
            verify(replication, never()).awaitReplicated();
            fixture.assertStored("1:offline");
            assertThat(fixture.logger.resource.writes).isEmpty();
        }
    }

    @Test
    void aTimedSyncMessageIsLoggedAndReplicatedBeforeTheSocketWrite() {
        OutgoingMessagesPipeline outgoing = start(ReplicationMode.SYNC_RECEIVED);

        outgoing.beforeTimedWrite(ORDER, 1, message("test request"));

        InOrder inOrder = inOrder(replication);
        inOrder.verify(replication).messageStored(ORDER, 1, message("test request"));
        inOrder.verify(replication).awaitReplicated();
        fixture.assertStored("1:test request");
        fixture.assertLogged("OUT test request");
    }

    @Test
    void whatTheStoreDoesNotKeepOnlyMovesTheReplicatedSeqNum() {
        OutgoingMessagesPipeline outgoing = start(ReplicationMode.ASYNC);
        fixture.store.filter = (messageType, message) -> message.get() == 'f';

        outgoing.afterWrite(HEARTBEAT, 1, message("heartbeat"));
        outgoing.afterWrite(ORDER, 2, message("filtered"));

        InOrder inOrder = inOrder(replication);
        inOrder.verify(replication).nextOutgoingSeqNumStored(2);
        inOrder.verify(replication).nextOutgoingSeqNumStored(3);
        verifyNoMoreInteractions(replication);
        fixture.assertStored("out=2", "out=3");
    }

    @Test
    void theReplicationGetsTheMessageAsItCameThoughTheStoreFilterReadIt() {
        OutgoingMessagesPipeline outgoing = start(ReplicationMode.ASYNC);
        fixture.store.filter = (messageType, message) -> message.get() == 'f';
        ByteBuffer message = message("order");

        outgoing.afterWrite(ORDER, 1, message);

        verify(replication).messageStored(ORDER, 1, message("order"));
        assertThat(message.position()).isZero();
    }

    @Test
    void aReceivedMessageIsQueuedThenItsSeqNumReplicated() {
        start(ReplicationMode.SYNC_RECEIVED);

        fixture.pipeline.getIncoming().onApplicationMessageHandled(ORDER, 8, RECEIVED_AT, message("order"));
        fixture.pipeline.getIncoming().storeNextIncomingSeqNum(9);
        fixture.pipeline.getIncoming().log(ORDER, RECEIVED_AT, message("garbled"));

        InOrder inOrder = inOrder(replication);
        inOrder.verify(replication).nextIncomingSeqNumStored(8);
        inOrder.verify(replication).nextIncomingSeqNumStored(9);
        verifyNoMoreInteractions(replication);
        fixture.assertStored("in=8", "in=9");
        fixture.assertLogged("IN order", "IN garbled");
    }

    @Test
    void theSessionGoesThroughTheReplicationsStore() {
        start(ReplicationMode.ASYNC);

        fixture.pipeline.getSession().storeNextOutgoingSeqNum(5);
        fixture.pipeline.getSession().resetSequenceNumbers();
        fixture.assertStored("out=5", "reset");
        fixture.stop(Deadline.immediate());

        InOrder inOrder = inOrder(replicatedStore);
        inOrder.verify(replicatedStore).start();
        inOrder.verify(replicatedStore).storeNextOutgoingSeqNum(5);
        inOrder.verify(replicatedStore).resetSequenceNumbers();
        inOrder.verify(replicatedStore).stop(any());
    }

    @Test
    void theReplicationReadsTheStoreOnlyOnceItHasWhatWasQueuedBeforeTheRead() {
        OutgoingMessagesPipeline outgoing = start(ReplicationMode.ASYNC);
        fixture.store.resource.holdNextWrite(false);
        List<Long> snapshot = new ArrayList<>();
        doAnswer(replicated -> {
            new Thread(this::releaseHeldWriteAfterAWhile).start();
            fixture.context.getReadByReplication().find(1, 1, (seqNum, message) -> snapshot.add(seqNum));
            return null;
        }).when(replication).messageStored(any(), anyLong(), any());

        outgoing.afterWrite(ORDER, 1, message("order"));

        assertThat(fixture.context.getReadByReplication()).isSameAs(fixture.context.getGuarded());
        assertThat(snapshot).containsExactly(1L);
    }

    private void releaseHeldWriteAfterAWhile() {
        try {
            fixture.store.resource.awaitHeldWrite();
            Thread.sleep(50);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        fixture.store.resource.releaseHeldWrite();
    }

    @Test
    void aSeqNumTheReplicationMovesOnStartIsQueued() {
        fixture.context.setReplicationMode(ReplicationMode.ASYNC);
        fixture.store.storeNextOutgoingSeqNum(7);
        List<Long> outgoingSeqNumWhenStarted = new ArrayList<>();
        fixture.create(fixture.settings().build());
        FixSessionMessagesStore store = fixture.context.getReadByReplication();
        doAnswer(start -> {
            store.start();
            outgoingSeqNumWhenStarted.add(store.getOutgoingSeqNum());
            store.storeNextOutgoingSeqNum(100);
            return replicatedStore;
        }).when(replicatedStore).start();

        fixture.pipeline.getSession().start();

        assertThat(outgoingSeqNumWhenStarted).containsExactly(7L);
        fixture.assertStored("out=7", "out=100");
        assertThat(fixture.pipeline.getSession().getOutgoingSeqNum()).isEqualTo(100);
    }
}
