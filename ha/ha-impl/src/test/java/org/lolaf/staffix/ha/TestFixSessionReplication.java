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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.api.monitoring.Timer;
import org.lolaf.replicos.StreamWriter;
import org.lolaf.replicos.spi.RecordFlag;
import org.lolaf.replicos.testkit.AllocatedBytes;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

@Isolated
class TestFixSessionReplication {

    private static final String MESSAGE = "8=FIX.4.4\u00019=5\u000135=D\u000110=000\u0001";
    private static final MessageType NEW_ORDER = MessageType.of("D", false);

    private static final int MAX_PAYLOAD_LENGTH = 1024;

    private final ReplicatedSessions sessions;
    private final RecordingStreamWriters writers;
    private final FixSessionMessagesStore local;
    private final List<FixSessionMessagesStore> started;

    TestFixSessionReplication() {
        this.writers = new RecordingStreamWriters(MAX_PAYLOAD_LENGTH);
        this.sessions = new ReplicatedSessions(writers::register);
        this.local = mock(FixSessionMessagesStore.class);
        this.started = new ArrayList<>();
    }

    /**
     * As {@link ReplicationFixEngineHa#replication} builds it.
     */
    private FixSessionReplication replication(FixSessionSettings settings, RecordingProbes probes) {
        ReplicatedSession session = sessions.register(settings, local);
        probes.add(HaProbes.sessionProbe(session));
        return new FixSessionReplication(session.getRegistered().writer(), session, Timer.VoidTimer.getInstance(),
                Timer.VoidTimer.getInstance(), started::add);
    }

    private static FixSessionSettings session(String name, FixSessionType type) {
        return FixSessionSettings.builder()
                .fixSessionId(FixSessionId.of(name, FixRegularVersion.VERSION_44, "SENDER", "TARGET"))
                .fixSessionType(type)
                .highAvailability(FixSessionSettings.HaSessionSettings.builder().replicationMode(ReplicationMode.ASYNC).build())
                .build();
    }

    private static FixSessionSettings sync(FixSessionSettings.HaSessionSettings.HaSessionSettingsBuilder<?, ?> highAvailability) {
        return session("main", FixSessionType.INITIATOR).toBuilder()
                .highAvailability(highAvailability.replicationMode(ReplicationMode.SYNC_APPLIED).build())
                .build();
    }

    private static ByteBuffer message() {
        return ByteBuffer.wrap(MESSAGE.getBytes(StandardCharsets.US_ASCII));
    }

    private String nextEvent() {
        return writers.next();
    }

    @Test
    void eachWriteIsLoggedInOrderWithTheSessionsKey() {
        FixSessionReplication replication = replication(session("main", FixSessionType.INITIATOR), new RecordingProbes());

        replication.messageStored(NEW_ORDER, 5, message());
        replication.nextOutgoingSeqNumStored(7);
        replication.nextIncomingSeqNumStored(3);
        replication.resetStored();

        assertThat(nextEvent()).isEqualTo("0 0 5 " + MESSAGE);
        assertThat(nextEvent()).isEqualTo("0 2 7 ");
        assertThat(nextEvent()).isEqualTo("0 1 3 ");
        assertThat(nextEvent()).isEqualTo("0 3 0 ");
        assertThat(writers.getLastFlag()).as("a reset ends a snapshot in progress").isEqualTo(RecordFlag.RESET);
        assertThat(nextEvent()).isEqualTo("none");
    }

    @Test
    void theStartedStoreIsHandedOnBeforeTheSessionWrites() {
        FixSessionMessagesStore sessionStore = mock(FixSessionMessagesStore.class);

        replication(session("main", FixSessionType.INITIATOR), new RecordingProbes()).onStarted(sessionStore);

        assertThat(started).containsExactly(sessionStore);
        assertThat(nextEvent()).isEqualTo("none");
    }

    @Test
    void theMessageIsLeftAsGiven() {
        ByteBuffer message = message();

        replication(session("main", FixSessionType.INITIATOR), new RecordingProbes()).messageStored(NEW_ORDER, 5, message);

        assertThat(message.position()).isZero();
        assertThat(message.limit()).isEqualTo(MESSAGE.length());
        assertThat(nextEvent()).endsWith(MESSAGE);
    }

    @Test
    void aSessionKeepsItsKeyWhenRebuiltAndTwoSessionsNeverShareOne() {
        replication(session("main", FixSessionType.INITIATOR), new RecordingProbes()).nextIncomingSeqNumStored(1);
        replication(session("main", FixSessionType.ACCEPTOR), new RecordingProbes()).nextIncomingSeqNumStored(1);
        replication(session("other", FixSessionType.INITIATOR), new RecordingProbes()).nextIncomingSeqNumStored(1);
        replication(session("main", FixSessionType.INITIATOR), new RecordingProbes()).nextIncomingSeqNumStored(2);

        assertThat(List.of(nextEvent(), nextEvent(), nextEvent(), nextEvent()))
                .containsExactly("0 1 1 ", "1 1 1 ", "2 1 1 ", "0 1 2 ");
    }

    @Test
    void aMessageTooLongForTheLogIsLeftOutAndAlerts() {
        RecordingProbes probes = new RecordingProbes();
        FixSessionReplication replication = replication(session("main", FixSessionType.INITIATOR), probes);

        replication.messageStored(NEW_ORDER, 5, ByteBuffer.allocate(MAX_PAYLOAD_LENGTH + 1));

        assertThat(nextEvent()).isEqualTo("none");
        assertThat(probes.evaluate(HaProbes.REPLICATION)).hasValueSatisfying(alert ->
                assertThat(alert.getMessage()).contains("longer than half the replication log"));
    }

    @Test
    void aMessageOfAnUnencryptedTypeIsLoggedPlaintextAndAnUntypedOneOrAnEventWithoutOneIsNot() {
        FixSessionReplication replication = replication(session("main", FixSessionType.INITIATOR).toBuilder()
                .highAvailability(FixSessionSettings.HaSessionSettings.builder().replicationMode(ReplicationMode.ASYNC)
                        .unencryptedMessageTypes(List.of("D")).build())
                .build(), new RecordingProbes());

        replication.messageStored(NEW_ORDER, 5, message());
        replication.messageStored(null, 6, message());
        replication.nextOutgoingSeqNumStored(8);

        assertThat(nextEvent()).isEqualTo("0 0 5 " + MESSAGE);
        assertThat(writers.getLastFlag()).isEqualTo(RecordFlag.PLAINTEXT);
        assertThat(nextEvent()).isEqualTo("0 0 6 " + MESSAGE);
        assertThat(writers.getLastFlag()).as("untyped").isEqualTo(RecordFlag.NONE);
        assertThat(nextEvent()).isEqualTo("0 2 8 ");
        assertThat(writers.getLastFlag()).isEqualTo(RecordFlag.NONE);
    }

    @Test
    @Timeout(5)
    void aSyncSendWithoutAFollowerInSyncGoesOutAtOnceUnacknowledged() {
        FixSessionReplication replication = replication(sync(FixSessionSettings.HaSessionSettings.builder()), new RecordingProbes());

        replication.awaitReplicated();
        assertThat(sessions.all().get(0).getUnacknowledgedSends()).as("nothing written yet").isZero();

        replication.nextOutgoingSeqNumStored(2);
        replication.awaitReplicated();
        replication.nextOutgoingSeqNumStored(3);
        replication.awaitReplicated();

        assertThat(sessions.all().get(0).getUnacknowledgedSends()).isEqualTo(2);
        assertThat(sessions.all().get(0).isLastSendUnacknowledged()).isTrue();
    }

    @Test
    void anAcknowledgedSyncSendIsNotCountedUnacknowledged() {
        writers.setAck(StreamWriter.Ack.ACKED);
        FixSessionReplication replication = replication(sync(FixSessionSettings.HaSessionSettings.builder()), new RecordingProbes());

        replication.nextOutgoingSeqNumStored(2);
        replication.awaitReplicated();

        assertThat(sessions.all().get(0).getUnacknowledgedSends()).isZero();
        assertThat(sessions.all().get(0).isLastSendUnacknowledged()).isFalse();
    }

    @Test
    void aSyncSendWaitsForTheSessionsQuorum() {
        writers.setAck(StreamWriter.Ack.ACKED);
        FixSessionReplication replication = replication(sync(FixSessionSettings.HaSessionSettings.builder().replicationQuorum(2)),
                new RecordingProbes());

        replication.nextOutgoingSeqNumStored(2);
        replication.awaitReplicated();

        assertThat(writers.getLastQuorum()).isEqualTo(2);
    }

    @Test
    void aStoppedReplicationClosesItsWriter() {
        FixSessionReplication replication = replication(session("main", FixSessionType.INITIATOR), new RecordingProbes());
        assertThat(writers.getOpenWriters()).isEqualTo(1);

        replication.stop();

        assertThat(writers.getOpenWriters()).isZero();
    }

    /**
     * Fewer bytes than writes rather than zero: a one-off may land in the window while the JIT settles, whereas an
     * object per write would cost at least 16 bytes each.
     */
    @Test
    void writesAllocateNothingPerWrite() {
        writers.setRecording(false);
        FixSessionReplication replication = replication(session("main", FixSessionType.INITIATOR), new RecordingProbes());
        ByteBuffer message = message();
        for (int i = 0; i < 20_000; i++) {
            replication.messageStored(NEW_ORDER, i, message);
            replication.nextIncomingSeqNumStored(i);
        }

        long before = AllocatedBytes.ofCurrentThread();
        for (int i = 0; i < 100_000; i++) {
            replication.messageStored(NEW_ORDER, i, message);
            replication.nextIncomingSeqNumStored(i);
        }

        assertThat(AllocatedBytes.ofCurrentThread() - before).isLessThan(200_000);
    }
}
