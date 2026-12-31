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
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.StoredMessageFilter;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.util.Map;
import javax.sql.DataSource;
import java.nio.ByteBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class TestJdbcMessageStoreSettings {

    private static final FixSessionId SESSION_ID = FixSessionId.of("test", FixRegularVersion.VERSION_44, "sender", "target");
    private static final MessageType HEARTBEAT = MessageType.of("0", true);
    private static final MessageType NEW_ORDER_SINGLE = MessageType.of("D", false);

    private static final ObjectRef<DataSource> DATA_SOURCE = ObjectRef.of("orders", DataSource.class);
    private static final ObjectRef<StoredMessageFilter> NO_HEARTBEATS = ObjectRef.of("no-heartbeats", StoredMessageFilter.class);
    private static final StoredMessageFilter HEARTBEATS_FILTER = (messageType, message) -> messageType.equals(HEARTBEAT);
    private static final ObjectRegistry OBJECTS = ObjectRegistry.of(Map.of(DATA_SOURCE.getName(), mock(DataSource.class),
            NO_HEARTBEATS.getName(), HEARTBEATS_FILTER));

    private static FixSessionMessagesStore sessionStore(JdbcMessageStoreSettings settings) {
        return new JdbcMessagesStore(settings, OBJECTS).getStore(SESSION_ID, mock(Probes.class));
    }

    @Test
    void theEngineFindsTheJdbcStoreFromItsSettings() {
        JdbcMessageStoreSettings settings = JdbcMessageStoreSettings.builder().dataSource(DATA_SOURCE).build();

        assertThat(settings.instance(OBJECTS)).isInstanceOf(JdbcMessagesStore.class);
    }

    @Test
    void aDataSourceThatIsNotRegisteredIsRefused() {
        JdbcMessageStoreSettings settings = JdbcMessageStoreSettings.builder().dataSource(ObjectRef.of("trades", DataSource.class)).build();

        assertThatThrownBy(() -> settings.instance(OBJECTS)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No object is registered as 'trades', the DataSource ones are [orders]");
    }

    @Test
    void aFetchSizeThatIsNotPositiveIsRefused() {
        assertThat(SettingsChecker.violations(JdbcMessageStoreSettings.builder().dataSource(DATA_SOURCE).findFetchSize(0).build()))
                .containsExactly("findFetchSize must be positive, got 0");
    }

    @Test
    void byDefaultEveryMessageIsStored() {
        FixSessionMessagesStore store = sessionStore(JdbcMessageStoreSettings.builder().dataSource(DATA_SOURCE).build());

        assertThat(store.filter(HEARTBEAT, ByteBuffer.allocate(0))).isFalse();
        assertThat(store.filter(NEW_ORDER_SINGLE, ByteBuffer.allocate(0))).isFalse();
    }

    @Test
    void theConfiguredMessageFilterDecidesWhichMessagesAreLeftOut() {
        FixSessionMessagesStore store = sessionStore(JdbcMessageStoreSettings.builder()
                .dataSource(DATA_SOURCE)
                .messageFilter(NO_HEARTBEATS)
                .build());

        assertThat(store.filter(HEARTBEAT, ByteBuffer.allocate(0))).isTrue();
        assertThat(store.filter(NEW_ORDER_SINGLE, ByteBuffer.allocate(0))).isFalse();
    }
}
