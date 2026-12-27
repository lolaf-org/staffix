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
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.stores.messages.testkit.AbstractMessagesStoreTest;

import java.util.Map;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class TestJdbcMessagesStore extends AbstractMessagesStoreTest {

    private static final ObjectRef<DataSource> DATA_SOURCE = ObjectRef.of("orders", DataSource.class);
    private static final ObjectRef<DataSource> OTHER_DATA_SOURCE = ObjectRef.of("archive", DataSource.class);
    private static final ObjectRegistry OBJECTS = ObjectRegistry.of(Map.of(DATA_SOURCE.getName(), mock(DataSource.class),
            OTHER_DATA_SOURCE.getName(), mock(DataSource.class)));

    @Override
    protected FixMessagesStore createStore() {
        JdbcMessageStoreSettings settings = JdbcMessageStoreSettings.builder()
                .instanceId("test-instance")
                .dataSource(DATA_SOURCE)
                .tablePrefix("")
                .build();

        return new JdbcMessagesStore(settings, OBJECTS);
    }

    private static JdbcMessagesStore storeNamed(String storageIdentity, ObjectRef<DataSource> dataSource, String tablePrefix) {
        return new JdbcMessagesStore(JdbcMessageStoreSettings.builder().storageIdentity(storageIdentity)
                .dataSource(dataSource).tablePrefix(tablePrefix).build(), OBJECTS);
    }

    @Test
    void aStorageIdentitySetByHandDoesNotHideOtherTablesOrAnotherDatabase() {
        JdbcMessagesStore replaced = storeNamed("node 1", DATA_SOURCE, "a_");

        assertThat(storeNamed("node 1", DATA_SOURCE, "a_").isSameStorageAs(replaced)).isTrue();
        assertThat(storeNamed("node 1", DATA_SOURCE, "b_").isSameStorageAs(replaced)).isFalse();
        assertThat(storeNamed("node 1", OTHER_DATA_SOURCE, "a_").isSameStorageAs(replaced)).isFalse();
    }

    @Test
    void theStorageIdentityReadFromTheDatabaseIsEnough() {
        assertThat(storeNamed(null, OTHER_DATA_SOURCE, "").isSameStorageAs(storeNamed(null, DATA_SOURCE, ""))).isTrue();
    }

    @Test
    void aTablePrefixThatIsNotAPlainIdentifierIsRefused() {
        JdbcMessageStoreSettings settings = JdbcMessageStoreSettings.builder()
                .dataSource(DATA_SOURCE)
                .tablePrefix("fix; DROP TABLE accounts; --")
                .build();

        assertThatThrownBy(() -> new JdbcMessagesStore(settings, OBJECTS)).isInstanceOf(IllegalArgumentException.class);
    }
}
