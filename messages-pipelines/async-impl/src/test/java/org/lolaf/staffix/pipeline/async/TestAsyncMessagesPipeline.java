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
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger.LogEvent;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.logging.VoidMessageLogger;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.time.UTCTime;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.batching;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.message;
import static org.mockito.Mockito.when;

/**
 * What reaches the store and the logger for each thing a session does.
 */
class TestAsyncMessagesPipeline {

    private static final com.sun.management.ThreadMXBean THREADS = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final MessageType ORDER = MessageType.of("D", false);
    private static final MessageType HEARTBEAT = MessageType.of("0", true);
    private static final UTCTime RECEIVED_AT = new UTCTime.TimeImpl().from(1_700_000_000L, 123_456_789).asImmutable();

    private PipelineFixture fixture;

    @BeforeEach
    void setup() {
        fixture = new PipelineFixture();
        when(fixture.context.getMessageTypeRegistry().find(ORDER.codeHash())).thenReturn(ORDER);
        when(fixture.context.getMessageTypeRegistry().find(HEARTBEAT.codeHash())).thenReturn(HEARTBEAT);
    }

    @AfterEach
    void shutdown() {
        fixture.close();
    }

    private void assertStored(String... writes) {
        await().untilAsserted(() -> assertThat(fixture.store.resource.writes).containsExactly(writes));
    }

    private void assertLogged(String... writes) {
        await().untilAsserted(() -> assertThat(fixture.logger.resource.writes).containsExactly(writes));
    }

    @Test
    void aSentMessageIsStoredAndLoggedFromOneRecord() {
        fixture.start();

        fixture.pipeline.getOutgoing().beforeWrite(ORDER, 1, message("order"));
        fixture.pipeline.getOutgoing().awaitReplicated();
        assertThat(fixture.pendingStoreWrites()).isZero();
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("order"));

        assertStored("1:order");
        assertLogged("OUT order");
        assertThat(fixture.logger.messageTypes).containsExactly(ORDER);
        assertThat(fixture.pipeline.getSession().getOutgoingSeqNum()).isEqualTo(2);
    }

    @Test
    void aReceivedMessageMovesTheSeqNumAndIsLoggedWithTheTimeItCameAt() {
        fixture.start();

        fixture.pipeline.getIncoming().onHandled(ORDER, 8, RECEIVED_AT, message("order"));

        assertStored("in=8");
        assertLogged("IN order");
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

        assertStored("1:failed", "2:offline", "out=4");
        assertLogged("EVENT after them");
    }

    @Test
    void aTimedMessageIsQueuedWholeBeforeTheSocketWrite() {
        fixture.start();

        fixture.pipeline.getOutgoing().beforeTimedWrite(HEARTBEAT, 1, message("test request"));

        assertStored("out=2");
        assertLogged("OUT test request");
    }

    @Test
    void whatIsOnlyLoggedNeverReachesTheStore() {
        fixture.start();

        fixture.pipeline.getOutgoing().afterResend(ORDER, message("again"));
        fixture.pipeline.getIncoming().log(HEARTBEAT, RECEIVED_AT, message("heartbeat"));
        fixture.pipeline.getIncoming().storeNextIncomingSeqNum(5);

        assertLogged("OUT again", "IN heartbeat");
        assertStored("in=5");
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
        fixture.pipeline.getIncoming().onHandled(ORDER, 50, RECEIVED_AT, message("received"));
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
        fixture.pipeline.getIncoming().onHandled(ORDER, 2, RECEIVED_AT, message("received"));
        fixture.pipeline.getSession().storeNextOutgoingSeqNum(10);
        fixture.pipeline.getOutgoing().afterWrite(HEARTBEAT, 10, message("heartbeat"));
        fixture.pipeline.getSession().resetSequenceNumbers();
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("after reset"));

        assertStored("1:first", "in=2", "out=10", "out=11", "reset", "1:after reset");
        assertLogged("OUT first", "EVENT between", "IN received", "OUT heartbeat", "OUT after reset");
    }

    @Test
    void whatTheStoreFiltersOnlyMovesItsSeqNum() {
        fixture.store.filter = (messageType, message) -> RecordingStore.text(message).equals("secret");
        fixture.start();

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("secret"));
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 2, message("kept"));

        assertStored("out=2", "2:kept");
        assertLogged("OUT secret", "OUT kept");
    }

    @Test
    void whatTheLoggerFiltersIsStoredAllTheSame() {
        when(fixture.context.getLoggerSettings().getMessageFilter())
                .thenReturn((messageType, eventType) -> messageType == ORDER && eventType == LogEventType.OUTGOING_MSG);
        fixture.start();

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("sent"));
        fixture.pipeline.getIncoming().onHandled(ORDER, 2, RECEIVED_AT, message("received"));

        assertStored("1:sent", "in=2");
        assertLogged("IN received");
    }

    @Test
    void aLoggerThatLogsNothingIsHandedNothing() {
        fixture.logger.logging = false;
        fixture.start();

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("sent"));
        fixture.pipeline.getIncoming().onHandled(ORDER, 2, RECEIVED_AT, message("received"));

        assertThat(fixture.pipeline.getSession().isLoggingEvents()).isFalse();
        assertThat(fixture.pipeline.getOutgoing().isLoggingOutgoing()).isFalse();
        assertStored("1:sent", "in=2");
        assertThat(fixture.logger.resource.writes).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theMessageIsLeftAsGiven(boolean direct) {
        fixture.store.filter = (messageType, message) -> RecordingStore.text(message).isEmpty();
        fixture.start();
        ByteBuffer whole = message("...a message...");
        ByteBuffer message = (direct ? ByteBuffer.allocateDirect(whole.remaining()).put(whole) : whole).position(3).limit(12);

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message);
        fixture.pipeline.getIncoming().onHandled(ORDER, 2, RECEIVED_AT, message);

        assertThat(message.position()).isEqualTo(3);
        assertThat(message.limit()).isEqualTo(12);
        assertStored("1:a message", "in=2");
        assertLogged("OUT a message", "IN a message");
    }

    @Test
    void aDirectMessageLargerThanTheBuffersIsReadWhole() {
        fixture.start(fixture.settings().messageByteBufferSize(8).build());
        String large = "x".repeat(100_000);
        ByteBuffer direct = ByteBuffer.allocateDirect(large.length()).put(message(large)).flip();

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, direct);
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 2, message("small"));

        assertStored("1:" + large, "2:small");
        assertLogged("OUT " + large, "OUT small");
    }

    @Test
    void heapBuffersReadTheSame() {
        fixture.start(fixture.settings().messageByteBufferSize(2).useDirectByteBuffer(false).build());

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("order"));

        assertStored("1:order");
        assertLogged("OUT order");
    }

    @Test
    void theParametersOfAnEventKeepTheTypeItsFormatNeeds() {
        fixture.start();

        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "%d of %s, %.1f, %s, %d", 3, "four", 2.5, null, 7L);
        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "100% as is");

        assertLogged("EVENT 3 of four, 2.5, null, 7", "EVENT 100% as is");
    }

    @Test
    void aMessageTypeTheDictionaryLacksIsLoggedWithItsCode() {
        fixture.start();

        fixture.pipeline.getIncoming().log(MessageType.of("U99", false), RECEIVED_AT, message("custom"));

        assertLogged("IN custom");
        assertThat(fixture.logger.messageTypes).singleElement().satisfies(type -> assertThat(type.code()).isEqualTo("U99"));
    }

    @Test
    void batchesKeepTheOrderOfMessagesAndEvents() {
        fixture.start(batching(fixture.settings(), 10).build());

        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("first"));
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 2, message("second"));
        fixture.pipeline.getSession().logEvent(RECEIVED_AT, "between");
        fixture.pipeline.getIncoming().onHandled(ORDER, 2, RECEIVED_AT, message("received"));

        assertLogged("OUT first", "OUT second", "EVENT between", "IN received");
        await().untilAsserted(() -> assertThat(fixture.store.messages).containsOnlyKeys(1L, 2L));
        await().untilAsserted(() -> assertThat(fixture.pendingStoreWrites()).isZero());
        assertThat(fixture.store.getIncomingSeqNum()).isEqualTo(2);
        assertThat(fixture.store.getOutgoingSeqNum()).isEqualTo(3);
        assertThat(fixture.store.batchSizes).isNotEmpty();
        assertThat(fixture.logger.batches).isPositive();
    }

    @Test
    void aLoggedMessageMadeImmutableOutlivesItsRecord() {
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
        fixture.context.setSessionReplication(new IgnoringReplication());
        fixture.start();

        assertNothingAllocatedPerMessage();
    }

    private void assertNothingAllocatedPerMessage() {
        ByteBuffer message = message("8=FIX.4.4|35=D|...");
        Runnable sendAndReceive = () -> {
            fixture.pipeline.getOutgoing().beforeWrite(ORDER, 1, message);
            fixture.pipeline.getOutgoing().awaitReplicated();
            fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message);
            fixture.pipeline.getIncoming().onHandled(ORDER, 2, RECEIVED_AT, message);
        };
        repeat(sendAndReceive, 20_000);

        long fewest = Long.MAX_VALUE;
        for (int attempt = 0; attempt < 3 && fewest > 0; attempt++) {
            long start = allocatedByThisThread();
            long measuringCost = allocatedByThisThread() - start;
            long before = allocatedByThisThread();
            repeat(sendAndReceive, 2_000);
            fewest = Math.min(fewest, allocatedByThisThread() - before - measuringCost);
        }

        assertThat(fewest).isZero();
    }

    private static void repeat(Runnable task, int times) {
        for (int i = 0; i < times; i++) {
            task.run();
        }
    }

    private static long allocatedByThisThread() {
        return THREADS.getThreadAllocatedBytes(Thread.currentThread().getId());
    }

    private static final class IgnoringReplication implements SessionReplication {

        @Override
        public void onStarted(FixSessionMessagesStore store) {
            // nothing replicated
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
        public void resetStored() {
            // nothing replicated
        }

        @Override
        public void awaitReplicated() {
            // nothing to wait for
        }

        @Override
        public void onSessionMeters(FixSessionsMonitoringContext meters) {
            // no meters
        }

        @Override
        public void stop() {
            // nothing to stop
        }
    }
}
