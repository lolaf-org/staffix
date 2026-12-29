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
package org.lolaf.staffix.impl.pipeline;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.pipeline.IncomingMessagesPipeline;
import org.lolaf.staffix.api.pipeline.MessagesPipeline;
import org.lolaf.staffix.api.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.api.pipeline.SessionPipeline;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.time.UTCTime;
import org.mockito.InOrder;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * What each direct pipeline does, in which order. That a session calls it around the socket write is covered by the
 * session's own tests.
 */
class TestDirectMessagesPipeline {

    private static final long SEQ_NUM = 7;

    private FixSessionMessagesStore store;
    private SessionReplication replication;
    private FixSessionMessagesStore replicatedStore;
    private FixMessagesLogger.Logger logger;
    private Clock clock;
    private UTCTime now;
    private MessageType messageType;
    private ByteBuffer message;

    @BeforeEach
    void setup() {
        store = mock(FixSessionMessagesStore.class);
        replicatedStore = mock(FixSessionMessagesStore.class);
        replication = mock(SessionReplication.class);
        when(replication.getStore()).thenReturn(replicatedStore);
        logger = mock(FixMessagesLogger.Logger.class);
        when(logger.isLoggingOutgoing()).thenReturn(true);
        when(logger.isLoggingIncoming()).thenReturn(true);
        now = mock(UTCTime.class);
        clock = mock(Clock.class);
        when(clock.now()).thenReturn(now);
        messageType = mock(MessageType.class);
        when(messageType.isStorable()).thenReturn(true);
        message = ByteBuffer.wrap("...a message...".getBytes()).position(3).limit(12);
    }

    @Test
    void aSentMessageIsStoredThenLoggedOnceWritten() throws Exception {
        OutgoingMessagesPipeline outgoing = DirectMessagesPipeline.notReplicated(store, logger, clock).getOutgoing();

        outgoing.beforeWrite(messageType, SEQ_NUM, message);
        outgoing.awaitReplicated();
        verifyNoInteractions(store, logger);

        outgoing.afterWrite(messageType, SEQ_NUM, message);
        InOrder inOrder = inOrder(store, logger);
        inOrder.verify(store).storeMessageSent(SEQ_NUM, message);
        inOrder.verify(logger).logOutgoing(now, messageType, message);
    }

    @Test
    void anAsyncReplicatedSessionDoesTheSameAndNeverWaits() throws Exception {
        OutgoingMessagesPipeline outgoing = DirectMessagesPipeline.asyncReplicated(store, replication, logger, clock).getOutgoing();

        outgoing.beforeWrite(messageType, SEQ_NUM, message);
        outgoing.awaitReplicated();
        verifyNoInteractions(store, logger);
        verify(replication, only()).getStore();

        outgoing.afterWrite(messageType, SEQ_NUM, message);
        InOrder inOrder = inOrder(store, replication, logger);
        inOrder.verify(store).storeMessageSent(SEQ_NUM, message);
        inOrder.verify(replication).messageStored(messageType, SEQ_NUM, message);
        inOrder.verify(logger).logOutgoing(now, messageType, message);
        verify(replication, never()).awaitReplicated();
    }

    @Test
    void aSyncReplicatedSessionStoresAndWaitsBeforeTheWriteAndLogsAfterIt() throws Exception {
        OutgoingMessagesPipeline outgoing = DirectMessagesPipeline.syncReplicated(store, replication, logger, clock).getOutgoing();

        outgoing.beforeWrite(messageType, SEQ_NUM, message);
        outgoing.beforeWrite(messageType, SEQ_NUM + 1, message);
        outgoing.awaitReplicated();
        InOrder inOrder = inOrder(store, replication);
        inOrder.verify(store).storeMessageSent(SEQ_NUM, message);
        inOrder.verify(replication).messageStored(messageType, SEQ_NUM, message);
        inOrder.verify(replication).messageStored(messageType, SEQ_NUM + 1, message);
        inOrder.verify(replication).awaitReplicated();
        verifyNoInteractions(logger);

        clearInvocations(store, replication);
        outgoing.afterWrite(messageType, SEQ_NUM, message);
        verify(logger).logOutgoing(now, messageType, message);
        verifyNoInteractions(store, replication);
    }

    @Test
    void aMessageWhoseWriteFailedIsStoredOnceAndNeverLogged() throws Exception {
        DirectMessagesPipeline.notReplicated(store, logger, clock).getOutgoing().afterFailedWrite(messageType, SEQ_NUM, message);
        DirectMessagesPipeline.asyncReplicated(store, replication, logger, clock).getOutgoing().afterFailedWrite(messageType, SEQ_NUM + 1, message);
        verify(store).storeMessageSent(SEQ_NUM, message);
        verify(store).storeMessageSent(SEQ_NUM + 1, message);
        verify(replication).messageStored(messageType, SEQ_NUM + 1, message);

        clearInvocations(store, replication);
        DirectMessagesPipeline.syncReplicated(store, replication, logger, clock).getOutgoing().afterFailedWrite(messageType, SEQ_NUM, message);
        verifyNoInteractions(store);
        verify(replication, only()).getStore();
        verify(logger, never()).logOutgoing(any(), any(), any());
    }

    @Test
    void aMessageWithNoConnectionIsStoredWithoutWaitingAndNotLogged() throws Exception {
        DirectMessagesPipeline.notReplicated(store, logger, clock).getOutgoing().withoutConnection(messageType, SEQ_NUM, message);
        DirectMessagesPipeline.asyncReplicated(store, replication, logger, clock).getOutgoing().withoutConnection(messageType, SEQ_NUM + 1, message);
        DirectMessagesPipeline.syncReplicated(store, replication, logger, clock).getOutgoing().withoutConnection(messageType, SEQ_NUM + 2, message);

        verify(store).storeMessageSent(SEQ_NUM, message);
        verify(store).storeMessageSent(SEQ_NUM + 1, message);
        verify(store).storeMessageSent(SEQ_NUM + 2, message);
        verify(replication).messageStored(messageType, SEQ_NUM + 1, message);
        verify(replication).messageStored(messageType, SEQ_NUM + 2, message);
        verify(replication, never()).awaitReplicated();
        verify(logger, never()).logOutgoing(any(), any(), any());
    }

    @Test
    void aTimedMessageIsStoredReplicatedAndLoggedBeforeTheWrite() throws Exception {
        DirectMessagesPipeline.notReplicated(store, logger, clock).getOutgoing().beforeTimedWrite(messageType, SEQ_NUM, message);
        InOrder inOrder = inOrder(store, logger);
        inOrder.verify(store).storeMessageSent(SEQ_NUM, message);
        inOrder.verify(logger).logOutgoing(now, messageType, message);

        clearInvocations(store, logger);
        DirectMessagesPipeline.syncReplicated(store, replication, logger, clock).getOutgoing().beforeTimedWrite(messageType, SEQ_NUM, message);
        inOrder = inOrder(store, replication, logger);
        inOrder.verify(store).storeMessageSent(SEQ_NUM, message);
        inOrder.verify(replication).messageStored(messageType, SEQ_NUM, message);
        inOrder.verify(replication).awaitReplicated();
        inOrder.verify(logger).logOutgoing(now, messageType, message);
    }

    @Test
    void whatAReplicatedSessionWritesBesidesItsMessagesGoesThroughTheReplicationsStore() {
        MessagesPipeline pipeline = DirectMessagesPipeline.asyncReplicated(store, replication, logger, clock);
        SessionPipeline session = pipeline.getSession();
        IncomingMessagesPipeline incoming = pipeline.getIncoming();

        session.start();
        incoming.onApplicationMessageHandled(messageType, SEQ_NUM, now, message);
        session.storeNextOutgoingSeqNum(SEQ_NUM);
        session.resetSequenceNumbers();
        session.stop(Deadline.of(Duration.ofSeconds(1)));

        InOrder inOrder = inOrder(replicatedStore);
        inOrder.verify(replicatedStore).start();
        inOrder.verify(replicatedStore).storeNextIncomingSeqNum(SEQ_NUM);
        inOrder.verify(replicatedStore).storeNextOutgoingSeqNum(SEQ_NUM);
        inOrder.verify(replicatedStore).resetSequenceNumbers();
        inOrder.verify(replicatedStore).stop(any());
        verifyNoInteractions(store);
    }

    @Test
    void aReplicatedMessageThatIsNotStoredMovesTheOutgoingSeqNumThenReplicatesIt() {
        when(messageType.isStorable()).thenReturn(false);

        DirectMessagesPipeline.asyncReplicated(store, replication, logger, clock).getOutgoing().afterWrite(messageType, SEQ_NUM, message);

        InOrder inOrder = inOrder(store, replication);
        inOrder.verify(store).storeNextOutgoingSeqNum(SEQ_NUM + 1);
        inOrder.verify(replication).nextOutgoingSeqNumStored(SEQ_NUM + 1);
        verify(replication, never()).messageStored(any(), anyLong(), any());
    }

    @Test
    void theReplicationGetsTheMessageAsItCameThoughTheStoreConsumedIt() {
        doAnswer(invocation -> consume(invocation.getArgument(1))).when(store).storeMessageSent(anyLong(), any());
        List<Integer> replicatedPositions = new ArrayList<>();
        doAnswer(invocation -> replicatedPositions.add(invocation.<ByteBuffer>getArgument(2).position()))
                .when(replication).messageStored(any(), anyLong(), any());

        DirectMessagesPipeline.asyncReplicated(store, replication, logger, clock).getOutgoing().afterWrite(messageType, SEQ_NUM, message);

        assertThat(replicatedPositions).containsExactly(3);
    }

    @Test
    void aMessageSentAgainIsOnlyLogged() throws Exception {
        DirectMessagesPipeline.notReplicated(store, logger, clock).getOutgoing().afterResend(messageType, message);

        verify(logger).logOutgoing(now, messageType, message);
        verifyNoInteractions(store);
    }

    @Test
    void aMessageThatIsNotStoredStillMovesTheOutgoingSeqNum() {
        OutgoingMessagesPipeline outgoing = DirectMessagesPipeline.notReplicated(store, logger, clock).getOutgoing();

        when(messageType.isStorable()).thenReturn(false);
        outgoing.afterWrite(messageType, SEQ_NUM, message);
        verify(store).storeNextOutgoingSeqNum(SEQ_NUM + 1);

        when(messageType.isStorable()).thenReturn(true);
        when(store.filter(messageType, message)).thenReturn(true);
        outgoing.afterWrite(messageType, SEQ_NUM + 1, message);
        verify(store).storeNextOutgoingSeqNum(SEQ_NUM + 2);
        verify(store, never()).storeMessageSent(anyLong(), any());
    }

    @Test
    void aReceivedMessageHasItsSeqNumStoredThenIsLogged() throws Exception {
        DirectMessagesPipeline.notReplicated(store, logger, clock).getIncoming().onApplicationMessageHandled(messageType, SEQ_NUM, now, message);

        InOrder inOrder = inOrder(store, logger);
        inOrder.verify(store).storeNextIncomingSeqNum(SEQ_NUM);
        inOrder.verify(logger).logIncoming(now, messageType, message);
    }

    @Test
    void whatTheLoggerDoesNotWantIsNotHandedToIt() throws Exception {
        when(logger.isLoggingOutgoing()).thenReturn(false);
        when(logger.isLoggingIncoming()).thenReturn(false);
        MessagesPipeline pipeline = DirectMessagesPipeline.notReplicated(store, logger, clock);

        pipeline.getOutgoing().afterWrite(messageType, SEQ_NUM, message);
        pipeline.getIncoming().onApplicationMessageHandled(messageType, SEQ_NUM, now, message);

        verify(logger, never()).logOutgoing(any(), any(), any());
        verify(logger, never()).logIncoming(any(), any(), any());
        verify(store).storeMessageSent(SEQ_NUM, message);
        verify(store).storeNextIncomingSeqNum(SEQ_NUM);
    }

    @Test
    void theMessageIsLeftAsGivenByAStoreAndALoggerConsumingIt() throws Exception {
        doAnswer(invocation -> consume(invocation.getArgument(1))).when(store).storeMessageSent(anyLong(), any());
        doAnswer(invocation -> consume(invocation.getArgument(2))).when(logger).logOutgoing(any(), any(), any());
        doAnswer(invocation -> consume(invocation.getArgument(2))).when(logger).logIncoming(any(), any(), any());
        when(store.filter(any(), any())).thenAnswer(invocation -> {
            consume(invocation.getArgument(1));
            return false;
        });
        MessagesPipeline pipeline = DirectMessagesPipeline.notReplicated(store, logger, clock);

        pipeline.getOutgoing().afterWrite(messageType, SEQ_NUM, message);
        pipeline.getIncoming().onApplicationMessageHandled(messageType, SEQ_NUM, now, message);

        assertThat(message.position()).isEqualTo(3);
        assertThat(message.limit()).isEqualTo(12);
    }

    private static Void consume(ByteBuffer message) {
        byte[] content = new byte[message.remaining()];
        message.get(content);
        assertThat(new String(content)).isEqualTo("a message");
        message.clear();
        return null;
    }

    @Test
    void aFailingLoggerNeverReachesTheSession() throws Exception {
        doThrow(new FixMessagesLogger.LoggingException()).when(logger).logOutgoing(any(), any(), any());
        doThrow(new FixMessagesLogger.LoggingException()).when(logger).logIncoming(any(), any(), any());
        doThrow(new FixMessagesLogger.LoggingException()).when(logger).logEvent(any(), any());
        MessagesPipeline pipeline = DirectMessagesPipeline.notReplicated(store, logger, clock);

        assertThatCode(() -> {
            pipeline.getOutgoing().afterWrite(messageType, SEQ_NUM, message);
            pipeline.getIncoming().onApplicationMessageHandled(messageType, SEQ_NUM, now, message);
            pipeline.getSession().logEvent(now, "an event");
        }).doesNotThrowAnyException();
    }

    @Test
    void theLoggerStartsBeforeTheStoreAndStopsBeforeIt() {
        SessionPipeline session = DirectMessagesPipeline.notReplicated(store, logger, clock).getSession();
        Deadline deadline = Deadline.of(Duration.ofSeconds(1));

        session.start();
        session.stop(deadline);

        InOrder inOrder = inOrder(store, logger);
        inOrder.verify(logger).start();
        inOrder.verify(store).start();
        inOrder.verify(logger).stop(deadline);
        inOrder.verify(store).stop(deadline);
    }

    @Test
    void theStoreIsStoppedWhenTheLoggerFailsTo() {
        when(logger.stop(any())).thenThrow(new IllegalStateException("cannot flush"));
        SessionPipeline session = DirectMessagesPipeline.notReplicated(store, logger, clock).getSession();

        assertThatThrownBy(() -> session.stop(Deadline.unlimited())).hasMessage("cannot flush");

        verify(store).stop(any());
    }
}
