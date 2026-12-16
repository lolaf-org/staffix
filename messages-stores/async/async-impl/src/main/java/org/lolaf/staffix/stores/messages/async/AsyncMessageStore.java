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
package org.lolaf.staffix.stores.messages.async;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.stores.core.async.*;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

@Slf4j
class AsyncMessageStore extends Startable.SimpleStartable<FixMessagesStore.FixSessionMessagesStore> implements FixMessagesStore.FixSessionMessagesStore {

    static final String PRETOUCH_MISSED_PAGES = "async.store.pretouch.missed.pages";

    private final FixMessagesStore.FixSessionMessagesStore wrappedStore;
    private final FixMessagesStore.BatchingFixSessionMessagesStore batchingWrappedStore;
    private final FixSessionId fixSessionId;
    private final AsyncMessagesStoreSettings asyncMessagesStoreSettings;
    private final AsyncStoreThreads<AsyncStoreEvent> asyncStoreThreads;
    private final Consumer<AsyncStoreEvent> eventsConsumer;
    private final Consumer<AsyncStoreEvent[]> batchingEventsConsumer;
    private final AsyncStoreEventSerde asyncStoreEventSerde;
    private final PersistentQueue<AsyncStoreEvent> messagesQueue;
    private final QueueReader<AsyncStoreEvent> queueReader;
    @Getter
    private final Probe queueSizeProbe;
    private final UnderlyingResourceWatchContext<AsyncStoreEvent> underlyingResourceWatchContext;
    private final FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[] batchedSentFixMessages;
    private final AtomicLong outgoingSequenceNumber;
    private final AtomicLong incomingSequenceNumber;
    private final AtomicLong processedEvents;
    private final AtomicLong lostWrites;
    private volatile boolean retryingFailedWrite;
    /**
     * The batch {@link #collectBatch} gathered, kept in fields so a write allocates nothing; the reader thread only.
     */
    private int batchMessageCount;
    private long batchIncomingSeqNum;
    private long batchOutgoingSeqNum;
    private Exception lastWriteFailure;

    AsyncMessageStore(FixMessagesStore.FixSessionMessagesStore wrappedStore, FixSessionId fixSessionId,
                      AsyncMessagesStoreSettings asyncMessagesStoreSettings, AsyncStoreThreads<AsyncStoreEvent> asyncStoreThreads,
                      AsyncEventInstanceProvider<AsyncStoreEvent> asyncEventInstanceProvider) {
        this.wrappedStore = wrappedStore;
        this.batchingWrappedStore = wrappedStore instanceof FixMessagesStore.BatchingFixSessionMessagesStore
                ? (FixMessagesStore.BatchingFixSessionMessagesStore) wrappedStore : null;
        this.fixSessionId = fixSessionId;
        this.lostWrites = new AtomicLong();
        this.asyncMessagesStoreSettings = asyncMessagesStoreSettings;
        this.asyncStoreThreads = asyncStoreThreads;
        this.eventsConsumer = this::onAsyncStoreEvent;
        this.batchingEventsConsumer = this::onAsyncStoreEvents;
        this.asyncStoreEventSerde = new AsyncStoreEventSerde(asyncEventInstanceProvider);
        this.messagesQueue = new PersistentQueue<>(fixSessionId);
        this.queueReader = messagesQueue.getReader();
        this.queueSizeProbe = QueueSizeEvaluator.probe("async-store-queue", "Messages waiting in the async store queue to be persisted",
                queueReader, asyncMessagesStoreSettings.getAsyncStoreSettings().getQueueSizeThresholdsSettings());
        this.batchedSentFixMessages = isBatchingEnabled()
                ? new FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[asyncMessagesStoreSettings.getAsyncStoreSettings().getEventsBatching()]
                : null;
        this.underlyingResourceWatchContext = new UnderlyingResourceWatchContext<>(wrappedStore::isUnderlyingStorageResourceAvailable, wrappedStore.getClass().getSimpleName(),
                asyncMessagesStoreSettings.getUnderlyingStoreResourceWatchTaskCheckDelay(), () -> unregisterEventsHandlingFromAsyncLoggersThreads(Deadline.immediate()),
                this::onUnderlyingResourceBackUp, "async-store-resource", "Availability of the store the async store persists to");
        outgoingSequenceNumber = new AtomicLong(1);
        incomingSequenceNumber = new AtomicLong(1);
        processedEvents = new AtomicLong();
    }

    private static void release(AsyncStoreEvent[] asyncStoreEvents) {
        for (AsyncStoreEvent e : asyncStoreEvents) {
            if (e == null) {
                break;
            }
            e.release();
        }
    }

    Probe getResourceDownProbe() {
        return underlyingResourceWatchContext.getResourceDownProbe();
    }

    private void onAsyncStoreEvent(AsyncStoreEvent event) {
        try {
            if (writeEvent(event)) {
                retryingFailedWrite = false;
            } else if (failsWithTheResourceUp()) {
                logAlreadyStored(writeFailedAlone(event) ? 1 : 0);
            } else {
                retryLater();
            }
        } finally {
            event.release();
        }
    }

    private void onAsyncStoreEvents(AsyncStoreEvent[] asyncStoreEvents) {
        try {
            if (writeEvents(asyncStoreEvents)) {
                retryingFailedWrite = false;
            } else if (failsWithTheResourceUp()) {
                writeOneByOne(asyncStoreEvents);
            } else {
                retryLater();
            }
        } finally {
            release(asyncStoreEvents);
        }
    }

    /**
     * Whether a write failed again though its resource is up, so waiting will not help. Its first failure says nothing:
     * a write can fail on a connection that died in an outage just ended, while the resource reports up.
     */
    private boolean failsWithTheResourceUp() {
        if (retryingFailedWrite && wrappedStore.isUnderlyingStorageResourceAvailable()) {
            retryingFailedWrite = false;
            return true;
        }
        return false;
    }

    private void writeOneByOne(AsyncStoreEvent[] asyncStoreEvents) {
        int alreadyStored = 0;
        for (AsyncStoreEvent event : asyncStoreEvents) {
            if (event == null) {
                break;
            }
            if (!writeEvent(event) && writeFailedAlone(event)) {
                alreadyStored++;
            }
        }
        logAlreadyStored(alreadyStored);
    }

    private void logAlreadyStored(int writes) {
        if (writes > 0) {
            log.info("{} writes read again for FIX session {} were already stored", writes, fixSessionId);
        }
    }

    /**
     * A write read again after a crash may be one the store already holds, and refuses.
     *
     * @return whether it is one
     */
    private boolean writeFailedAlone(AsyncStoreEvent event) {
        processedEvents.incrementAndGet();
        if (alreadyStored(event)) {
            return true;
        }
        lostWrites.incrementAndGet();
        log.error("A write of FIX session {} is lost, it failed alone with the resource up", fixSessionId, lastWriteFailure);
        return false;
    }

    private boolean alreadyStored(AsyncStoreEvent event) {
        if (!FixMessagesStore.StoreEventType.STORE_MESSAGE.equals(event.getStoreEvent())) {
            return false;
        }
        AtomicBoolean found = new AtomicBoolean();
        try {
            wrappedStore.find(event.getSequenceNumber(), event.getSequenceNumber(), (seqNum, message) -> {
                found.set(true);
                return false;
            });
        } catch (Exception ex) {
            log.warn("Unable to tell whether FIX session {} holds message {}", fixSessionId, event.getSequenceNumber(), ex);
        }
        return found.get();
    }

    /**
     * What failed stays in the queue, on disk, so a stop or a crash until the retry costs nothing.
     */
    private void retryLater() {
        log.warn("Failed to store for FIX session {}, the write stays queued: {}", fixSessionId, lastWriteFailure.toString());
        if (!queueReader.returnPolled()) {
            return;
        }
        retryingFailedWrite = true;
        if (isStarted() && hasInactiveUnderlyingResourceWatchDog()) {
            startUnderlyingResourceWatchdog();
        }
    }

    @Override
    public void onSessionMeters(FixSessionsMonitoringContext meters) {
        wrappedStore.onSessionMeters(meters);
        meters.getCounter(PRETOUCH_MISSED_PAGES, "Pages of the async store's queue its writer reached before the pretouch"
                + " thread, each a page fault on the session thread: a steady rise means pretouchAheadTime is too short.",
                Map.of(), messagesQueue::pretouchMissedPages);
    }

    @Override
    public long getLostWrites() {
        return lostWrites.get();
    }

    private boolean writeEvent(AsyncStoreEvent event) {
        try {
            switch (event.getStoreEvent()) {
                case STORE_MESSAGE:
                    wrappedStore.storeMessageSent(event.getSequenceNumber(), event.getMessage());
                    break;
                case STORE_INCOMING_SEQ_NUM:
                    wrappedStore.storeNextIncomingSeqNum(event.getSequenceNumber());
                    break;
                case STORE_OUTGOING_SEQ_NUM:
                    wrappedStore.storeNextOutgoingSeqNum(event.getSequenceNumber());
                    break;
                case RESET_SEQ_NUM:
                    wrappedStore.resetSequenceNumbers();
                    lostWrites.set(0);
                    break;
            }
            processedEvents.incrementAndGet();
            return true;
        } catch (Exception ex) {
            lastWriteFailure = ex;
            return false;
        }
    }

    private boolean writeEvents(AsyncStoreEvent[] asyncStoreEvents) {
        try {
            int batchSize = collectBatch(asyncStoreEvents);
            if (batchMessageCount > 0 || batchIncomingSeqNum >= 0 || batchOutgoingSeqNum >= 0) {
                batchingWrappedStore.storeSentFixMessagesAndSeqNums(batchedSentFixMessages, batchMessageCount,
                        batchIncomingSeqNum, batchOutgoingSeqNum);
            }
            processedEvents.addAndGet(batchSize);
            return true;
        } catch (Exception ex) {
            lastWriteFailure = ex;
            return false;
        }
    }

    /**
     * Gathers the events into one write, the last seqnum of each kind winning; a reset is written at once, wiping
     * what came before it, which written after would collide with the next messages.
     *
     * @return the events taken
     */
    private int collectBatch(AsyncStoreEvent[] asyncStoreEvents) {
        int batchSize = 0;
        batchMessageCount = 0;
        batchIncomingSeqNum = -1;
        batchOutgoingSeqNum = -1;
        for (AsyncStoreEvent e : asyncStoreEvents) {
            if (e == null) {
                break;
            }
            batchSize++;
            switch (e.getStoreEvent()) {
                case STORE_MESSAGE:
                    batchedSentFixMessages[batchMessageCount++] = e;
                    batchOutgoingSeqNum = e.getSequenceNumber() + 1;
                    break;
                case RESET_SEQ_NUM:
                    batchMessageCount = 0;
                    batchIncomingSeqNum = -1;
                    batchOutgoingSeqNum = -1;
                    wrappedStore.resetSequenceNumbers();
                    lostWrites.set(0);
                    break;
                case STORE_INCOMING_SEQ_NUM:
                    batchIncomingSeqNum = e.getSequenceNumber();
                    break;
                case STORE_OUTGOING_SEQ_NUM:
                    batchOutgoingSeqNum = e.getSequenceNumber();
                    break;
            }
        }
        return batchSize;
    }

    @Override
    protected void startMe() throws StartStopException {
        if (isBatchingEnabled() && batchingWrappedStore == null) {
            throw new IllegalArgumentException("AsyncMessageStore messages batching enabled but target store "
                    + wrappedStore.getClass().getName() + " does not implement interface " + FixMessagesStore.BatchingFixSessionMessagesStore.class.getName());
        }
        // the queue restarts its offers count, from what a previous run left unprocessed
        processedEvents.set(0);
        retryingFailedWrite = false;
        messagesQueue.start(asyncMessagesStoreSettings.getAsyncStoreSettings(), "fix-messages");
        if (wrappedStore.isUnderlyingStorageResourceAvailable()) {
            wrappedStore.start();
            registerEventsHandlingFromAsyncLoggersThreads();
            if (asyncMessagesStoreSettings.getFlushPendingMessagesOnStartupDelay() != null) {
                flushMessagesIfNeeded(Deadline.of(asyncMessagesStoreSettings.getFlushPendingMessagesOnStartupDelay()));
            }
            failStartIfWritesArePending();
            incomingSequenceNumber.set(wrappedStore.getIncomingSeqNum());
            outgoingSequenceNumber.set(wrappedStore.getOutgoingSeqNum());
        } else {
            throw new StartStopException("Underlying messages storage resource '" + wrappedStore.getUnderlyingStorageResourceDescription() + "' is not available for FIX session " + fixSessionId);
        }
    }

    private void failStartIfWritesArePending() throws StartStopException {
        long pendingWrites = getPendingWrites();
        if (pendingWrites > 0) {
            stopMe(Deadline.immediate());
            throw new StartStopException("Async messages store for FIX session " + fixSessionId + " still has " + pendingWrites
                    + " writes pending from a previous run, refusing to start with stale sequence numbers");
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        flushMessagesIfNeeded(stopDeadline);
        // unregistering first lets a write that fails meanwhile start its watchdog before it is stopped below
        if (!unregisterEventsHandlingFromAsyncLoggersThreads(stopDeadline)) {
            log.warn("Async messages store for FIX session {} stops while its reader thread is still writing to it, it will read that write again at its next start", fixSessionId);
        }
        if (underlyingResourceWatchContext.isStarted()) {
            log.warn("AsyncMessageStore shutdown with an underlying resource state active watchdog for FIX session {}", fixSessionId);
            underlyingResourceWatchContext.stop(stopDeadline);
        }

        wrappedStore.stop(stopDeadline);
        messagesQueue.stop();
        log.info("Async messages store for FIX session {} stopped", fixSessionId);
    }

    private boolean unregisterEventsHandlingFromAsyncLoggersThreads(Deadline deadline) {
        return isBatchingEnabled()
                ? asyncStoreThreads.unregisterBatching(batchingEventsConsumer, deadline)
                : asyncStoreThreads.unregister(eventsConsumer, deadline);
    }

    private void onUnderlyingResourceBackUp() {
        if (isStarted()) {
            registerEventsHandlingFromAsyncLoggersThreads();
        }
    }

    private void flushMessagesIfNeeded(Deadline flushDeadline) {
        if (!flushDeadline.isImmediate() && getPendingWrites() > 0) {
            Duration deadlineDuration = flushDeadline.getRemainingTime();
            log.info("Waiting up to {} to flush {} messages for FIX session {}", deadlineDuration, getPendingWrites(), fixSessionId);
            if (flushDeadline.waitAsLongAs(() -> getPendingWrites() > 0)) {
                log.info("All messages flushed for FIX session {}", fixSessionId);
            } else {
                log.warn("Unable to flush all messages for FIX session {} within {}, remaining {}", fixSessionId, deadlineDuration, getPendingWrites());
            }
        }
    }

    private void startUnderlyingResourceWatchdog() {
        if (underlyingResourceWatchContext.isStarted()) {
            log.error("AsyncMessageStore for FIX session {} underlying resource state watchdog is already existing abnormal situation", fixSessionId);
            return;
        }
        log.info("Starting AsyncMessageStore underlying resource state watchdog for FIX session {}", fixSessionId);
        underlyingResourceWatchContext.startWatchDog(wrappedStore.getUnderlyingStorageResourceDescription());
    }

    private void registerEventsHandlingFromAsyncLoggersThreads() {
        if (isBatchingEnabled()) {
            asyncStoreThreads.registerBatching(queueReader, batchingEventsConsumer, asyncStoreEventSerde, AsyncStoreEvent.class);
        } else {
            asyncStoreThreads.register(queueReader, eventsConsumer, asyncStoreEventSerde);
        }
    }

    private boolean isBatchingEnabled() {
        return asyncMessagesStoreSettings.getAsyncStoreSettings().getEventsBatching() > 0;
    }

    boolean hasInactiveUnderlyingResourceWatchDog() {
        return !underlyingResourceWatchContext.isStarted();
    }

    long getQueueOffersCount() {
        return messagesQueue.offersCount();
    }

    long getQueuePollsCount() {
        return queueReader.pollsCount();
    }

    boolean hasEmptyQueue() {
        return queueReader.isEmpty();
    }

    @Override
    public Optional<String> getStorageIdentity() {
        return wrappedStore.getStorageIdentity();
    }

    @Override
    public boolean filter(MessageType messageType, ByteBuffer message) {
        return wrappedStore.filter(messageType, message);
    }

    @Override
    public void resetSequenceNumbers() {
        outgoingSequenceNumber.set(1);
        incomingSequenceNumber.set(1);
        messagesQueue.offer(asyncStoreEventSerde, asyncStoreEventSerde.resetSeqNum());
    }

    @Override
    public long getIncomingSeqNum() {
        // work in memory as we may have delay to store storeNextIncomingSeqNum, which may lead to wrong false sequences detection
        return incomingSequenceNumber.get();
    }

    @Override
    public long getOutgoingSeqNum() {
        // work in memory as we may have delay to store storeOutgoingSeqNum, which may lead to wrong false sequences detection
        return outgoingSequenceNumber.get();
    }

    @Override
    public long getNextOutgoingSeqNum() {
        return outgoingSequenceNumber.getAndIncrement();
    }

    @Override
    public void storeNextIncomingSeqNum(long nextIncomingSeqNum) {
        this.incomingSequenceNumber.set(nextIncomingSeqNum);
        messagesQueue.offer(asyncStoreEventSerde, asyncStoreEventSerde.storeSeqNum(FixMessagesStore.StoreEventType.STORE_INCOMING_SEQ_NUM, nextIncomingSeqNum));
    }

    @Override
    public void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) {
        outgoingSequenceNumber.set(nextOutgoingSeqNum);
        messagesQueue.offer(asyncStoreEventSerde, asyncStoreEventSerde.storeSeqNum(FixMessagesStore.StoreEventType.STORE_OUTGOING_SEQ_NUM, nextOutgoingSeqNum));
    }

    @Override
    public void storeMessageSent(long outgoingSeqNum, ByteBuffer message) {
        outgoingSequenceNumber.set(outgoingSeqNum + 1);
        messagesQueue.offer(asyncStoreEventSerde, asyncStoreEventSerde.storeMessage(outgoingSeqNum, message));
    }

    /**
     * Throws a {@link StoreException} rather than read a wrapped store that is missing writes: a resend answered from
     * it would gap fill the missing messages, and the peer would never see them.
     */
    @Override
    public void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) {
        awaitPendingWritesBeforeFind();
        wrappedStore.find(startSequenceNumber, stopSequenceNumber, consumer);
    }

    /**
     * Waits for the writes offered before the find only: a session that keeps sending never empties the queue.
     */
    private void awaitPendingWritesBeforeFind() {
        failFindIfUnderlyingStoreIsDown();
        Duration timeout = asyncMessagesStoreSettings.getFindWaitForEmptyQueueTimeout();
        long offeredBeforeFind = messagesQueue.offersCount();
        if (timeout == null || processedEvents.get() >= offeredBeforeFind) {
            return;
        }
        boolean written = Deadline.of(timeout).waitAsLongAs(() -> processedEvents.get() < offeredBeforeFind
                && hasInactiveUnderlyingResourceWatchDog());
        failFindIfUnderlyingStoreIsDown();
        if (!written) {
            throw new StoreException("Async messages store for FIX session " + fixSessionId + " still has "
                    + (offeredBeforeFind - processedEvents.get()) + " writes pending after waiting " + timeout
                    + ", refusing to read an incomplete store");
        }
    }

    private void failFindIfUnderlyingStoreIsDown() {
        if (!hasInactiveUnderlyingResourceWatchDog()) {
            throw new StoreException("Underlying messages storage resource '" + wrappedStore.getUnderlyingStorageResourceDescription()
                    + "' is down for FIX session " + fixSessionId + ", refusing to read an incomplete store");
        }
    }

    /**
     * Never negative, though a reader can process an event just before the queue counts its offer.
     */
    @Override
    public long getPendingWrites() {
        return Math.max(0, messagesQueue.offersCount() - processedEvents.get());
    }
}
