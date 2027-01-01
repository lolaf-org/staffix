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
package org.lolaf.staffix.ha.it;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.ha.HaSessionStatus;
import org.lolaf.staffix.api.ha.HaStatus;
import org.lolaf.staffix.api.ha.LeaderElection.Role;
import org.lolaf.staffix.api.session.ConfigValuePlaceholder;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.stores.sessions.file.FileSessionsSettingsStoreSettings;
import org.lolaf.staffix.stores.sessions.jdbc.JdbcSessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingLogger;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * The session settings of a pair: what changes on the leader reaches the follower, whichever store holds them, and what
 * differs is reported.
 */
class TestSessionSettingsReplication extends AbstractHaPairTests {

    private static final ObjectRef<DataSource> SETTINGS_DATABASE = ObjectRef.of("settings-database", DataSource.class);
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            .withDatabaseName("staffix-test").withUsername("test").withPassword("test");

    private SettingsStorage settingsStorage;
    private boolean fileSettingsStores;
    private boolean sharedSettingsDirectory;
    private Map<String, Duration> timeoutPerNode;
    private HikariDataSource settingsDataSource;

    @Override
    void customize(FixEngineBuilder.FixEngineBuilderBuilder engine, String nodeId, FixSessionSettings... settings) {
        if (fileSettingsStores || usesSettingsDatabase()) {
            engine.instanceId(engineIdOf(nodeId))
                    .clearFixSessionsSettingsStores()
                    .fixSessionsSettingsStore(settingsStoreOf(nodeId, settings))
                    .objectRegistry(settingsObjects());
        }
    }

    @Override
    @AfterEach
    void stop() {
        super.stop();
        if (settingsDataSource != null) {
            settingsDataSource.close();
        }
    }

    private String engineIdOf(String nodeId) {
        return settingsStorage == SettingsStorage.JDBC_SAME_ENGINE_ID ? "same-engine" : nodeId;
    }

    private FixSessionsSettingsStoreSettings settingsStoreOf(String nodeId, FixSessionSettings... settings) {
        if (usesSettingsDatabase()) {
            return seeded(engineIdOf(nodeId), JdbcSessionsSettingsStoreSettings.builder().dataSource(SETTINGS_DATABASE)
                    .engineIdOverride(settingsStorage == SettingsStorage.JDBC_SHARED_ROWS ? "pair" : null).build(), settings);
        }
        FileSessionsSettingsStoreSettings.FileSessionsSettingsStoreSettingsBuilder fileStore = FileSessionsSettingsStoreSettings.builder()
                .fixSessionSettingsDirectory(settingsDirectory(nodeId));
        if (timeoutPerNode != null) {
            fileStore.configValueResolver(new NodeValues(timeoutPerNode.get(nodeId).toString()));
        }
        return seeded(nodeId, fileStore.build(), settings);
    }

    private FixSessionsSettingsStoreSettings seeded(String nodeId, FixSessionsSettingsStoreSettings storeSettings, FixSessionSettings... settings) {
        FixSessionsSettingsStore seeding = storeSettings.instance(settingsObjects());
        seeding.bind(nodeId);
        seeding.start();
        for (FixSessionSettings session : settings) {
            if (seeding.find(session.getFixSessionId(), session.getFixSessionType()).isEmpty()) {
                seeding.add(session);
            }
        }
        seeding.stop(Deadline.of(Duration.ofSeconds(5)));
        return storeSettings;
    }

    private ObjectRegistry settingsObjects() {
        return usesSettingsDatabase() ? ObjectRegistry.of(Map.of(SETTINGS_DATABASE.getName(), settingsDataSource())) : ObjectRegistry.empty();
    }

    private boolean usesSettingsDatabase() {
        return settingsStorage == SettingsStorage.JDBC_ROWS_PER_NODE || settingsStorage == SettingsStorage.JDBC_SHARED_ROWS
                || settingsStorage == SettingsStorage.JDBC_SAME_ENGINE_ID;
    }

    private DataSource settingsDataSource() {
        if (settingsDataSource == null) {
            if (!POSTGRES.isRunning()) {
                POSTGRES.start();
            }
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(POSTGRES.getJdbcUrl());
            config.setUsername(POSTGRES.getUsername());
            config.setPassword(POSTGRES.getPassword());
            config.setMaximumPoolSize(4);
            settingsDataSource = new HikariDataSource(config);
            execute("drop table if exists fix_sessions_settings");
            execute("create table fix_sessions_settings (engine_id varchar(255) not null, store_instance_id varchar(255) not null,"
                    + " qualified_name varchar(255) not null, session_type varchar(16) not null, settings text not null,"
                    + " updated_at timestamp(6) with time zone not null, version bigint not null,"
                    + " primary key (engine_id, store_instance_id, qualified_name))");
        }
        return settingsDataSource;
    }

    private void execute(String sql) {
        try (Connection connection = settingsDataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private long rows(String where) throws SQLException {
        try (Connection connection = settingsDataSource.getConnection(); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("select count(*) from fix_sessions_settings where " + where)) {
            result.next();
            return result.getLong(1);
        }
    }

    private void useStorage(SettingsStorage storage) {
        settingsStorage = storage;
        fileSettingsStores = storage == SettingsStorage.FILES_PER_NODE || storage == SettingsStorage.SHARED_DIRECTORY;
        sharedSettingsDirectory = storage == SettingsStorage.SHARED_DIRECTORY;
    }

    private boolean followerHolds(FixSessionSettings settings) {
        return followerSettings().find(settings.getFixSessionId(), settings.getFixSessionType()).isPresent();
    }

    private boolean followerRuns(FixSessionSettings settings) {
        return ((AdminApi) follower).getManagedFixSessionsSettings().stream()
                .anyMatch(managed -> managed.getFixSessionId().equals(settings.getFixSessionId()));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SettingsStorage.class)
    void aSessionAddedChangedAndRemovedOnTheLeaderReachesTheFollower(SettingsStorage storage) {
        useStorage(storage);
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        awaitNoSettingsDifference();
        FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next());

        leaderSettings().add(added);
        await().until(() -> followerHolds(added));
        awaitNoSettingsDifference();

        leaderSettings().update(added.toBuilder().logInOrOutResponseTimeout(Duration.ofSeconds(77)).build());
        await().untilAsserted(() -> assertThat(followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow()
                .getLogInOrOutResponseTimeout()).isEqualTo(Duration.ofSeconds(77)));
        awaitNoSettingsDifference();

        leaderSettings().remove(leaderSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow());
        await().until(() -> !followerHolds(added));
        awaitNoSettingsDifference();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SettingsStorage.class)
    void changesMadeWhileTheFollowerWasDownReachItWhenItReturns(SettingsStorage storage) {
        useStorage(storage);
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings removed = addedAndReplicated();
        FixSessionSettings added = removed.toBuilder().fixSessionId(FixSessionId.of("later", FixRegularVersion.VERSION_44, "LATER", "CLIENT")).build();
        follower.stop(Deadline.of(Duration.ofSeconds(5)));

        leaderSettings().remove(leaderSettings().find(removed.getFixSessionId(), removed.getFixSessionType()).orElseThrow());
        leaderSettings().add(added);
        follower = startFollower.get();

        await().until(() -> followerHolds(added) && !followerHolds(removed));
        awaitNoSettingsDifference();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(SettingsStorage.class)
    void aFailoverRunsTheSessionsAddedAndNotThoseRemoved(SettingsStorage storage) {
        useStorage(storage);
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings removed = addedAndReplicated();
        leaderSettings().remove(leaderSettings().find(removed.getFixSessionId(), removed.getFixSessionType()).orElseThrow());
        await().until(() -> !followerHolds(removed));
        FixSessionSettings added = removed.toBuilder().fixSessionId(FixSessionId.of("later", FixRegularVersion.VERSION_44, "LATER", "CLIENT")).build();
        leaderSettings().add(added);
        await().until(() -> followerHolds(added));

        ballot.elect("b");

        await().until(() -> b.getStatus().getRole() == Role.LEADER);
        await().until(() -> ((AdminApi) follower).getManagedFixSessions().stream()
                .anyMatch(session -> session.getFixSessionId().equals(added.getFixSessionId())));
        assertThat(followerRuns(removed)).isFalse();
    }

    @Test
    void anInitiatorSessionRemovedOnTheLeaderIsRemovedFromTheFollower() {
        useStorage(SettingsStorage.FILES_PER_NODE);
        startPair(Pair.INITIATORS, ReplicationMode.ASYNC);
        awaitNoSettingsDifference();
        FixSessionSettings settings = leaderSettings().getSettings().iterator().next();

        leaderSettings().remove(settings);

        await().until(() -> !followerHolds(settings));
        awaitNoSettingsDifference();
    }

    @Test
    void aTableWithoutTheOverrideKeepsARowPerNode() throws SQLException {
        useStorage(SettingsStorage.JDBC_ROWS_PER_NODE);
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        addedAndReplicated();

        assertThat(rows("engine_id = 'a'")).isEqualTo(2);
        assertThat(rows("engine_id = 'b'")).isEqualTo(2);
    }

    @Test
    void aFollowerSharingTheLeadersRowsDoesNotWriteThem() throws SQLException {
        useStorage(SettingsStorage.JDBC_SHARED_ROWS);
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings added = addedAndReplicated();
        leaderSettings().update(added.toBuilder().logInOrOutResponseTimeout(Duration.ofSeconds(77)).build());
        await().untilAsserted(() -> assertThat(followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow()
                .getLogInOrOutResponseTimeout()).isEqualTo(Duration.ofSeconds(77)));

        await().during(Duration.ofMillis(300)).until(() -> rows("qualified_name like '%added%' and version = 2") == 1);
        assertThat(rows("engine_id <> 'pair'")).isZero();
    }

    @Test
    void aPlaceholderResolvingDifferentlyOnEachNodeReadsAsTheSameAndKeepsEachNodesValue() throws IOException {
        useStorage(SettingsStorage.FILES_PER_NODE);
        timeoutPerNode = Map.of("a", Duration.ofSeconds(45), "b", Duration.ofSeconds(50));
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next()).toBuilder()
                .logInOrOutResponseTimeout(Duration.ofSeconds(45))
                .placeholders(Map.of("/logInOrOutResponseTimeout", "${node:timeout}"))
                .build();

        leaderSettings().add(added);

        await().until(() -> followerHolds(added));
        assertThat(followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow().getLogInOrOutResponseTimeout())
                .isEqualTo(Duration.ofSeconds(50));
        assertThat(settingsFile("b", added)).contains("${node:timeout}").doesNotContain("PT50S").doesNotContain("PT45S");
        awaitNoSettingsDifference();
    }

    enum SettingsStorage {
        FILES_PER_NODE, SHARED_DIRECTORY, JDBC_ROWS_PER_NODE, JDBC_SHARED_ROWS, JDBC_SAME_ENGINE_ID
    }

    @RequiredArgsConstructor
    private static final class NodeValues implements ConfigValueResolver {

        private final String value;

        @Override
        public Optional<String> resolve(ConfigValuePlaceholder placeholder) {
            return Optional.of(value);
        }

        @Override
        public Optional<String> sourceName() {
            return Optional.of("node");
        }
    }

    private File settingsDirectory(String nodeId) {
        return storageDirectory.resolve(sharedSettingsDirectory ? "settings" : "settings-" + nodeId).toFile();
    }

    private static FixSessionSettings addedSession(FixSessionSettings settings) {
        return settings.toBuilder().fixSessionId(FixSessionId.of("added", FixRegularVersion.VERSION_44, "ADDED", "CLIENT")).build();
    }

    private FixSessionsSettingsStore leaderSettings() {
        return leader.getFixSessionsSettingsStores().get(0);
    }

    private FixSessionsSettingsStore followerSettings() {
        return follower.getFixSessionsSettingsStores().get(0);
    }

    private void awaitNoSettingsDifference() {
        await().untilAsserted(() -> assertThat(b.getStatus().getSessionSettingsDifferences()).isEmpty());
    }

    private String settingsFile(String nodeId, FixSessionSettings settings) throws IOException {
        return Files.readString(new File(settingsDirectory(nodeId), settings.getFixSessionId().forFileName(".yaml")).toPath());
    }

    @Test
    void aSessionAddedAndChangedOnTheLeaderReachesTheFollower() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        awaitNoSettingsDifference();
        FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next());

        leaderSettings().add(added);

        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isPresent());
        FixSessionSettings changed = added.toBuilder().logInOrOutResponseTimeout(Duration.ofSeconds(77)).build();
        leaderSettings().update(changed);

        await().untilAsserted(() -> assertThat(followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow()
                .getLogInOrOutResponseTimeout()).isEqualTo(Duration.ofSeconds(77)));
        awaitNoSettingsDifference();
        await().untilAsserted(() -> assertThat(a.getSessionStatuses()).hasSize(2).allMatch(HaSessionStatus::isInSync));
    }

    @Test
    void aSessionAddedWhileTheFollowerWasDownReachesItWhenItReturns() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next());
        follower.stop(Deadline.of(Duration.ofSeconds(5)));

        leaderSettings().add(added);
        follower = startFollower.get();

        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isPresent());
        awaitNoSettingsDifference();
    }

    @Test
    void aPlaceholderReachesTheFollowerAsAnExpressionAndNeverAsItsValue() throws IOException {
        String property = "staffix.test.ha.settings.timeout";
        String expression = "${sysprop:" + property + "}";
        System.setProperty(property, "PT45S");
        try {
            fileSettingsStores = true;
            startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
            FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next()).toBuilder()
                    .logInOrOutResponseTimeout(Duration.ofSeconds(45))
                    .placeholders(Map.of("/logInOrOutResponseTimeout", expression))
                    .build();

            leaderSettings().add(added);

            await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isPresent());
            assertThat(settingsFile("b", added)).contains(expression).doesNotContain("PT45S");
            assertThat(followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow().getLogInOrOutResponseTimeout())
                    .isEqualTo(Duration.ofSeconds(45));
            awaitNoSettingsDifference();
        } finally {
            System.clearProperty(property);
        }
    }

    @Test
    void aSessionRemovedOnTheLeaderIsRemovedFromTheFollowerAndDoesNotComeBackAtAFailover() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings added = addedAndReplicated();

        leaderSettings().remove(leaderSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow());

        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isEmpty());
        assertThat(new File(settingsDirectory("b"), added.getFixSessionId().forFileName(".yaml"))).doesNotExist();
        awaitNoSettingsDifference();
        ballot.elect("b");
        await().until(() -> b.getStatus().getRole() == Role.LEADER);
        await().during(Duration.ofMillis(300)).until(() -> ((AdminApi) follower).getManagedFixSessionsSettings().stream()
                .noneMatch(settings -> settings.getFixSessionId().equals(added.getFixSessionId())));
    }

    @Test
    void aSessionRemovedWhileTheFollowerWasDownIsRemovedWhenItReturns() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings added = addedAndReplicated();
        follower.stop(Deadline.of(Duration.ofSeconds(5)));

        leaderSettings().remove(leaderSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow());
        follower = startFollower.get();

        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isEmpty());
        awaitNoSettingsDifference();
    }

    @Test
    void aSessionOnlyTheFollowerHasIsKeptAndReported() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        awaitNoSettingsDifference();
        FixSessionSettings onlyHere = addedSession(followerSettings().getSettings().iterator().next());

        followerSettings().add(onlyHere);

        await().untilAsserted(() -> assertThat(b.getStatus().getSessionSettingsDifferences()).singleElement()
                .satisfies(difference -> assertThat(difference.getKind()).isEqualTo(HaStatus.SessionSettingsDifference.Kind.EXTRA_HERE)));
        await().during(Duration.ofMillis(300)).until(() -> followerSettings().find(onlyHere.getFixSessionId(), onlyHere.getFixSessionType()).isPresent());
    }

    @Test
    void aSessionRemovedThenAddedAgainStaysOnTheFollower() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings added = addedAndReplicated();

        leaderSettings().remove(leaderSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow());
        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isEmpty());
        leaderSettings().add(added);

        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isPresent());
        await().during(Duration.ofMillis(300)).until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isPresent());
        awaitNoSettingsDifference();
    }

    @Test
    void aSessionAddedOnTheLeaderStartsAtItsFirstSequenceNumber() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        await().until(() -> b.getStatus().getRole() == Role.FOLLOWER);

        FixSessionSettings added = addedAndReplicated();

        await().ignoreExceptions().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(10))
                .until(() -> ((AdminApi) leader).getOutgoingSeqNum(added.getFixSessionId()) == 1);
    }

    @Test
    void aSessionRefusedForLackOfAComponentReachesTheFollowerOnceItHasIt() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        awaitNoSettingsDifference();
        addLogger(leader, "audit");
        FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next()).toBuilder()
                .fixMessageLoggerInstanceId("audit").build();
        leaderSettings().add(added);
        await().untilAsserted(() -> assertThat(b.getStatus().getSessionSettingsDifferences()).singleElement()
                .satisfies(difference -> assertThat(difference.getKind()).isEqualTo(HaStatus.SessionSettingsDifference.Kind.MISSING_HERE)));
        await().during(Duration.ofMillis(300)).until(() -> !followerHolds(added));

        addLogger(follower, "audit");

        await().until(() -> followerHolds(added));
        awaitNoSettingsDifference();
    }

    private static void addLogger(FixEngine engine, String instanceId) {
        AdminApi admin = (AdminApi) engine;
        TestingFixMessagesLoggerSettings logger = TestingFixMessagesLoggerSettings.builder().instanceId(instanceId)
                .testingLogger(new TestingLogger(instanceId)).build();
        admin.addComponent(admin.getComponentsStoresInstanceIds().get(0), ComponentDefinition.of(logger));
    }

    private FixSessionSettings addedAndReplicated() {
        FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next());
        leaderSettings().add(added);
        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isPresent());
        awaitNoSettingsDifference();
        return added;
    }

    @Test
    void aReplicatedSettingsStoreCannotBeChangedOnTheFollower() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        await().until(() -> b.getStatus().getRole() == Role.FOLLOWER);
        FixSessionSettings settings = followerSettings().getSettings().iterator().next();

        assertThatThrownBy(() -> ((AdminApi) follower).removeFixSessionSettings(settings.getFixSessionId(), settings.getFixSessionType()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("change it on the engine that leads");

        assertThat(followerSettings().find(settings.getFixSessionId(), settings.getFixSessionType())).isPresent();
    }

    @Test
    void withSessionSettingsNotReplicatedADifferenceIsOnlyReported() {
        fileSettingsStores = true;
        sessionSettingsReplicated = false;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next());

        leaderSettings().add(added);

        await().untilAsserted(() -> assertThat(b.getStatus().getSessionSettingsDifferences()).singleElement()
                .satisfies(difference -> assertThat(difference.getKind()).isEqualTo(HaStatus.SessionSettingsDifference.Kind.MISSING_HERE)));
        assertThat(followerSettings().find(added.getFixSessionId(), added.getFixSessionType())).isEmpty();
    }

    @Test
    void aFollowerSharingTheLeadersSettingsDirectoryPicksUpAChangeWithoutWritingIt() throws IOException {
        fileSettingsStores = true;
        sharedSettingsDirectory = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        awaitNoSettingsDifference();
        FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next());

        leaderSettings().add(added);

        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isPresent());
        awaitNoSettingsDifference();
        File file = new File(settingsDirectory("a"), added.getFixSessionId().forFileName(".yaml"));
        long writtenByTheLeaderAt = file.lastModified();
        assertThat(settingsFile("a", added)).contains("ADDED");
        await().during(Duration.ofMillis(300)).until(() -> file.lastModified() == writtenByTheLeaderAt);
    }

    @Test
    void theFollowerReportsWhereItsSessionSettingsDifferFromTheLeadersAndStopsOnceTheyAgree() {
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        await().untilAsserted(() -> assertThat(b.getStatus().getSessionSettingsDifferences()).isEmpty());
        FixSessionSettings settings = follower.getFixSessionsSettingsStores().get(0).getSettings().iterator().next();
        FixSessionSettings changed = settings.toBuilder().logInOrOutResponseTimeout(Duration.ofSeconds(77)).build();

        follower.getFixSessionsSettingsStores().get(0).update(changed);

        await().untilAsserted(() -> assertThat(b.getStatus().getSessionSettingsDifferences()).singleElement()
                .satisfies(difference -> assertThat(difference.getKind()).isEqualTo(HaStatus.SessionSettingsDifference.Kind.DIFFERENT)));

        leader.getFixSessionsSettingsStores().get(0).update(changed);

        await().untilAsserted(() -> assertThat(b.getStatus().getSessionSettingsDifferences()).isEmpty());

        FixSessionSettings extra = settings.toBuilder().fixSessionId(FixSessionId.of("extra", FixRegularVersion.VERSION_44, "EXTRA", "CLIENT")).build();
        leader.getFixSessionsSettingsStores().get(0).add(extra);

        await().untilAsserted(() -> assertThat(b.getStatus().getSessionSettingsDifferences()).singleElement()
                .satisfies(difference -> assertThat(difference.getKind()).isEqualTo(HaStatus.SessionSettingsDifference.Kind.MISSING_HERE)));
    }
}
