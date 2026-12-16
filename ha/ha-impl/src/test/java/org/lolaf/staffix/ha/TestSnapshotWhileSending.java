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
import org.lolaf.staffix.api.ha.FixEngineHa.ReplicatingStore;
import org.lolaf.staffix.api.ha.LeaderElection.Role;
import org.lolaf.staffix.api.msg.MessageType;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A follower caught up by snapshot while the session sends: once in sync, it holds every message the leader sent.
 */
class TestSnapshotWhileSending extends HaPairFixture {

    private static final MessageType NEW_ORDER = MessageType.of("D", false);
    /**
     * Enough of them that the snapshot goes in several chunks.
     */
    private static final int STORED_BEFORE = 40;
    private static final int MESSAGE_LENGTH = 8_000;

    TestSnapshotWhileSending() {
        super(false);
    }

    /**
     * A message has its seqnum before it is stored, for as long as its write to the socket takes.
     */
    @Test
    void aMessageNumberedButNotStoredYetWhenTheSnapshotReadsUpToItReachesTheFollower() {
        ReadableStore leaderStore = new ReadableStore();
        ReplicatingStore store = a.ha.replicatingStore(MAIN, leaderStore, new RecordingProbes());
        store.start();
        for (int i = 0; i < STORED_BEFORE; i++) {
            send(store, store.getNextOutgoingSeqNum());
        }
        long beingSent = store.getNextOutgoingSeqNum();
        leaderStore.afterReadingUpTo(STORED_BEFORE, () -> send(store, beingSent));

        startPairInSync();
        assertThat(leaderStore.isReadInSeveralChunks()).isTrue();
        long last = store.getNextOutgoingSeqNum();
        send(store, last);

        await().until(() -> seqNumsHeldByTheFollower().contains(last));
        assertThat(seqNumsHeldByTheFollower())
                .containsExactlyElementsOf(LongStream.rangeClosed(1, last).boxed().collect(Collectors.toList()));
    }

    private static void send(ReplicatingStore store, long seqNum) {
        byte[] message = new byte[MESSAGE_LENGTH];
        Arrays.fill(message, (byte) 'x');
        byte[] header = "8=FIX.4.4\u00019=5\u000135=D\u000158=".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(header, 0, message, 0, header.length);
        store.storeMessageSent(NEW_ORDER, seqNum, ByteBuffer.wrap(message));
    }

    private List<Long> seqNumsHeldByTheFollower() {
        return b.engine.store(MAIN).writes.stream().filter(write -> write.startsWith("message "))
                .map(write -> Long.parseLong(write.split(" ", 3)[1])).collect(Collectors.toList());
    }

    /**
     * Counts its seqnums and reads its messages back, as a session's store does. The snapshot reads it on the
     * leader's sender thread.
     */
    private static final class ReadableStore extends RecordingEngine.RecordingStore {

        private final TreeMap<Long, byte[]> messages;
        private long nextOutgoingSeqNum;
        private int reads;
        private long awaitedSeqNum;
        private Runnable onAwaitedSeqNumRead;

        private ReadableStore() {
            this.messages = new TreeMap<>();
            this.nextOutgoingSeqNum = 1;
            this.onAwaitedSeqNumRead = () -> {
            };
        }

        synchronized void afterReadingUpTo(long seqNum, Runnable action) {
            awaitedSeqNum = seqNum;
            onAwaitedSeqNumRead = action;
        }

        synchronized boolean isReadInSeveralChunks() {
            return reads > 1;
        }

        @Override
        public synchronized long getOutgoingSeqNum() {
            return nextOutgoingSeqNum;
        }

        @Override
        public synchronized long getNextOutgoingSeqNum() {
            return nextOutgoingSeqNum++;
        }

        @Override
        public synchronized void storeMessageSent(long outgoingSeqNum, ByteBuffer message) {
            byte[] stored = new byte[message.remaining()];
            message.get(stored);
            messages.put(outgoingSeqNum, stored);
            nextOutgoingSeqNum = outgoingSeqNum + 1;
        }

        @Override
        public synchronized void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) {
            reads++;
            for (Map.Entry<Long, byte[]> message : List.copyOf(messages.subMap(startSequenceNumber, true, stopSequenceNumber, true).entrySet())) {
                if (!consumer.onMessage(message.getKey(), ByteBuffer.wrap(message.getValue()))) {
                    return;
                }
            }
            if (stopSequenceNumber >= awaitedSeqNum) {
                Runnable action = onAwaitedSeqNumRead;
                onAwaitedSeqNumRead = () -> {
                };
                action.run();
            }
        }
    }
}
