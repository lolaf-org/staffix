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
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.pipeline.SessionPipeline;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore.StoreMessagesConsumer;
import org.lolaf.staffix.api.time.UTCTime;

import java.util.Map;

/**
 * Goes through the queue for what is written, and waits for it before what is read. Starts and stops the queue and both
 * its readers.
 */
final class AsyncSessionPipeline implements SessionPipeline {

    static final String PRETOUCH_MISSED_PAGES = "async.queue.pretouch.missed.pages";

    private final SessionQueue queue;
    private final FixSessionMessagesStore store;
    private final FixMessagesLogger.Logger logger;
    private final QueueToLoggerWriter loggerWriter;

    /**
     * @param store  the queued store, guarded
     * @param logger what the events finally go to, only asked what it logs
     */
    AsyncSessionPipeline(SessionQueue queue, FixSessionMessagesStore store, FixMessagesLogger.Logger logger, QueueToLoggerWriter loggerWriter) {
        this.queue = queue;
        this.store = store;
        this.logger = logger;
        this.loggerWriter = loggerWriter;
    }

    @Override
    public long getIncomingSeqNum() {
        return store.getIncomingSeqNum();
    }

    @Override
    public long getOutgoingSeqNum() {
        return store.getOutgoingSeqNum();
    }

    @Override
    public long takeNextOutgoingSeqNum() {
        return store.getNextOutgoingSeqNum();
    }

    @Override
    public void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) {
        store.storeNextOutgoingSeqNum(nextOutgoingSeqNum);
    }

    @Override
    public void resetSequenceNumbers() {
        store.resetSequenceNumbers();
    }

    @Override
    public void find(long startSeqNum, long stopSeqNum, StoreMessagesConsumer consumer) {
        store.find(startSeqNum, stopSeqNum, consumer);
    }

    @Override
    public boolean isLoggingEvents() {
        return logger.isLoggingEvents();
    }

    @Override
    public void logEvent(UTCTime eventTime, String event) {
        queue.event(eventTime, event, null);
    }

    @Override
    public void logEvent(UTCTime eventTime, String event, Object... params) {
        queue.event(eventTime, event, params);
    }

    @Override
    public void onSessionMeters(FixSessionsMonitoringContext meters) {
        store.onSessionMeters(meters);
        logger.onSessionMeters(meters);
        meters.getCounter(PRETOUCH_MISSED_PAGES, "Pages of the async pipeline's queue its writer reached before the pretouch"
                + " thread, each a page fault on the session thread: a steady rise means pretouchAheadTime is too short.",
                Map.of(), queue::getPretouchMissedPages);
    }

    @Override
    public SessionPipeline start() {
        queue.start();
        try {
            loggerWriter.start();
            store.start();
        } catch (RuntimeException ex) {
            loggerWriter.stop(Deadline.immediate());
            queue.stop();
            throw ex;
        }
        return this;
    }

    /**
     * The store first: a logger that is down would otherwise use up the deadline, and leave writes pending for the next
     * start to wait for.
     */
    @Override
    public SessionPipeline stop(Deadline stopDeadline) {
        try {
            store.stop(stopDeadline);
        } finally {
            try {
                loggerWriter.stop(stopDeadline);
            } finally {
                queue.stop();
            }
        }
        return this;
    }

    @Override
    public boolean isStarted() {
        return store.isStarted();
    }
}
