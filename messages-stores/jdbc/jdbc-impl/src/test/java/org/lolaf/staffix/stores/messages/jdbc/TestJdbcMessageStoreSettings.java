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
package org.lolaf.staffix.stores.messages.jdbc;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.version.FixRegularVersion;

import javax.sql.DataSource;
import java.nio.ByteBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TestJdbcMessageStoreSettings {

    private static final FixSessionId SESSION_ID = FixSessionId.of("test", FixRegularVersion.VERSION_44, "sender", "target");
    private static final MessageType HEARTBEAT = MessageType.of("0", true);
    private static final MessageType NEW_ORDER_SINGLE = MessageType.of("D", false);

    private static FixSessionMessagesStore sessionStore(JdbcMessageStoreSettings settings) {
        return new JdbcMessagesStore(settings).getStore(SESSION_ID, mock(Probes.class));
    }

    @Test
    void theEngineFindsTheJdbcStoreFromItsSettings() {
        JdbcMessageStoreSettings settings = JdbcMessageStoreSettings.builder().dataSource(mock(DataSource.class)).build();

        assertThat(settings.instance()).isInstanceOf(JdbcMessagesStore.class);
    }

    @Test
    void byDefaultEveryMessageIsStored() {
        FixSessionMessagesStore store = sessionStore(JdbcMessageStoreSettings.builder().dataSource(mock(DataSource.class)).build());

        assertThat(store.filter(HEARTBEAT, ByteBuffer.allocate(0))).isFalse();
        assertThat(store.filter(NEW_ORDER_SINGLE, ByteBuffer.allocate(0))).isFalse();
    }

    @Test
    void theConfiguredMessageFilterDecidesWhichMessagesAreLeftOut() {
        FixSessionMessagesStore store = sessionStore(JdbcMessageStoreSettings.builder()
                .dataSource(mock(DataSource.class))
                .messageFilter((messageType, message) -> messageType.equals(HEARTBEAT))
                .build());

        assertThat(store.filter(HEARTBEAT, ByteBuffer.allocate(0))).isTrue();
        assertThat(store.filter(NEW_ORDER_SINGLE, ByteBuffer.allocate(0))).isFalse();
    }
}
