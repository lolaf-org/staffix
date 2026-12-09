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
package org.lolaf.staffix.api.session.plugins;

import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.time.UTCTime;

/**
 * The timing callbacks of a {@link FixSessionPlugin}, with the time the session made them, for a plugin that measures
 * durations. A wrapper replaying callbacks later on another thread, such as the async one, calls these instead, so a
 * duration ends when the session finished and not when the replay ran.
 *
 * <p>The engine itself never calls them: unwrapped, the plugin receives the plain callbacks and reads the clock there.
 *
 * @param <T> the plugin's encoding token type
 */
public interface DurationMeasuringPlugin<T> {

    /**
     * {@link FixSessionPlugin#onMessageDecodingFinished}, with the time it was called.
     *
     * @param messageType             the type of the FIX message that was decoded
     * @param localReceiveTimeInNanos the local timestamp in nanoseconds when the message was received
     * @param localReceiveTime        the local timestamp when the message was received
     * @param endTimeInNanos          when the session called back, on the {@link System#nanoTime()} clock
     */
    void onMessageDecodingFinished(MessageType messageType, long localReceiveTimeInNanos, UTCTime localReceiveTime,
                                   long endTimeInNanos);

    /**
     * {@link FixSessionPlugin#onMessageReceived}, with the time it was called.
     *
     * @param messageType             the type of the FIX message
     * @param payloadSize             the size of the message payload in bytes
     * @param localReceiveTimeInNanos the local timestamp in nanoseconds when the message was received
     * @param localReceiveTime        the local timestamp when the message was received
     * @param endTimeInNanos          when the session called back, on the {@link System#nanoTime()} clock
     */
    void onMessageReceived(MessageType messageType, int payloadSize, long localReceiveTimeInNanos, UTCTime localReceiveTime,
                           long endTimeInNanos);

    /**
     * {@link FixSessionPlugin#onMessageEncodingFinished}, with the time it was called.
     *
     * @param messageType              the type of the FIX message that was encoded
     * @param encodingStartTimeInNanos the local timestamp in nanoseconds when encoding started
     * @param encodingToken            the token this plugin returned from {@link FixSessionPlugin#getMessageEncodingToken}
     *                                 for this message, or {@code null}
     * @param endTimeInNanos           when the session called back, on the {@link System#nanoTime()} clock
     */
    void onMessageEncodingFinished(MessageType messageType, long encodingStartTimeInNanos, T encodingToken,
                                   long endTimeInNanos);

    /**
     * {@link FixSessionPlugin#onMessageSent}, with the time it was called.
     *
     * @param messageType             the type of the FIX message
     * @param payloadSize             the size of the message payload in bytes
     * @param localSendingTimeInNanos the local timestamp in nanoseconds when the message was sent
     * @param localSendingTime        the local timestamp when the message was sent
     * @param endTimeInNanos          when the session called back, on the {@link System#nanoTime()} clock
     */
    void onMessageSent(MessageType messageType, int payloadSize, long localSendingTimeInNanos, UTCTime localSendingTime,
                       long endTimeInNanos);
}
