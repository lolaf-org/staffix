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
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.unsafe.UnsafeOperations;
import org.lolaf.ringos.unsafe.UnsafeOperationsApi;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger.LogEvent;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;

/**
 * One entry of the queue, reused: the session fills it with what it hands over, and a reader with what it reads, which
 * is only its own target's part.
 */
@Getter
final class QueueEntry implements SentFixMessage, LogEvent {

    private final UTCTime.TimeImpl logTime;
    private QueueEntryType type;
    private QueueEntryTarget target;
    private long sequenceNumber;
    private MessageType messageType;
    private ByteBuffer message;
    private int messageLength;
    private String event;
    @Nullable
    private Object[] eventParams;
    @Nullable
    private ByteBuffer ownBuffer;

    /**
     * One to write from, pointing to the messages it is given.
     */
    QueueEntry() {
        this(null);
    }

    /**
     * One to read into.
     *
     * @param ownBuffer what messages are read into, replaced by a larger one when a message does not fit
     */
    QueueEntry(@Nullable ByteBuffer ownBuffer) {
        this.ownBuffer = ownBuffer;
        this.logTime = new UTCTime.TimeImpl();
    }

    /**
     * Starts an entry over, the message of the previous one forgotten.
     */
    void setHeader(QueueEntryType type, QueueEntryTarget target) {
        this.type = type;
        this.target = target;
        this.message = null;
    }

    void setSequenceNumber(long sequenceNumber) {
        this.sequenceNumber = sequenceNumber;
    }

    void setLogTime(UTCTime time) {
        logTime.from(time.getEpochSeconds(), time.getNanosOfSecond());
    }

    void setMessage(@Nullable MessageType messageType, ByteBuffer message) {
        this.messageType = messageType;
        this.message = message;
        this.messageLength = message.remaining();
    }

    void setEvent(String event, @Nullable Object[] eventParams) {
        this.event = event;
        this.eventParams = eventParams;
    }

    /**
     * Empty, to read a message of that length into.
     */
    ByteBuffer ownBufferFor(int length) {
        if (length > ownBuffer.capacity()) {
            boolean direct = ownBuffer.isDirect();
            UnsafeOperationsApi.ifAvailableDo(UnsafeOperations::invokeCleanerIfNeeded, ownBuffer);
            ownBuffer = direct ? ByteBuffer.allocateDirect(length) : ByteBuffer.allocate(length);
        }
        return ownBuffer.clear().limit(length);
    }

    /**
     * Makes a message that was read whole again for another write: the one that failed may have consumed it.
     */
    void rewindMessage() {
        if (message != null) {
            message.clear().limit(messageLength);
        }
    }

    void forget() {
        messageType = null;
        message = null;
        event = null;
        eventParams = null;
    }

    public FixMessagesStore.StoreEventType getStoreEventType() {
        return type.getStoreEventType();
    }

    @Override
    public LogEventType getLogEventType() {
        return type.getLogEventType();
    }

    @Override
    public LogEvent asImmutable() {
        ByteBuffer copy = message.isDirect() ? ByteBuffer.allocateDirect(message.remaining()) : ByteBuffer.allocate(message.remaining());
        copy.put(message.duplicate()).flip();
        return new ImmutableLogEvent(logTime.asImmutable(), messageType, copy, getLogEventType());
    }

    @Value
    private static class ImmutableLogEvent implements LogEvent {
        UTCTime logTime;
        MessageType messageType;
        ByteBuffer message;
        LogEventType logEventType;

        @Override
        public LogEvent asImmutable() {
            return this;
        }
    }
}
