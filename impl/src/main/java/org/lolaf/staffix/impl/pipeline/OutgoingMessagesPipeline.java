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

import org.lolaf.staffix.api.msg.MessageType;

import java.nio.ByteBuffer;

/**
 * Records what a session sends, around the socket write, which the session keeps. Called from the thread that owns the
 * session. A message runs from its position to its limit, and both are left as they were given.
 */
public interface OutgoingMessagesPipeline {

    /**
     * Called before the socket write, once per message of a batch. Nothing to do unless the replication is
     * synchronous.
     *
     * @param messageType the type of the message
     * @param seqNum      its MsgSeqNum(34)
     * @param message     the message as it goes out
     */
    default void beforeWrite(MessageType messageType, long seqNum, ByteBuffer message) {
        // recorded after the write
    }

    /**
     * Called once per socket write, after its last {@link #beforeWrite}: returns when the message may go out. Nothing
     * to wait for unless the replication is synchronous.
     */
    default void awaitReplicated() {
        // nothing to wait for
    }

    /**
     * Called once the message is on the socket.
     *
     * @param messageType the type of the message
     * @param seqNum      its MsgSeqNum(34)
     * @param message     the message as it went out
     */
    void afterWrite(MessageType messageType, long seqNum, ByteBuffer message);

    /**
     * Called when the socket write failed: stores the message unless {@link #beforeWrite} did, so the peer can ask for
     * it. It is not logged, as it never went out.
     *
     * @param messageType the type of the message
     * @param seqNum      its MsgSeqNum(34)
     * @param message     the message that did not go out
     */
    void afterFailedWrite(MessageType messageType, long seqNum, ByteBuffer message);

    /**
     * Called for a message with no connection to go out on, instead of every other method: it is stored, so the peer
     * asks for it once it logs on, and not logged.
     *
     * @param messageType the type of the message
     * @param seqNum      its MsgSeqNum(34)
     * @param message     the message that did not go out
     */
    void withoutConnection(MessageType messageType, long seqNum, ByteBuffer message);

    /**
     * Called instead of {@link #beforeWrite} and {@link #awaitReplicated} for a message whose answer is timed. It does
     * everything there is to do, the log included, so that nothing holds the session's thread while the answer comes
     * in. Nothing is called after the write.
     *
     * @param messageType the type of the message
     * @param seqNum      its MsgSeqNum(34)
     * @param message     the message as it goes out
     */
    void beforeTimedWrite(MessageType messageType, long seqNum, ByteBuffer message);

    /**
     * Called once a retransmission is on the socket: it is logged, as it is stored already.
     *
     * @param messageType the type of the message
     * @param message     the message as it went out
     */
    void afterResend(MessageType messageType, ByteBuffer message);

    /**
     * Whether sent messages are logged, so whether the event of a failed write may show the message.
     */
    boolean isLoggingOutgoing();
}
