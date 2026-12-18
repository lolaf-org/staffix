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

import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger.LogEvent;
import org.lolaf.staffix.api.logging.FixMessagesLogger.Logger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LoggingException;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;

import java.time.Duration;

/**
 * Writes the queue to the session's logger.
 */
final class QueueToLoggerWriter extends QueueToResourceWriter {

    private final Logger logger;
    @Nullable
    private final BatchingLogger batchingLogger;
    private final LoggerReaderSettings settings;
    /**
     * The messages of the batch being written; null when entries are written one by one.
     */
    @Nullable
    private final LogEvent[] batchMessages;

    /**
     * @param loggerSettings null for a session without a logger: its queue is still read, so that its files go
     */
    QueueToLoggerWriter(FixSessionId fixSessionId, SessionQueue queue, QueueReaderThreads threads, LoggerReaderSettings settings,
                        Logger logger, @Nullable FixMessagesLoggerSettings loggerSettings, MessageTypeRegistry messageTypeRegistry) {
        super(fixSessionId, "logger", queue.getLoggerReader(), new QueueEntrySerde.ForLogger(messageTypeRegistry), queue.getLoggerBacklog(), threads,
                settings, logger::isUnderlyingStorageResourceAvailable, logger::getUnderlyingStorageResourceDescription,
                loggerSettings == null ? Duration.ZERO : loggerSettings.getResourceCheckInterval(),
                loggerSettings == null ? FixMessagesLoggerSettings.DEFAULT_ALERT_CLEAR_DELAY : loggerSettings.getAlertClearDelay());
        boolean batching = settings.getEventsBatching() > 0;
        if (batching && loggerSettings != null && !(logger instanceof BatchingLogger)) {
            throw new IllegalArgumentException("The async pipeline of FIX session " + fixSessionId + " writes to its logger in batches, but "
                    + logger.getClass().getName() + " is not a " + BatchingLogger.class.getName());
        }
        this.logger = logger;
        this.batchingLogger = logger instanceof BatchingLogger ? (BatchingLogger) logger : null;
        this.batchMessages = batching ? new LogEvent[settings.getEventsBatching()] : null;
        this.settings = settings;
    }

    /**
     * Starts even with the logger's resource down: the logs stay queued until it is back.
     */
    @Override
    protected void startMe() throws StartStopException {
        countBacklog();
        logger.start();
        if (!isResourceAvailable()) {
            startReadingOnceAvailable();
            return;
        }
        startReading();
        flushPreviousRun(settings.getFlushPendingMessagesOnStartupDelay());
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        stopReading(stopDeadline);
        logger.stop(stopDeadline);
    }

    @Override
    void write(QueueEntry queueEntry) throws LoggingException {
        switch (queueEntry.getLogEventType()) {
            case INCOMING_MSG:
                logger.logIncoming(queueEntry.getLogTime(), queueEntry.getMessageType(), queueEntry.getMessage());
                break;
            case OUTGOING_MSG:
                logger.logOutgoing(queueEntry.getLogTime(), queueEntry.getMessageType(), queueEntry.getMessage());
                break;
            case EVENT:
                logger.logEvent(queueEntry.getLogTime(), queueEntry.getEvent());
                break;
            case EVENT_WITH_PARAMS:
                logger.logEvent(queueEntry.getLogTime(), queueEntry.getEvent(), queueEntry.getEventParams());
                break;
        }
    }

    /**
     * The messages go in batches, cut at each event: an event is logged on its own, and in its place. A session without
     * a logger drops them one by one, its logger taking no batches.
     */
    @Override
    void write(QueueEntry[] entries, int count) throws LoggingException {
        if (batchingLogger == null) {
            for (int i = 0; i < count; i++) {
                write(entries[i]);
            }
            return;
        }
        int messages = 0;
        for (int i = 0; i < count; i++) {
            if (entries[i].getLogEventType().isMessageEvent()) {
                batchMessages[messages++] = entries[i];
            } else {
                writeBatch(messages);
                messages = 0;
                write(entries[i]);
            }
        }
        writeBatch(messages);
    }

    private void writeBatch(int messages) throws LoggingException {
        if (messages > 0) {
            batchingLogger.logEvents(batchMessages, messages);
        }
    }
}
