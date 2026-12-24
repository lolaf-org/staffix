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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.executor.IdleStrategyFactory;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger.LogEvent;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.logging.VoidMessageLogger;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.stores.messages.testkit.AllocatedBytes;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.*;
import static org.mockito.Mockito.when;

/**
 * What reaches the store and the logger for each thing a session does.
 */
class TestAsyncMessagesPipeline {

    private PipelineFixture fixture;

    @BeforeEach
    void setup() {
        fixture = new PipelineFixture();
    }

    @AfterEach
    void shutdown() {
        fixture.close();
    }

    @Test
    void aSentMessageIsStoredAndLoggedFromOneEntry() {
        fixture.start();

        fixture.pipeline.getOutgoing().beforeWrite(ORDER, 1, message("order"));
        fixture.pipeline.getOutgoing().awaitReplicated();
        assertThat(fixture.pendingStoreWrites()).isZero();
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("order"));

        fixture.assertStored("1:order");
        fixture.assertLogged("OUT order");
        assertThat(fixture.logger.messageTypes).containsExactly(ORDER);
        assertThat(fixture.pipeline.getSession().getOutgoingSeqNum()).isEqualTo(2);
    }

    @Test
    void aReceivedMessageMovesTheSeqNumAndIsLoggedWithTheTimeItCameAt() {
        fixture.start();

        fixture.pipeline.getIncoming().onApplicationMessageHandled(ORDER, 8, RECEIVED_AT, message("order"));

        fixture.assertStored("in=8");
        fixture.assertLogged("IN order");
        assertThat(fixture.logger.times).singleElement().satisfies(time -> {
            assertThat(time.getEpochSeconds()).isEqualTo(RECEIVED_AT.getEpochSeconds());
            assertThat(time.getNanosOfSecond()).isEqualTo(RECEIVED_AT.getNanosOfSecond());
        });
        assertThat(fixture.pipeline.getSession().getIncomingSeqNum()).isEqualTo(8);
    }

    @Test
    void aMessageThatNeverWentOutIsStoredAndNotLogged() {
        fixture.start();

        fixture.pipeline.getOutgoing().afterFailedWrite(ORDER, 1, message("failed"));
        fixture.pipeline.getOutgoing().withoutConnection(ORDER, 2, message("offline"));
        fixture.pipeline.getOutgoing().withoutConnection(HEARTBEAT, 3, message("heartbeat"));
        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "after them");

        fixture.assertStored("1:failed", "2:offline", "out=4");
        fixture.assertLogged("EVENT after them");
    }

    @Test
    void aTimedMessageIsQueuedWholeBeforeTheSocketWrite() {
        fixture.start();

        fixture.pipeline.getOutgoing().beforeTimedWrite(HEARTBEAT, 1, message("test request"));

        fixture.assertStored("out=2");
        fixture.assertLogged("OUT test request");
    }

    @Test
    void whatIsOnlyLoggedNeverReachesTheStore() {
        fixture.start();

        fixture.pipeline.getOutgoing().afterResend(ORDER, message("again"));
        fixture.pipeline.getIncoming().log(HEARTBEAT, RECEIVED_AT, message("heartbeat"));
        fixture.pipeline.getIncoming().storeNextIncomingSeqNum(5);

        fixture.assertLogged("OUT again", "IN heartbeat");
        fixture.assertStored("in=5");
    }

    @Test
    void aBatchHoldsNoMoreThanItsSize() throws InterruptedException {
        fixture.start(batching(fixture.settings(), 10).build());
        fixture.store.resource.holdNextWrite(false);
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("m1"));
        fixture.store.resource.awaitHeldWrite();

        for (long seqNum = 2; seqNum <= 25; seqNum++) {
            fixture.pipeline.getOutgoing().afterWrite(ORDER, seqNum, message("m" + seqNum));
        }
        fixture.store.resource.releaseHeldWrite();

        await().untilAsserted(() -> assertThat(fixture.store.messages).hasSize(25));
        assertThat(fixture.store.batchSizes).containsExactly(1, 10, 10, 4);
    }

    @Test
    void aBatchEndingInAResetLeavesTheStoreReset() {
        fixture.start(batching(fixture.settings(), 10).build());

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 7, message("seventh"));
        fixture.pipeline.getIncoming().onApplicationMessageHandled(ORDER, 50, RECEIVED_AT, message("received"));
        fixture.pipeline.getSession().resetSequenceNumbers();

        await().untilAsserted(() -> assertThat(fixture.store.resource.writes).endsWith("reset"));
        await().during(Duration.ofMillis(200)).untilAsserted(() -> assertThat(fixture.store.resource.writes).endsWith("reset"));
        assertThat(fixture.store.getOutgoingSeqNum()).isEqualTo(1);
        assertThat(fixture.store.getIncomingSeqNum()).isEqualTo(1);
    }

    @Test
    void everythingReachesBothInTheOrderTheSessionDidIt() {
        fixture.start();

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("first"));
        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "between");
        fixture.pipeline.getIncoming().onApplicationMessageHandled(ORDER, 2, RECEIVED_AT, message("received"));
        fixture.pipeline.getSession().storeNextOutgoingSeqNum(10);
        fixture.pipeline.getOutgoing().afterWrite(HEARTBEAT, 10, message("heartbeat"));
        fixture.pipeline.getSession().resetSequenceNumbers();
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("after reset"));

        fixture.assertStored("1:first", "in=2", "out=10", "out=11", "reset", "1:after reset");
        fixture.assertLogged("OUT first", "EVENT between", "IN received", "OUT heartbeat", "OUT after reset");
    }

    @Test
    void whatTheStoreFiltersOnlyMovesItsSeqNum() {
        fixture.store.filter = (messageType, message) -> RecordingStore.text(message).equals("secret");
        fixture.start();

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("secret"));
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 2, message("kept"));

        fixture.assertStored("out=2", "2:kept");
        fixture.assertLogged("OUT secret", "OUT kept");
    }

    @Test
    void theNamedObjectsMakeTheThreadsAndTuneTheQueue() {
        List<String> configured = new CopyOnWriteArrayList<>();
        ThreadFactory threads = task -> new Thread(task, "named");
        ThreadFactory counting = task -> {
            configured.add("thread");
            return threads.newThread(task);
        };
        QueueConfigurer configurer = (sessionId, queue) -> configured.add("queue " + sessionId.getName());
        IdleStrategyFactory idling = () -> {
            configured.add("idling");
            return new BackoffIdleStrategy();
        };
        fixture.objects = ObjectRegistry.of(Map.of("threads", counting, "configurer", configurer, "idling", idling));

        fixture.start(fixture.settings()
                .threadFactory(ObjectRef.of("threads", ThreadFactory.class))
                .queue(AsyncQueueSettings.builder().directory(fixture.queueDirectory)
                        .builderConfigurer(ObjectRef.of("configurer", QueueConfigurer.class)).build())
                .storeReader(StoreReaderSettings.builder().readerThreadsIdleStrategy(ObjectRef.of("idling", IdleStrategyFactory.class)).build())
                .build());

        assertThat(configured).contains("thread", "queue test").containsOnlyOnce("idling");
    }

    @Test
    void whatTheLoggerFiltersIsStoredAllTheSame() {
        LoggedMessageFilter sentOrders = (messageType, eventType) -> messageType == ORDER && eventType == LogEventType.OUTGOING_MSG;
        fixture.objects = ObjectRegistry.of(Map.of("sent-orders", sentOrders));
        when(fixture.context.getLoggerSettings().getMessageFilter()).thenReturn(ObjectRef.of("sent-orders", LoggedMessageFilter.class));
        fixture.start();

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("sent"));
        fixture.pipeline.getIncoming().onApplicationMessageHandled(ORDER, 2, RECEIVED_AT, message("received"));

        fixture.assertStored("1:sent", "in=2");
        fixture.assertLogged("IN received");
    }

    @Test
    void aLoggerThatLogsNothingIsHandedNoMessage() {
        fixture.logger.logging = false;
        fixture.start();

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("sent"));
        fixture.pipeline.getIncoming().onApplicationMessageHandled(ORDER, 2, RECEIVED_AT, message("received"));

        assertThat(fixture.pipeline.getSession().isLoggingEvents()).isFalse();
        fixture.assertStored("1:sent", "in=2");
        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "after them");
        fixture.assertLogged("EVENT after them");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theMessageIsLeftAsGiven(boolean direct) {
        fixture.store.filter = (messageType, message) -> RecordingStore.text(message).isEmpty();
        fixture.start();
        ByteBuffer whole = message("...a message...");
        ByteBuffer message = (direct ? ByteBuffer.allocateDirect(whole.remaining()).put(whole) : whole).position(3).limit(12);

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message);
        fixture.pipeline.getIncoming().onApplicationMessageHandled(ORDER, 2, RECEIVED_AT, message);

        assertThat(message.position()).isEqualTo(3);
        assertThat(message.limit()).isEqualTo(12);
        fixture.assertStored("1:a message", "in=2");
        fixture.assertLogged("OUT a message", "IN a message");
    }

    @Test
    void aDirectMessageLargerThanTheBuffersIsReadWhole() {
        fixture.start(fixture.settings().messageByteBufferSize(8).build());
        String large = "x".repeat(100_000);
        ByteBuffer direct = ByteBuffer.allocateDirect(large.length()).put(message(large)).flip();

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, direct);
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 2, message("small"));

        fixture.assertStored("1:" + large, "2:small");
        fixture.assertLogged("OUT " + large, "OUT small");
    }

    @Test
    void heapBuffersReadTheSame() {
        fixture.start(fixture.settings().messageByteBufferSize(2).useDirectByteBuffer(false).build());

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("order"));

        fixture.assertStored("1:order");
        fixture.assertLogged("OUT order");
    }

    @Test
    void theParametersOfAnEventKeepTheTypeItsFormatNeeds() {
        fixture.start();

        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "%d of %s, %.1f, %s, %d", 3, "four", 2.5, null, 7L);
        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "100% as is");

        fixture.assertLogged("EVENT 3 of four, 2.5, null, 7", "EVENT 100% as is");
    }

    @Test
    void aMessageTypeTheDictionaryLacksIsLoggedWithItsCode() {
        fixture.start();

        fixture.pipeline.getIncoming().log(MessageType.of("U99", false), RECEIVED_AT, message("custom"));

        fixture.assertLogged("IN custom");
        assertThat(fixture.logger.messageTypes).singleElement().satisfies(type -> assertThat(type.code()).isEqualTo("U99"));
    }

    @Test
    void batchesKeepTheOrderOfMessagesAndEvents() {
        fixture.start(batching(fixture.settings(), 10).build());

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("first"));
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 2, message("second"));
        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "between");
        fixture.pipeline.getIncoming().onApplicationMessageHandled(ORDER, 2, RECEIVED_AT, message("received"));

        fixture.assertLogged("OUT first", "OUT second", "EVENT between", "IN received");
        await().untilAsserted(() -> assertThat(fixture.store.messages).containsOnlyKeys(1L, 2L));
        await().untilAsserted(() -> assertThat(fixture.pendingStoreWrites()).isZero());
        assertThat(fixture.store.getIncomingSeqNum()).isEqualTo(2);
        assertThat(fixture.store.getOutgoingSeqNum()).isEqualTo(3);
        assertThat(fixture.store.batchSizes).isNotEmpty();
        assertThat(fixture.logger.batches).isPositive();
    }

    @Test
    void aLoggedMessageMadeImmutableOutlivesItsEntry() {
        fixture.start(batching(fixture.settings(), 2).build());

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("first"));
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 2, message("other"));
        for (int seqNum = 3; seqNum <= 200; seqNum++) {
            fixture.pipeline.getOutgoing().afterWrite(ORDER, seqNum, message("reuse"));
        }

        await().untilAsserted(() -> assertThat(fixture.logger.immutables).hasSize(200));
        LogEvent first = fixture.logger.immutables.get(0);
        assertThat(RecordingStore.text(first.getMessage())).isEqualTo("first");
        assertThat(first.getMessageType()).isEqualTo(ORDER);
        assertThat(first.getLogEventType()).isEqualTo(LogEventType.OUTGOING_MSG);
        assertThat(RecordingStore.text(fixture.logger.immutables.get(1).getMessage())).isEqualTo("other");
    }

    @Test
    void aSessionWithoutALoggerIsStored() {
        fixture.context.setLogger(VoidMessageLogger.getInstance());
        fixture.context.setLoggerSettings(null);
        fixture.start(batching(fixture.settings(), 10).build());

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("order"));

        await().untilAsserted(() -> assertThat(fixture.store.messages).containsEntry(1L, "order"));
        assertThat(fixture.probes).containsOnlyKeys("async-queue", "async-store-queue", "async-store-resource");
    }

    @Test
    void theSessionsThreadAllocatesNothingPerMessage() {
        fixture.start();

        assertNothingAllocatedPerMessage();
    }

    @Test
    void aSyncReplicatedSessionsThreadAllocatesNothingPerMessage() {
        fixture.context.setReplicationMode(ReplicationMode.SYNC_RECEIVED);
        fixture.context.setSessionReplication(new IgnoringReplication(fixture));
        fixture.start();

        assertNothingAllocatedPerMessage();
    }

    private void assertNothingAllocatedPerMessage() {
        ByteBuffer message = message("8=FIX.4.4|35=D|...");
        Runnable sendAndReceive = () -> {
            fixture.pipeline.getOutgoing().beforeWrite(ORDER, 1, message);
            fixture.pipeline.getOutgoing().awaitReplicated();
            fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message);
            fixture.pipeline.getIncoming().onApplicationMessageHandled(ORDER, 2, RECEIVED_AT, message);
        };

        assertThat(AllocatedBytes.fewestPerMeasure(sendAndReceive, 20_000, 2_000)).isZero();
    }

    private static final class IgnoringReplication implements SessionReplication {

        private final PipelineFixture fixture;

        private IgnoringReplication(PipelineFixture fixture) {
            this.fixture = fixture;
        }

        @Override
        public FixSessionMessagesStore getStore() {
            return fixture.context.getReadByReplication();
        }

        @Override
        public void messageStored(@Nullable MessageType messageType, long outgoingSeqNum, ByteBuffer message) {
            // nothing replicated
        }

        @Override
        public void nextIncomingSeqNumStored(long nextIncomingSeqNum) {
            // nothing replicated
        }

        @Override
        public void nextOutgoingSeqNumStored(long nextOutgoingSeqNum) {
            // nothing replicated
        }

        @Override
        public void awaitReplicated() {
            // nothing to wait for
        }
    }
}
