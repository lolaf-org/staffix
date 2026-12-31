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

import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.JdbcStorageIdentity;
import org.lolaf.staffix.api.stores.StoredMessageFilter;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/**
 * Persists messages and sequence numbers to a relational database, for state that must outlive the engine's
 * host or be visible to something other than the engine.
 */
@Slf4j
public class JdbcMessagesStore extends Startable.SimpleStartable<FixMessagesStore> implements FixMessagesStore {

    private final JdbcMessageStoreSettings settings;
    private final DataSource dataSource;
    private final StoredMessageFilter messageFilter;
    private final Map<FixSessionId, FixSessionMessagesStore> sessionStores;
    private final JdbcStorageIdentity storageIdentity;
    private ScheduledExecutorService scheduledExecutorService;
    private boolean embeddedScheduledExecutorService;

    /**
     * @param objects gives the data source, and the filter and the executor when the settings name one
     * @throws IllegalArgumentException if a named object is not registered
     */
    public JdbcMessagesStore(JdbcMessageStoreSettings settings, ObjectRegistry objects) {
        this.settings = settings;
        this.dataSource = objects.get(settings.getDataSource());
        this.messageFilter = objects.getOptional(settings.getMessageFilter()).orElse(StoredMessageFilter.NONE);
        this.scheduledExecutorService = objects.getOptional(settings.getScheduledExecutorService()).orElse(null);
        this.sessionStores = new ConcurrentHashMap<>();
        this.storageIdentity = new JdbcStorageIdentity(dataSource, settings.getTablePrefix(), settings.getStorageIdentity());
    }

    @Override
    public FixSessionMessagesStore getStore(FixSessionId fixSessionId, Probes probes) {
        return sessionStores.computeIfAbsent(fixSessionId,
                sid -> new JdbcFixSessionMessagesStore(settings, dataSource, messageFilter, fixSessionId, scheduledExecutorService, storageIdentity));
    }

    @Override
    public Optional<String> test(Deadline deadline) throws SQLException {
        String messages = JdbcFixSessionMessagesStore.tableName(settings);
        String sessionStates = messages + "_session_state";
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.setQueryTimeout((int) Math.min(Integer.MAX_VALUE, Math.max(1L, deadline.getRemainingTime().toSeconds())));
            statement.executeQuery("SELECT session_id, sequence_number, message_data FROM " + messages + " WHERE 1 = 0").close();
            statement.executeQuery("SELECT session_id, incoming_seq_num, outgoing_seq_num FROM " + sessionStates + " WHERE 1 = 0").close();
        }
        return Optional.of("The database answers and has the tables " + messages + " and " + sessionStates);
    }

    /**
     * A storage identity set by hand stays the same when the data source or the table prefix changes.
     */
    @Override
    public boolean isSameStorageAs(FixMessagesStore replaced) {
        if (settings.getStorageIdentity() == null) {
            return true;
        }
        JdbcMessagesStore other = (JdbcMessagesStore) replaced;
        return dataSource == other.dataSource && settings.getTablePrefix().equals(other.settings.getTablePrefix());
    }

    @Override
    protected void startMe() throws StartStopException {
        log.info("Starting JDBC messages store with instance id: {}", settings.getInstanceId());
        if (scheduledExecutorService == null && settings.getMaxMessagesPerSession() > 0) {
            scheduledExecutorService = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "staffix-jdbc-store-messages-pruning");
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((t1, e) -> log.error("Uncaught exception occurred in thread {}", t1, e));
                return t;
            });
            embeddedScheduledExecutorService = true;
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        log.info("Stopping JDBC messages store");
        sessionStores.clear();
        // Shutdown embedded executor if created
        if (embeddedScheduledExecutorService && scheduledExecutorService != null) {
            embeddedScheduledExecutorService = false;
            scheduledExecutorService.shutdown();
            try {
                if (!scheduledExecutorService.awaitTermination(5, TimeUnit.SECONDS)) {
                    scheduledExecutorService.shutdownNow();
                }
            } catch (InterruptedException e) {
                scheduledExecutorService.shutdownNow();
                Thread.currentThread().interrupt();
            }
            scheduledExecutorService = null;
        }
    }

    @Override
    public String getInstanceId() {
        return settings.getInstanceId();
    }
}
