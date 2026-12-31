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
package org.lolaf.staffix.stores.loggers.file;

import org.assertj.core.api.Assertions;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.codec.serde.UtcDateTimeSerde;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.GZIPInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestFileMessagesLogger {

    FileMessagesLogger fileMessagesLogger;
    FixMessagesLogger.Logger logger;
    UTCTime logTime;
    MessageType messageType;
    File logsDir;
    File logFile;
    Instant now;
    String expectedLogTime;
    FileMessagesLoggerSettings settings;
    FixSessionId fixSessionId;

    @BeforeEach
    void setup() {
        logsDir = new File("./target/tests-" + System.currentTimeMillis());
        settings = FileMessagesLoggerSettings
                .builder()
                .compressFileTimeUnit(TimeUnit.MINUTES)
                .compressFileValue(2)
                .logDirectory(logsDir.getPath())
                .build();
        fileMessagesLogger = new FileMessagesLogger(settings, ObjectRegistry.empty());
        fileMessagesLogger.start();
        fixSessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
        logger = fileMessagesLogger.instanciateLogger("engine", "test", fixSessionId, null);
        logger.start();
        now = Instant.now();
        logTime = UTCTime.of(now);
        expectedLogTime = new String(UtcDateTimeSerde.serializeTime(logTime, settings.getLogTimePrecision()));
        messageType = MessageType.of("A", false);
        logFile = new File(logsDir, fixSessionId.forFileName(".log"));
    }

    @AfterEach
    void shutdown() {
        logger.stop(Deadline.immediate());
        fileMessagesLogger.stop(Deadline.immediate());
    }

    @ParameterizedTest
    @EnumSource(value = TimeUnit.class, names = {"NANOSECONDS", "MICROSECONDS"})
    void aCompressionPeriodInAUnitItCannotCountInIsRefused(TimeUnit unit) {
        assertThat(SettingsChecker.violations(settings.toBuilder().compressFileTimeUnit(unit).build()))
                .containsExactly("compressFileTimeUnit must be one of MILLISECONDS, SECONDS, MINUTES, HOURS, DAYS, got " + unit);
    }

    @ParameterizedTest
    @EnumSource(value = TimeUnit.class, names = {"MINUTES", "HOURS", "DAYS"})
    void aTimePrecisionItCannotWriteIsRefused(TimeUnit unit) {
        assertThat(SettingsChecker.violations(settings.toBuilder().logTimePrecision(unit).build()))
                .containsExactly("logTimePrecision must be one of NANOSECONDS, MICROSECONDS, MILLISECONDS, SECONDS, got " + unit);
    }

    @Test
    void writesWholeLogfmtLinesEvenForAMessageLargerThanItsBuffer() throws IOException, FixMessagesLogger.LoggingException {
        logger.stop(Deadline.immediate());
        fileMessagesLogger.stop(Deadline.immediate());
        settings = settings.toBuilder().lineFormat(FileMessagesLoggerSettings.LineFormat.LOGFMT).build();
        fileMessagesLogger = new FileMessagesLogger(settings, ObjectRegistry.empty());
        fileMessagesLogger.start();
        MessageTypeRegistry registry = mock(MessageTypeRegistry.class);
        when(registry.getMessageTypes()).thenReturn(List.of());
        logger = fileMessagesLogger.instanciateLogger("engine", "test", fixSessionId, registry);
        logger.start();
        String text = "58=" + "x".repeat(10 * 1024);

        logger.logIncoming(logTime, messageType, ByteBuffer.wrap(("8=FIX.4.4\u0001" + text + "\u0001").getBytes()));
        logger.logEvent(logTime, "Logged on");

        List<String> lines = Files.readAllLines(logFile.toPath());
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).endsWith(" fix.md=i fix.mt=A - 8=FIX.4.4|" + text + "|");
        assertThat(lines.get(1)).endsWith(" fix.sn=test - Logged on");
        String time = lines.get(0).substring("time=".length(), lines.get(0).indexOf(' '));
        assertThat(Instant.parse(time)).isEqualTo(now.truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void theNamedFormatAndFileNamingReplaceTheDefaults() throws FixMessagesLogger.LoggingException {
        logger.stop(Deadline.immediate());
        fileMessagesLogger.stop(Deadline.immediate());
        LogFileNaming naming = (sessionId, directory) -> new File(directory, "custom-" + sessionId.getName());
        FileLogLineFormat format = PlainFileLogLineFormat.builder().logInPrefix(" custom: ").build();
        settings = settings.toBuilder()
                .customLineFormat(ObjectRef.of("format", FileLogLineFormat.class))
                .logFileName(ObjectRef.of("naming", LogFileNaming.class))
                .build();
        fileMessagesLogger = new FileMessagesLogger(settings, ObjectRegistry.of(Map.of("format", format, "naming", naming)));
        fileMessagesLogger.start();
        logger = fileMessagesLogger.instanciateLogger("engine", "test", fixSessionId, null);
        logger.start();

        logger.logIncoming(logTime, messageType, ByteBuffer.wrap("test log".getBytes()));

        assertThat(new File(logsDir, "custom-test")).content().isEqualTo(expectedLogTime + " custom: test log\n");
    }

    @Test
    void testLogsAreAppendedToExistingFile() throws IOException, FixMessagesLogger.LoggingException {
        logger.stop(Deadline.immediate());

        FileOutputStream fos = new FileOutputStream(logFile);
        fos.write("test initial log".getBytes());
        fos.flush();
        fos.close();

        logger.start();
        logger.logIncoming(logTime, messageType, ByteBuffer.wrap("test log".getBytes()));

        assertThat(logFile).isFile().content().isEqualTo("test initial log" + expectedLogTime + " <-: test log\n");
    }

    @Test
    void testLogCompressionDelete() throws FixMessagesLogger.LoggingException {
        fileMessagesLogger.stop(Deadline.immediate());
        settings = FileMessagesLoggerSettings
                .builder()
                .compressFileTimeUnit(TimeUnit.MILLISECONDS)
                .compressFileValue(10)
                .maxCompressedFiles(2)
                .logDirectory(logsDir.getPath())
                .build();
        fileMessagesLogger = new FileMessagesLogger(settings, ObjectRegistry.empty());
        fileMessagesLogger.start();
        logger = fileMessagesLogger.instanciateLogger("engine", "test", fixSessionId, null);
        logger.start();

        logger.logIncoming(UTCTime.of(Instant.now()), messageType, ByteBuffer.wrap("test log".getBytes()));

        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(11));
        logger.logIncoming(UTCTime.of(Instant.now()), messageType, ByteBuffer.wrap("test log2".getBytes()));
        assertCompressLogsFilesCount(1);

        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(11));
        logger.logIncoming(UTCTime.of(Instant.now()), messageType, ByteBuffer.wrap("test log3".getBytes()));
        assertCompressLogsFilesCount(2);

        // should delete first compressed logs and we should stay with 2 compressed logs
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(11));
        logger.logIncoming(UTCTime.of(Instant.now()), messageType, ByteBuffer.wrap("test log4".getBytes()));

        LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(1));

        assertCompressLogsFilesCount(2);

    }

    private void assertCompressLogsFilesCount(int expected) {
        Awaitility.await().untilAsserted(() -> {
            File parent = logFile.getParentFile();
            File[] gz = parent.listFiles((dir, name) -> name.endsWith(".gz"));
            assertThat(gz).isNotEmpty().hasSize(expected);
        });
    }

    @Test
    void testLogCompression() throws IOException, FixMessagesLogger.LoggingException {
        logger.logIncoming(logTime, messageType, ByteBuffer.wrap("test log".getBytes()));
        logger.logIncoming(logTime, messageType, ByteBuffer.wrap("test log2".getBytes()));

        logTime = UTCTime.of(Instant.now().plusSeconds(121));
        String newExpectedLogTime = new String(UtcDateTimeSerde.serializeTime(logTime, settings.getLogTimePrecision()));

        logger.logIncoming(logTime, messageType, ByteBuffer.wrap("test log compressed".getBytes()));

        assertThat(logFile).isFile().content().isEqualTo(newExpectedLogTime + " <-: test log compressed\n");

        assertCompressLogsFilesCount(1);

        File gzFile = logFile.getParentFile().listFiles((dir, name) -> name.endsWith(".gz"))[0];
        FileInputStream gzFileIn = new FileInputStream(gzFile);
        GZIPInputStream in = new GZIPInputStream(gzFileIn);
        byte[] content = in.readAllBytes();
        in.close();
        gzFileIn.close();

        assertThat(new String(content)).isEqualTo(expectedLogTime + " <-: test log\n" + expectedLogTime + " <-: test log2\n");

    }

    /**
     * The session's fail-safe wrapper raises the messages-logger alert from what a log call throws: a write failure
     * kept here would leave the file silently incomplete.
     */
    @Test
    void aFailedWriteIsThrownWithItsCause() throws IOException {
        logger.stop(Deadline.immediate());
        fileMessagesLogger.stop(Deadline.immediate());
        fileMessagesLogger = new FileMessagesLogger(FileMessagesLoggerSettings.builder()
                .logDirectory(logsDir.getPath())
                .writeMode("r")
                .build(), ObjectRegistry.empty());
        fileMessagesLogger.start();
        logger = fileMessagesLogger.instanciateLogger("engine", "test", fixSessionId, null);
        assertThat(logFile.createNewFile() || logFile.isFile()).isTrue();
        logger.start();

        Assertions.assertThatThrownBy(() -> logger.logIncoming(logTime, messageType, ByteBuffer.wrap("test log".getBytes())))
                .isInstanceOf(FixMessagesLogger.LoggingException.class)
                .hasMessageContaining(logFile.getName())
                .hasCauseInstanceOf(IOException.class);
    }

    @Test
    void aLogDirectoryThatCannotBeWrittenIsUnavailable() {
        assertThat(logger.isUnderlyingStorageResourceAvailable()).isTrue();
        assertThat(logger.getUnderlyingStorageResourceDescription()).contains(logsDir.getName());
        assertThat(logger.getShortName()).isEqualTo("file");

        assertThat(logsDir.setWritable(false)).isTrue();
        try {
            assertThat(logger.isUnderlyingStorageResourceAvailable()).isFalse();
        } finally {
            logsDir.setWritable(true);
        }
    }

    @Test
    void testLogIncoming() throws FixMessagesLogger.LoggingException {
        logger.logIncoming(logTime, messageType, ByteBuffer.wrap("test log".getBytes()));

        assertThat(logFile).isFile().content().isEqualTo(expectedLogTime + " <-: test log\n");

        logger.logIncoming(logTime, messageType, ByteBuffer.wrap("test log2".getBytes()));

        assertThat(logFile).isFile().content().isEqualTo(expectedLogTime + " <-: test log\n" + expectedLogTime + " <-: test log2\n");
    }

    @Test
    void testLogOutgoing() throws FixMessagesLogger.LoggingException {
        logger.logOutgoing(logTime, messageType, ByteBuffer.wrap("test log".getBytes()));

        assertThat(logFile).isFile().content().isEqualTo(expectedLogTime + " ->: test log\n");

        logger.logOutgoing(logTime, messageType, ByteBuffer.wrap("test log2".getBytes()));

        assertThat(logFile).isFile().content().isEqualTo(expectedLogTime + " ->: test log\n" + expectedLogTime + " ->: test log2\n");
    }

    @Test
    void testLogEvent() throws FixMessagesLogger.LoggingException {
        logger.logEvent(logTime, "test event");

        assertThat(logFile).isFile().content().isEqualTo(expectedLogTime + " EVENT: test event\n");

        logger.logEvent(logTime, "test event %s", "param1");

        assertThat(logFile).isFile().content().isEqualTo(expectedLogTime + " EVENT: test event\n" + expectedLogTime + " EVENT: test event param1\n");
    }

    @Test
    void theTestSaysWhetherItsDirectoryCanBeUsedWithoutCreatingIt(@TempDir File parent) throws IOException {
        File missing = new File(parent, "logs");
        assertThat(loggerIn(missing).test(Deadline.unlimited())).contains("The directory does not exist yet and can be created");
        assertThat(missing).doesNotExist();

        File file = new File(parent, "file");
        assertThat(file.createNewFile()).isTrue();
        FileMessagesLogger wrong = loggerIn(file);
        assertThatThrownBy(() -> wrong.test(Deadline.unlimited())).isInstanceOf(IOException.class).hasMessage(file + " is not a directory");
    }

    private static FileMessagesLogger loggerIn(File directory) {
        return new FileMessagesLogger(FileMessagesLoggerSettings.builder().logDirectory(directory.getPath()).build(), ObjectRegistry.empty());
    }
}
