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

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.JdbcStorageIdentity;
import org.lolaf.staffix.api.stores.StoredMessageFilter;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.stores.messages.testkit.AbstractFixSessionMessagesStoreTest;

import java.time.Duration;
import java.util.Map;
import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.Mockito.mock;


abstract class AbstractJdbcFixSessionMessagesStore extends AbstractFixSessionMessagesStoreTest<JdbcFixSessionMessagesStore> {

    private static final ObjectRef<DataSource> DATA_SOURCE = ObjectRef.of("orders", DataSource.class);

    private static final FixSessionId PRUNED_SESSION = FixSessionId.of("pruned", FixRegularVersion.VERSION_44, "PRUNED", "TARGET");
    private static final String PRUNING_THREAD = "staffix-jdbc-store-messages-pruning";

    private HikariDataSource dataSource;
    private ScheduledExecutorService scheduledExecutorService;

    @Override
    protected final void beforeSetUp() throws Exception {
        scheduledExecutorService = Executors.newSingleThreadScheduledExecutor();
        dataSource = getDataSource();
        initializeSchema(getDbSchemaResourceName());
    }

    abstract HikariDataSource getDataSource();

    abstract String getDbSchemaResourceName();

    String transformSchemaInitStatement(String sql) {
        return sql;
    }

    @Override
    protected JdbcFixSessionMessagesStore createSessionStore(FixSessionId sessionId, StoredMessageFilter messagesFilter) {
        return new JdbcFixSessionMessagesStore(JdbcMessageStoreSettings.builder()
                .dataSource(DATA_SOURCE)
                .build(), dataSource, messagesFilter, sessionId, scheduledExecutorService);
    }

    static JdbcStorageIdentity identity(DataSource source, String tablePrefix) {
        return new JdbcStorageIdentity(source, tablePrefix, null);
    }

    @Test
    void storesOnOneDatabaseAndTablesShareTheirStorageIdentity() {
        assertThat(identity(dataSource, "").get()).hasValueSatisfying(id -> assertThat(id).startsWith("jdbc:"));
        assertThat(identity(dataSource, "").get()).isEqualTo(identity(dataSource, "").get());
        assertThat(messageStore.getStorageIdentity())
                .isEqualTo(identity(dataSource, "").get());
    }

    @Test
    void anotherTablePrefixIsAnotherStorage() {
        assertThat(identity(dataSource, "other").get()).isNotEqualTo(identity(dataSource, "").get());
    }

    @Test
    void aConfiguredStorageIdentityWinsOverTheDatabases() {
        JdbcStorageIdentity configured = new JdbcStorageIdentity(dataSource, "", "shared-db");

        assertThat(configured.get()).contains("shared-db");
    }

    @Test
    void anUnreachableDatabaseHasNoStorageIdentityUntilItIsBack() {
        FailingDataSource failing = new FailingDataSource(dataSource);
        JdbcStorageIdentity identity = identity(failing, "");

        failing.setDown(true);
        assertThat(identity.get()).isEmpty();
        failing.setDown(false);
        assertThat(identity.get()).isEqualTo(identity(dataSource, "").get());
    }

    @Test
    void aBatchWhoseSequenceNumbersFailToStoreLeavesItsMessagesOutToo() {
        FailingDataSource database = startStoreOn(new FailingDataSource(dataSource));
        messageStore.storeMessageSent(1L, ByteBuffer.wrap("message1".getBytes()));

        database.setFailingUpdates(true);
        assertThatThrownBy(() -> messageStore.storeSentFixMessagesAndSeqNums(
                new FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[]{
                        new TestingSentFixMessage(2L, ByteBuffer.wrap("message2".getBytes()))
                }, 1, 7L, 3L))
                .isInstanceOf(FixMessagesStore.FixSessionMessagesStore.StoreException.class);
        database.setFailingUpdates(false);
        messageStore.stop(Deadline.immediate()).start();

        assertThat(messageStore.getIncomingSeqNum()).isEqualTo(1L);
        assertThat(messageStore.getOutgoingSeqNum()).isEqualTo(2L);
        List<FixMessagesStore.FixSessionMessagesStore.StoreMessage> messages = messageStore.find(1L, 10L);
        assertThat(messages).hasSize(1);
        assertMessage(messages, 0, "message1");
    }

    @Override
    protected void beforeTearDown() {
        dataSource.close();
        dataSource = null;
        scheduledExecutorService.shutdown();
    }

    private void initializeSchema(String schemaName) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            InputStream schemaStream = getClass().getResourceAsStream("/db/" + schemaName);
            assertThat(schemaStream).isNotNull();
            String schemaSql = new BufferedReader(new InputStreamReader(schemaStream, StandardCharsets.UTF_8))
                    .lines()
                    .collect(Collectors.joining("\n"));
            for (String sql : schemaSql.split(";")) {
                String trimmed = transformSchemaInitStatement(sql.trim());
                if (!trimmed.isEmpty()) {
                    try {
                        stmt.execute(trimmed);
                    } catch (SQLException e) {
                        // ORA-00942: table or view does not exist fix
                        if (!e.getMessage().contains("ORA-00942") && e.getErrorCode() != 942) {
                            throw e;
                        }
                    }
                }
            }
        }
    }

    @Test
    @Override
    protected void shouldHaveSequenceNumbersStartingWithOneForNewSessionsStores() {
        super.shouldHaveSequenceNumbersStartingWithOneForNewSessionsStores();

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT incoming_seq_num, outgoing_seq_num FROM fix_messages_session_state WHERE session_id = ?")) {
            stmt.setString(1, sessionId.getQualifiedName());
            ResultSet rs = stmt.executeQuery();
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong("incoming_seq_num")).isEqualTo(1L);
            assertThat(rs.getLong("outgoing_seq_num")).isEqualTo(1L);
        } catch (SQLException e) {
            fail(e);
        }
    }


    @Test
    @Override
    protected void shouldUpdateIncomingSequenceNumber() {
        super.shouldUpdateIncomingSequenceNumber();

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT incoming_seq_num FROM fix_messages_session_state WHERE session_id = ?")) {
            stmt.setString(1, sessionId.getQualifiedName());
            ResultSet rs = stmt.executeQuery();
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong("incoming_seq_num")).isEqualTo(42L);
        } catch (SQLException e) {
            fail(e);
        }
    }

    @Test
    @Override
    protected void shouldUpdateOutgoingSequenceNumber() {
        super.shouldUpdateOutgoingSequenceNumber();

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT outgoing_seq_num FROM fix_messages_session_state WHERE session_id = ?")) {
            stmt.setString(1, sessionId.getQualifiedName());
            ResultSet rs = stmt.executeQuery();
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong("outgoing_seq_num")).isEqualTo(99L);
        } catch (SQLException e) {
            fail(e);
        }
    }

    @Test
    @Override
    protected void shouldResetSequenceNumbersAndDeleteMessages() {
        super.shouldResetSequenceNumbersAndDeleteMessages();

        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT incoming_seq_num, outgoing_seq_num FROM fix_messages_session_state WHERE session_id = ?")) {
            stmt.setString(1, sessionId.getQualifiedName());
            ResultSet rs = stmt.executeQuery();
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong("incoming_seq_num")).isEqualTo(1L);
            assertThat(rs.getLong("outgoing_seq_num")).isEqualTo(1L);
        } catch (SQLException e) {
            fail(e);
        }
    }

    @Test
    void shouldHandleTablePrefixConfiguration() {

        assertThat(messageStore.getTableName()).hasToString("fix_messages");

        messageStore = new JdbcFixSessionMessagesStore(JdbcMessageStoreSettings.builder()
                .dataSource(DATA_SOURCE)
                .tablePrefix("test")
                .build(), dataSource, messagesFilter, sessionId, scheduledExecutorService);

        assertThat(messageStore.getTableName()).hasToString("test_fix_messages");
    }

    @Test
    void shouldPruneOldMessagesWithNonGappedSequenceNumbers() throws Exception {
        getMessageStoreForPruning(100);

        // Store 150 messages to exceed the threshold. The store stays stopped until the fixture is
        // built and asserted: start() schedules the pruner one pruningCheckInterval out, and on a slow
        // dialect these 150 round-trips can outlast that window, pruning the fixture as it is written.
        for (long i = 1; i <= 150; i++) {
            insertMessageDirectly(sessionId.getQualifiedName(), i);
        }

        assertThat(countMessagesInDatabase(sessionId.getQualifiedName())).isEqualTo(150);

        messageStore.start();

        Awaitility.await().untilAsserted(() -> assertThat(countMessagesInDatabase(sessionId.getQualifiedName()))
                .as("Message count after pruning should be exactly maxMessagesPerSession (100)")
                .isEqualTo(100));

        // Verify min and max sequence numbers
        long[] minMax = getMinMaxSequenceNumbers(sessionId.getQualifiedName());
        long minSeq = minMax[0];
        long maxSeq = minMax[1];

        assertThat(maxSeq)
                .as("Maximum sequence number should be 150 (last message stored)")
                .isEqualTo(150);

        assertThat(minSeq)
                .as("Minimum sequence number should be 51 (150 - 100 + 1)")
                .isEqualTo(51);

        // Verify we can retrieve all the retained messages
        var messages = messageStore.find(minSeq, maxSeq);
        assertThat(messages)
                .as("Should be able to retrieve all retained messages")
                .hasSize(100);

        // Verify the first retained message has sequence number 51
        assertThat(messages.get(0).getSeqNum())
                .as("First retained message should have sequence number 51")
                .isEqualTo(51);

        // Verify the last retained message has sequence number 150
        assertThat(messages.get(messages.size() - 1).getSeqNum())
                .as("Last retained message should have sequence number 150")
                .isEqualTo(150);
    }

    @Test
    void shouldPruneOldMessagesInSeveralBatches() throws Exception {
        getMessageStoreForPruning(100);
        messageStore.pruneBatchRows = 7;
        for (long i = 1; i <= 150; i++) {
            insertMessageDirectly(sessionId.getQualifiedName(), i);
        }

        messageStore.start();

        Awaitility.await().untilAsserted(() -> assertThat(countMessagesInDatabase(sessionId.getQualifiedName()))
                .isEqualTo(100));
        assertThat(getMinMaxSequenceNumbers(sessionId.getQualifiedName())).containsExactly(51, 150);
    }

    @Test
    void shouldPruneOldMessagesWithGappedSequenceNumbers() throws Exception {
        getMessageStoreForPruning(3);

        // Insert 6 messages with non-contiguous seq nums: 1, 4, 6, 7, 10, 15. Started only after the
        // fixture is asserted, for the reason given above.
        for (long seqNum : new long[]{1L, 4L, 6L, 7L, 10L, 15L}) {
            insertMessageDirectly(sessionId.getQualifiedName(), seqNum);
        }
        assertThat(countMessagesInDatabase(sessionId.getQualifiedName())).isEqualTo(6);

        messageStore.start();

        // the 4th newest, 6, and every older one go: keeps (7, 10, 15)
        Awaitility.await().untilAsserted(() ->
                assertThat(countMessagesInDatabase(sessionId.getQualifiedName()))
                        .as("Message count after pruning should be exactly maxMessagesPerSession (3)")
                        .isEqualTo(3));

        long[] minMax = getMinMaxSequenceNumbers(sessionId.getQualifiedName());
        assertThat(minMax[0])
                .as("Minimum sequence number should be 7 (oldest of the 3 kept messages)")
                .isEqualTo(7);
        assertThat(minMax[1])
                .as("Maximum sequence number should be 15")
                .isEqualTo(15);

        var messages = messageStore.find(0, 100);
        assertThat(messages)
                .as("Should be able to retrieve all retained messages")
                .hasSize(3);

        assertThat(messages.stream().map(FixMessagesStore.FixSessionMessagesStore.StoreMessage::getSeqNum).collect(Collectors.toList()))
                .as("First retained message should have sequence number 51")
                .containsExactly(7L, 10L, 15L);
    }

    /**
     * A reset the database misses leaves the messages from before it in the table, under the numbers the session then
     * reuses: the next call to reach the database completes it first, keeping the numbers taken since.
     */
    @Test
    void aResetTheDatabaseMissedIsCompletedByTheNextWrite() throws Exception {
        FailingDataSource database = startStoreOn(new FailingDataSource(dataSource));
        storeMessages(3);
        database.setDown(true);

        assertThatThrownBy(messageStore::resetSequenceNumbers).isInstanceOf(FixMessagesStore.FixSessionMessagesStore.StoreException.class);
        assertThatThrownBy(() -> messageStore.storeNextIncomingSeqNum(5L)).isInstanceOf(FixMessagesStore.FixSessionMessagesStore.StoreException.class);
        database.setDown(false);
        messageStore.storeMessageSent(1L, ByteBuffer.wrap("after the reset".getBytes(StandardCharsets.UTF_8)));

        assertThat(messageStore.find(1L, 100L)).extracting(message -> StandardCharsets.UTF_8.decode(message.getMessage()).toString())
                .containsExactly("after the reset");
        assertThat(storedSequenceNumbers()).containsExactly(5L, 2L);
    }

    @Test
    void aReadAfterAMissedResetSeesNoMessageFromBeforeIt() throws Exception {
        FailingDataSource database = startStoreOn(new FailingDataSource(dataSource));
        storeMessages(3);
        database.setDown(true);
        assertThatThrownBy(messageStore::resetSequenceNumbers).isInstanceOf(FixMessagesStore.FixSessionMessagesStore.StoreException.class);
        database.setDown(false);

        assertThat(messageStore.find(1L, 100L)).isEmpty();
        assertThat(storedSequenceNumbers()).containsExactly(1L, 1L);
    }

    /**
     * Its two statements are one transaction: a reset failing between them changes nothing, then completes whole.
     */
    @Test
    void aResetFailingHalfWayChangesNothing() throws Exception {
        FailingDataSource database = startStoreOn(new FailingDataSource(dataSource));
        storeMessages(3);
        database.setFailingDeletes(true);

        assertThatThrownBy(messageStore::resetSequenceNumbers).isInstanceOf(FixMessagesStore.FixSessionMessagesStore.StoreException.class);

        assertThat(storedSequenceNumbers()).containsExactly(1L, 4L);
        assertThat(countMessagesInDatabase(sessionId.getQualifiedName())).isEqualTo(3);
        database.setFailingDeletes(false);
        assertThat(messageStore.find(1L, 100L)).isEmpty();
        assertThat(storedSequenceNumbers()).containsExactly(1L, 1L);
    }

    @Test
    void sequenceNumbersAreCommittedOnADataSourceThatDoesNotItself() throws Exception {
        try (HikariDataSource withoutAutoCommit = withoutAutoCommit()) {
            messageStore.stop(Deadline.unlimited());
            deleteSessionStates();
            startStoreOn(withoutAutoCommit);
            assertThat(storedSequenceNumbers()).containsExactly(1L, 1L);

            messageStore.storeNextIncomingSeqNum(5L);
            assertThat(storedSequenceNumbers()).containsExactly(5L, 1L);
            messageStore.storeNextOutgoingSeqNum(6L);
            assertThat(storedSequenceNumbers()).containsExactly(5L, 6L);
            messageStore.storeSentFixMessagesAndSeqNums(new FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[0], 0, 7L, 8L);
            assertThat(storedSequenceNumbers()).containsExactly(7L, 8L);
        }
    }

    @Test
    void sentMessagesAreCommittedOnADataSourceThatDoesNotItself() throws Exception {
        try (HikariDataSource withoutAutoCommit = withoutAutoCommit()) {
            startStoreOn(withoutAutoCommit);

            messageStore.storeMessageSent(1L, ByteBuffer.wrap("message1".getBytes(StandardCharsets.UTF_8)));
            assertThat(countMessagesInDatabase(sessionId.getQualifiedName())).isEqualTo(1);
            assertThat(storedSequenceNumbers()).containsExactly(1L, 2L);
            messageStore.storeSentFixMessages(new FixMessagesStore.BatchingFixSessionMessagesStore.SentFixMessage[]{
                    new TestingSentFixMessage(2L, ByteBuffer.wrap("message2".getBytes(StandardCharsets.UTF_8)))}, 1);
            assertThat(countMessagesInDatabase(sessionId.getQualifiedName())).isEqualTo(2);
        }
    }

    @Test
    void pruningIsCommittedOnADataSourceThatDoesNotItself() throws Exception {
        try (HikariDataSource withoutAutoCommit = withoutAutoCommit()) {
            prunePrunedSessionThrough(new JdbcMessagesStore(pruningSettings().build(),
                    ObjectRegistry.of(Map.of(DATA_SOURCE.getName(), withoutAutoCommit))));
        }
    }

    private HikariDataSource withoutAutoCommit() {
        HikariConfig config = new HikariConfig();
        dataSource.copyStateTo(config);
        config.setPoolName("without-auto-commit");
        config.setAutoCommit(false);
        return new HikariDataSource(config);
    }

    private void deleteSessionStates() throws SQLException {
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM fix_messages_session_state");
        }
    }

    private <D extends DataSource> D startStoreOn(D database) {
        messageStore.stop(Deadline.unlimited());
        messageStore = new JdbcFixSessionMessagesStore(JdbcMessageStoreSettings.builder().dataSource(DATA_SOURCE).build(),
                database, messagesFilter, sessionId, scheduledExecutorService);
        messageStore.start();
        return database;
    }

    private void storeMessages(int count) {
        for (long seqNum = 1; seqNum <= count; seqNum++) {
            messageStore.storeMessageSent(seqNum, ByteBuffer.wrap(("before the reset " + seqNum).getBytes(StandardCharsets.UTF_8)));
        }
    }

    private List<Long> storedSequenceNumbers() throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT incoming_seq_num, outgoing_seq_num FROM fix_messages_session_state WHERE session_id = ?")) {
            stmt.setString(1, sessionId.getQualifiedName());
            ResultSet rs = stmt.executeQuery();
            assertThat(rs.next()).isTrue();
            return List.of(rs.getLong("incoming_seq_num"), rs.getLong("outgoing_seq_num"));
        }
    }

    @Test
    void prunesOnItsOwnThreadWhenNoExecutorIsGivenAndStopsItWithTheStore() throws Exception {
        JdbcMessagesStore store = new JdbcMessagesStore(pruningSettings().build(), ObjectRegistry.of(Map.of(DATA_SOURCE.getName(), dataSource)));

        prunePrunedSessionThrough(store);

        Awaitility.await().until(() -> Thread.getAllStackTraces().keySet().stream()
                .noneMatch(thread -> thread.getName().equals(PRUNING_THREAD)));
    }

    @Test
    void prunesAtAnIntervalUnderAMillisecond() throws Exception {
        prunePrunedSessionThrough(new JdbcMessagesStore(pruningSettings().pruningCheckInterval(java.time.Duration.ofNanos(1)).build(),
                ObjectRegistry.of(Map.of(DATA_SOURCE.getName(), dataSource))));
    }

    @Test
    void prunesOnTheExecutorItIsGivenAndLeavesItRunning() throws Exception {
        ObjectRef<ScheduledExecutorService> executor = ObjectRef.of("pruning", ScheduledExecutorService.class);
        JdbcMessagesStore store = new JdbcMessagesStore(pruningSettings().scheduledExecutorService(executor).build(),
                ObjectRegistry.of(Map.of(DATA_SOURCE.getName(), dataSource, executor.getName(), scheduledExecutorService)));

        prunePrunedSessionThrough(store);

        assertThat(scheduledExecutorService.isShutdown()).isFalse();
    }

    private JdbcMessageStoreSettings.JdbcMessageStoreSettingsBuilder pruningSettings() {
        return JdbcMessageStoreSettings.builder()
                .dataSource(DATA_SOURCE)
                .maxMessagesPerSession(3)
                .pruningCheckInterval(java.time.Duration.ofMillis(200));
    }

    private void prunePrunedSessionThrough(JdbcMessagesStore store) throws SQLException {
        for (long seqNum = 1; seqNum <= 6; seqNum++) {
            insertMessageDirectly(PRUNED_SESSION.getQualifiedName(), seqNum);
        }
        store.start();
        FixMessagesStore.FixSessionMessagesStore sessionStore = store.getStore(PRUNED_SESSION, mock(Probes.class));
        sessionStore.start();
        try {
            Awaitility.await().untilAsserted(() -> assertThat(countMessagesInDatabase(PRUNED_SESSION.getQualifiedName())).isEqualTo(3));
            assertThat(getMinMaxSequenceNumbers(PRUNED_SESSION.getQualifiedName())).containsExactly(4, 6);
        } finally {
            sessionStore.stop(Deadline.unlimited());
            store.stop(Deadline.unlimited());
        }
    }

    private void getMessageStoreForPruning(int maxMessagesPerSession) {
        messageStore = new JdbcFixSessionMessagesStore(
                JdbcMessageStoreSettings.builder()
                        .dataSource(DATA_SOURCE)
                        .maxMessagesPerSession(maxMessagesPerSession)
                        .pruningCheckInterval(java.time.Duration.ofSeconds(1))
                        .build(),
                dataSource, messagesFilter, sessionId, scheduledExecutorService);
    }

    private void insertMessageDirectly(String sessionIdStr, long seqNum) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "INSERT INTO fix_messages (session_id, sequence_number, message_data) VALUES (?, ?, ?)")) {
            stmt.setString(1, sessionIdStr);
            stmt.setLong(2, seqNum);
            stmt.setBytes(3, ("Message-" + seqNum).getBytes(StandardCharsets.UTF_8));
            stmt.executeUpdate();
        }
    }

    private long countMessagesInDatabase(String sessionIdStr) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT COUNT(*) FROM fix_messages WHERE session_id = ?")) {
            stmt.setString(1, sessionIdStr);
            ResultSet rs = stmt.executeQuery();
            if (rs.next()) {
                return rs.getLong(1);
            }
            return 0;
        }
    }

    private long[] getMinMaxSequenceNumbers(String sessionIdStr) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT MIN(sequence_number), MAX(sequence_number) FROM fix_messages WHERE session_id = ?")) {
            stmt.setString(1, sessionIdStr);
            ResultSet rs = stmt.executeQuery();
            if (rs.next()) {
                return new long[]{rs.getLong(1), rs.getLong(2)};
            }
            return new long[]{0, 0};
        }
    }

    @Test
    void theTestReadsTheTablesOfTheStore() throws SQLException {
        assertThat(messagesStoreOn(dataSource, "").test(Deadline.of(Duration.ofSeconds(30))))
                .contains("The database answers and has the tables fix_messages and fix_messages_session_state");
    }

    @Test
    void theTestFailsOnMissingTablesAndOnADatabaseThatIsDown() {
        JdbcMessagesStore wrongPrefix = messagesStoreOn(dataSource, "wrong");
        assertThatThrownBy(() -> wrongPrefix.test(Deadline.of(Duration.ofSeconds(30)))).isInstanceOf(SQLException.class);

        FailingDataSource failing = new FailingDataSource(dataSource);
        failing.setDown(true);
        JdbcMessagesStore unreachable = messagesStoreOn(failing, "");
        assertThatThrownBy(() -> unreachable.test(Deadline.of(Duration.ofSeconds(30)))).isInstanceOf(SQLException.class)
                .hasMessage("the database is down");
    }

    private static JdbcMessagesStore messagesStoreOn(DataSource source, String tablePrefix) {
        return new JdbcMessagesStore(JdbcMessageStoreSettings.builder().dataSource(DATA_SOURCE).tablePrefix(tablePrefix).build(),
                ObjectRegistry.of(Map.of(DATA_SOURCE.getName(), source)));
    }
}
