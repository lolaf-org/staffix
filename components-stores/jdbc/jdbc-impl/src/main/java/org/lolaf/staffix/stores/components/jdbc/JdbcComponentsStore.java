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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import lombok.Getter;
import lombok.Value;
import lombok.experimental.Delegate;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.components.document.ComponentDocuments;
import org.lolaf.staffix.components.document.StoredComponents;
import org.lolaf.staffix.settings.document.SettingsDocuments;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Keeps each component as JSON in one row of {@code fix_components}, keyed by the engine id, this store's instance id and
 * the component's name, so the engines and stores sharing the table each have only their own components.
 *
 * <p>A component is replaced only at the {@code version} this store read or wrote: a change made meanwhile by another
 * writer fails the write instead of being overwritten.
 */
@Slf4j
public class JdbcComponentsStore implements ComponentsStore {

    private static final String INTEGRITY_VIOLATION = "23";

    @Getter
    private final String instanceId;
    @Getter
    private final List<ConfigValueResolver> configValueResolvers;
    private final DataSource dataSource;
    private final String tableName;
    private final ObjectMapper rowMapper;
    private final StoredComponents storedComponents;
    private final List<Row<?>> components;
    private @Nullable String engineId;

    protected JdbcComponentsStore(JdbcComponentsStoreSettings settings, ObjectRegistry objects) {
        this.instanceId = settings.getInstanceId();
        this.configValueResolvers = settings.getConfigValueResolvers();
        this.dataSource = objects.get(settings.getDataSource());
        this.tableName = settings.getTablePrefix().isEmpty() ? "fix_components" : settings.getTablePrefix() + "_fix_components";
        this.rowMapper = strict(new ObjectMapper());
        // the admin API gives YAML documents, which JSON is too
        this.storedComponents = new StoredComponents(strict(new ObjectMapper(new YAMLFactory())), configValueResolvers);
        this.components = new ArrayList<>();
    }

    private static ObjectMapper strict(ObjectMapper mapper) {
        return mapper.enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Override
    public synchronized void bind(String engineId) {
        this.engineId = engineId;
    }

    private String getEngineId() {
        if (engineId == null) {
            throw new IllegalStateException("The components store '" + instanceId + "' is not bound to an engine");
        }
        return engineId;
    }

    @Override
    public synchronized List<ComponentDefinition<?>> load() {
        configValueResolvers.forEach(ConfigValueResolver::refresh);
        List<Row<?>> rows = readRows();
        rows.sort(Comparator.comparing(Row::getName));
        components.clear();
        components.addAll(rows);
        components.forEach(component -> log.info("Loaded {} from {}", StoredComponents.describe(component), tableName));
        return List.copyOf(components);
    }

    private List<Row<?>> readRows() {
        List<Row<?>> rows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement select = connection.prepareStatement("SELECT component, settings, version FROM " + tableName
                     + " WHERE engine_id = ? AND store_instance_id = ?")) {
            setParameters(select, getEngineId(), instanceId);
            try (ResultSet resultSet = select.executeQuery()) {
                while (resultSet.next()) {
                    rows.add(toRow(resultSet.getString("component"), resultSet.getString("settings"), resultSet.getLong("version")));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Unable to read the components of engine " + getEngineId() + " and store " + instanceId
                    + " from " + tableName, e);
        }
        return rows;
    }

    private Row<?> toRow(String name, String settings, long version) {
        String source = tableName + " row " + getEngineId() + "/" + instanceId + "/" + name;
        JsonNode parsed = SettingsDocuments.parse(rowMapper, settings, source);
        ComponentDefinition<?> definition = storedComponents.read(parsed, toJson(parsed), source);
        String nameInTheSettings = StoredComponents.nameOf(definition.getSettings());
        if (!nameInTheSettings.equals(name)) {
            throw new IllegalArgumentException(source + " holds the settings of " + nameInTheSettings);
        }
        return new Row<>(definition, name, version);
    }

    @Override
    public synchronized <S extends ComponentSettings<?>> ComponentDefinition<S> save(ComponentDefinition<S> definition) {
        Optional<Row<?>> replaced = find(definition);
        String name = StoredComponents.nameOf(definition.getSettings());
        JsonNode document = storedComponents.documentToSave(definition, replaced, name);
        String json = toJson(document);
        if (replaced.isPresent()) {
            update(definition, name, json, replaced.get().getVersion());
        } else {
            insert(definition, name, json);
        }
        Row<S> saved = new Row<>(ComponentDefinition.of(definition.getSettings(), json, ComponentDocuments.getPlaceholders(document)), name,
                replaced.map(row -> row.getVersion() + 1).orElse(1L));
        replaced.ifPresentOrElse(other -> components.set(components.indexOf(other), saved), () -> components.add(saved));
        return saved;
    }

    private void insert(ComponentDefinition<?> definition, String name, String json) {
        try {
            write("INSERT INTO " + tableName + " (engine_id, store_instance_id, component, settings, version, updated_at)"
                    + " VALUES (?, ?, ?, ?, 1, ?)", getEngineId(), instanceId, name, json, Timestamp.from(Instant.now()));
        } catch (SQLException e) {
            if (e.getSQLState() != null && e.getSQLState().startsWith(INTEGRITY_VIOLATION)) {
                log.error("Unable to add {} to {}", StoredComponents.describe(definition), tableName, e);
                throw new IllegalStateException(tableName + " already has " + definition.getSettings().describe()
                        + ", added since this engine read it: restart the engine to read it", e);
            }
            throw failed("add", definition, e);
        }
    }

    private void update(ComponentDefinition<?> definition, String name, String json, long version) {
        int updated;
        try {
            updated = write("UPDATE " + tableName + " SET settings = ?, version = ?, updated_at = ?"
                            + " WHERE engine_id = ? AND store_instance_id = ? AND component = ? AND version = ?",
                    json, version + 1, Timestamp.from(Instant.now()), getEngineId(), instanceId, name, version);
        } catch (SQLException e) {
            throw failed("save", definition, e);
        }
        if (updated == 0) {
            throw new IllegalStateException(definition.getSettings().describe() + " was changed or removed in " + tableName
                    + " since this engine read it: restart the engine to read the table again, or remove the component and add it again");
        }
    }

    /**
     * Deletes whatever version the row is at: removing a component is not a change another writer's could be lost to.
     */
    @Override
    public synchronized void remove(ComponentDefinition<?> definition) {
        find(definition).ifPresent(stored -> {
            try {
                write("DELETE FROM " + tableName + " WHERE engine_id = ? AND store_instance_id = ? AND component = ?",
                        getEngineId(), instanceId, stored.getName());
            } catch (SQLException e) {
                throw failed("remove", definition, e);
            }
            components.remove(stored);
        });
    }

    private int write(String sql, Object... parameters) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            setParameters(statement, parameters);
            int rows = statement.executeUpdate();
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
            return rows;
        }
    }

    private static void setParameters(PreparedStatement statement, Object... parameters) throws SQLException {
        for (int i = 0; i < parameters.length; i++) {
            statement.setObject(i + 1, parameters[i]);
        }
    }

    /**
     * Logs the error, as its message can quote the row and its secrets: whoever asked for the change is not told it.
     */
    private IllegalStateException failed(String action, ComponentDefinition<?> definition, SQLException e) {
        log.error("Unable to {} {} in {}", action, StoredComponents.describe(definition), tableName, e);
        return new IllegalStateException("Unable to " + action + " " + definition.getSettings().describe() + " in " + tableName
                + ": the log of the engine tells why", e);
    }

    private String toJson(JsonNode document) {
        try {
            return rowMapper.writeValueAsString(document);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to write a component as JSON", e);
        }
    }

    private Optional<Row<?>> find(ComponentDefinition<?> definition) {
        return components.stream().filter(held -> held.getSettings().isSameComponent(definition.getSettings())).findFirst();
    }

    @Override
    public boolean isPersistent() {
        return true;
    }

    @Value
    private static class Row<S extends ComponentSettings<?>> implements ComponentDefinition<S> {

        @Delegate
        ComponentDefinition<S> definition;
        String name;
        long version;
    }

    public static class Factory implements ComponentFactory<ComponentsStore, JdbcComponentsStoreSettings> {

        @Override
        public ComponentsStore newInstance(JdbcComponentsStoreSettings settings, ObjectRegistry objects) {
            return new JdbcComponentsStore(settings, objects);
        }

        @Override
        public Class<JdbcComponentsStoreSettings> getSettingsClass() {
            return JdbcComponentsStoreSettings.class;
        }
    }
}
