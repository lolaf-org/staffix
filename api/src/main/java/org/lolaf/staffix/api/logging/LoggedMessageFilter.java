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
package org.lolaf.staffix.api.logging;

import org.lolaf.staffix.api.msg.MessageType;

/**
 * Chooses the messages a logger leaves out, such as heartbeats, which otherwise dominate a quiet session's log. Called on
 * the message path unless the session goes through the async messages pipeline.
 */
@FunctionalInterface
public interface LoggedMessageFilter {

    /**
     * Logs every message.
     */
    LoggedMessageFilter NONE = (messageType, eventType) -> false;

    /**
     * Whether a message is left out of the log.
     *
     * @param messageType the message's type
     * @param eventType   whether the message was received or sent
     * @return true for a message that is not logged
     */
    boolean excludes(MessageType messageType, FixMessagesLogger.LogEventType eventType);
}
