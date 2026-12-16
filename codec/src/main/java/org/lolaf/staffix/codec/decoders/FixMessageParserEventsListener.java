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
package org.lolaf.staffix.codec.decoders;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.codec.DecodingException;
import org.lolaf.staffix.api.codec.FixMessageDecoder;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * Observes the parser: a message starting, its decoder succeeding or failing, and the rejects it collected.
 *
 * <p>How the session layer learns what the parser did without the parser knowing about sessions.
 */
public interface FixMessageParserEventsListener {

    /**
     * A whole message was read, whatever its outcome, which {@link #onMessageDecoded} or {@link #onMessageDecodingFailed}
     * then reports.
     *
     * @param messageType      the type of the message
     * @param localReceiveTime when the message was received
     * @param message          the message as it was received, from its position to its limit, to be left as given
     */
    default void onMessageReceived(MessageType messageType, UTCTime localReceiveTime, ByteBuffer message) {

    }

    /**
     * A decoder threw while it was given a field, which rejects the message.
     *
     * @param messageType the type of the message
     * @param fieldTag    the field
     * @param failure     what the decoder threw
     */
    default void onFieldProcessingFailed(MessageType messageType, int fieldTag, Exception failure) {

    }

    /**
     * A message was read and its decoder accepted it.
     *
     * @param messageType             the type of the message
     * @param fixMessageDecoder       its decoder
     * @param incomingSeqNum          its MsgSeqNum(34)
     * @param possibleDuplicate       whether it carries PossDupFlag(43)=Y
     * @param possResend              whether it carries PossResend(97)=Y
     * @param localReceiveTimeInNanos when it was received, on the monotonic clock
     * @param localReceiveTime        when it was received
     * @param message                 the message as it was received, from its position to its limit, to be left as given
     */
    default void onMessageDecoded(MessageType messageType, FixMessageDecoder fixMessageDecoder, long incomingSeqNum, boolean possibleDuplicate, boolean possResend, long localReceiveTimeInNanos, UTCTime localReceiveTime, ByteBuffer message) {

    }

    /**
     * A message is not to be handled: garbled, out of sequence or rejected, or only partly received yet.
     *
     * @param messageType             the type of the message
     * @param fixMessageDecoder       its decoder
     * @param incomingSeqNum          its MsgSeqNum(34)
     * @param decodingFailureCause    why, a {@link org.lolaf.staffix.api.codec.NotEnoughDataException} for a message that
     *                                is read again once the rest of it arrives
     * @param localReceiveTimeInNanos when it was received, on the monotonic clock
     * @param localReceiveTime        when it was received
     * @param message                 the message as it was received, from its position to its limit, to be left as given,
     *                                or null when it could not be read whole
     */
    default void onMessageDecodingFailed(MessageType messageType, FixMessageDecoder fixMessageDecoder, long incomingSeqNum, DecodingException decodingFailureCause, long localReceiveTimeInNanos, UTCTime localReceiveTime, @Nullable ByteBuffer message) {

    }

    default void onMessageRejects(MessageType messageType, FixMessageDecoder fixMessageDecoder, long incomingSeqNum, List<MessageReject> rejects) {

    }

    default void onMessageDecodingEnd(MessageType messageType, int payloadSize, long localReceiveTimeInNanos, UTCTime localReceiveTime) {

    }

    default void onMessageDecodingStart(MessageType messageType, long localReceiveTimeInNanos, UTCTime localReceiveTime) {

    }

    @NoArgsConstructor(access = AccessLevel.PRIVATE)
    final class VoidFixMessageParserEventsListener implements FixMessageParserEventsListener {
        private static final FixMessageParserEventsListener INSTANCE = new VoidFixMessageParserEventsListener();

        public static FixMessageParserEventsListener getInstance() {
            return INSTANCE;
        }

    }
}
