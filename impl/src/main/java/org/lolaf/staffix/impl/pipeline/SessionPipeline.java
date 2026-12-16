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

import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore.StoreException;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore.StoreMessagesConsumer;
import org.lolaf.staffix.api.time.UTCTime;

/**
 * A session's sequence numbers, stored messages and events. Starting and stopping it starts and stops the store and the
 * logger behind the whole pipeline. Called from the thread that owns the session, except where said otherwise.
 */
public interface SessionPipeline extends Startable<SessionPipeline> {

    /**
     * The MsgSeqNum(34) expected next. Read from memory, from any thread, and never fails.
     */
    long getIncomingSeqNum();

    /**
     * The MsgSeqNum(34) the next message goes out with. Read from memory, from any thread, and never fails.
     */
    long getOutgoingSeqNum();

    /**
     * Returns {@link #getOutgoingSeqNum()} and reserves it for the message being sent. Never fails.
     */
    long takeNextOutgoingSeqNum();

    /**
     * Stores the next outgoing sequence number when no message is sent with it.
     *
     * @param nextOutgoingSeqNum the MsgSeqNum(34) the next message goes out with
     */
    void storeNextOutgoingSeqNum(long nextOutgoingSeqNum);

    /**
     * Sets both sequence numbers back to 1.
     */
    void resetSequenceNumbers();

    /**
     * Reads stored messages back, in ascending order, the ones sent before the call included. Called from the resend
     * thread.
     *
     * @param startSeqNum the first MsgSeqNum(34) to read
     * @param stopSeqNum  the last one
     * @param consumer    given each message, and stops the read by answering false
     * @throws StoreException if the messages cannot be read
     */
    void find(long startSeqNum, long stopSeqNum, StoreMessagesConsumer consumer) throws StoreException;

    /**
     * Whether session events are logged.
     */
    boolean isLoggingEvents();

    /**
     * Logs a session event.
     *
     * @param eventTime when it happened, reused once the call returns
     * @param event     the event
     */
    void logEvent(UTCTime eventTime, String event);

    /**
     * Logs a session event, formatted as {@link String#format(String, Object...)} does.
     *
     * @param eventTime when it happened, reused once the call returns
     * @param event     the event's format
     * @param params    what the format refers to
     */
    void logEvent(UTCTime eventTime, String event, Object... params);

    /**
     * Called each time the session starts, unless it has no monitoring.
     *
     * @param meters the session's meters, tagged with it
     */
    void onSessionMeters(FixSessionsMonitoringContext meters);
}
