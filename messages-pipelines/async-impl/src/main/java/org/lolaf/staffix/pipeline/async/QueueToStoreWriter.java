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

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Writes the queue to the session's store.
 */
@Slf4j
final class QueueToStoreWriter extends QueueToResourceWriter {

    private static final long UNCHANGED = -1;

    private final FixSessionMessagesStore store;
    @Nullable
    private final BatchingFixSessionMessagesStore batchingStore;
    private final StoreReaderSettings settings;
    private final AtomicLong lostMessages;
    /**
     * The messages of the batch being written; null when entries are written one by one.
     */
    @Nullable
    private final SentFixMessage[] batchMessages;

    QueueToStoreWriter(FixSessionId fixSessionId, SessionQueue queue, QueueReaderThreads threads, StoreReaderSettings settings,
                       FixSessionMessagesStore store, FixMessagesStoreSettings storeSettings) {
        super(fixSessionId, queue.getStoreReader(), new QueueEntrySerde.ForStore(), queue.getStoreBacklog(), threads, settings.isBatching(),
                settings.getQueueSizeThresholds(), store::isUnderlyingStorageResourceAvailable, store::getUnderlyingStorageResourceDescription,
                storeSettings.getResourceCheckInterval(), storeSettings.getAlertClearDelay());
        if (batching && !(store instanceof BatchingFixSessionMessagesStore)) {
            throw new IllegalArgumentException("The async pipeline of FIX session " + fixSessionId + " writes to its store in batches, but "
                    + store.getClass().getName() + " is not a " + BatchingFixSessionMessagesStore.class.getName());
        }
        if (!batching && store instanceof BatchingFixSessionMessagesStore) {
            log.info("The {} store of FIX session {} can write in batches, but the async pipeline writes to it one message at a time:"
                    + " set eventsBatching on the pipeline's store reader to enable batching", store.getShortName(), fixSessionId);
        }
        this.store = store;
        this.batchingStore = batching ? (BatchingFixSessionMessagesStore) store : null;
        this.batchMessages = batching ? new SentFixMessage[settings.getEventsBatching()] : null;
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
        flushPreviousRun(settings.getFlushPendingMessagesOnStartupDelay());
        long pending = getBacklog().getPending();
        if (pending > 0) {
            stopMe(Deadline.immediate());
            throw new StartStopException("The store of FIX session " + fixSessionId + " still has " + pending
                    + " writes pending from a previous run, refusing to start with stale sequence numbers");
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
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
        TargetBacklog backlog = getBacklog();
        long offeredBefore = backlog.getOffered();
        if (backlog.isProcessedUpTo(offeredBefore)) {
            return;
        }
        boolean written = Deadline.of(settings.getFindWaitTimeout())
                .waitAsLongAs(() -> !backlog.isProcessedUpTo(offeredBefore) && !isWaitingForResource());
        failFindIfWaitingForResource();
        if (!written) {
            throw new StoreException("The store of FIX session " + fixSessionId + " still has " + backlog.getPending()
                    + " writes pending, refusing to read it incomplete");
        }
    }

    private void failFindIfWaitingForResource() {
        if (isWaitingForResource()) {
            throw new StoreException("Underlying messages storage resource '" + getResourceDescription() + "' is down for FIX session "
                    + fixSessionId + ", refusing to read an incomplete store");
        }
    }

    @Override
    void write(QueueEntry queueEntry) {
        switch (queueEntry.getStoreEventType()) {
            case STORE_MESSAGE:
                store.storeMessageSent(queueEntry.getSequenceNumber(), queueEntry.getMessage());
                break;
            case STORE_INCOMING_SEQ_NUM:
                store.storeNextIncomingSeqNum(queueEntry.getSequenceNumber());
                break;
            case STORE_OUTGOING_SEQ_NUM:
                store.storeNextOutgoingSeqNum(queueEntry.getSequenceNumber());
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
    void write(QueueEntry[] entries, int count) {
        int messages = 0;
        long nextIncomingSeqNum = UNCHANGED;
        long nextOutgoingSeqNum = UNCHANGED;
        for (int i = 0; i < count; i++) {
            QueueEntry queueEntry = entries[i];
            switch (queueEntry.getStoreEventType()) {
                case STORE_MESSAGE:
                    batchMessages[messages++] = queueEntry;
                    nextOutgoingSeqNum = queueEntry.getSequenceNumber() + 1;
                    break;
                case STORE_INCOMING_SEQ_NUM:
                    nextIncomingSeqNum = queueEntry.getSequenceNumber();
                    break;
                case STORE_OUTGOING_SEQ_NUM:
                    nextOutgoingSeqNum = queueEntry.getSequenceNumber();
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
    boolean isAlreadyWritten(QueueEntry queueEntry) {
        if (queueEntry.getType() != QueueEntryType.SENT_MESSAGE) {
            return false;
        }
        AtomicBoolean found = new AtomicBoolean();
        try {
            store.find(queueEntry.getSequenceNumber(), queueEntry.getSequenceNumber(), (seqNum, message) -> {
                found.set(true);
                return false;
            });
        } catch (Exception ex) {
            log.warn("Unable to tell whether the store of FIX session {} holds message {}", fixSessionId, queueEntry.getSequenceNumber(), ex);
        }
        return found.get();
    }

    @Override
    void onLost(QueueEntry queueEntry) {
        lostMessages.incrementAndGet();
    }
}
