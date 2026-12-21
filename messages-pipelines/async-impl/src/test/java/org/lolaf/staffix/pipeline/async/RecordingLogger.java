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
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Keeps what it is given and the order it came in, and consumes the buffers it is given as a real logger does. The write
 * itself is kept last, so a test that waited for it finds the rest.
 */
class RecordingLogger implements FixMessagesLogger.BatchingLogger {

    final RecordingResource resource;
    final List<MessageType> messageTypes;
    final List<UTCTime> times;
    final List<LogEvent> immutables;
    final List<String> lifecycle;
    volatile int batches;
    volatile FixSessionsMonitoringContext meters;
    volatile boolean logging;
    private volatile boolean started;

    RecordingLogger(List<String> lifecycle) {
        this.resource = new RecordingResource();
        this.messageTypes = new CopyOnWriteArrayList<>();
        this.times = new CopyOnWriteArrayList<>();
        this.immutables = new CopyOnWriteArrayList<>();
        this.lifecycle = lifecycle;
        this.logging = true;
    }

    @Override
    public void logIncoming(UTCTime logTime, MessageType messageType, ByteBuffer message) {
        log(LogEventType.INCOMING_MSG, logTime, messageType, message);
    }

    @Override
    public void logOutgoing(UTCTime logTime, MessageType messageType, ByteBuffer message) {
        log(LogEventType.OUTGOING_MSG, logTime, messageType, message);
    }

    private void log(LogEventType type, UTCTime logTime, MessageType messageType, ByteBuffer message) {
        messageTypes.add(messageType);
        times.add(logTime.asImmutable());
        resource.write(List.of(asWrite(type, message)));
    }

    private static String asWrite(LogEventType type, ByteBuffer message) {
        return (type == LogEventType.INCOMING_MSG ? "IN " : "OUT ") + RecordingStore.text(message);
    }

    @Override
    public void logEvents(LogEvent[] logEvents, int eventsCount) {
        List<String> writes = new ArrayList<>();
        List<LogEvent> copies = new ArrayList<>();
        for (int i = 0; i < eventsCount; i++) {
            copies.add(logEvents[i].asImmutable());
            writes.add(asWrite(logEvents[i].getLogEventType(), logEvents[i].getMessage()));
        }
        immutables.addAll(copies);
        batches++;
        resource.write(writes);
    }

    @Override
    public void logEvent(UTCTime eventTime, String event) {
        times.add(eventTime.asImmutable());
        resource.write(List.of("EVENT " + event));
    }

    @Override
    public void onSessionMeters(FixSessionsMonitoringContext meters) {
        this.meters = meters;
    }

    @Override
    public boolean isLoggingEvents() {
        return logging;
    }

    @Override
    public boolean isLoggingOutgoing() {
        return logging;
    }

    @Override
    public boolean isLoggingIncoming() {
        return logging;
    }

    @Override
    public boolean isUnderlyingStorageResourceAvailable() {
        return resource.isAvailable();
    }

    @Override
    public String getUnderlyingStorageResourceDescription() {
        return "recording logger";
    }

    @Override
    public FixMessagesLogger.Logger start() {
        lifecycle.add("logger started");
        started = true;
        return this;
    }

    @Override
    public FixMessagesLogger.Logger stop(Deadline stopDeadline) {
        lifecycle.add("logger stopped");
        started = false;
        return this;
    }

    @Override
    public boolean isStarted() {
        return started;
    }
}
