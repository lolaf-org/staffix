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
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.time.Clock;

import java.nio.ByteBuffer;

/**
 * Stores then logs on the session's thread, once the message is on the socket so that neither delays it.
 */
@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class DirectOutgoingMessagesPipeline implements OutgoingMessagesPipeline {

    final FixSessionMessagesStore store;
    private final FixMessagesLogger.Logger logger;
    private final Clock clock;

    @Override
    public void afterWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        store(messageType, seqNum, message);
        log(messageType, message);
    }

    @Override
    public void afterFailedWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        store(messageType, seqNum, message);
    }

    @Override
    public void withoutConnection(MessageType messageType, long seqNum, ByteBuffer message) {
        store(messageType, seqNum, message);
    }

    @Override
    public void beforeTimedWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        store(messageType, seqNum, message);
        log(messageType, message);
    }

    @Override
    public void afterResend(MessageType messageType, ByteBuffer message) {
        log(messageType, message);
    }

    @Override
    public boolean isLoggingOutgoing() {
        return logger.isLoggingOutgoing();
    }

    final void store(MessageType messageType, long seqNum, ByteBuffer message) {
        int position = message.position();
        int limit = message.limit();
        if (messageType.isStorable() && !store.filter(messageType, message)) {
            storeMessage(messageType, seqNum, message.limit(limit).position(position));
        } else {
            storeNextOutgoingSeqNum(seqNum + 1);
        }
        message.limit(limit).position(position);
    }

    void storeMessage(MessageType messageType, long seqNum, ByteBuffer message) {
        store.storeMessageSent(seqNum, message);
    }

    void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) {
        store.storeNextOutgoingSeqNum(nextOutgoingSeqNum);
    }

    final void log(MessageType messageType, ByteBuffer message) {
        if (!logger.isLoggingOutgoing()) {
            return;
        }
        int position = message.position();
        int limit = message.limit();
        try {
            logger.logOutgoing(clock.now(), messageType, message);
        } catch (FixMessagesLogger.LoggingException ex) {
            log.warn("Failed to log a sent message", ex);
        }
        message.limit(limit).position(position);
    }
}
