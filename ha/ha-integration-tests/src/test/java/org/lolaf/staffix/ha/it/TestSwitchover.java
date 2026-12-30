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
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.betty.api.settings.IOSettings;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.*;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.alerting.ProbeScope;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.ha.HaAdmin;
import org.lolaf.staffix.api.ha.HaSessionStatus;
import org.lolaf.staffix.api.ha.HaStatus;
import org.lolaf.staffix.api.ha.SwitchoverOutcome;
import org.lolaf.staffix.api.session.ConfigValuePlaceholder;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.ha.ReplicationHaSettings;
import org.lolaf.staffix.impl.alerting.ProbesImpl;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.pipeline.async.AsyncQueueSettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.file.FileMessageStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessagesStore;
import org.lolaf.staffix.stores.sessions.file.FileSessionsSettingsStoreSettings;
import org.lolaf.staffix.stores.sessions.jdbc.JdbcSessionsSettingsStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestPorts;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingLogger;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * A highly available pair, a leading and a following engine, and the counterparty they trade with: leadership moving
 * by a switchover or by a failover, as the counterparty sees it, whichever side of the session the pair runs and in
 * either replication mode.
 */
class TestSwitchover {

    private static final FixSessionId ACCEPTOR_ID = FixSessionId.of("ha", FixRegularVersion.VERSION_44, "ACCEPTOR", "INITIATOR");
    private static final FixSessionId INITIATOR_ID = FixSessionId.of("ha", FixRegularVersion.VERSION_44, "INITIATOR", "ACCEPTOR");
    private static final long JUMP = 10_000;
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            .withDatabaseName("staffix-test").withUsername("test").withPassword("test");

    private final List<Runnable> stops = new ArrayList<>();
    private final SharedLeaderElection.Ballot ballot = new SharedLeaderElection.Ballot("a");
    private final Counterparty counterparty = new Counterparty();
    private final TestingLogger counterpartyLog = new TestingLogger("counterparty");
    @TempDir
    Path storageDirectory;
    private HaAdmin a;
    private HaAdmin b;
    private AdminApi counterpartyEngine;
    private FixSessionId counterpartySession;
    private boolean sharedStorage;
    private boolean followerMissesTheSession;
    private boolean fileSettingsStores;
    private boolean sharedSettingsDirectory;
    private boolean sessionSettingsReplicated = true;
    private boolean asyncPipeline;
    private SettingsStorage settingsStorage;
    private Map<String, Duration> timeoutPerNode;
    private static final ObjectRef<DataSource> SETTINGS_DATABASE = ObjectRef.of("settings-database", DataSource.class);
    private HikariDataSource settingsDataSource;
    private Duration switchoverTimeout = Duration.ofSeconds(30);
    private Duration followerStallTimeout = Duration.ofSeconds(10);
    private Duration logFullTimeout = Duration.ofSeconds(1);
    private Duration slowFollowerHoldOff = Duration.ofSeconds(1);
    private Duration replicationAckTimeout = Duration.ofSeconds(1);
    private HoldableStore leaderStore;
    private HoldableStore followerStore;
    private Supplier<FixEngine> startFollower;
    private FixEngine follower;
    private FixEngine leader;
    private Echo followerApplication;

    static Stream<Arguments> pairsAndModes() {
        return Stream.of(Pair.values()).flatMap(pair -> Stream.of(ReplicationMode.ASYNC, ReplicationMode.SYNC_RECEIVED, ReplicationMode.SYNC_APPLIED)
                .map(mode -> Arguments.of(pair, mode)));
    }

    private FixSessionSettings sessionSettings(FixSessionId id, FixSession.FixSessionType type, ReplicationMode mode) {
        return sessionSettings(id, type, mode, "app");
    }

    private FixSessionSettings sessionSettings(FixSessionId id, FixSession.FixSessionType type, ReplicationMode mode,
                                               String applicationId) {
        return FixSessionSettings.builder()
                .fixSessionId(id)
                .fixSessionType(type)
                .fixApplicationFactoryInstanceId("app")
                .fixApplicationInstanceId(applicationId)
                .desiredSessionState(FixSessionDesiredState.LOGGED_IN)
                .highAvailability(HaSessionSettings.builder().replicationMode(mode).replicationAckTimeout(replicationAckTimeout).build())
                .build();
    }

    private static FixEngineBuilder.FixEngineBuilderBuilder engine(String name, TestingLogger logger, FixApplication application,
                                                                   FixSessionSettings settings, FixMessagesStoreSettings store) {
        return FixEngineBuilder.builder()
                .instanceId(name)
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(store)
                        .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().testingLogger(logger).build())
                        .build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().instanceId("app").application("app", application).build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().fixSessionSetting(settings).build());
    }

    private static FixInitiatorBuilder initiator(FixSessionId id, InetSocketAddress... addresses) {
        FixInitiatorTarget.FixInitiatorTargetBuilder target = FixInitiatorTarget.builder().fixSessionId(id);
        for (InetSocketAddress address : addresses) {
            target.connectAddress(address);
        }
        // the counterparty receives a message of several MiB, past the 1 MiB betty grows its read buffer to by default
        return FixInitiatorBuilder.builder().connectionRetry(Duration.ofMillis(10)).mainTarget(target.build())
                .ioSettings(IOSettings.builder().maxReadBufferSize(8 << 20).build()).build();
    }

    /**
     * A fresh pair's first leader moved its sessions ahead as it took the lead, so the first Logon showed a gap.
     */
    private static void countGapsFromHere(Counterparty counterparty) {
        assertThat(counterparty.resendRequests.get()).as("the boot jump").isEqualTo(1);
        counterparty.resendRequests.set(0);
    }

    private void start(Pair pair, ReplicationMode mode) {
        startPair(pair, mode);
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        await().until(() -> a.getStatus().getFollowerConnections().stream().anyMatch(HaStatus.FollowerConnection::isInSync));
    }

    private void startPair(Pair pair, ReplicationMode mode) {
        InetSocketAddress replicationA = new InetSocketAddress("localhost", TestPorts.findFree());
        InetSocketAddress replicationB = new InetSocketAddress("localhost", TestPorts.findFree());
        if (pair == Pair.ACCEPTORS) {
            InetSocketAddress fixA = new InetSocketAddress("localhost", TestPorts.findFree());
            InetSocketAddress fixB = new InetSocketAddress("localhost", TestPorts.findFree());
            FixEngine engineA = haEngine("a", sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, mode), replicationA, replicationB);
            engineA.newAcceptor(FixAcceptorBuilder.builder().bindAddress(fixA).build()).start();
            startFollower = () -> {
                FixEngine engineB = haEngine("b", sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, mode), replicationA, replicationB);
                if (followerMissesTheSession) {
                    engineB.getFixSessionsSettingsStores().get(0).remove(sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, mode));
                }
                engineB.newAcceptor(FixAcceptorBuilder.builder().bindAddress(fixB).build()).start();
                return engineB;
            };
            follower = startFollower.get();
            FixEngine counterpartyFixEngine = start(engine("counterparty", counterpartyLog, counterparty,
                    sessionSettings(INITIATOR_ID, FixSession.FixSessionType.INITIATOR, ReplicationMode.NONE),
                    MemoryMessageStoreSettings.builder().build()).build().instance());
            counterpartyFixEngine.newInitiator(initiator(INITIATOR_ID, fixA, fixB)).start();
            counterpartyEngine = (AdminApi) counterpartyFixEngine;
            counterpartySession = INITIATOR_ID;
        } else {
            InetSocketAddress fix = new InetSocketAddress("localhost", TestPorts.findFree());
            FixEngine counterpartyFixEngine = start(engine("counterparty", counterpartyLog, counterparty,
                    sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, ReplicationMode.NONE),
                    MemoryMessageStoreSettings.builder().build()).build().instance());
            counterpartyFixEngine.newAcceptor(FixAcceptorBuilder.builder().bindAddress(fix).build()).start();
            counterpartyEngine = (AdminApi) counterpartyFixEngine;
            counterpartySession = ACCEPTOR_ID;
            haEngine("a", sessionSettings(INITIATOR_ID, FixSession.FixSessionType.INITIATOR, mode), replicationA, replicationB)
                    .newInitiator(initiator(INITIATOR_ID, fix)).start();
            startFollower = () -> {
                FixEngine engineB = haEngine("b", sessionSettings(INITIATOR_ID, FixSession.FixSessionType.INITIATOR, mode), replicationA, replicationB);
                engineB.newInitiator(initiator(INITIATOR_ID, fix)).start();
                return engineB;
            };
            follower = startFollower.get();
        }
        await().until(() -> counterparty.logons.get() == 1);
        counterparty.roundTrips(10);
        countGapsFromHere(counterparty);
    }

    private FixEngine haEngine(String nodeId, FixSessionSettings settings, InetSocketAddress replicationA, InetSocketAddress replicationB) {
        return haEngine(nodeId, replicationA, replicationB, settings);
    }

    private FixEngine haEngine(String nodeId, InetSocketAddress replicationA, InetSocketAddress replicationB,
                               FixSessionSettings... settings) {
        Echo echo = new Echo();
        if (nodeId.equals("b")) {
            followerApplication = echo;
        }
        FixEngineBuilder.FixEngineBuilderBuilder builder = engine(nodeId, new TestingLogger(nodeId), echo, settings[0], storeOf(nodeId));
        if (asyncPipeline) {
            builder.componentsStore(MemoryComponentsStoreSettings.builder().instanceId("pipeline")
                    .messagesPipeline(AsyncMessagesPipelineSettings.builder()
                            .queue(AsyncQueueSettings.builder().directory(storageDirectory.resolve("queues-" + nodeId).toString()).build())
                            .build())
                    .build());
        }
        FixEngine engine = start(builder
                .instanceId(engineIdOf(nodeId))
                .clearFixSessionsSettingsStores()
                .fixSessionsSettingsStore(settingsStoreOf(nodeId, settings))
                .objectRegistry(settingsObjects())
                .highAvailability(ReplicationHaSettings.builder()
                        .sessionSettingsReplicated(sessionSettingsReplicated)
                        .nodeId(nodeId)
                        .peer("a", replicationA)
                        .peer("b", replicationB)
                        .heartbeatInterval(Duration.ofMillis(100))
                        .reconnectInterval(Duration.ofMillis(50))
                        .promotionOutgoingSeqNumJump(JUMP)
                        .switchoverTimeout(switchoverTimeout)
                        .followerStallTimeout(followerStallTimeout)
                        .followerCheckInterval(Duration.ofMillis(50))
                        .logFullTimeout(logFullTimeout)
                        .slowFollowerHoldOff(slowFollowerHoldOff)
                        .leaderElection(SharedLeaderElection.Settings.builder().ballot(ballot).nodeId(nodeId).build())
                        .build())
                .build().instance());
        HaAdmin ha = ((AdminApi) engine).getHa().orElseThrow();
        if (nodeId.equals("a")) {
            a = ha;
            leader = engine;
        } else {
            b = ha;
        }
        return engine;
    }

    private String engineIdOf(String nodeId) {
        return settingsStorage == SettingsStorage.JDBC_SAME_ENGINE_ID ? "same-engine" : nodeId;
    }

    private FixSessionsSettingsStoreSettings settingsStoreOf(String nodeId, FixSessionSettings... settings) {
        if (usesSettingsDatabase()) {
            return seeded(engineIdOf(nodeId), JdbcSessionsSettingsStoreSettings.builder().dataSource(SETTINGS_DATABASE)
                    .engineIdOverride(settingsStorage == SettingsStorage.JDBC_SHARED_ROWS ? "pair" : null).build(), settings);
        }
        if (!fileSettingsStores) {
            return MemorySessionsSettingsStoreSettings.builder().fixSessionSettings(List.of(settings)).build();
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

        await().until(() -> b.getStatus().getRole() == org.lolaf.staffix.api.ha.LeaderElection.Role.LEADER);
        await().until(() -> ((AdminApi) follower).getManagedFixSessions().stream()
                .anyMatch(session -> session.getFixSessionId().equals(added.getFixSessionId())));
        assertThat(followerRuns(removed)).isFalse();
    }

    @org.junit.jupiter.api.Test
    void anInitiatorSessionRemovedOnTheLeaderIsRemovedFromTheFollower() {
        useStorage(SettingsStorage.FILES_PER_NODE);
        startPair(Pair.INITIATORS, ReplicationMode.ASYNC);
        awaitNoSettingsDifference();
        FixSessionSettings settings = leaderSettings().getSettings().iterator().next();

        leaderSettings().remove(settings);

        await().until(() -> !followerHolds(settings));
        awaitNoSettingsDifference();
    }

    @org.junit.jupiter.api.Test
    void aTableWithoutTheOverrideKeepsARowPerNode() throws SQLException {
        useStorage(SettingsStorage.JDBC_ROWS_PER_NODE);
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        addedAndReplicated();

        assertThat(rows("engine_id = 'a'")).isEqualTo(2);
        assertThat(rows("engine_id = 'b'")).isEqualTo(2);
    }

    @org.junit.jupiter.api.Test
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

    @org.junit.jupiter.api.Test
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

    @org.junit.jupiter.api.Test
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

    @org.junit.jupiter.api.Test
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

    @org.junit.jupiter.api.Test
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

    @org.junit.jupiter.api.Test
    void aSessionRemovedOnTheLeaderIsRemovedFromTheFollowerAndDoesNotComeBackAtAFailover() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        FixSessionSettings added = addedAndReplicated();

        leaderSettings().remove(leaderSettings().find(added.getFixSessionId(), added.getFixSessionType()).orElseThrow());

        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isEmpty());
        assertThat(new File(settingsDirectory("b"), added.getFixSessionId().forFileName(".yaml"))).doesNotExist();
        awaitNoSettingsDifference();
        ballot.elect("b");
        await().until(() -> b.getStatus().getRole() == org.lolaf.staffix.api.ha.LeaderElection.Role.LEADER);
        await().during(Duration.ofMillis(300)).until(() -> ((AdminApi) follower).getManagedFixSessionsSettings().stream()
                .noneMatch(settings -> settings.getFixSessionId().equals(added.getFixSessionId())));
    }

    @org.junit.jupiter.api.Test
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

    @org.junit.jupiter.api.Test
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

    @org.junit.jupiter.api.Test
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

    @org.junit.jupiter.api.Test
    void aSessionAddedOnTheLeaderStartsAtItsFirstSequenceNumber() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        await().until(() -> b.getStatus().getRole() == org.lolaf.staffix.api.ha.LeaderElection.Role.FOLLOWER);

        FixSessionSettings added = addedAndReplicated();

        await().ignoreExceptions().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(10))
                .until(() -> ((AdminApi) leader).getOutgoingSeqNum(added.getFixSessionId()) == 1);
    }

    @org.junit.jupiter.api.Test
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
        admin.addComponent(admin.getComponentsStoresInstanceIds().get(0), new ComponentDefinition() {
            @Override
            public ComponentSettings<?> getSettings() {
                return logger;
            }

            @Override
            public Optional<String> getDocument() {
                return Optional.empty();
            }
        });
    }

    private FixSessionSettings addedAndReplicated() {
        FixSessionSettings added = addedSession(leaderSettings().getSettings().iterator().next());
        leaderSettings().add(added);
        await().until(() -> followerSettings().find(added.getFixSessionId(), added.getFixSessionType()).isPresent());
        awaitNoSettingsDifference();
        return added;
    }

    @org.junit.jupiter.api.Test
    void aReplicatedSettingsStoreCannotBeChangedOnTheFollower() {
        fileSettingsStores = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        await().until(() -> b.getStatus().getRole() == org.lolaf.staffix.api.ha.LeaderElection.Role.FOLLOWER);
        FixSessionSettings settings = followerSettings().getSettings().iterator().next();

        assertThatThrownBy(() -> ((AdminApi) follower).removeFixSessionSettings(settings.getFixSessionId(), settings.getFixSessionType()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("change it on the engine that leads");

        assertThat(followerSettings().find(settings.getFixSessionId(), settings.getFixSessionType())).isPresent();
    }

    @org.junit.jupiter.api.Test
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

    @org.junit.jupiter.api.Test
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

    private static HoldableStore holdableStore(String name) {
        return new HoldableStore(new MemoryMessagesStore.MemoryStoreFactoryImpl()
                .newInstance(MemoryMessageStoreSettings.builder().build(), ObjectRegistry.empty()).getStore(ACCEPTOR_ID, new ProbesImpl(ProbeScope.builder().type("session").name(name).build())));
    }

    private FixMessagesStoreSettings storeOf(String nodeId) {
        if (leaderStore != null && nodeId.equals("a")) {
            return TestingFixMessagesStoreSettings.builder().testingFixSessionMessagesStore(leaderStore).build();
        }
        if (followerStore != null && nodeId.equals("b")) {
            return TestingFixMessagesStoreSettings.builder().testingFixSessionMessagesStore(followerStore).build();
        }
        return sharedStorage
                ? FileMessageStoreSettings.builder().storageDirectoryPath(storageDirectory.toString()).syncWrites(false).build()
                : MemoryMessageStoreSettings.builder().build();
    }

    private FixEngine start(FixEngine engine) {
        engine.start();
        stops.add(() -> engine.stop(Deadline.of(Duration.ofSeconds(5))));
        return engine;
    }

    private long counterpartyIncomingSeqNum() {
        return counterpartyEngine.getIncomingSeqNum(counterpartySession);
    }

    private List<String> receivedSince(int index) {
        List<String> messages = counterpartyLog.getIncomingMessages();
        return messages.subList(index, messages.size()).stream()
                .map(message -> message.replace('\u0001', '|'))
                .collect(Collectors.toList());
    }

    @AfterEach
    void stop() {
        stops.forEach(Runnable::run);
        if (settingsDataSource != null) {
            settingsDataSource.close();
        }
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aSwitchoverLogsTheCounterpartyOutAndTheNewLeaderCarriesOnFromTheSameSequenceNumbers(Pair pair, ReplicationMode mode) {
        start(pair, mode);
        long expected = counterpartyIncomingSeqNum();

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 2);
        assertThat(counterparty.logoutsReceived.get()).as("a Logout from the old leader").isEqualTo(1);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: b took over where a left").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
        assertThat(b.getStatus().getRole()).isEqualTo(org.lolaf.staffix.api.ha.LeaderElection.Role.LEADER);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aFailoverDropsTheCounterpartyWithoutALogoutAndTheNewLeaderMovesItsSequenceNumbersAhead(Pair pair, ReplicationMode mode) {
        start(pair, mode);
        long expected = counterpartyIncomingSeqNum();

        ballot.elect("b");

        await().until(() -> counterparty.logons.get() == 2);
        assertThat(counterparty.logoutsReceived.get()).as("the old leader stopped without a Logout").isZero();
        await().until(() -> counterparty.resendRequests.get() == 1);
        counterparty.roundTrips(10);
        assertThat(counterpartyIncomingSeqNum()).as("past the jump").isGreaterThan(expected + JUMP);
    }

    /**
     * A restarted follower holds nothing, its replica being in memory: only a full snapshot lets it take over without
     * a jump.
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aFollowerRestartedWhileTheLeaderTradesIsCaughtUpAndTakesOverCleanly(Pair pair, ReplicationMode mode) {
        start(pair, mode);

        follower.stop(Deadline.of(Duration.ofSeconds(5)));
        counterparty.roundTrips(10);
        follower = startFollower.get();
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        counterparty.roundTrips(10);
        long expected = counterpartyIncomingSeqNum();

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 2);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: the snapshot gave b all of a's state").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
    }

    /**
     * The session's writes during the snapshot reach the follower through it, and its end carries the seqnums they
     * moved.
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aFollowerRestartedWhileTheCounterpartyKeepsTradingIsCaughtUpAndTakesOverCleanly(Pair pair, ReplicationMode mode)
            throws InterruptedException {
        start(pair, mode);
        counterparty.roundTrips(100);
        follower.stop(Deadline.of(Duration.ofSeconds(5)));
        AtomicBoolean trading = new AtomicBoolean(true);
        Thread trader = new Thread(() -> {
            while (trading.get()) {
                counterparty.roundTrips(1);
            }
        });
        trader.start();

        follower = startFollower.get();
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        trading.set(false);
        trader.join();
        long expected = counterpartyIncomingSeqNum();

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 2);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: the snapshot gave b all of a's state").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
    }

    /**
     * The message has its seqnum but is not in the leader's store yet, so the snapshot does not carry it: it must reach
     * the follower once stored, or the new leader gap fills it.
     */
    @ParameterizedTest
    @EnumSource(value = ReplicationMode.class, names = {"ASYNC", "SYNC_RECEIVED", "SYNC_APPLIED"})
    void aMessageBeingSentWhileAFollowerIsCaughtUpIsResentByTheNewLeader(ReplicationMode mode) {
        leaderStore = holdableStore("leader");
        start(Pair.ACCEPTORS, mode);
        follower.stop(Deadline.of(Duration.ofSeconds(5)));
        await().until(() -> a.getStatus().getFollowerConnections().stream().noneMatch(HaStatus.FollowerConnection::isInSync));
        long heldSeqNum = counterpartyIncomingSeqNum();

        leaderStore.hold();
        String answer;
        try {
            answer = counterparty.request();
            await().until(leaderStore::isHoldingAMessage);
            follower = startFollower.get();
            await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        } finally {
            leaderStore.release();
        }
        counterparty.awaitAnswer(answer);

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);
        await().until(() -> counterparty.logons.get() == 2);
        int receivedBefore = counterpartyLog.getIncomingMessages().size();
        counterpartyEngine.setIncomingSeqNum(counterpartySession, heldSeqNum);
        counterparty.roundTrips(1);

        await().untilAsserted(() -> assertThat(receivedSince(receivedBefore)).as("resent, not gap filled")
                .anyMatch(message -> message.contains("|34=" + heldSeqNum + "|") && message.contains("|43=Y|")
                        && message.contains("|147=" + answer + "|")));
    }

    /**
     * Unlike a restarted follower, a dropped one keeps its copy, which a snapshot completes with only what it missed,
     * under a running session.
     */
    @ParameterizedTest
    @EnumSource(value = ReplicationMode.class, names = {"ASYNC", "SYNC_RECEIVED", "SYNC_APPLIED"})
    void aFollowerDroppedAsTooSlowIsCaughtUpAndTakesOverCleanly(ReplicationMode mode) {
        followerStore = holdableStore("follower");
        followerStallTimeout = Duration.ZERO;
        logFullTimeout = Duration.ofMillis(200);
        slowFollowerHoldOff = Duration.ofMillis(100);
        replicationAckTimeout = Duration.ofMillis(200);
        start(Pair.ACCEPTORS, mode);

        int resetsBefore = followerStore.resets();
        followerStore.hold();
        try {
            for (int answers = 0; a.getStatus().getDroppedFollowers().isEmpty(); answers++) {
                assertThat(answers).as("big answers before the log filled up").isLessThan(20);
                counterparty.bigRoundTrip();
            }
            assertThat(counterparty.logons.get()).as("the writes waited, the session stayed up").isEqualTo(1);
        } finally {
            followerStore.release();
        }

        await().atMost(Duration.ofSeconds(60)).until(() -> a.getStatus().getDroppedFollowers().isEmpty());
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        assertThat(followerStore.resets()).as("the snapshot kept the follower's copy").isEqualTo(resetsBefore);
        counterparty.roundTrips(10);
        long expected = counterpartyIncomingSeqNum();

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 2);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: the snapshot gave b all of a's state").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
    }

    @ParameterizedTest
    @EnumSource(value = ReplicationMode.class, names = {"ASYNC", "SYNC_RECEIVED", "SYNC_APPLIED"})
    void aMessageLongerThanALogFrameReachesTheFollowerWholeAndTheNewLeaderResendsIt(ReplicationMode mode) {
        start(Pair.ACCEPTORS, mode);
        long bigSeqNum = counterpartyIncomingSeqNum();
        counterparty.bigRoundTrip();
        assertThat(counterparty.lastTextLength.get()).isEqualTo(Counterparty.BIG_ANSWER_LENGTH);

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);
        await().until(() -> counterparty.logons.get() == 2);
        counterpartyEngine.setIncomingSeqNum(counterpartySession, bigSeqNum);
        counterparty.roundTrips(1);

        await().atMost(Duration.ofSeconds(30)).until(() -> counterparty.longestPossibleDuplicate.get() == Counterparty.BIG_ANSWER_LENGTH);
        await().alias("a, now following, is caught up by a snapshot carrying the big message in fragments")
                .until(() -> a.getStatus().getLeader() != null && a.getStatus().getLeader().isInSync());
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aLeaderStoppingCleanlyLogsTheCounterpartyOutAndItsFollowerCarriesOnWithoutAJump(Pair pair, ReplicationMode mode) {
        start(pair, mode);
        long expected = counterpartyIncomingSeqNum();

        leader.stop(Deadline.of(Duration.ofSeconds(5)));

        await().until(() -> counterparty.logons.get() == 2);
        assertThat(counterparty.logoutsReceived.get()).as("a Logout from the stopping leader").isEqualTo(1);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: a handed over every write as it stopped").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aPairThatFailedOverFailsBackCleanlyOnceTheOldLeaderCaughtUp(Pair pair, ReplicationMode mode) {
        start(pair, mode);
        ballot.elect("b");
        await().until(() -> counterparty.logons.get() == 2 && counterparty.resendRequests.get() == 1);
        counterparty.roundTrips(10);
        await().until(() -> a.getStatus().getLeader() != null && a.getStatus().getLeader().isInSync());
        long expected = counterpartyIncomingSeqNum();
        int receivedBefore = counterpartyLog.getIncomingMessages().size();

        assertThat(b.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 3);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("only the failover's gap: a caught up on b, newer epoch included")
                .isEqualTo(1);
        assertThat(counterpartyIncomingSeqNum()).as(() -> "b's Logout, a's Logon and ten answers, received "
                + receivedSince(receivedBefore)).isEqualTo(expected + 12);
        assertThat(a.getStatus().getRole()).isEqualTo(org.lolaf.staffix.api.ha.LeaderElection.Role.LEADER);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void theAsyncPipelineSwitchesOverWithoutAGap(Pair pair, ReplicationMode mode) {
        asyncPipeline = true;
        aSwitchoverLogsTheCounterpartyOutAndTheNewLeaderCarriesOnFromTheSameSequenceNumbers(pair, mode);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void theAsyncPipelineFailsOverPastTheJump(Pair pair, ReplicationMode mode) {
        asyncPipeline = true;
        aFailoverDropsTheCounterpartyWithoutALogoutAndTheNewLeaderMovesItsSequenceNumbersAhead(pair, mode);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void theAsyncPipelineCatchesARestartedFollowerUpBySnapshot(Pair pair, ReplicationMode mode) {
        asyncPipeline = true;
        aFollowerRestartedWhileTheLeaderTradesIsCaughtUpAndTakesOverCleanly(pair, mode);
    }

    /**
     * The old leader follows through the queue it led with, then leads from it again.
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void theAsyncPipelineFailsBackCleanly(Pair pair, ReplicationMode mode) {
        asyncPipeline = true;
        aPairThatFailedOverFailsBackCleanlyOnceTheOldLeaderCaughtUp(pair, mode);
    }

    @org.junit.jupiter.api.Test
    void aSessionAddedToTheFollowersSettingsStoreIsReplicatedWithoutARestart() {
        followerMissesTheSession = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        await().untilAsserted(() -> assertThat(a.getSessionStatuses()).singleElement().satisfies(session -> {
            assertThat(session.isInSync()).isFalse();
            assertThat(session.getNotReplicatedReason()).isEqualTo("UNKNOWN_SESSION");
        }));

        follower.getFixSessionsSettingsStores().get(0).add(sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, ReplicationMode.ASYNC));

        await().untilAsserted(() -> assertThat(a.getSessionStatuses()).singleElement().satisfies(session -> {
            assertThat(session.isInSync()).isTrue();
            assertThat(session.getNotReplicatedReason()).isNull();
        }));
    }

    @org.junit.jupiter.api.Test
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

    /**
     * Replicating into the leader's own storage would rewrite its data, so the follower refuses it: nothing is in sync
     * to switch over to, and a failover takes the session over from the storage, moving its seqnums ahead.
     */
    @org.junit.jupiter.api.Test
    void aStorageSharedWithTheLeaderIsRefusedAndAFailoverStillMovesTheSequenceNumbersAhead() {
        sharedStorage = true;
        switchoverTimeout = Duration.ofMillis(500);
        startPair(Pair.ACCEPTORS, ReplicationMode.SYNC_APPLIED);
        await().untilAsserted(() -> assertThat(a.getSessionStatuses()).singleElement().satisfies(session -> {
            assertThat(session.isInSync()).isFalse();
            assertThat(session.getNotReplicatedReason()).isEqualTo("SHARED_STORAGE");
        }));
        assertThat(b.getSessionStatuses()).singleElement()
                .satisfies(session -> assertThat(session.getNotReplicatedReason()).isEqualTo("SHARED_STORAGE"));

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.NO_FOLLOWER_IN_SYNC);
        counterparty.roundTrips(10);
        long expected = counterpartyIncomingSeqNum();

        ballot.elect("b");

        await().until(() -> counterparty.logons.get() == 2);
        await().until(() -> counterparty.resendRequests.get() == 1);
        counterparty.roundTrips(10);
        assertThat(counterpartyIncomingSeqNum()).as("past the jump").isGreaterThan(expected + JUMP);
    }

    /**
     * One pair of acceptors serving three sessions: the replicated ones move together. The one that is not starts on the
     * new leader from that node's own empty store: its counterparty refuses its Logons as MsgSeqNum too low until the
     * refused Logons have carried its seqnum past the counterparty's, then the new leader asks for everything from 1 and
     * its application receives again what the old leader already processed.
     */
    @org.junit.jupiter.api.Test
    void severalSessionsSwitchOverTogetherAndOnlyTheUnreplicatedOneIsRefused() {
        ReplicationMode[] modes = {ReplicationMode.ASYNC, ReplicationMode.SYNC_APPLIED, ReplicationMode.NONE};
        InetSocketAddress replicationA = new InetSocketAddress("localhost", TestPorts.findFree());
        InetSocketAddress replicationB = new InetSocketAddress("localhost", TestPorts.findFree());
        InetSocketAddress fixA = new InetSocketAddress("localhost", TestPorts.findFree());
        InetSocketAddress fixB = new InetSocketAddress("localhost", TestPorts.findFree());
        FixSessionSettings[] pairSessions = new FixSessionSettings[modes.length];
        FixSessionSettings[] counterpartySessions = new FixSessionSettings[modes.length];
        Counterparty[] counterparties = new Counterparty[modes.length];
        SimpleApplicationFactorySettings.SimpleApplicationFactorySettingsBuilder applications =
                SimpleApplicationFactorySettings.builder().instanceId("app");
        for (int i = 0; i < modes.length; i++) {
            String name = modes[i].name().toLowerCase();
            pairSessions[i] = sessionSettings(FixSessionId.of(name, FixRegularVersion.VERSION_44, "ACCEPTOR", name.toUpperCase()),
                    FixSession.FixSessionType.ACCEPTOR, modes[i]);
            counterpartySessions[i] = sessionSettings(FixSessionId.of(name, FixRegularVersion.VERSION_44, name.toUpperCase(), "ACCEPTOR"),
                    FixSession.FixSessionType.INITIATOR, ReplicationMode.NONE, name);
            counterparties[i] = new Counterparty();
            applications.application(name, counterparties[i]);
        }
        haEngine("a", replicationA, replicationB, pairSessions).newAcceptor(FixAcceptorBuilder.builder().bindAddress(fixA).build()).start();
        haEngine("b", replicationA, replicationB, pairSessions).newAcceptor(FixAcceptorBuilder.builder().bindAddress(fixB).build()).start();
        FixEngine counterpartyFixEngine = start(FixEngineBuilder.builder()
                .instanceId("counterparty")
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().build())
                        .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().testingLogger(new TestingLogger("counterparty")).build())
                        .build())
                .fixApplicationFactory(applications.build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().fixSessionSettings(List.of(counterpartySessions)).build())
                .build().instance());
        for (FixSessionSettings session : counterpartySessions) {
            counterpartyFixEngine.newInitiator(initiator(session.getFixSessionId(), fixA, fixB).toBuilder()
                    .instanceId(session.getFixSessionId().getName()).build()).start();
        }
        AdminApi counterpartyAdmin = (AdminApi) counterpartyFixEngine;
        for (Counterparty counterparty : counterparties) {
            await().until(() -> counterparty.logons.get() == 1);
            counterparty.roundTrips(10);
        }
        countGapsFromHere(counterparties[0]);
        countGapsFromHere(counterparties[1]);
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        assertThat(b.getSessionStatuses()).as("the session not replicated is not listed").hasSize(2);
        long[] expected = new long[modes.length];
        for (int i = 0; i < modes.length; i++) {
            expected[i] = counterpartyAdmin.getIncomingSeqNum(counterpartySessions[i].getFixSessionId());
        }

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        Counterparty unreplicated = counterparties[2];
        await().until(() -> counterparties[0].logons.get() == 2 && counterparties[1].logons.get() == 2);
        assertThat(unreplicated.logons.get()).as("b's Logons are refused as MsgSeqNum too low, its store being empty")
                .isEqualTo(1);
        for (int i = 0; i < 2; i++) {
            Counterparty counterparty = counterparties[i];
            counterparty.roundTrips(10);
            assertThat(counterparty.resendRequests.get()).as("%s: no gap", modes[i]).isZero();
            assertThat(counterpartyAdmin.getIncomingSeqNum(counterpartySessions[i].getFixSessionId()))
                    .as("%s: a's Logout, b's Logon and ten answers", modes[i]).isEqualTo(expected[i] + 12);
        }
        assertThat(unreplicated.logoutsReceived.get()).as("logged out cleanly by a, like the others").isEqualTo(1);
        await().until(() -> unreplicated.logons.get() == 2);
        await().untilAsserted(() -> assertThat(followerApplication.possibleDuplicates.get("none")).as("b's seqnums climbed past "
                + "the counterparty's through the refused Logons, then b asked it to resend from 1: the counterparty's old "
                + "messages, which a already processed, reach b's application again").hasValueGreaterThanOrEqualTo(10));
        assertThat(followerApplication.possibleDuplicates.get("async")).hasValue(0);
        assertThat(followerApplication.possibleDuplicates.get("sync_applied")).hasValue(0);
    }

    /**
     * Which side of the session the highly available pair runs.
     */
    enum Pair {
        ACCEPTORS,
        INITIATORS
    }
}
