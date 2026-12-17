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
 * A record in the queue: who it is for, its kind, the store's part then the logger's, each only when it is for them,
 * and the message last, as it has no length. Reading takes one target's part and leaves the rest.
 */
abstract class RecordSerde implements AsyncEventSerde<PipelineRecord> {

    private static final int FOR_STORE = 1;
    private static final int FOR_LOGGER = 2;
    private static final int LOG_TIME_LENGTH = Long.BYTES + Integer.BYTES;
    private static final byte NULL_PARAM = 0;
    private static final byte LONG_PARAM = 1;
    private static final byte DOUBLE_PARAM = 2;
    private static final byte STRING_PARAM = 3;

    /**
     * What the session writes its records with; it reads none.
     */
    static final AsyncEventSerde<PipelineRecord> WRITER = new AsyncEventSerde<>() {
        @Override
        public void serialize(DocumentContext documentContext, PipelineRecord pipelineRecord) {
            write(documentContext, pipelineRecord);
        }

        @Override
        public void deserialize(DocumentContext documentContext, PipelineRecord pipelineRecord) {
            throw new UnsupportedOperationException();
        }
    };

    @Override
    public final void serialize(DocumentContext documentContext, PipelineRecord pipelineRecord) {
        write(documentContext, pipelineRecord);
    }

    private static void write(DocumentContext documentContext, PipelineRecord pipelineRecord) {
        Bytes<?> bytes = documentContext.wire().bytes();
        bytes.writeByte((byte) ((pipelineRecord.isForStore() ? FOR_STORE : 0) | (pipelineRecord.isForLogger() ? FOR_LOGGER : 0)));
        bytes.writeByte(pipelineRecord.getKind().getCode());
        if (pipelineRecord.isForStore()) {
            bytes.writeLong(pipelineRecord.getSequenceNumber());
        }
        if (pipelineRecord.isForLogger()) {
            bytes.writeLong(pipelineRecord.getLogTime().getEpochSeconds());
            bytes.writeInt(pipelineRecord.getLogTime().getNanosOfSecond());
            if (pipelineRecord.getLogEventType().isMessageEvent()) {
                byte[] messageType = pipelineRecord.getMessageType().serialized();
                bytes.writeUnsignedByte(messageType.length);
                bytes.write(messageType);
            } else {
                writeEvent(bytes, pipelineRecord.getEvent(), pipelineRecord.getEventParams());
            }
        }
        ByteBuffer message = pipelineRecord.getMessage();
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

    @Override
    public final void deserialize(DocumentContext documentContext, PipelineRecord pipelineRecord) {
        Bytes<?> bytes = documentContext.wire().bytes();
        readHeader(bytes, pipelineRecord);
        if (isForTarget(pipelineRecord)) {
            read(bytes, pipelineRecord);
        }
    }

    private static void readHeader(Bytes<?> bytes, PipelineRecord pipelineRecord) {
        int targets = bytes.readByte();
        pipelineRecord.setHeader(RecordKind.from(bytes.readByte()), (targets & FOR_STORE) != 0, (targets & FOR_LOGGER) != 0);
    }

    /**
     * Reads who a record is for and nothing else.
     */
    AsyncEventSerde<PipelineRecord> headerOnly() {
        return new AsyncEventSerde<>() {
            @Override
            public void deserialize(DocumentContext documentContext, PipelineRecord pipelineRecord) {
                readHeader(documentContext.wire().bytes(), pipelineRecord);
            }

            @Override
            public void serialize(DocumentContext documentContext, PipelineRecord pipelineRecord) {
                throw new UnsupportedOperationException();
            }
        };
    }

    /**
     * Whether the record, its header read, is for what this serde reads for.
     */
    abstract boolean isForTarget(PipelineRecord pipelineRecord);

    abstract void read(Bytes<?> bytes, PipelineRecord pipelineRecord);

    private static ByteBuffer readMessage(Bytes<?> bytes, PipelineRecord pipelineRecord) {
        ByteBuffer message = pipelineRecord.ownBufferFor((int) bytes.readRemaining());
        bytes.read(message);
        return message.flip();
    }

    static final class ForStore extends RecordSerde {

        @Override
        boolean isForTarget(PipelineRecord pipelineRecord) {
            return pipelineRecord.isForStore();
        }

        @Override
        void read(Bytes<?> bytes, PipelineRecord pipelineRecord) {
            pipelineRecord.setSequenceNumber(bytes.readLong());
            if (pipelineRecord.getKind() != RecordKind.SENT_MESSAGE) {
                return;
            }
            if (pipelineRecord.isForLogger()) {
                bytes.readSkip(LOG_TIME_LENGTH);
                bytes.readSkip(bytes.readUnsignedByte());
            }
            pipelineRecord.setMessage(null, readMessage(bytes, pipelineRecord));
        }
    }

    static final class ForLogger extends RecordSerde {

        private final MessageTypeRegistry messageTypeRegistry;
        private final byte[] messageTypeCode;

        ForLogger(MessageTypeRegistry messageTypeRegistry) {
            this.messageTypeRegistry = messageTypeRegistry;
            this.messageTypeCode = new byte[255];
        }

        @Override
        boolean isForTarget(PipelineRecord pipelineRecord) {
            return pipelineRecord.isForLogger();
        }

        @Override
        void read(Bytes<?> bytes, PipelineRecord pipelineRecord) {
            if (pipelineRecord.isForStore()) {
                bytes.readSkip(Long.BYTES);
            }
            pipelineRecord.getLogTime().from(bytes.readLong(), bytes.readInt());
            if (pipelineRecord.getLogEventType().isMessageEvent()) {
                MessageType messageType = readMessageType(bytes);
                pipelineRecord.setMessage(messageType, readMessage(bytes, pipelineRecord));
            } else {
                String event = bytes.readUtf8();
                pipelineRecord.setEvent(event, pipelineRecord.getKind() == RecordKind.EVENT_WITH_PARAMS ? readParams(bytes) : null);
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
    }
}
