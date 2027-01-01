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

import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.threading.FastThreadLocal;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.JdbcStorageIdentity;
import org.lolaf.staffix.api.stores.StoredMessageFilter;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
@SuppressWarnings("java:S2077")
class JdbcFixSessionMessagesStore extends Startable.SimpleStartable<FixMessagesStore.FixSessionMessagesStore>
        implements FixMessagesStore.BatchingFixSessionMessagesStore {

    private final FastThreadLocal<List<CachedInputStream>> cachedInputStreamTL;
    private final DataSource dataSource;
    private final FixSessionId fixSessionId;
    private final StoredMessageFilter messageFilter;
    private final AtomicLong incomingSequenceNumber;
    private final AtomicLong outgoingSequenceNumber;
    @Getter(AccessLevel.PACKAGE)
    private final String tableName;

    // SQL statements
    private final String insertMessageSql;
    private final String updateIncomingSeqNumSql;
    private final String updateOutgoingSeqNumSql;
    private final String selectMessagesSql;
    // Pruning configuration
    private final int maxMessagesPerSession;
    private final int findFetchSize;
    private final Duration pruningCheckInterval;
    private final ScheduledExecutorService scheduledExecutorService;
    private final String updateSeqNumsSql;
    private final String deleteAllMessagesSql;
    private final JdbcStorageIdentity storageIdentity;
    /**
     * The most rows one pruning delete removes, so the first prune of a large table is not one huge transaction.
     */
    int pruneBatchRows = 10_000;
    private String findCutoffSeqNumSql;
    private String findBatchEndSeqNumSql;
    private ScheduledFuture<?> pruningTask;
    /**
     * Read by finds on the resend and replication threads too, which must not miss a reset pending.
     */
    private volatile boolean resetPending;

    JdbcFixSessionMessagesStore(JdbcMessageStoreSettings settings, DataSource dataSource, StoredMessageFilter messageFilter,
                                FixSessionId fixSessionId, ScheduledExecutorService scheduledExecutorService) {
        this(settings, dataSource, messageFilter, fixSessionId, scheduledExecutorService, new JdbcStorageIdentity(dataSource, settings.getTablePrefix(), settings.getStorageIdentity()));
    }

    JdbcFixSessionMessagesStore(JdbcMessageStoreSettings settings, DataSource dataSource, StoredMessageFilter messageFilter,
                                FixSessionId fixSessionId, ScheduledExecutorService scheduledExecutorService, JdbcStorageIdentity storageIdentity) {
        this.storageIdentity = storageIdentity;
        this.cachedInputStreamTL = FastThreadLocal.withInitial(ArrayList::new);
        this.dataSource = dataSource;
        this.fixSessionId = fixSessionId;
        this.messageFilter = messageFilter;
        this.incomingSequenceNumber = new AtomicLong(1);
        this.outgoingSequenceNumber = new AtomicLong(1);
        this.tableName = tableName(settings);
        this.updateSeqNumsSql = "UPDATE " + tableName + "_session_state SET incoming_seq_num = ?, outgoing_seq_num = ? WHERE session_id = ?";
        this.deleteAllMessagesSql = "DELETE FROM " + tableName + " WHERE session_id = ?";
        this.insertMessageSql = "INSERT INTO " + tableName +
                " (session_id, sequence_number, message_data) VALUES (?, ?, ?)";
        this.updateIncomingSeqNumSql = "UPDATE " + tableName + "_session_state " +
                "SET incoming_seq_num = ? WHERE session_id = ?";
        this.updateOutgoingSeqNumSql = "UPDATE " + tableName + "_session_state " +
                "SET outgoing_seq_num = ? WHERE session_id = ?";
        this.selectMessagesSql = "SELECT sequence_number, message_data FROM " + tableName +
                " WHERE session_id = ? AND sequence_number BETWEEN ? AND ? ORDER BY sequence_number";

        // Pruning configuration
        this.maxMessagesPerSession = settings.getMaxMessagesPerSession();
        this.findFetchSize = settings.getFindFetchSize();
        this.pruningCheckInterval = settings.getPruningCheckInterval();
        this.scheduledExecutorService = scheduledExecutorService;
    }

    private static String offsetOneRow(boolean isOracle) {
        return isOracle ? " OFFSET ? ROWS FETCH NEXT 1 ROWS ONLY" : " LIMIT 1 OFFSET ?";
    }

    static String tableName(JdbcMessageStoreSettings settings) {
        return settings.getTablePrefix().isEmpty() ? "fix_messages" : settings.getTablePrefix() + "_fix_messages";
    }

    private static void clean(List<CachedInputStream> cachedInputStreams, int count) {
        for (int i = 0; i < count; i++) {
            cachedInputStreams.get(i).clean();
        }
    }

    @Override
    public String getShortName() {
        return "JDBC";
    }

    @Override
    public boolean isUnderlyingStorageResourceAvailable() {
        try (Connection conn = dataSource.getConnection()) {
            return conn.isValid(5);
        } catch (SQLException e) {
            return false;
        }
    }

    @Override
    public Optional<String> getStorageIdentity() {
        return storageIdentity.get();
    }

    @Override
    public String getUnderlyingStorageResourceDescription() {
        try {
            return "JDBC store for datasource " + dataSource.toString();
        } catch (Exception ex) {
            return "JDBC store";
        }
    }

    @Override
    protected void startMe() throws StartStopException {
        try {
            initializeSessionStateTableIfNeeded();
            loadSequenceNumbers();
            createCutoffSqlQuery();
            if (maxMessagesPerSession > 0) {
                long intervalMillis = Math.max(1L, pruningCheckInterval.toMillis());
                pruningTask = scheduledExecutorService.scheduleAtFixedRate(
                        this::pruneOldMessages, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
                log.info("Scheduled messages pruning task for session {} with interval {}, maxMessages {}",
                        fixSessionId, pruningCheckInterval, maxMessagesPerSession);
            }
            log.info("JDBC messages store for FIX session {} started with incomingSeqNum {} and outgoingSeqNum {}",
                    fixSessionId, incomingSequenceNumber.get(), outgoingSequenceNumber.get());
        } catch (SQLException e) {
            throw new StartStopException("Failed to start JDBC session messages store", e);
        }
    }

    private void createCutoffSqlQuery() throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            boolean isOracle = conn.getMetaData().getDatabaseProductName()
                    .toLowerCase().contains("oracle");
            this.findCutoffSeqNumSql = "SELECT sequence_number FROM " + tableName
                    + " WHERE session_id = ? ORDER BY sequence_number DESC" + offsetOneRow(isOracle);
            this.findBatchEndSeqNumSql = "SELECT sequence_number FROM " + tableName
                    + " WHERE session_id = ? AND sequence_number <= ? ORDER BY sequence_number ASC" + offsetOneRow(isOracle);
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        if (pruningTask != null) {
            pruningTask.cancel(false);
            pruningTask = null;
        }
        log.info("JDBC messages store for FIX session {} stopped with incomingSeqNum {} and outgoingSeqNum {}",
                fixSessionId, incomingSequenceNumber.get(), outgoingSequenceNumber.get());
    }

    private void initializeSessionStateTableIfNeeded() throws SQLException {
        try (Connection conn = dataSource.getConnection()) {
            // Check if session state exists
            String checkSql = "SELECT COUNT(*) FROM " + tableName + "_session_state WHERE session_id = ?";
            try (PreparedStatement stmt = conn.prepareStatement(checkSql)) {
                stmt.setString(1, fixSessionId.getQualifiedName());
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 0) {
                        // Insert initial state
                        String insertSql = "INSERT INTO " + tableName + "_session_state " +
                                "(session_id, incoming_seq_num, outgoing_seq_num) VALUES (?, 1, 1)";
                        try (PreparedStatement insertStmt = conn.prepareStatement(insertSql)) {
                            insertStmt.setString(1, fixSessionId.getQualifiedName());
                            insertStmt.executeUpdate();
                            commitUnlessAutomatic(conn);
                        }
                    }
                }
            }
        }
    }

    private void loadSequenceNumbers() throws SQLException {
        String seqNumSelect = "SELECT incoming_seq_num, outgoing_seq_num FROM " +
                tableName + "_session_state WHERE session_id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(seqNumSelect)) {
            stmt.setString(1, fixSessionId.getQualifiedName());
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    incomingSequenceNumber.set(rs.getLong(1));
                    outgoingSequenceNumber.set(rs.getLong(2));
                }
            }
        }
    }

    @Override
    public boolean filter(MessageType messageType, ByteBuffer message) {
        return messageFilter.excludes(messageType, message);
    }

    /**
     * A reset the database could not take is completed by the next call that reaches it, before anything else: until
     * then the table still holds the messages from before the reset, under the numbers the session now reuses.
     */
    @Override
    public void resetSequenceNumbers() {
        incomingSequenceNumber.set(1);
        outgoingSequenceNumber.set(1);
        resetPending = true;
        try (Connection conn = dataSource.getConnection()) {
            completePendingResetIfNeeded(conn);
        } catch (SQLException e) {
            throw failed("Failed to reset sequence numbers", e);
        }
    }

    /**
     * Completes a reset the database could not take when it was asked, the session having carried on from 1 on its
     * in-memory counters. Every call that reaches the database runs it first, or it would act on the rows from before
     * the reset, stored under the numbers the session now reuses: a find resending them as current, writes mixing two
     * histories, seqnum updates leaving the old rows in place. Stores the current numbers rather than 1, so a reset
     * completed late keeps those taken since.
     */
    private void completePendingResetIfNeeded(Connection conn) throws SQLException {
        if (!resetPending) {
            return;
        }
        synchronized (this) {
            if (!resetPending) {
                return;
            }
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement reset = conn.prepareStatement(updateSeqNumsSql);
                 PreparedStatement deleteAll = conn.prepareStatement(deleteAllMessagesSql)) {
                reset.setLong(1, incomingSequenceNumber.get());
                reset.setLong(2, outgoingSequenceNumber.get());
                reset.setString(3, fixSessionId.getQualifiedName());
                reset.executeUpdate();
                deleteAll.setString(1, fixSessionId.getQualifiedName());
                deleteAll.executeUpdate();
                conn.commit();
                resetPending = false;
                log.info("Reset sequence numbers for session {}", fixSessionId);
            } catch (SQLException e) {
                rollbackQuietly(conn);
                throw e;
            } finally {
                conn.setAutoCommit(autoCommit);
            }
        }
    }

    private static void commitUnlessAutomatic(Connection conn) throws SQLException {
        if (!conn.getAutoCommit()) {
            conn.commit();
        }
    }

    private void rollbackQuietly(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException e) {
            log.debug("Failed to roll back a transaction of session {}", fixSessionId, e);
        }
    }

    @Override
    public long getIncomingSeqNum() {
        return incomingSequenceNumber.get();
    }

    @Override
    public long getOutgoingSeqNum() {
        return outgoingSequenceNumber.get();
    }

    @Override
    public long getNextOutgoingSeqNum() {
        return outgoingSequenceNumber.getAndIncrement();
    }

    @Override
    public void storeNextIncomingSeqNum(long nextIncomingSeqNum) {
        incomingSequenceNumber.set(nextIncomingSeqNum);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(updateIncomingSeqNumSql)) {
            completePendingResetIfNeeded(conn);
            updateSequenceNumber(nextIncomingSeqNum, stmt);
            commitUnlessAutomatic(conn);
        } catch (SQLException e) {
            throw failed("Failed to store incoming sequence number", e);
        }
    }

    @Override
    public void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) {
        outgoingSequenceNumber.set(nextOutgoingSeqNum);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(updateOutgoingSeqNumSql)) {
            completePendingResetIfNeeded(conn);
            updateSequenceNumber(nextOutgoingSeqNum, stmt);
            commitUnlessAutomatic(conn);
        } catch (SQLException e) {
            throw failed("Failed to store outgoing sequence number", e);
        }
    }

    private void updateSequenceNumber(long nextSeqNum, PreparedStatement stmt) throws SQLException {
        stmt.setLong(1, nextSeqNum);
        stmt.setString(2, fixSessionId.getQualifiedName());
        stmt.executeUpdate();
    }

    @Override
    public void storeMessageSent(long outgoingSeqNum, ByteBuffer message) {
        List<CachedInputStream> cachedInputStreams = cachedInputStreamTL.get();
        if (cachedInputStreams.isEmpty()) {
            cachedInputStreams.add(new CachedInputStream());
        }
        CachedInputStream cachedInputStream = cachedInputStreams.get(0);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement insert = conn.prepareStatement(insertMessageSql);
             PreparedStatement updateSequenceStmt = conn.prepareStatement(updateOutgoingSeqNumSql)) {
            completePendingResetIfNeeded(conn);
            storeMessage(outgoingSeqNum, message, insert, cachedInputStream);
            insert.executeUpdate();
            long nextOutgoingSeqNum = outgoingSeqNum + 1;
            updateSequenceNumber(nextOutgoingSeqNum, updateSequenceStmt);
            commitUnlessAutomatic(conn);
            outgoingSequenceNumber.set(nextOutgoingSeqNum);
        } catch (SQLException e) {
            throw failed("Failed to store message", e);
        } finally {
            cachedInputStream.clean();
        }
    }

    @Override
    public void storeSentFixMessages(SentFixMessage[] sentFixMessages, int sentFixMessageCount) throws StoreException {
        List<CachedInputStream> cachedInputStreams = cachedInputStreams(sentFixMessageCount);
        try (Connection conn = dataSource.getConnection()) {
            completePendingResetIfNeeded(conn);
            insertMessages(conn, sentFixMessages, sentFixMessageCount, cachedInputStreams);
            commitUnlessAutomatic(conn);
        } catch (SQLException e) {
            throw failed("Failed to store batched messages", e);
        } finally {
            clean(cachedInputStreams, sentFixMessageCount);
        }
    }

    @Override
    public void storeSentFixMessagesAndSeqNums(SentFixMessage[] sentFixMessages, int sentFixMessageCount,
                                               long nextIncomingSeqNum, long nextOutgoingSeqNum) throws StoreException {
        if (nextIncomingSeqNum >= 0) {
            incomingSequenceNumber.set(nextIncomingSeqNum);
        }
        if (nextOutgoingSeqNum >= 0) {
            outgoingSequenceNumber.set(nextOutgoingSeqNum);
        }
        boolean seqNumsChange = nextIncomingSeqNum >= 0 || nextOutgoingSeqNum >= 0;
        if (sentFixMessageCount == 0 || !seqNumsChange) {
            // an explicit transaction would cost a round trip for its COMMIT
            storeAutocommitted(sentFixMessages, sentFixMessageCount, nextIncomingSeqNum, nextOutgoingSeqNum);
            return;
        }
        List<CachedInputStream> cachedInputStreams = cachedInputStreams(sentFixMessageCount);
        try (Connection conn = dataSource.getConnection()) {
            completePendingResetIfNeeded(conn);
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                insertMessages(conn, sentFixMessages, sentFixMessageCount, cachedInputStreams);
                updateSequenceNumbers(conn, nextIncomingSeqNum, nextOutgoingSeqNum);
                conn.commit();
            } catch (SQLException e) {
                rollbackQuietly(conn);
                throw e;
            } finally {
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw failed("Failed to store batched messages and sequence numbers", e);
        } finally {
            clean(cachedInputStreams, sentFixMessageCount);
        }
    }

    private void storeAutocommitted(SentFixMessage[] sentFixMessages, int sentFixMessageCount,
                                    long nextIncomingSeqNum, long nextOutgoingSeqNum) {
        if (sentFixMessageCount > 0) {
            storeSentFixMessages(sentFixMessages, sentFixMessageCount);
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            completePendingResetIfNeeded(conn);
            updateSequenceNumbers(conn, nextIncomingSeqNum, nextOutgoingSeqNum);
            commitUnlessAutomatic(conn);
        } catch (SQLException e) {
            throw failed("Failed to store sequence numbers", e);
        }
    }

    private List<CachedInputStream> cachedInputStreams(int count) {
        List<CachedInputStream> cachedInputStreams = cachedInputStreamTL.get();
        while (cachedInputStreams.size() < count) {
            cachedInputStreams.add(new CachedInputStream());
        }
        return cachedInputStreams;
    }

    private void insertMessages(Connection conn, SentFixMessage[] sentFixMessages, int sentFixMessageCount,
                                List<CachedInputStream> cachedInputStreams) throws SQLException {
        if (sentFixMessageCount == 0) {
            return;
        }
        try (PreparedStatement stmt = conn.prepareStatement(insertMessageSql)) {
            for (int i = 0; i < sentFixMessageCount; i++) {
                SentFixMessage sfm = sentFixMessages[i];
                storeMessage(sfm.getSequenceNumber(), sfm.getMessage(), stmt, cachedInputStreams.get(i));
                stmt.addBatch();
            }
            stmt.executeBatch();
        }
    }

    private void updateSequenceNumbers(Connection conn, long nextIncomingSeqNum, long nextOutgoingSeqNum)
            throws SQLException {
        if (nextIncomingSeqNum >= 0 && nextOutgoingSeqNum >= 0) {
            try (PreparedStatement stmt = conn.prepareStatement(updateSeqNumsSql)) {
                stmt.setLong(1, nextIncomingSeqNum);
                stmt.setLong(2, nextOutgoingSeqNum);
                stmt.setString(3, fixSessionId.getQualifiedName());
                stmt.executeUpdate();
            }
        } else if (nextIncomingSeqNum >= 0) {
            try (PreparedStatement stmt = conn.prepareStatement(updateIncomingSeqNumSql)) {
                updateSequenceNumber(nextIncomingSeqNum, stmt);
            }
        } else if (nextOutgoingSeqNum >= 0) {
            try (PreparedStatement stmt = conn.prepareStatement(updateOutgoingSeqNumSql)) {
                updateSequenceNumber(nextOutgoingSeqNum, stmt);
            }
        }
    }

    private void storeMessage(long outgoingSequenceNumber, ByteBuffer message, PreparedStatement insert, CachedInputStream cachedInputStream) throws SQLException {
        insert.setString(1, fixSessionId.getQualifiedName());
        insert.setLong(2, outgoingSequenceNumber);
        insert.setBinaryStream(3, cachedInputStream.setBuffer(message), message.remaining());
    }

    @Override
    public void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) {
        try (Connection conn = dataSource.getConnection()) {
            completePendingResetIfNeeded(conn);
            boolean autoCommit = conn.getAutoCommit();
            // PostgreSQL fetches by cursor only inside a transaction and with a fetch size: otherwise its driver reads
            // the whole result before the first row
            conn.setAutoCommit(false);
            try (PreparedStatement stmt = conn.prepareStatement(selectMessagesSql)) {
                stmt.setFetchSize(findFetchSize);
                stmt.setString(1, fixSessionId.getQualifiedName());
                stmt.setLong(2, startSequenceNumber);
                stmt.setLong(3, stopSequenceNumber);
                try (ResultSet rs = stmt.executeQuery()) {
                    // handed over row by row rather than collected first: a peer is free to ask for a range of any
                    // width, and this is the store most likely to be asked for one that does not fit in memory
                    while (rs.next() && consumer.onMessage(rs.getLong(1), ByteBuffer.wrap(rs.getBytes(2)))) {
                        // nothing more to do, the consumer has taken the message
                    }
                }
            } finally {
                rollbackQuietly(conn);
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw failed("Failed to load FIX messages", e);
        }
    }

    private void pruneOldMessages() {
        try {
            // the newest row past those kept, read down the index from the newest: no count, only the kept rows scanned
            Long cutoffSeqNum = seqNumAt(findCutoffSeqNumSql, null, maxMessagesPerSession);
            if (cutoffSeqNum == null) {
                return;
            }
            long deleted = 0;
            Long batchEnd;
            do {
                batchEnd = seqNumAt(findBatchEndSeqNumSql, cutoffSeqNum, pruneBatchRows - 1);
                deleted += deleteMessagesUpTo(batchEnd == null ? cutoffSeqNum : batchEnd);
            } while (batchEnd != null && batchEnd < cutoffSeqNum && isStarted());
            log.info("Pruned {} old messages for session {}, up to sequence number {}", deleted, fixSessionId, cutoffSeqNum);
        } catch (Exception e) {
            log.warn("Error occurred when pruning old messages for session {}", fixSessionId, e);
        }
    }

    private @Nullable Long seqNumAt(String sql, @Nullable Long upTo, long offset) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            int index = 1;
            stmt.setString(index++, fixSessionId.getQualifiedName());
            if (upTo != null) {
                stmt.setLong(index++, upTo);
            }
            stmt.setLong(index, offset);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private StoreException failed(String what, SQLException e) {
        return new StoreException(what + " for session " + fixSessionId, e);
    }

    private int deleteMessagesUpTo(long cutoffSeqNum) throws SQLException {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "DELETE FROM " + tableName + " WHERE session_id = ? AND sequence_number <= ?")) {
            stmt.setString(1, fixSessionId.getQualifiedName());
            stmt.setLong(2, cutoffSeqNum);
            int deleted = stmt.executeUpdate();
            commitUnlessAutomatic(conn);
            return deleted;
        }
    }

    private static final class CachedInputStream extends InputStream {

        private ByteBuffer buffer;

        CachedInputStream setBuffer(ByteBuffer buffer) {
            this.buffer = buffer;
            return this;
        }

        void clean() {
            buffer = null;
        }

        @Override
        public int read(byte[] bytes, int off, int len) {
            buffer.get(bytes, off, len);
            return len;
        }

        @Override
        public int read() {
            if (!buffer.hasRemaining()) {
                return -1;
            }
            return buffer.get() & 0xFF;
        }
    }
}