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
package org.lolaf.staffix.api.stores;

import org.lolaf.staffix.api.msg.MessageType;

import java.nio.ByteBuffer;

/**
 * Chooses the sent messages a store does not keep, which it then cannot replay on a ResendRequest. Called on the session's
 * thread for each one, so it must neither block nor allocate.
 */
@FunctionalInterface
public interface StoredMessageFilter {

    /**
     * Stores every message.
     */
    StoredMessageFilter NONE = (messageType, message) -> false;

    /**
     * Whether a message is left out of the store.
     *
     * @param messageType the message's type
     * @param message     the encoded message, between its position and limit, which must be left as they are
     * @return true for a message that is not stored
     */
    boolean excludes(MessageType messageType, ByteBuffer message);
}
