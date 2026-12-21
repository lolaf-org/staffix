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

import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.stores.FixMessagesStore.BatchingFixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;

/**
 * Keeps what it is given and the order it came in, and consumes the buffers it is given as a real store does.
 */
class RecordingStore implements BatchingFixSessionMessagesStore {

    final RecordingResource resource;
    final NavigableMap<Long, String> messages;
    final List<String> lifecycle;
    volatile BiPredicate<MessageType, ByteBuffer> filter;
    final List<Integer> batchSizes;
    volatile FixSessionsMonitoringContext meters;
    private volatile long incomingSeqNum;
    private volatile long outgoingSeqNum;
    private volatile boolean started;

    RecordingStore(List<String> lifecycle) {
        this.resource = new RecordingResource();
        this.messages = new ConcurrentSkipListMap<>();
        this.batchSizes = new CopyOnWriteArrayList<>();
        this.lifecycle = lifecycle;
        this.filter = (messageType, message) -> false;
        this.incomingSeqNum = 1;
        this.outgoingSeqNum = 1;
    }

    static String text(ByteBuffer message) {
        byte[] bytes = new byte[message.remaining()];
        message.get(bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    @Override
    public void storeMessageSent(long seqNum, ByteBuffer message) {
        String text = text(message);
        resource.write(List.of(seqNum + ":" + text));
        messages.put(seqNum, text);
        outgoingSeqNum = seqNum + 1;
    }

    @Override
    public void storeSentFixMessages(SentFixMessage[] sentFixMessages, int count) {
        List<String> writes = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            texts.add(text(sentFixMessages[i].getMessage()));
            writes.add(sentFixMessages[i].getSequenceNumber() + ":" + texts.get(i));
        }
        resource.write(writes);
        batchSizes.add(count);
        for (int i = 0; i < count; i++) {
            messages.put(sentFixMessages[i].getSequenceNumber(), texts.get(i));
        }
    }

    @Override
    public void storeNextIncomingSeqNum(long nextIncomingSeqNum) {
        resource.write(List.of("in=" + nextIncomingSeqNum));
        incomingSeqNum = nextIncomingSeqNum;
    }

    @Override
    public void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) {
        resource.write(List.of("out=" + nextOutgoingSeqNum));
        outgoingSeqNum = nextOutgoingSeqNum;
    }

    @Override
    public void resetSequenceNumbers() {
        resource.write(List.of("reset"));
        incomingSeqNum = 1;
        outgoingSeqNum = 1;
        messages.clear();
    }

    @Override
    public void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) {
        messages.subMap(startSequenceNumber, true, stopSequenceNumber, true).entrySet().stream()
                .allMatch(stored -> consumer.onMessage(stored.getKey(), ByteBuffer.wrap(stored.getValue().getBytes(StandardCharsets.US_ASCII))));
    }

    @Override
    public boolean filter(MessageType messageType, ByteBuffer message) {
        return filter.test(messageType, message);
    }

    @Override
    public long getIncomingSeqNum() {
        return incomingSeqNum;
    }

    @Override
    public long getOutgoingSeqNum() {
        return outgoingSeqNum;
    }

    @Override
    public long getNextOutgoingSeqNum() {
        throw new UnsupportedOperationException("The pipeline numbers the messages from memory");
    }

    @Override
    public void onSessionMeters(FixSessionsMonitoringContext meters) {
        this.meters = meters;
    }

    @Override
    public boolean isUnderlyingStorageResourceAvailable() {
        return resource.isAvailable();
    }

    @Override
    public String getUnderlyingStorageResourceDescription() {
        return "recording store";
    }

    @Override
    public FixSessionMessagesStore start() {
        lifecycle.add("store started");
        started = true;
        return this;
    }

    @Override
    public FixSessionMessagesStore stop(Deadline stopDeadline) {
        lifecycle.add("store stopped");
        started = false;
        return this;
    }

    @Override
    public boolean isStarted() {
        return started;
    }
}
