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

import org.lolaf.staffix.api.codec.FixFieldsEncoder;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.RttMeasurement;
import org.lolaf.staffix.api.time.UTCTime;

import java.nio.ByteBuffer;

/**
 * The callbacks of a {@link FixSessionPlugin} that a plugin may leave unused, see {@link FixSessionPlugin#isUsing}.
 */
public enum PluginCallback {

    /**
     * {@link FixSessionPlugin#onLogon}
     */
    LOGON("onLogon"),
    /**
     * {@link FixSessionPlugin#onLogout}
     */
    LOGOUT("onLogout"),
    /**
     * {@link FixSessionPlugin#onMessageDecodingStarted}
     */
    MESSAGE_DECODING_STARTED("onMessageDecodingStarted", MessageType.class, long.class, UTCTime.class),
    /**
     * {@link FixSessionPlugin#onMessageDecodingFinished}
     */
    MESSAGE_DECODING_FINISHED("onMessageDecodingFinished", MessageType.class, long.class, UTCTime.class, long.class),
    /**
     * {@link FixSessionPlugin#onMessageReceived}
     */
    MESSAGE_RECEIVED("onMessageReceived", MessageType.class, int.class, long.class, UTCTime.class, long.class),
    /**
     * {@link FixSessionPlugin#getMessageEncodingToken}
     */
    MESSAGE_ENCODING_TOKEN("getMessageEncodingToken", MessageType.class, long.class),
    /**
     * {@link FixSessionPlugin#onMessageEncodingStarted}
     */
    MESSAGE_ENCODING_STARTED("onMessageEncodingStarted", MessageType.class, long.class, Object.class),
    /**
     * {@link FixSessionPlugin#onMessageEncodedBody}
     */
    MESSAGE_ENCODED_BODY("onMessageEncodedBody", MessageType.class, ByteBuffer.class, FixFieldsEncoder.class, long.class, Object.class),
    /**
     * {@link FixSessionPlugin#onMessageEncodingFinished}
     */
    MESSAGE_ENCODING_FINISHED("onMessageEncodingFinished", MessageType.class, long.class, Object.class, long.class),
    /**
     * {@link FixSessionPlugin#onMessageSent}
     */
    MESSAGE_SENT("onMessageSent", MessageType.class, int.class, long.class, UTCTime.class, long.class),
    /**
     * {@link FixSessionPlugin#onRttMeasurement}
     */
    RTT_MEASUREMENT("onRttMeasurement", RttMeasurement.class);

    private final String methodName;
    private final Class<?>[] parameterTypes;

    PluginCallback(String methodName, Class<?>... parameterTypes) {
        this.methodName = methodName;
        this.parameterTypes = parameterTypes;
    }

    boolean isOverriddenBy(Class<?> pluginClass) {
        try {
            return pluginClass.getMethod(methodName, parameterTypes).getDeclaringClass() != FixSessionPlugin.class;
        } catch (NoSuchMethodException ex) {
            throw new IllegalStateException("FixSessionPlugin has no " + methodName + " callback with these parameters", ex);
        }
    }
}
