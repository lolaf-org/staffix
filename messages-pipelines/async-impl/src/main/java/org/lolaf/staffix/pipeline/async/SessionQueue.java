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
import org.lolaf.staffix.stores.core.async.AsyncQueueSettings;
import org.lolaf.staffix.stores.core.async.PersistentQueue;
import org.lolaf.staffix.stores.core.async.QueueReader;
import org.lolaf.staffix.stores.core.async.pretoucher.PretouchThread;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;

/**
 * A session's queue as the session writes it: one record per message, for the store, the logger or both. A record the
 * queue refuses, such as on a full disk, is lost and raises an alert; it never reaches the session.
 */
@Slf4j
final class SessionQueue {

    static final String PROBE_NAME = "async-queue";
    private static final String STORE_READER = "store";
    private static final String LOGGER_READER = "logger";
    private static final String QUEUE_TYPE = "messages";

    private final FixSessionId fixSessionId;
    private final AsyncQueueSettings settings;
    private final PretouchThread pretouchThread;
    private final PersistentQueue<PipelineRecord> queue;
    private final RecordSerde serde;
    private final PipelineRecord pipelineRecord;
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

    SessionQueue(FixSessionId fixSessionId, AsyncQueueSettings settings, Duration alertClearDelay, PretouchThread pretouchThread) {
        this.fixSessionId = fixSessionId;
        this.settings = settings;
        this.pretouchThread = pretouchThread;
        this.queue = new PersistentQueue<>(fixSessionId, List.of(STORE_READER, LOGGER_READER));
        this.serde = new RecordSerde.ForStore();
        this.pipelineRecord = new PipelineRecord();
        this.storeBacklog = new TargetBacklog();
        this.loggerBacklog = new TargetBacklog();
        this.appendFailure = new RaisedAlertEvaluator();
        this.probe = Probe.builder().name(PROBE_NAME).description("Queue between the session and its store and logger")
                .evaluator(appendFailure.withClearDelay(alertClearDelay)).onlyWhileActive(false).build();
    }

    QueueReader<PipelineRecord> getStoreReader() {
        return queue.getReader(STORE_READER);
    }

    QueueReader<PipelineRecord> getLoggerReader() {
        return queue.getReader(LOGGER_READER);
    }

    void start() {
        queue.start(settings, QUEUE_TYPE);
        pretouchThread.add(this, queue);
    }

    void stop() {
        pretouchThread.remove(this);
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
        if (kept) {
            pipelineRecord.of(RecordKind.SENT_MESSAGE, true, loggedAt != null);
            pipelineRecord.withSequenceNumber(seqNum);
        } else {
            pipelineRecord.of(loggedAt != null ? RecordKind.SENT_MESSAGE_NOT_KEPT : RecordKind.OUTGOING_SEQ_NUM, true, loggedAt != null);
            pipelineRecord.withSequenceNumber(seqNum + 1);
        }
        if (loggedAt != null) {
            pipelineRecord.withLogTime(loggedAt);
        }
        if (kept || loggedAt != null) {
            pipelineRecord.withMessage(messageType, message);
        }
        append();
    }

    /**
     * An application message received and handled.
     */
    void received(MessageType messageType, long nextIncomingSeqNum, UTCTime receivedAt, ByteBuffer message) {
        pipelineRecord.of(RecordKind.RECEIVED_MESSAGE, true, true);
        pipelineRecord.withSequenceNumber(nextIncomingSeqNum);
        pipelineRecord.withLogTime(receivedAt);
        pipelineRecord.withMessage(messageType, message);
        append();
    }

    /**
     * A message to log and nothing else.
     *
     * @param kind {@link RecordKind#SENT_MESSAGE} or {@link RecordKind#RECEIVED_MESSAGE}
     */
    void logged(RecordKind kind, MessageType messageType, UTCTime time, ByteBuffer message) {
        pipelineRecord.of(kind, false, true);
        pipelineRecord.withLogTime(time);
        pipelineRecord.withMessage(messageType, message);
        append();
    }

    void nextIncomingSeqNum(long nextIncomingSeqNum) {
        pipelineRecord.of(RecordKind.INCOMING_SEQ_NUM, true, false);
        pipelineRecord.withSequenceNumber(nextIncomingSeqNum);
        append();
    }

    void nextOutgoingSeqNum(long nextOutgoingSeqNum) {
        pipelineRecord.of(RecordKind.OUTGOING_SEQ_NUM, true, false);
        pipelineRecord.withSequenceNumber(nextOutgoingSeqNum);
        append();
    }

    void reset() {
        lostMessages = 0;
        pipelineRecord.of(RecordKind.RESET_SEQ_NUMS, true, false);
        pipelineRecord.withSequenceNumber(1);
        append();
    }

    /**
     * @param params what the event's format refers to; null when it is the event itself
     */
    void event(UTCTime eventTime, String event, @Nullable Object[] params) {
        pipelineRecord.of(params == null ? RecordKind.EVENT : RecordKind.EVENT_WITH_PARAMS, false, true);
        pipelineRecord.withLogTime(eventTime);
        pipelineRecord.withEvent(event, params);
        append();
    }

    private void append() {
        try {
            queue.offer(serde, pipelineRecord);
        } catch (Exception ex) {
            lost(ex);
            return;
        } finally {
            pipelineRecord.forget();
        }
        if (pipelineRecord.isForStore()) {
            storeBacklog.onOffered();
        }
        if (pipelineRecord.isForLogger()) {
            loggerBacklog.onOffered();
        }
        if (appendFailure.isRaised()) {
            appendFailure.clear();
        }
    }

    private void lost(Exception ex) {
        if (pipelineRecord.isForStore() && pipelineRecord.getKind() == RecordKind.SENT_MESSAGE) {
            lostMessages++;
        }
        log.error("Failed to queue a {} record of FIX session {}, it is neither stored nor logged", pipelineRecord.getKind(), fixSessionId, ex);
        appendFailure.raise(Alert.major("Messages cannot be queued, they are neither stored nor logged: " + ex));
    }
}
