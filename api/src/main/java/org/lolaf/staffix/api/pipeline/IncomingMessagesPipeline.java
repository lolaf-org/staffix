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
package org.lolaf.staffix.api.pipeline;

import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;

/**
 * Records what a session receives. Called from the thread that owns the session. A message runs from its position to
 * its limit, and both are left as they were given.
 */
public interface IncomingMessagesPipeline {

    /**
     * Called once an application message is handled: stores the sequence number expected next and logs the message. Never
     * for an admin message, which {@link #log} already got before it was handled.
     *
     * @param messageType        the type of the message
     * @param nextIncomingSeqNum the MsgSeqNum(34) the session expects next
     * @param receivedAt         when the message was received, reused once the call returns
     * @param message            the message as it was received
     */
    void onApplicationMessageHandled(MessageType messageType, long nextIncomingSeqNum, UTCTime receivedAt, ByteBuffer message);

    /**
     * Logs a message that settles no sequence number here: an admin message before it is handled, or one that is
     * garbled or out of sequence.
     *
     * @param messageType the type of the message
     * @param receivedAt  when the message was received, reused once the call returns
     * @param message     the message as it was received
     */
    void log(MessageType messageType, UTCTime receivedAt, ByteBuffer message);

    /**
     * Stores the sequence number expected next, for what is not an application message: an admin message once handled,
     * a reset, a gap fill.
     *
     * @param nextIncomingSeqNum the MsgSeqNum(34) the session expects next
     */
    void storeNextIncomingSeqNum(long nextIncomingSeqNum);
}
