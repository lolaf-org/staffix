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
package org.lolaf.staffix.stores.messages.memory;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.StoredMessageFilter;
import org.lolaf.staffix.stores.messages.testkit.AbstractMessagesStoreTest;

import java.nio.ByteBuffer;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Test class for {@link MemoryMessagesStore} using the generic test kit.
 */
class TestMemoryMessagesStore extends AbstractMessagesStoreTest {

    @Override
    protected FixMessagesStore createStore() {
        return new MemoryMessagesStore(MemoryMessageStoreSettings.builder()
                .useDirectMemory(false)
                .build(), ObjectRegistry.empty());
    }

    @Test
    void theNamedFilterChoosesWhatIsNotStored() {
        StoredMessageFilter adminMessages = (messageType, message) -> messageType.isAdmin();
        FixMessagesStore store = MemoryMessageStoreSettings.builder()
                .messageFilter(ObjectRef.of("admin", StoredMessageFilter.class))
                .build().instance(ObjectRegistry.of(Map.of("admin", adminMessages)));

        assertThat(store.getStore(sessionId, mock(Probes.class)).filter(MessageType.of("0", true), ByteBuffer.allocate(0))).isTrue();
        assertThat(store.getStore(sessionId, mock(Probes.class)).filter(MessageType.of("D", false), ByteBuffer.allocate(0))).isFalse();
    }
}