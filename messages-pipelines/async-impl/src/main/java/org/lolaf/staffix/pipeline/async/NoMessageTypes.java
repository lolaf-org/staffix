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

import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;

import java.util.Collection;
import java.util.List;

/**
 * For log entries read outside a session, so without its dictionary: their types are kept as their codes.
 */
final class NoMessageTypes implements MessageTypeRegistry {

    static final NoMessageTypes INSTANCE = new NoMessageTypes();

    private NoMessageTypes() {
    }

    @Override
    public FixDictionaryId getTargetDictionary() {
        throw new UnsupportedOperationException("Outside any session, so of no dictionary");
    }

    @Override
    public MessageType find(String messageType) {
        return null;
    }

    @Override
    public MessageType find(int messageTypeHash) {
        return null;
    }

    @Override
    public Collection<MessageType> getMessageTypes() {
        return List.of();
    }
}
