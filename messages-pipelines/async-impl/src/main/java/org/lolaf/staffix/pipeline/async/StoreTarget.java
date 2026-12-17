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

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore.BatchingFixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore.StoreException;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore.StoreMessagesConsumer;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.stores.core.async.AsyncStoreThreads;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Writes the queue to the session's store.
 */
@Slf4j
final class StoreTarget extends QueueTarget {

    private static final long UNCHANGED = -1;

    private final FixSessionMessagesStore store;
    @Nullable
    private final BatchingFixSessionMessagesStore batchingStore;
    private final TargetBacklog backlog;
    private final StoreReaderSettings settings;
    private final AtomicLong lostMessages;
    /**
     * The messages of the batch being written; null when records are written one by one.
     */
    @Nullable
    private final SentFixMessage[] batchMessages;

    StoreTarget(FixSessionId fixSessionId, SessionQueue queue, AsyncStoreThreads<PipelineRecord> threads, StoreReaderSettings settings,
                FixSessionMessagesStore store, FixMessagesStoreSettings storeSettings) {
        super(fixSessionId, "store", queue.getStoreReader(), new RecordSerde.ForStore(), queue.getStoreBacklog(), threads, settings,
                store::isUnderlyingStorageResourceAvailable, store::getUnderlyingStorageResourceDescription,
                storeSettings.getResourceCheckInterval().isZero() ? FixMessagesStoreSettings.DEFAULT_RESOURCE_CHECK_INTERVAL
                        : storeSettings.getResourceCheckInterval(),
                storeSettings.getAlertClearDelay());
        boolean batching = settings.getEventsBatching() > 0;
        if (batching && !(store instanceof BatchingFixSessionMessagesStore)) {
            throw new IllegalArgumentException("The async pipeline of FIX session " + fixSessionId + " writes to its store in batches, but "
                    + store.getClass().getName() + " is not a " + BatchingFixSessionMessagesStore.class.getName());
        }
        this.store = store;
        this.batchingStore = batching ? (BatchingFixSessionMessagesStore) store : null;
        this.batchMessages = batching ? new SentFixMessage[settings.getEventsBatching()] : null;
        this.backlog = queue.getStoreBacklog();
        this.settings = settings;
        this.lostMessages = new AtomicLong();
    }

    long getLostMessages() {
        return lostMessages.get();
    }

    /**
     * Refuses to start on sequence numbers that a pending write would change.
     */
    @Override
    protected void startMe() throws StartStopException {
        countBacklog();
        if (!isResourceAvailable()) {
            throw new StartStopException("Underlying messages storage resource '" + getResourceDescription()
                    + "' is not available for FIX session " + fixSessionId);
        }
        store.start();
        startReading();
        Duration flushDelay = settings.getFlushPendingMessagesOnStartupDelay();
        flush(flushDelay == null ? null : Deadline.of(flushDelay));
        long pending = backlog.getPending();
        if (pending > 0) {
            stopMe(Deadline.immediate());
            throw new StartStopException("The store of FIX session " + fixSessionId + " still has " + pending
                    + " writes pending from a previous run, refusing to start with stale sequence numbers");
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        flush(stopDeadline);
        stopReading(stopDeadline);
        store.stop(stopDeadline);
    }

    /**
     * Throws rather than read a store that is missing writes: a resend answered from it would gap fill the missing
     * messages, and the peer would never see them.
     */
    void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) {
        awaitWhatWasSentBefore();
        store.find(startSequenceNumber, stopSequenceNumber, consumer);
    }

    /**
     * Not for an empty queue, which a session that keeps sending never has.
     */
    private void awaitWhatWasSentBefore() {
        failFindIfWaitingForResource();
        Duration timeout = settings.getFindWaitForEmptyQueueTimeout();
        long offeredBefore = backlog.getOffered();
        if (timeout == null || backlog.isProcessedUpTo(offeredBefore)) {
            return;
        }
        boolean written = Deadline.of(timeout).waitAsLongAs(() -> !backlog.isProcessedUpTo(offeredBefore) && !isWaitingForResource());
        failFindIfWaitingForResource();
        if (!written) {
            throw new StoreException("The store of FIX session " + fixSessionId + " still has " + backlog.getPending()
                    + " writes pending after waiting " + timeout + ", refusing to read it incomplete");
        }
    }

    private void failFindIfWaitingForResource() {
        if (isWaitingForResource()) {
            throw new StoreException("Underlying messages storage resource '" + getResourceDescription() + "' is down for FIX session "
                    + fixSessionId + ", refusing to read an incomplete store");
        }
    }

    @Override
    void write(PipelineRecord pipelineRecord) {
        switch (pipelineRecord.getKind().getStoreEventType()) {
            case STORE_MESSAGE:
                store.storeMessageSent(pipelineRecord.getSequenceNumber(), pipelineRecord.getMessage());
                break;
            case STORE_INCOMING_SEQ_NUM:
                store.storeNextIncomingSeqNum(pipelineRecord.getSequenceNumber());
                break;
            case STORE_OUTGOING_SEQ_NUM:
                store.storeNextOutgoingSeqNum(pipelineRecord.getSequenceNumber());
                break;
            case RESET_SEQ_NUM:
                reset();
                break;
        }
    }

    /**
     * One write for all of them, the last sequence number of each way winning. A reset is written at once and drops
     * what came before it, which written after would collide with the next messages.
     */
    @Override
    void write(PipelineRecord[] records, int count) {
        int messages = 0;
        long nextIncomingSeqNum = UNCHANGED;
        long nextOutgoingSeqNum = UNCHANGED;
        for (int i = 0; i < count; i++) {
            PipelineRecord pipelineRecord = records[i];
            switch (pipelineRecord.getKind().getStoreEventType()) {
                case STORE_MESSAGE:
                    batchMessages[messages++] = pipelineRecord;
                    nextOutgoingSeqNum = pipelineRecord.getSequenceNumber() + 1;
                    break;
                case STORE_INCOMING_SEQ_NUM:
                    nextIncomingSeqNum = pipelineRecord.getSequenceNumber();
                    break;
                case STORE_OUTGOING_SEQ_NUM:
                    nextOutgoingSeqNum = pipelineRecord.getSequenceNumber();
                    break;
                case RESET_SEQ_NUM:
                    messages = 0;
                    nextIncomingSeqNum = UNCHANGED;
                    nextOutgoingSeqNum = UNCHANGED;
                    reset();
                    break;
            }
        }
        if (messages > 0 || nextIncomingSeqNum != UNCHANGED || nextOutgoingSeqNum != UNCHANGED) {
            batchingStore.storeSentFixMessagesAndSeqNums(batchMessages, messages, nextIncomingSeqNum, nextOutgoingSeqNum);
        }
    }

    private void reset() {
        store.resetSequenceNumbers();
        lostMessages.set(0);
    }

    @Override
    boolean isAlreadyWritten(PipelineRecord pipelineRecord) {
        if (pipelineRecord.getKind() != RecordKind.SENT_MESSAGE) {
            return false;
        }
        AtomicBoolean found = new AtomicBoolean();
        try {
            store.find(pipelineRecord.getSequenceNumber(), pipelineRecord.getSequenceNumber(), (seqNum, message) -> {
                found.set(true);
                return false;
            });
        } catch (Exception ex) {
            log.warn("Unable to tell whether the store of FIX session {} holds message {}", fixSessionId, pipelineRecord.getSequenceNumber(), ex);
        }
        return found.get();
    }

    @Override
    void onLost(PipelineRecord pipelineRecord, Exception failure) {
        lostMessages.incrementAndGet();
        log.error("A {} record of FIX session {} is not stored, it failed alone with the resource up", pipelineRecord.getKind(), fixSessionId,
                failure);
    }
}
