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

import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.serde.SerDe;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.stores.loggers.core.AbstractLogger;
import org.lolaf.staffix.stores.loggers.core.MessagesCoreBatchingLogger;

import java.io.*;
import java.nio.BufferOverflowException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

/**
 * Writes every message to a file of its own, independent of the application's logging framework.
 *
 * <p>Batched: a log write per message would put a syscall on the message path.
 */
@Slf4j
public class FileMessagesLogger extends MessagesCoreBatchingLogger {

    private static final String BASE_DATE_FORMAT = "yyyyMMdd";
    private static final Set<TimeUnit> COMPRESSION_UNITS = EnumSet.range(TimeUnit.MILLISECONDS, TimeUnit.DAYS);
    private static final Set<TimeUnit> TIME_PRECISIONS = EnumSet.range(TimeUnit.NANOSECONDS, TimeUnit.SECONDS);
    private final FileMessagesLoggerSettings settings;
    private final FileLogLineFormat lineFormat;
    private final LogFileNaming logFileNaming;

    /**
     * @throws IllegalArgumentException if a time unit is not one the logger can use, or if a named object is not registered
     */
    protected FileMessagesLogger(FileMessagesLoggerSettings settings, ObjectRegistry objects) {
        super(settings, objects);
        requireOneOf(COMPRESSION_UNITS, settings.getCompressFileTimeUnit(), "compressFileTimeUnit");
        requireOneOf(TIME_PRECISIONS, settings.getLogTimePrecision(), "logTimePrecision");
        this.settings = settings;
        this.lineFormat = objects.getOptional(settings.getCustomLineFormat())
                .orElse(settings.getLineFormat() == FileMessagesLoggerSettings.LineFormat.LOGFMT ? settings.getLogfmt() : settings.getPlain());
        this.logFileNaming = objects.getOptional(settings.getLogFileName()).orElse(LogFileNaming.DEFAULT);
    }

    private static void requireOneOf(Set<TimeUnit> supported, TimeUnit unit, String setting) {
        if (!supported.contains(unit)) {
            throw new IllegalArgumentException(setting + " is " + unit + ", but can only be one of " + supported);
        }
    }

    @Override
    protected void startMe() throws StartStopException {
        // nothing to do
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        // nothing to do
    }

    @Override
    public BatchingLogger instanciateLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry) {
        return new LoggerImpl(settings, logFileNaming, lineFormat.newFormatter(fixEngineId, fixInstanceId, fixSessionId,
                messageTypeRegistry, settings.getLogTimePrecision()), fixSessionId);
    }

    static final class LoggerImpl extends AbstractLogger implements BatchingLogger {

        private final FileLogLineFormatter formatter;
        private final LogFileNaming logFileNaming;
        private final FileMessagesLoggerSettings settings;
        private final File logsDir;
        private final LogFileName logFileNameFormatter;
        private File logFile;
        private FileChannel fileChannel;
        private RandomAccessFile logFileAccess;
        @Getter(AccessLevel.PACKAGE)
        private UTCTime nextFileCompressionTime;
        /**
         * One per {@link Line}, each grown on its own, so a large message does not grow the buffers of the others.
         */
        private final ByteBuffer[] lineBuffers = new ByteBuffer[Line.values().length];

        private LoggerImpl(FileMessagesLoggerSettings settings, LogFileNaming logFileNaming, FileLogLineFormatter formatter, FixSessionId fixSessionId) {
            super(settings, fixSessionId);
            this.settings = settings;
            this.logFileNaming = logFileNaming;
            this.formatter = formatter;
            this.logsDir = new File(settings.getLogDirectory());
            this.logFileNameFormatter = LogFileName.from(settings.getCompressFileTimeUnit());
            for (Line line : Line.values()) {
                lineBuffers[line.ordinal()] = ByteBuffer.allocate(2 * 1024);
            }
        }

        private void compress(File toCompress, File orginalFile) throws IOException {
            log.info("Compressing FIX log file {}", toCompress);
            if (settings.getMaxCompressedFiles() > 0) {
                File[] gzLogFiles = orginalFile.getParentFile().listFiles(pathname -> pathname.getName().startsWith(orginalFile.getName() + "_") && pathname.getName().endsWith(".gz"));
                if (gzLogFiles != null) {
                    int filesToDelete = gzLogFiles.length - settings.getMaxCompressedFiles() + 1;
                    if (filesToDelete > 0) {
                        Arrays.sort(gzLogFiles, Comparator.comparingLong(File::lastModified));
                        for (int i = 0; i < filesToDelete; i++) {
                            if (!gzLogFiles[i].delete()) {
                                log.warn("Cannot delete GZ log file {}", gzLogFiles[i]);
                            }
                        }
                    }
                }
            }
            File target = new File(orginalFile.getParentFile(), logFileNameFormatter.getFormattedFileName(orginalFile));
            FileInputStream fis = new FileInputStream(toCompress);
            FileOutputStream fos = new FileOutputStream(target);
            GZIPOutputStream gzipOS = new GZIPOutputStream(fos);
            byte[] buffer = new byte[8192];
            int len;
            while ((len = fis.read(buffer)) != -1) {
                gzipOS.write(buffer, 0, len);
            }
            gzipOS.finish();
            gzipOS.close();
            fos.close();
            fis.close();
            if (!toCompress.delete()) {
                log.warn("Cannot delete log file after its compression {}", toCompress);
            }
            log.info("Compressing FIX log file {} done", target);
        }

        @Override
        protected void startMe() throws StartStopException {
            if (!logsDir.exists() && !logsDir.mkdirs()) {
                throw new IllegalStateException("Cannot create directory " + settings.getLogDirectory());
            }
            openFileChannel();
            nextFileCompressionTime = computeNextFileCompressionTime();
        }

        @Override
        protected void stopMe(Deadline stopDeadline) throws StartStopException {
            try {
                closeFileChannel();
            } catch (IOException e) {
                log.error("Failed to close log file", e);
            }
        }

        private void openFileChannel() {
            logFile = logFileNaming.fileOf(getFixSessionId(), logsDir);
            try {
                logFileAccess = new RandomAccessFile(logFile, settings.getWriteMode());
                logFileAccess.seek(logFileAccess.length());
                fileChannel = logFileAccess.getChannel();
            } catch (IOException e) {
                throw new IllegalStateException("Cannot create log file", e);
            }
        }

        public UTCTime computeNextFileCompressionTime() {
            LocalDateTime date = LocalDateTime.now(ZoneId.of("UTC"));
            switch (settings.getCompressFileTimeUnit()) {
                case MILLISECONDS:
                    date = date.truncatedTo(ChronoUnit.MILLIS);
                    date = date.plusNanos(TimeUnit.MILLISECONDS.toNanos(settings.getCompressFileValue()));
                    break;
                case SECONDS:
                    date = date.truncatedTo(ChronoUnit.SECONDS);
                    date = date.plusSeconds(settings.getCompressFileValue());
                    break;
                case MINUTES:
                    date = date.truncatedTo(ChronoUnit.MINUTES);
                    date = date.plusMinutes(settings.getCompressFileValue());
                    break;
                case HOURS:
                    date = date.truncatedTo(ChronoUnit.HOURS);
                    date = date.plusHours(settings.getCompressFileValue());
                    break;
                case DAYS:
                    date = date.truncatedTo(ChronoUnit.DAYS);
                    date = date.plusDays(settings.getCompressFileValue());
                    break;
                default:
                    throw new IllegalStateException("Compression time unit " + settings.getCompressFileTimeUnit() + " is not supported");
            }
            return UTCTime.ImmutableTimeImpl.from(date.toInstant(ZoneOffset.UTC));
        }

        private void closeFileChannel() throws IOException {
            fileChannel.force(true);
            fileChannel.close();
            logFileAccess.close();
            logFileAccess = null;
            fileChannel = null;
        }

        /**
         * A full disk or a directory gone read-only, the failures a write to this file can have that do not go away
         * on their own.
         */
        @Override
        public boolean isUnderlyingStorageResourceAvailable() {
            return logsDir.isDirectory() && logsDir.canWrite() && logsDir.getUsableSpace() > 0;
        }

        @Override
        public String getShortName() {
            return "file";
        }

        @Override
        public String getUnderlyingStorageResourceDescription() {
            return "log directory " + logsDir.getAbsolutePath();
        }

        @Override
        public void logEvents(LogEvent[] logEvents, int eventsCount) throws LoggingException {
            for (int i = 0; i < eventsCount; i++) {
                LogEvent logEvent = logEvents[i];
                if (logEvent.getLogEventType().equals(LogEventType.INCOMING_MSG)) {
                    logIncoming(logEvent.getLogTime(), logEvent.getMessageType(), logEvent.getMessage());
                } else if (logEvent.getLogEventType().equals(LogEventType.OUTGOING_MSG)) {
                    logOutgoing(logEvent.getLogTime(), logEvent.getMessageType(), logEvent.getMessage());
                } else {
                    throw new IllegalStateException("Unknown LogEventType " + logEvent.getLogEventType());
                }
            }
        }

        @Override
        public void logIncoming(UTCTime logTime, MessageType messageType, ByteBuffer message) throws LoggingException {
            logLine(logTime, Line.INCOMING, messageType, message);
        }

        @Override
        public void logOutgoing(UTCTime logTime, MessageType messageType, ByteBuffer message) throws LoggingException {
            logLine(logTime, Line.OUTGOING, messageType, message);
        }

        /**
         * A failed switch to the next file is reported once the message is written to the current one, so it is not
         * lost to a rename that did not happen.
         */
        private void logLine(UTCTime logTime, Line kind, MessageType messageType, ByteBuffer text) throws LoggingException {
            IOException switchFailure = null;
            if (nextFileCompressionTime.compareTo(logTime) < 0) {
                try {
                    switchToNextLogFile();
                } catch (IOException e) {
                    switchFailure = e;
                }
            }
            try {
                ByteBuffer line = fillBuffer(logTime, kind, messageType, text, text.position());
                logFileAccess.write(line.array(), line.position(), line.remaining());
            } catch (IOException e) {
                throw new LoggingException("Failed to write to log file " + logFile, e);
            }
            if (switchFailure != null) {
                throw new LoggingException("Failed to switch from log file " + logFile + " to the next one", switchFailure);
            }
        }

        private ByteBuffer fillBuffer(UTCTime logTime, Line kind, MessageType messageType, ByteBuffer text, int textStart) {
            ByteBuffer line = lineBuffers[kind.ordinal()].clear();
            try {
                switch (kind) {
                    case INCOMING:
                        formatter.formatIncoming(logTime, messageType, text, line);
                        break;
                    case OUTGOING:
                        formatter.formatOutgoing(logTime, messageType, text, line);
                        break;
                    default:
                        formatter.formatEvent(logTime, text, line);
                }
                return line.flip();
            } catch (BufferOverflowException e) {
                lineBuffers[kind.ordinal()] = ByteBuffer.allocate(line.capacity() * 2);
                log.debug("New {} line buffer size is {}", kind, line.capacity() * 2);
                return fillBuffer(logTime, kind, messageType, text.position(textStart), textStart);
            }
        }

        private void switchToNextLogFile() throws IOException {
            nextFileCompressionTime = computeNextFileCompressionTime();
            closeFileChannel();
            File tmpFile = new File(logFile.getParentFile(), logFile.getName() + ".tmp");
            if (!logFile.renameTo(tmpFile)) {
                // try to reopen the file channel
                openFileChannel();
                throw new IOException("Unable to rename log file to .tmp file");
            }
            openFileChannel();
            Thread compressionThread = new Thread(() -> {
                try {
                    compress(tmpFile, logFile);
                } catch (IOException e) {
                    log.error("Failed to compress log file {}", tmpFile, e);
                }
            }, "FIX-logs-compression");
            compressionThread.setDaemon(false);
            compressionThread.start();
        }

        @Override
        public void logEvent(UTCTime eventTime, String event) throws LoggingException {
            logLine(eventTime, Line.EVENT, null, ByteBuffer.wrap(event.getBytes(SerDe.CHARSET)));
        }

        private enum Line { INCOMING, OUTGOING, EVENT }

        enum LogFileName {
            MILLISECONDS(new SimpleDateFormat(BASE_DATE_FORMAT + "-HHmmssSSS")),
            SECONDS(new SimpleDateFormat(BASE_DATE_FORMAT + "-HHmmss")),
            MINUTES(new SimpleDateFormat(BASE_DATE_FORMAT + "-HHmm")),
            HOURS(new SimpleDateFormat(BASE_DATE_FORMAT + "-HH")),
            DAYS(new SimpleDateFormat(BASE_DATE_FORMAT));

            private final SimpleDateFormat dateFormat;

            LogFileName(SimpleDateFormat dateFormat) {
                this.dateFormat = dateFormat;
            }

            static LogFileName from(TimeUnit timeUnit) {
                switch (timeUnit) {
                    case MILLISECONDS:
                        return MILLISECONDS;
                    case SECONDS:
                        return SECONDS;
                    case MINUTES:
                        return MINUTES;
                    case HOURS:
                        return HOURS;
                    case DAYS:
                        return DAYS;
                    default:
                        throw new IllegalStateException("Time unit " + timeUnit + " is not supported");
                }
            }

            String getFormattedFileName(File file) {
                synchronized (this) {
                    return file.getName() + "_" + dateFormat.format(new Date()) + ".gz";
                }
            }
        }
    }

    public static class FileMessagesLoggerFactoryImpl implements FixMessagesLoggerSettings.FixMessagesLoggerFactory<FileMessagesLoggerSettings> {

        @Override
        public FixMessagesLogger newInstance(FileMessagesLoggerSettings settings, ObjectRegistry objects) {
            return new FileMessagesLogger(settings, objects);
        }

        @Override
        public Class<FileMessagesLoggerSettings> getSettingsClass() {
            return FileMessagesLoggerSettings.class;
        }
    }
}