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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.monitoring.Timer;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.StoreEventType;
import org.lolaf.replicos.AckWait;
import org.lolaf.replicos.StreamWriter;
import org.lolaf.replicos.spi.RecordFlag;

import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Appends a replicated session's writes to the replication log, in the order the session stored them.
 *
 * <p>Relies on the engine's guarantees: the writes come from the session's thread one at a time, which is what keeps
 * the log in the order the writes were stored and lets one {@link StreamWriter} serve them all. A store event is a
 * record whose content type is its {@link StoreEventType} code, and whose position is its seqnum.
 */
@Slf4j
final class FixSessionReplication implements SessionReplication {

    private final StreamWriter writer;
    private final ReplicatedSession session;
    private final SnapshotStore snapshotStore;
    private final Timer syncReceivedAckLatency;
    private final Timer syncAppliedAckLatency;
    private final Consumer<FixSessionMessagesStore> onStarted;
    @Getter
    private final FixSessionMessagesStore store;
    private Timer sessionSyncAckLatency;
    private long lastAppendedOffset;

    /**
     * @param syncReceivedAckLatency records how long a {@code SYNC_RECEIVED} send waited for the follower's ack, when
     *                               it came; {@code syncAppliedAckLatency} the same for {@code SYNC_APPLIED}
     * @param onStarted              given {@link #getStore()} once started, before the session writes
     */
    FixSessionReplication(StreamWriter writer, ReplicatedSession session, Timer syncReceivedAckLatency, Timer syncAppliedAckLatency,
                          Consumer<FixSessionMessagesStore> onStarted) {
        this.lastAppendedOffset = -1;
        this.writer = writer;
        this.session = session;
        this.snapshotStore = session.getConfig().getSnapshotStore();
        this.syncReceivedAckLatency = syncReceivedAckLatency;
        this.syncAppliedAckLatency = syncAppliedAckLatency;
        this.sessionSyncAckLatency = Timer.VoidTimer.getInstance();
        this.onStarted = onStarted;
        this.store = new ReplicatedStore(snapshotStore.getStore(), this);
    }

    void onStoreStarted() {
        snapshotStore.onStarted();
        onStarted.accept(store);
    }

    @Override
    public void awaitReplicated() {
        ReplicatedSession.Config config = session.getConfig();
        AckWait ackWait = config.getAckWait();
        if (lastAppendedOffset >= 0 && ackWait != null) {
            long startNanos = System.nanoTime();
            StreamWriter.Ack ack = writer.awaitAck(lastAppendedOffset, ackWait);
            if (ack == StreamWriter.Ack.ACKED) {
                long waitedNanos = System.nanoTime() - startNanos;
                Timer engineTimer = config.getReplicationMode() == ReplicationMode.SYNC_RECEIVED ? syncReceivedAckLatency
                        : syncAppliedAckLatency;
                engineTimer.record(waitedNanos, TimeUnit.NANOSECONDS);
                sessionSyncAckLatency.record(waitedNanos, TimeUnit.NANOSECONDS);
            }
            session.recordAck(ack);
        }
    }

    void onSessionMeters(FixSessionsMonitoringContext meters) {
        ReplicatedSession.Config config = session.getConfig();
        if (config.getReplicationMode().isSync() && config.isSyncAckLatencyEnabled()) {
            sessionSyncAckLatency = HaMeters.sessionSyncAckLatency(meters);
        }
    }

    void stop() {
        writer.close();
    }

    void resetStored() {
        snapshotStore.onReset();
        append(StoreEventType.RESET_SEQ_NUM, 0, UnencryptedMessageTypes.NO_MESSAGE_TYPE, null);
    }

    @Override
    public void nextIncomingSeqNumStored(long nextIncomingSeqNum) {
        append(StoreEventType.STORE_INCOMING_SEQ_NUM, nextIncomingSeqNum, UnencryptedMessageTypes.NO_MESSAGE_TYPE, null);
    }

    @Override
    public void nextOutgoingSeqNumStored(long nextOutgoingSeqNum) {
        snapshotStore.onStored(nextOutgoingSeqNum - 1);
        append(StoreEventType.STORE_OUTGOING_SEQ_NUM, nextOutgoingSeqNum, UnencryptedMessageTypes.NO_MESSAGE_TYPE, null);
    }

    @Override
    public void messageStored(@Nullable MessageType messageType, long outgoingSeqNum, ByteBuffer message) {
        snapshotStore.onStored(outgoingSeqNum);
        append(StoreEventType.STORE_MESSAGE, outgoingSeqNum,
                messageType == null ? UnencryptedMessageTypes.NO_MESSAGE_TYPE : messageType.codeHash(), message);
    }

    /**
     * Never throws into the session: an event the log cannot take, a message longer than it holds, is left out. Its
     * follower never gets that message, and a resend of it after a failover is gap filled; the session's next event
     * brings the follower's seqnums back in line.
     */
    private void append(StoreEventType eventType, long sequenceNumber, int messageTypeHash, @Nullable ByteBuffer message) {
        int messageIndex = message == null ? 0 : message.position();
        int messageLength = message == null ? 0 : message.remaining();
        try {
            lastAppendedOffset = writer.append(eventType.getCode(), flag(eventType, messageTypeHash), sequenceNumber,
                    message, messageIndex, messageLength);
        } catch (IllegalArgumentException e) {
            session.recordUnreplicatedEvent();
            log.error("FIX session {} {} {} {} not replicated, its follower will not have it: {}. Raise logCapacity to "
                            + "replicate messages this long", session.getFixSessionType(), session.getFixSessionId(), eventType,
                    sequenceNumber, e.getMessage());
        }
    }

    private RecordFlag flag(StoreEventType eventType, int messageTypeHash) {
        if (eventType == StoreEventType.RESET_SEQ_NUM) {
            return RecordFlag.RESET;
        }
        return session.getConfig().getUnencryptedMessageTypes().isUnencrypted(messageTypeHash)
                ? RecordFlag.PLAINTEXT : RecordFlag.NONE;
    }
}
