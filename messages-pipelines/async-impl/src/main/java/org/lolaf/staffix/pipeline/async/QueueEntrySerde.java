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

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.wire.DocumentContext;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.serde.Hashing;
import org.lolaf.staffix.api.serde.SerDe;

import java.nio.ByteBuffer;

/**
 * An entry in the queue: its type, who it is for, the store's part then the logger's, each only when it is for them,
 * and the message last, as it has no length. Reading takes one target's part and leaves the rest.
 */
abstract class QueueEntrySerde {

    /**
     * Reads an entry's type and who it is for, and nothing else, being for no target.
     */
    static final QueueEntrySerde HEADER_ONLY = new QueueEntrySerde() {
        @Override
        boolean isForTarget(QueueEntry queueEntry) {
            return false;
        }

        @Override
        void readBody(Bytes<?> bytes, QueueEntry queueEntry) {
            throw new UnsupportedOperationException();
        }
    };
    /**
     * Takes the logger's entries without reading what they log, for a logger that drops them.
     */
    static final QueueEntrySerde DROPPING_LOGS = new QueueEntrySerde() {
        @Override
        boolean isForTarget(QueueEntry queueEntry) {
            return queueEntry.getTarget().isForLogger();
        }

        @Override
        void readBody(Bytes<?> bytes, QueueEntry queueEntry) {
            // left unread, as nothing logs it
        }
    };
    private static final int LOG_TIME_LENGTH = Long.BYTES + Integer.BYTES;
    private static final byte NULL_PARAM = 0;
    private static final byte LONG_PARAM = 1;
    private static final byte DOUBLE_PARAM = 2;
    private static final byte STRING_PARAM = 3;

    static void serialize(DocumentContext documentContext, QueueEntry queueEntry) {
        Bytes<?> bytes = documentContext.wire().bytes();
        bytes.writeByte(queueEntry.getType().getCode());
        bytes.writeByte(queueEntry.getTarget().getCode());
        if (queueEntry.getTarget().isForStore()) {
            bytes.writeLong(queueEntry.getSequenceNumber());
        }
        if (queueEntry.getTarget().isForLogger()) {
            bytes.writeLong(queueEntry.getLogTime().getEpochSeconds());
            bytes.writeInt(queueEntry.getLogTime().getNanosOfSecond());
            if (queueEntry.getLogEventType().isMessageEvent()) {
                byte[] messageType = queueEntry.getMessageType().serialized();
                bytes.writeUnsignedByte(messageType.length);
                bytes.write(messageType);
            } else {
                writeEvent(bytes, queueEntry.getEvent(), queueEntry.getEventParams());
            }
        }
        ByteBuffer message = queueEntry.getMessage();
        if (message != null) {
            bytes.write(bytes.writePosition(), message, message.position(), message.remaining());
            bytes.writeSkip(message.remaining());
        }
    }

    private static void writeEvent(Bytes<?> bytes, String event, @Nullable Object[] params) {
        bytes.writeUtf8(event);
        if (params != null) {
            bytes.writeInt(params.length);
            for (Object param : params) {
                writeParam(bytes, param);
            }
        }
    }

    /**
     * Numbers stay numbers, as the event is only formatted once read, and may say {@code %d}.
     */
    private static void writeParam(Bytes<?> bytes, @Nullable Object param) {
        if (param == null) {
            bytes.writeByte(NULL_PARAM);
        } else if (param instanceof Long || param instanceof Integer || param instanceof Short || param instanceof Byte) {
            bytes.writeByte(LONG_PARAM);
            bytes.writeLong(((Number) param).longValue());
        } else if (param instanceof Double || param instanceof Float) {
            bytes.writeByte(DOUBLE_PARAM);
            bytes.writeDouble(((Number) param).doubleValue());
        } else {
            bytes.writeByte(STRING_PARAM);
            bytes.writeUtf8(param.toString());
        }
    }

    private static ByteBuffer readMessage(Bytes<?> bytes, QueueEntry queueEntry) {
        ByteBuffer message = queueEntry.ownBufferFor((int) bytes.readRemaining());
        bytes.read(message);
        return message.flip();
    }

    /**
     * Reads the header, then the body when the entry is for this serde's target.
     */
    final void deserialize(DocumentContext documentContext, QueueEntry queueEntry) {
        Bytes<?> bytes = documentContext.wire().bytes();
        queueEntry.setHeader(QueueEntryType.from(bytes.readByte()), QueueEntryTarget.from(bytes.readByte()));
        if (isForTarget(queueEntry)) {
            readBody(bytes, queueEntry);
        }
    }

    /**
     * Whether the entry, its header read, is for what this serde reads for.
     */
    abstract boolean isForTarget(QueueEntry queueEntry);

    abstract void readBody(Bytes<?> bytes, QueueEntry queueEntry);

    static final class ForStore extends QueueEntrySerde {

        @Override
        boolean isForTarget(QueueEntry queueEntry) {
            return queueEntry.getTarget().isForStore();
        }

        @Override
        void readBody(Bytes<?> bytes, QueueEntry queueEntry) {
            queueEntry.setSequenceNumber(bytes.readLong());
            if (queueEntry.getType() != QueueEntryType.SENT_MESSAGE) {
                return;
            }
            if (queueEntry.getTarget().isForLogger()) {
                bytes.readSkip(LOG_TIME_LENGTH);
                bytes.readSkip(bytes.readUnsignedByte());
            }
            queueEntry.setMessage(null, readMessage(bytes, queueEntry));
        }
    }

    static final class ForLogger extends QueueEntrySerde {

        private final MessageTypeRegistry messageTypeRegistry;
        private final byte[] messageTypeCode;

        ForLogger(MessageTypeRegistry messageTypeRegistry) {
            this.messageTypeRegistry = messageTypeRegistry;
            this.messageTypeCode = new byte[255];
        }

        private static Object[] readParams(Bytes<?> bytes) {
            Object[] params = new Object[bytes.readInt()];
            for (int i = 0; i < params.length; i++) {
                params[i] = readParam(bytes);
            }
            return params;
        }

        @Nullable
        private static Object readParam(Bytes<?> bytes) {
            byte type = bytes.readByte();
            switch (type) {
                case NULL_PARAM:
                    return null;
                case LONG_PARAM:
                    return bytes.readLong();
                case DOUBLE_PARAM:
                    return bytes.readDouble();
                case STRING_PARAM:
                    return bytes.readUtf8();
                default:
                    throw new IllegalStateException("Unknown event parameter type " + type);
            }
        }

        @Override
        boolean isForTarget(QueueEntry queueEntry) {
            return queueEntry.getTarget().isForLogger();
        }

        @Override
        void readBody(Bytes<?> bytes, QueueEntry queueEntry) {
            if (queueEntry.getTarget().isForStore()) {
                bytes.readSkip(Long.BYTES);
            }
            queueEntry.getLogTime().from(bytes.readLong(), bytes.readInt());
            if (queueEntry.getLogEventType().isMessageEvent()) {
                MessageType messageType = readMessageType(bytes);
                queueEntry.setMessage(messageType, readMessage(bytes, queueEntry));
            } else {
                String event = bytes.readUtf8();
                queueEntry.setEvent(event, queueEntry.getType() == QueueEntryType.EVENT_WITH_PARAMS ? readParams(bytes) : null);
            }
        }

        /**
         * A type the dictionary lacks is received all the same, and logged.
         */
        private MessageType readMessageType(Bytes<?> bytes) {
            int length = bytes.readUnsignedByte();
            bytes.read(messageTypeCode, 0, length);
            MessageType messageType = messageTypeRegistry.find(Hashing.hash(messageTypeCode, 0, length));
            return messageType != null ? messageType : MessageType.of(new String(messageTypeCode, 0, length, SerDe.CHARSET), false);
        }
    }
}
