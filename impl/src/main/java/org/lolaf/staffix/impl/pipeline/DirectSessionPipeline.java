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
package org.lolaf.staffix.impl.pipeline;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.pipeline.SessionPipeline;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore.StoreMessagesConsumer;
import org.lolaf.staffix.api.time.UTCTime;

/**
 * Goes straight to the store and the logger.
 */
@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
final class DirectSessionPipeline implements SessionPipeline {

    private final FixSessionMessagesStore store;
    private final FixMessagesLogger.Logger logger;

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
        try {
            logger.logEvent(eventTime, event);
        } catch (FixMessagesLogger.LoggingException ex) {
            log.warn("Failed to log an event", ex);
        }
    }

    @Override
    public void logEvent(UTCTime eventTime, String event, Object... params) {
        try {
            logger.logEvent(eventTime, event, params);
        } catch (FixMessagesLogger.LoggingException ex) {
            log.warn("Failed to log an event", ex);
        }
    }

    @Override
    public void onSessionMeters(FixSessionsMonitoringContext meters) {
        store.onSessionMeters(meters);
        logger.onSessionMeters(meters);
    }

    @Override
    public SessionPipeline start() {
        logger.start();
        store.start();
        return this;
    }

    @Override
    public SessionPipeline stop(Deadline stopDeadline) {
        try {
            logger.stop(stopDeadline);
        } finally {
            store.stop(stopDeadline);
        }
        return this;
    }

    @Override
    public boolean isStarted() {
        return store.isStarted();
    }
}
