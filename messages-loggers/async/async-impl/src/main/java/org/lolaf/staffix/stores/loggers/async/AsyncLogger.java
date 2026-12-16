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
package org.lolaf.staffix.stores.loggers.async;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.stores.core.async.*;
import org.lolaf.staffix.stores.core.async.QueueSizeEvaluator;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

@Slf4j
class AsyncLogger extends Startable.SimpleStartable<FixMessagesLogger.Logger> implements FixMessagesLogger.Logger {

    static final String PRETOUCH_MISSED_PAGES = "async.logger.pretouch.missed.pages";

    private final FixMessagesLogger.Logger wrappedLogger;
    private final FixMessagesLogger.BatchingLogger batchingWrappedLogger;
    private final FixSessionId fixSessionId;
    private final AsyncMessagesLoggerSettings asyncMessagesLoggerSettings;
    private final AsyncStoreThreads<AsyncLogEvent> asyncLoggersThreads;
    private final Consumer<AsyncLogEvent> eventsConsumer;
    private final Consumer<AsyncLogEvent[]> batchingEventsConsumer;
    private final BiPredicate<MessageType, FixMessagesLogger.LogEventType> wrappedLoggerMessageFilter;
    private final FixMessagesLogger.BatchingLogger.LogEvent[] batchedMessages;
    private final AsyncLogEventSerde asyncLogEventSerde;
    private final PersistentQueue<AsyncLogEvent> messagesQueue;
    private final QueueReader<AsyncLogEvent> queueReader;
    @Getter
    private final Probe queueSizeProbe;
    private final UnderlyingResourceWatchContext<AsyncLogEvent> underlyingResourceWatchContext;

    AsyncLogger(FixMessagesLogger.Logger wrappedLogger, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry,
                AsyncMessagesLoggerSettings asyncMessagesLoggerSettings, AsyncStoreThreads<AsyncLogEvent> asyncLoggersThreads,
                AsyncEventInstanceProvider<AsyncLogEvent> asyncEventInstanceProvider) {
        this.wrappedLogger = wrappedLogger;
        this.batchingWrappedLogger = wrappedLogger instanceof FixMessagesLogger.BatchingLogger ? (FixMessagesLogger.BatchingLogger) wrappedLogger : null;
        this.fixSessionId = fixSessionId;
        this.asyncMessagesLoggerSettings = asyncMessagesLoggerSettings;
        this.asyncLoggersThreads = asyncLoggersThreads;
        this.eventsConsumer = this::onAsyncLogEvent;
        this.batchingEventsConsumer = this::onAsyncLogEvents;
        this.wrappedLoggerMessageFilter = asyncMessagesLoggerSettings.getWrappedLoggerSettings().getMessageFilter();
        this.batchedMessages = isBatchingEnabled()
                ? new FixMessagesLogger.BatchingLogger.LogEvent[asyncMessagesLoggerSettings.getAsyncStoreSettings().getEventsBatching()]
                : null;
        this.asyncLogEventSerde = new AsyncLogEventSerde(messageTypeRegistry, asyncEventInstanceProvider);
        this.messagesQueue = new PersistentQueue<>(fixSessionId);
        this.queueReader = messagesQueue.getReader();
        this.queueSizeProbe = QueueSizeEvaluator.probe("async-logger-queue", "Messages waiting in the async logger queue to be logged",
                queueReader, asyncMessagesLoggerSettings.getAsyncStoreSettings().getQueueSizeThresholdsSettings());
        this.underlyingResourceWatchContext = new UnderlyingResourceWatchContext<>(this::replayAsyncLogEvents,
                this::replayAsyncLogEvent, wrappedLogger::isUnderlyingStorageResourceAvailable, wrappedLogger.getClass().getSimpleName(),
                asyncMessagesLoggerSettings.getUnderlyingLoggerResourceWatchTaskCheckDelay(), () -> unregisterEventsHandlingFromAsyncLoggersThreads(Deadline.immediate()),
                this::onUnderlyingResourceBackUp,
                "async-logger-resource", "Availability of the logger the async logger writes to");
    }

    Probe getResourceDownProbe() {
        return underlyingResourceWatchContext.getResourceDownProbe();
    }

    @Override
    public void onSessionMeters(FixSessionsMonitoringContext meters) {
        wrappedLogger.onSessionMeters(meters);
        meters.getCounter(PRETOUCH_MISSED_PAGES, "Pages of the async logger's queue its writer reached before the pretouch"
                + " thread, each a page fault on the session thread: a steady rise means pretouchAheadTime is too short.",
                Map.of(), messagesQueue::pretouchMissedPages);
    }

    @Override
    public boolean isLoggingEvents() {
        return wrappedLogger.isLoggingEvents();
    }

    @Override
    public boolean isLoggingOutgoing() {
        return wrappedLogger.isLoggingOutgoing();
    }

    @Override
    public boolean isLoggingIncoming() {
        return wrappedLogger.isLoggingIncoming();
    }

    @Override
    protected void startMe() throws StartStopException {
        if (isBatchingEnabled() && batchingWrappedLogger == null) {
            throw new IllegalArgumentException("AsyncLogger messages batching enabled but target logger "
                    + wrappedLogger.getClass().getName() + " does not implement interface " + FixMessagesLogger.BatchingLogger.class.getName());
        }
        messagesQueue.start(asyncMessagesLoggerSettings.getAsyncStoreSettings(), "logs");
        wrappedLogger.start();
        if (wrappedLogger.isUnderlyingStorageResourceAvailable()) {
            registerEventsHandlingFromAsyncLoggersThreads();
            flushMessageOnStartupIfNeeded();
        } else {
            startUnderlyingResourceWatchdog(null, null);
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        if (!stopDeadline.isImmediate() && !queueReader.isEmpty()) {
            log.info("Waiting up to {} to flush {} logs for FIX session {}", stopDeadline.getRemainingTime(), queueReader.getSize(), fixSessionId);
            if (!stopDeadline.waitAsLongAs(() -> !queueReader.isEmpty())) {
                log.warn("Unable to flush AsyncLogger queue within given deadline for FIX session {}", fixSessionId);
            }
        }
        // unregistering first lets a write that fails meanwhile start its watchdog before it is stopped below
        if (!unregisterEventsHandlingFromAsyncLoggersThreads(stopDeadline)) {
            log.warn("Async logger for FIX session {} stops while its reader thread is still writing to it, a write it fails will be lost", fixSessionId);
        }
        if (underlyingResourceWatchContext.isStarted()) {
            log.warn("AsyncLogger shutdown with an logger underlying resource state active watchdog for FIX session {}", fixSessionId);
            underlyingResourceWatchContext.stop(stopDeadline);
        }

        wrappedLogger.stop(stopDeadline);
        messagesQueue.stop();
        log.info("Async logger store for FIX session {} stopped", fixSessionId);
    }

    private boolean unregisterEventsHandlingFromAsyncLoggersThreads(Deadline deadline) {
        return isBatchingEnabled()
                ? asyncLoggersThreads.unregisterBatching(batchingEventsConsumer, deadline)
                : asyncLoggersThreads.unregister(eventsConsumer, deadline);
    }

    private void onUnderlyingResourceBackUp() {
        if (isStarted()) {
            registerEventsHandlingFromAsyncLoggersThreads();
        }
    }

    private void flushMessageOnStartupIfNeeded() {
        Duration flushMessageDuration = asyncMessagesLoggerSettings.getFlushPendingMessagesOnStartupDelay();
        if (flushMessageDuration != null && !queueReader.isEmpty()) {
            log.info("Waiting up to {} to flush {} logs for FIX session {}", flushMessageDuration, queueReader.getSize(), fixSessionId);
            if (Deadline.of(flushMessageDuration).waitAsLongAs(() -> !queueReader.isEmpty())) {
                log.info("All logs flushed for FIX session {}", fixSessionId);
            } else {
                log.info("Unable to flush all logs for FIX session {} within {}, remaining {}", fixSessionId, flushMessageDuration, queueReader.getSize());
            }
        }
    }

    private void startUnderlyingResourceWatchdog(AsyncLogEvent[] asyncLogEventsToReplay, AsyncLogEvent asyncLogEventToReplay) {
        if (underlyingResourceWatchContext.isStarted()) {
            log.error("AsyncLogger logger for FIX session {} underlying resource state watchdog is already existing abnormal situation", fixSessionId);
            return;
        }
        log.info("Starting AsyncLogger logger underlying resource state watchdog for FIX session {}", fixSessionId);
        underlyingResourceWatchContext.startWatchDog(asyncLogEventsToReplay, asyncLogEventToReplay, wrappedLogger.getUnderlyingStorageResourceDescription());
    }

    private void registerEventsHandlingFromAsyncLoggersThreads() {
        if (isBatchingEnabled()) {
            asyncLoggersThreads.registerBatching(queueReader, batchingEventsConsumer, asyncLogEventSerde, AsyncLogEvent.class);
        } else {
            asyncLoggersThreads.register(queueReader, eventsConsumer, asyncLogEventSerde);
        }
    }

    private boolean isBatchingEnabled() {
        return asyncMessagesLoggerSettings.getAsyncStoreSettings().getEventsBatching() > 0;
    }

    boolean hasInactiveUnderlyingResourceWatchDog() {
        return !underlyingResourceWatchContext.isStarted();
    }

    private void onAsyncLogEvent(AsyncLogEvent asyncLogEvent) {
        try {
            if (!writeEvent(asyncLogEvent)) {
                keepForReplay(null, asyncLogEvent);
            }
        } finally {
            asyncLogEvent.release();
        }
    }

    private void onAsyncLogEvents(AsyncLogEvent[] asyncLogEvents) {
        try {
            if (!writeEvents(asyncLogEvents)) {
                keepForReplay(asyncLogEvents, null);
            }
        } finally {
            release(asyncLogEvents);
        }
    }

    /**
     * Even when the resource reports up: a write can fail on a connection that died in an outage just ended.
     */
    private void keepForReplay(AsyncLogEvent[] asyncLogEvents, AsyncLogEvent asyncLogEvent) {
        if (isStarted() && hasInactiveUnderlyingResourceWatchDog()) {
            startUnderlyingResourceWatchdog(asyncLogEvents, asyncLogEvent);
        } else {
            lost("stopped or already replaying");
        }
    }

    private boolean replayAsyncLogEvent(AsyncLogEvent asyncLogEvent) {
        return writeEvent(asyncLogEvent) || dropUnlessResourceDown();
    }

    private boolean replayAsyncLogEvents(AsyncLogEvent[] asyncLogEvents) {
        if (writeEvents(asyncLogEvents) || dropUnlessResourceDown()) {
            release(asyncLogEvents);
            return true;
        }
        return false;
    }

    private boolean dropUnlessResourceDown() {
        if (!wrappedLogger.isUnderlyingStorageResourceAvailable()) {
            return false;
        }
        lost("the replay failed with the resource up");
        return true;
    }

    private void lost(String reason) {
        log.error("Logs lost for FIX session {}, {}", fixSessionId, reason);
    }

    private boolean writeEvent(AsyncLogEvent asyncLogEvent) {
        try {
            switch (asyncLogEvent.getLogEventType()) {
                case INCOMING_MSG:
                    wrappedLogger.logIncoming(asyncLogEvent.getLogTime(), asyncLogEvent.getMessageType(), asyncLogEvent.getMessage());
                    break;
                case OUTGOING_MSG:
                    wrappedLogger.logOutgoing(asyncLogEvent.getLogTime(), asyncLogEvent.getMessageType(), asyncLogEvent.getMessage());
                    break;
                case EVENT:
                    wrappedLogger.logEvent(asyncLogEvent.getLogTime(), asyncLogEvent.getEvent());
                    break;
                case EVENT_WITH_PARAMS:
                    wrappedLogger.logEvent(asyncLogEvent.getLogTime(), asyncLogEvent.getEvent(), asyncLogEvent.getEventParams());
                    break;
            }
            return true;
        } catch (Exception ex) {
            log.error("Failed to log a message for FIX session {}", fixSessionId, ex);
            return false;
        }
    }

    private boolean writeEvents(AsyncLogEvent[] asyncLogEvents) {
        try {
            int eventsCount = 0;
            for (AsyncLogEvent e : asyncLogEvents) {
                if (e == null) {
                    break;
                }
                switch (e.getLogEventType()) {
                    case INCOMING_MSG:
                    case OUTGOING_MSG:
                        batchedMessages[eventsCount++] = e;
                        break;
                    case EVENT:
                        wrappedLogger.logEvent(e.getLogTime(), e.getEvent());
                        break;
                    case EVENT_WITH_PARAMS:
                        wrappedLogger.logEvent(e.getLogTime(), e.getEvent(), e.getEventParams());
                        break;
                }
            }
            if (eventsCount > 0) {
                batchingWrappedLogger.logEvents(batchedMessages, eventsCount);
            }
            return true;
        } catch (Exception ex) {
            log.error("Failed to log a batch of messages for FIX session {}", fixSessionId, ex);
            return false;
        }
    }

    private static void release(AsyncLogEvent[] asyncLogEvents) {
        for (AsyncLogEvent e : asyncLogEvents) {
            if (e == null) {
                break;
            }
            e.release();
        }
    }

    @Override
    public void logIncoming(UTCTime logTime, MessageType messageType, ByteBuffer message) {
        if (wrappedLoggerMessageFilter.test(messageType, FixMessagesLogger.LogEventType.INCOMING_MSG)) {
            return;
        }
        messagesQueue.offer(asyncLogEventSerde, asyncLogEventSerde.logIncoming(logTime, messageType, message));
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
    public void logOutgoing(UTCTime logTime, MessageType messageType, ByteBuffer message) {
        if (wrappedLoggerMessageFilter.test(messageType, FixMessagesLogger.LogEventType.OUTGOING_MSG)) {
            return;
        }
        messagesQueue.offer(asyncLogEventSerde, asyncLogEventSerde.logOutgoing(logTime, messageType, message));
    }

    @Override
    public void logEvent(UTCTime eventTime, String event) {
        messagesQueue.offer(asyncLogEventSerde, asyncLogEventSerde.event(eventTime, event));
    }

    @Override
    public void logEvent(UTCTime eventTime, String event, Object... params) {
        messagesQueue.offer(asyncLogEventSerde, asyncLogEventSerde.event(eventTime, event, params));
    }
}