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
package org.lolaf.staffix.stores.components.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.valfirst.slf4jtest.TestLoggerFactory;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.assertj.core.util.Throwables;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.testkit.AbstractPersistentComponentsStorePlaceholdersTest;
import org.lolaf.staffix.stores.loggers.slf4j.Slf4jMessagesLoggerSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tracing.otlp.OtelTracingSettings;
import org.slf4j.event.Level;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

abstract class AbstractJdbcComponentsStoreTest extends AbstractPersistentComponentsStorePlaceholdersTest {

    private static final String ENGINE = "engine-a";
    private static final String STORE = "test";
    private static final String ROW = "fix_components row engine-a/test/";
    private static final ObjectRef<DataSource> DATA_SOURCE = ObjectRef.of("components", DataSource.class);

    private HikariDataSource dataSource;

    abstract HikariConfig dataSourceConfig();

    abstract String schemaResourceName();

    @BeforeEach
    void createTable() throws SQLException, IOException {
        dataSource = new HikariDataSource(dataSourceConfig());
        for (String sql : readSchema().split(";")) {
            if (!sql.isBlank()) {
                try {
                    execute(sql.trim());
                } catch (SQLException e) {
                    // ORA-00942: the first drop finds no table
                    if (e.getErrorCode() != 942) {
                        throw e;
                    }
                }
            }
        }
    }

    @AfterEach
    void closeDataSource() {
        dataSource.close();
        TestLoggerFactory.clearAll();
    }

    private String readSchema() throws IOException {
        try (InputStream schema = getClass().getResourceAsStream("/db/" + schemaResourceName())) {
            assertThat(schema).isNotNull();
            return new String(schema.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void execute(String sql, Object... parameters) throws SQLException {
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            statement.execute();
        }
    }

    private void insertRow(String component, String settings) throws SQLException {
        execute("INSERT INTO fix_components (engine_id, store_instance_id, component, settings, version, updated_at)"
                + " VALUES (?, ?, ?, ?, 1, ?)", ENGINE, STORE, component, settings, Timestamp.from(Instant.now()));
    }

    private List<String> rows(String column) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT " + column + " FROM fix_components")) {
            while (resultSet.next()) {
                rows.add(resultSet.getString(1));
            }
        }
        return rows;
    }

    private ComponentsStore storeOf(String engineId, String instanceId) {
        ComponentsStore store = JdbcComponentsStoreSettings.builder().instanceId(instanceId).dataSource(DATA_SOURCE).build()
                .instance(ObjectRegistry.of(Map.of(DATA_SOURCE.getName(), dataSource)));
        store.bind(engineId);
        return store;
    }

    private ComponentsStore loadedStore() {
        ComponentsStore store = openStore();
        store.load();
        return store;
    }

    @Override
    protected ComponentsStore openStore() {
        return storeOf(ENGINE, STORE);
    }

    @Override
    protected String savedComponents() throws SQLException {
        return String.join("\n", rows("settings"));
    }

    private static ComponentDefinition<?> orders(int maxEntries) {
        return ComponentDefinition.of(MemoryMessageStoreSettings.builder().instanceId("orders").maxEntriesInMemory(maxEntries).build());
    }

    private static List<ComponentSettings<?>> load(ComponentsStore store) {
        return store.load().stream().map(ComponentDefinition::getSettings).collect(Collectors.toList());
    }

    private static List<String> errors() {
        return TestLoggerFactory.getTestLogger(JdbcComponentsStore.class).getAllLoggingEvents().stream()
                .filter(event -> event.getLevel() == Level.ERROR).map(event -> event.getFormattedMessage()).collect(Collectors.toList());
    }

    private void refused(String message) {
        assertThatThrownBy(openStore()::load).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }

    @Test
    void whatIsSavedIsThereOnceOpenedAgainInTheOrderOfTheNames() throws SQLException {
        ComponentsStore store = loadedStore();
        store.save(ComponentDefinition.of(OtelTracingSettings.builder().otlpEndpointUrl("http://collector:4318").build()));
        store.save(orders(5));
        store.save(ComponentDefinition.of(Slf4jMessagesLoggerSettings.builder().build()));

        List<ComponentSettings<?>> loaded = load(openStore());

        assertThat(rows("component")).containsExactlyInAnyOrder("messages-store.orders", "messages-logger.default",
                "session-plugin.OtelTracingSettings.default");
        assertThat(loaded).extracting(ComponentSettings::describe)
                .containsExactly("messages-logger 'default'", "messages-store 'orders'", "session-plugin 'default'");
        assertThat(loaded.get(1)).usingRecursiveComparison().isEqualTo(orders(5).getSettings());
        assertThat(store.isPersistent()).isTrue();
    }

    @Test
    void aYamlDocumentIsSavedAsJson() throws Exception {
        String yaml = "# ours\nschemaVersion: 1\ntype: MemoryMessageStoreSettings\ninstanceId: orders\nmaxEntriesInMemory: 5\n";

        ComponentDefinition<?> saved = loadedStore().save(ComponentDefinition.of(orders(5).getSettings(), yaml, Map.of()));

        String json = rows("settings").get(0);
        assertThat(new ObjectMapper().readTree(json).get("maxEntriesInMemory").asInt()).isEqualTo(5);
        assertThat(saved.getDocument()).contains(json);
    }

    /**
     * Longer than what Oracle takes as a {@code varchar2}, which is at most 32767 bytes.
     */
    @Test
    void aLongDocumentIsSavedWhole() {
        OtelTracingSettings tracing = OtelTracingSettings.builder().otlpEndpointUrl("http://collector:4318")
                .header("tenant", "x".repeat(100_000)).build();
        ComponentsStore store = loadedStore();

        store.save(ComponentDefinition.of(tracing));
        store.save(ComponentDefinition.of(tracing.toBuilder().header("desk", "y".repeat(100_000)).build()));

        assertThat(settingsOf(openStore().load().get(0)).getHeaders())
                .containsEntry("tenant", "x".repeat(100_000)).containsEntry("desk", "y".repeat(100_000));
    }

    @Test
    void aComponentIsReplacedAsOftenAsNeeded() throws SQLException {
        ComponentsStore store = loadedStore();
        store.save(orders(5));
        store.save(orders(6));
        store.save(orders(7));

        assertThat(rows("version")).containsExactly("3");
        ComponentsStore reopened = loadedStore();
        reopened.save(orders(8));
        assertThat(load(openStore())).extracting("maxEntriesInMemory").containsExactly(8);
    }

    @Test
    void aRemovedComponentLosesItsRow() throws SQLException {
        ComponentsStore store = loadedStore();
        store.save(orders(5));
        store.save(ComponentDefinition.of(Slf4jMessagesLoggerSettings.builder().build()));

        store.remove(orders(6));
        store.remove(ComponentDefinition.of(MemoryMessageStoreSettings.builder().instanceId("unknown").build()));

        assertThat(rows("component")).containsExactly("messages-logger.default");
        assertThat(store.load()).hasSize(1);
    }

    @Test
    void enginesAndStoresSharingTheTableEachHaveTheirOwnComponents() {
        ComponentsStore otherEngine = storeOf("engine-b", STORE);
        ComponentsStore otherStore = storeOf(ENGINE, "other");
        loadedStore().save(orders(1));
        otherEngine.save(orders(2));
        otherStore.save(orders(3));

        otherEngine.remove(orders(2));

        assertThat(load(openStore())).extracting("maxEntriesInMemory").containsExactly(1);
        assertThat(load(storeOf("engine-b", STORE))).isEmpty();
        assertThat(load(storeOf(ENGINE, "other"))).extracting("maxEntriesInMemory").containsExactly(3);
    }

    @Test
    void aChangeMadeMeanwhileIsNotOverwritten() {
        ComponentsStore store = loadedStore();
        store.save(orders(1));
        loadedStore().save(orders(2));

        assertThatThrownBy(() -> store.save(orders(3))).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("messages-store 'orders' was changed or removed in fix_components since this engine read it");
        assertThat(load(openStore())).extracting("maxEntriesInMemory").containsExactly(2);

        store.remove(orders(1));
        store.save(orders(3));
        assertThat(load(openStore())).extracting("maxEntriesInMemory").containsExactly(3);
    }

    @Test
    void aComponentAddedMeanwhileIsNotOverwritten() {
        ComponentsStore store = loadedStore();
        loadedStore().save(orders(2));

        assertThatThrownBy(() -> store.save(orders(3))).isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("fix_components already has messages-store 'orders', added since this engine read it");
        assertThat(load(openStore())).extracting("maxEntriesInMemory").containsExactly(2);
    }

    @Test
    void whyTheDatabaseRefusedAChangeIsOnlyInTheLog() throws SQLException {
        ComponentsStore store = loadedStore();
        execute("DROP TABLE fix_components");

        assertThatThrownBy(() -> store.save(orders(1))).isInstanceOf(IllegalStateException.class)
                .hasMessage("Unable to add messages-store 'orders' in fix_components: the log of the engine tells why");
        assertThat(errors()).containsExactly("Unable to add messages-store 'orders' (MemoryMessageStoreSettings) in fix_components");
    }

    @Test
    void aChangeIsCommittedOnADataSourceThatDoesNotItself() {
        dataSource.close();
        HikariConfig config = dataSourceConfig();
        config.setAutoCommit(false);
        dataSource = new HikariDataSource(config);

        loadedStore().save(orders(1));

        assertThat(load(openStore())).extracting("maxEntriesInMemory").containsExactly(1);
    }

    @Test
    void aRowThatCannotBeUsedIsNamedWithItsProblem() throws SQLException {
        insertRow("messages-store.orders", "{\"schemaVersion\": 99}");
        refused(ROW + "messages-store.orders");

        execute("UPDATE fix_components SET settings = ?", "{\"schemaVersion\": 1, \"type\": \"Unknown\"}");
        refused(ROW + "messages-store.orders: no component of type 'Unknown'");

        execute("UPDATE fix_components SET settings = ?", "{\"schemaVersion\": 1, \"type\": \"MemoryMessageStoreSettings\","
                + " \"instanceId\": \"other\"}");
        refused(ROW + "messages-store.orders holds the settings of messages-store.other");

        execute("UPDATE fix_components SET settings = ?", "{\"schemaVersion\": 1, \"type\": \"MemoryMessageStoreSettings\","
                + " \"instanceId\": \"orders\", \"maxEntriesInMemory\": \"${env:STAFFIX_TEST_NOT_SET}\"}");
        refused("STAFFIX_TEST_NOT_SET");
    }

    @Test
    void aSecretIsNotShownWhenTheJsonIsWrong() throws SQLException {
        insertRow("session-plugin.OtelTracingSettings.default", "{\"schemaVersion\": 1, \"password\": secret}");

        assertThatThrownBy(openStore()::load)
                .hasMessageContaining(ROW + "session-plugin.OtelTracingSettings.default is not valid JSON, at line ")
                .satisfies(failure -> assertThat(Throwables.getStackTrace(failure)).doesNotContain("secret"));
    }

    /**
     * The admin API reads the documents as YAML, which takes no tab for indentation.
     */
    @Test
    void aRowIndentedByHandWithTabsCanBeChanged() throws Exception {
        insertRow("messages-store.orders",
                "{\n\t\"schemaVersion\": 1,\n\t\"type\": \"MemoryMessageStoreSettings\",\n\t\"instanceId\": \"orders\"\n}");
        ComponentsStore store = openStore();

        assertThat(documentOf(store.load().get(0)).get("instanceId").asText()).isEqualTo("orders");
        store.save(orders(5));

        assertThat(load(openStore())).extracting("maxEntriesInMemory").containsExactly(5);
    }

    @Test
    void theTableCanHaveAPrefix() throws SQLException {
        execute("ALTER TABLE fix_components RENAME TO gateway_fix_components");
        try {
            ComponentsStore store = JdbcComponentsStoreSettings.builder().dataSource(DATA_SOURCE).tablePrefix("gateway").build()
                    .instance(ObjectRegistry.of(Map.of(DATA_SOURCE.getName(), dataSource)));
            store.bind(ENGINE);
            store.save(orders(5));

            assertThat(store.load()).hasSize(1);
        } finally {
            execute("DROP TABLE gateway_fix_components");
        }
    }

    @Test
    void aComponentAddedToARunningEngineIsThereOnceItRestarts() {
        insertMessageStoreOfTheEngine();
        FixEngine engine = engine();
        engine.start();
        try {
            ((AdminApi) engine).addComponent(STORE, orders(5));
        } finally {
            engine.stop(Deadline.unlimited());
        }

        assertThat(((AdminApi) engine()).getChangeableComponents()).extracting(component -> component.getSettings().getInstanceId())
                .containsExactly("default", "orders");
    }

    private void insertMessageStoreOfTheEngine() {
        loadedStore().save(ComponentDefinition.of(MemoryMessageStoreSettings.builder().build()));
    }

    private FixEngine engine() {
        return FixEngineBuilder.builder()
                .instanceId(ENGINE)
                .registerObject(DATA_SOURCE, dataSource)
                .componentsStore(JdbcComponentsStoreSettings.builder().instanceId(STORE).dataSource(DATA_SOURCE).build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().build())
                .build().instance();
    }
}
