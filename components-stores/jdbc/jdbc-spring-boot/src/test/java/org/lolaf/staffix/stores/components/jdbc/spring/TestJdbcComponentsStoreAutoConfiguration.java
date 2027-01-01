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
package org.lolaf.staffix.stores.components.jdbc.spring;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.spring.boot.StaffixAutoConfiguration;
import org.lolaf.staffix.spring.boot.spi.FixMessagesStoreSettingsContributor;
import org.lolaf.staffix.spring.boot.spi.FixSessionsSettingsStoreSettingsContributor;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class TestJdbcComponentsStoreAutoConfiguration {

    @Container
    private static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));

    private static final String DATA_SOURCE = "staffix.components-store-jdbc.data-source-bean=componentsDb";
    private static final String PREFIX = "staffix.components-store-jdbc.table-prefix=desk";

    private final ApplicationContextRunner application = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(StaffixAutoConfiguration.class, JdbcComponentsStoreAutoConfiguration.class))
            .withUserConfiguration(Application.class)
            .withPropertyValues("staffix.engine.instance-id=gateway");

    @BeforeEach
    void createTable() throws SQLException {
        execute("DROP TABLE IF EXISTS desk_fix_components");
        execute("CREATE TABLE desk_fix_components (engine_id varchar(255), store_instance_id varchar(255), component varchar(255),"
                + " settings text, version bigint, updated_at timestamp with time zone,"
                + " PRIMARY KEY (engine_id, store_instance_id, component))");
    }

    private static void execute(String sql) throws SQLException {
        try (Connection connection = dataSource().getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static DataSource dataSource() {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(postgres.getJdbcUrl());
        dataSource.setUser(postgres.getUsername());
        dataSource.setPassword(postgres.getPassword());
        return dataSource;
    }

    private static List<MemoryMessageStoreSettings> messagesStores(FixEngine engine) {
        return ((AdminApi) engine).getComponentsSettings().stream()
                .filter(MemoryMessageStoreSettings.class::isInstance)
                .map(MemoryMessageStoreSettings.class::cast)
                .toList();
    }

    @Test
    void theComponentsOfTheTableJoinThoseOfTheProperties() throws SQLException {
        execute("INSERT INTO desk_fix_components VALUES ('gateway', 'jdbc', 'messages-store.orders', '{\"schemaVersion\": 1,"
                + " \"type\": \"MemoryMessageStoreSettings\", \"instanceId\": \"orders\", \"maxEntriesInMemory\": \"${orders.max}\"}', 1, now())");

        application.withPropertyValues(DATA_SOURCE, PREFIX, "orders.max=12").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(messagesStores(context.getBean(FixEngine.class))).hasSize(2).last().satisfies(store -> {
                assertThat(store.getInstanceId()).isEqualTo("orders");
                assertThat(store.getMaxEntriesInMemory()).isEqualTo(12);
            });
        });
    }

    @Test
    void aComponentAddedWhileTheApplicationRunsIsThereAtItsNextStart() {
        MemoryMessageStoreSettings orders = MemoryMessageStoreSettings.builder().instanceId("orders").build();
        ApplicationContextRunner configured = application.withPropertyValues(DATA_SOURCE, PREFIX);

        configured.run(context -> ((AdminApi) context.getBean(FixEngine.class))
                .addComponent(JdbcComponentsStoreContributor.INSTANCE_ID, ComponentDefinition.of(orders)));

        configured.run(context -> assertThat(messagesStores(context.getBean(FixEngine.class)))
                .extracting(MemoryMessageStoreSettings::getInstanceId).containsExactly("memory", "orders"));
    }

    @Test
    void withoutADataSourceThereIsNoStore() {
        application.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(((AdminApi) context.getBean(FixEngine.class)).getComponentsStoresInstanceIds()).containsExactly("default");
        });
    }

    @Test
    void aTablePrefixWithoutADataSourceStopsTheApplication() {
        application.withPropertyValues(PREFIX).run(context -> assertThat(context).getFailure().hasStackTraceContaining(
                "staffix.components-store-jdbc.table-prefix is set without staffix.components-store-jdbc.data-source-bean"));
    }

    @Configuration(proxyBeanMethods = false)
    static class Application {

        @Bean
        FixMessagesStoreSettingsContributor messagesStore() {
            return registry -> registry.put("memory", MemoryMessageStoreSettings.builder().instanceId("memory").build());
        }

        @Bean
        FixSessionsSettingsStoreSettingsContributor sessionsSettingsStore() {
            return registry -> registry.put("default", MemorySessionsSettingsStoreSettings.builder().build());
        }

        @Bean
        DataSource componentsDb() {
            return dataSource();
        }
    }
}
