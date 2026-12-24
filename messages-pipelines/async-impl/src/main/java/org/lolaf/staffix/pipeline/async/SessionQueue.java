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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.alerting.RaisedAlertEvaluator;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.pipeline.async.pretoucher.PretouchThread;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;

/**
 * A session's queue as the session writes it: one entry per message, for the store, the logger or both. An entry the
 * queue refuses, such as on a full disk, is lost and raises an alert; it never reaches the session.
 */
@Slf4j
final class SessionQueue {

    static final String PROBE_NAME = "async-queue";
    static final String STORE_READER = "store";
    static final String LOGGER_READER = "logger";

    private final FixSessionId fixSessionId;
    private final AsyncQueueSettings settings;
    private final QueueConfigurer configurer;
    private final PretouchThread pretouchThread;
    private final PersistentQueue queue;
    private final QueueEntry queueEntry;
    @Getter
    private final TargetBacklog storeBacklog;
    @Getter
    private final TargetBacklog loggerBacklog;
    private final RaisedAlertEvaluator appendFailure;
    @Getter
    private final Probe probe;
    /**
     * The sent messages that could not be queued, so will not be stored.
     */
    @Getter
    private volatile long lostMessages;

    SessionQueue(FixSessionId fixSessionId, AsyncQueueSettings settings, QueueConfigurer configurer, Duration alertClearDelay,
                 PretouchThread pretouchThread) {
        this.fixSessionId = fixSessionId;
        this.settings = settings;
        this.configurer = configurer;
        this.pretouchThread = pretouchThread;
        this.queue = new PersistentQueue(fixSessionId, List.of(STORE_READER, LOGGER_READER));
        this.queueEntry = new QueueEntry();
        this.storeBacklog = new TargetBacklog();
        this.loggerBacklog = new TargetBacklog();
        this.appendFailure = new RaisedAlertEvaluator();
        this.probe = Probe.builder().name(PROBE_NAME).description("Queue between the session and its store and logger")
                .evaluator(appendFailure.withClearDelay(alertClearDelay)).onlyWhileActive(false).build();
    }

    QueueReader getStoreReader() {
        return queue.getReader(STORE_READER);
    }

    QueueReader getLoggerReader() {
        return queue.getReader(LOGGER_READER);
    }

    void start() {
        queue.start(settings, configurer);
        pretouchThread.add(queue);
    }

    void stop() {
        pretouchThread.remove(queue);
        queue.stop();
    }

    long getPretouchMissedPages() {
        return queue.pretouchMissedPages();
    }

    /**
     * A message sent for the first time.
     *
     * @param kept     whether the store keeps it, or only its sequence number
     * @param loggedAt the time to log it with; null not to log it
     */
    void sent(MessageType messageType, long seqNum, boolean kept, ByteBuffer message, @Nullable UTCTime loggedAt) {
        if (!kept && loggedAt == null) {
            nextOutgoingSeqNum(seqNum + 1);
            return;
        }
        queueEntry.setHeader(kept ? QueueEntryType.SENT_MESSAGE : QueueEntryType.SENT_MESSAGE_NOT_KEPT,
                loggedAt != null ? QueueEntryTarget.STORE_AND_LOGGER : QueueEntryTarget.STORE);
        queueEntry.setSequenceNumber(kept ? seqNum : seqNum + 1);
        queueEntry.setMessage(messageType, message);
        if (loggedAt != null) {
            queueEntry.setLogTime(loggedAt);
        }
        append();
    }

    /**
     * An application message received and handled.
     */
    void received(MessageType messageType, long nextIncomingSeqNum, UTCTime receivedAt, ByteBuffer message) {
        queueEntry.setHeader(QueueEntryType.RECEIVED_MESSAGE, QueueEntryTarget.STORE_AND_LOGGER);
        queueEntry.setSequenceNumber(nextIncomingSeqNum);
        queueEntry.setLogTime(receivedAt);
        queueEntry.setMessage(messageType, message);
        append();
    }

    /**
     * A message to log and nothing else.
     *
     * @param type {@link QueueEntryType#SENT_MESSAGE} or {@link QueueEntryType#RECEIVED_MESSAGE}
     */
    void logged(QueueEntryType type, MessageType messageType, UTCTime time, ByteBuffer message) {
        queueEntry.setHeader(type, QueueEntryTarget.LOGGER);
        queueEntry.setLogTime(time);
        queueEntry.setMessage(messageType, message);
        append();
    }

    void nextIncomingSeqNum(long nextIncomingSeqNum) {
        queueEntry.setHeader(QueueEntryType.INCOMING_SEQ_NUM, QueueEntryTarget.STORE);
        queueEntry.setSequenceNumber(nextIncomingSeqNum);
        append();
    }

    void nextOutgoingSeqNum(long nextOutgoingSeqNum) {
        queueEntry.setHeader(QueueEntryType.OUTGOING_SEQ_NUM, QueueEntryTarget.STORE);
        queueEntry.setSequenceNumber(nextOutgoingSeqNum);
        append();
    }

    void reset() {
        lostMessages = 0;
        queueEntry.setHeader(QueueEntryType.RESET_SEQ_NUMS, QueueEntryTarget.STORE);
        queueEntry.setSequenceNumber(1);
        append();
    }

    /**
     * @param params what the event's format refers to; null when it is the event itself
     */
    void event(UTCTime eventTime, String event, @Nullable Object[] params) {
        queueEntry.setHeader(params == null ? QueueEntryType.EVENT : QueueEntryType.EVENT_WITH_PARAMS, QueueEntryTarget.LOGGER);
        queueEntry.setLogTime(eventTime);
        queueEntry.setEvent(event, params);
        append();
    }

    private void append() {
        try {
            queue.offer(queueEntry);
        } catch (Throwable ex) {
            // an Error too: a full tmpfs fails the write to its mapped file with an InternalError
            lost(ex);
            return;
        } finally {
            queueEntry.forget();
        }
        if (queueEntry.getTarget().isForStore()) {
            storeBacklog.onOffered();
        }
        if (queueEntry.getTarget().isForLogger()) {
            loggerBacklog.onOffered();
        }
        if (appendFailure.isRaised()) {
            appendFailure.clear();
        }
    }

    private void lost(Throwable ex) {
        if (queueEntry.getTarget().isForStore() && queueEntry.getType() == QueueEntryType.SENT_MESSAGE) {
            lostMessages++;
        }
        log.error("Failed to queue a {} entry of FIX session {}, it is neither stored nor logged", queueEntry.getType(), fixSessionId, ex);
        appendFailure.raise(Alert.major("Messages cannot be queued, they are neither stored nor logged: " + ex));
    }
}
