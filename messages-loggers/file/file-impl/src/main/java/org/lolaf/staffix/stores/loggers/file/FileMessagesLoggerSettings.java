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

import lombok.Builder;
import lombok.Getter;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.logging.AbstractFixMessageLoggerSettings;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.metadata.OneOf;
import org.lolaf.staffix.api.metadata.Pattern;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.api.metadata.WritableDirectory;

import java.util.concurrent.TimeUnit;

/**
 * Where the file message logger writes, how it rolls, and the prefixes marking a message's direction.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public class FileMessagesLoggerSettings extends AbstractFixMessageLoggerSettings {

    /**
     * The layout of each line, unless {@link #customLineFormat} names another.
     */
    @Builder.Default
    private final LineFormat lineFormat = LineFormat.PLAIN;
    /**
     * Settings of the plain line format.
     */
    @Builder.Default
    private final PlainFileLogLineFormat plain = PlainFileLogLineFormat.builder().build();
    /**
     * Settings of the logfmt line format.
     */
    @Builder.Default
    private final LogfmtFileLogLineFormat logfmt = LogfmtFileLogLineFormat.builder().build();
    /**
     * A line format of your own, used in place of {@link #lineFormat}.
     */
    private final @Nullable ObjectRef<FileLogLineFormat> customLineFormat;
    /**
     * The mode the log file is opened with, as {@link java.io.RandomAccessFile} spells it.
     */
    @Pattern(regexp = "rw[sd]?")
    @Builder.Default
    private final String writeMode = "rw";
    /**
     * Where the log files are written. Required.
     */
    @NotBlank
    @WritableDirectory
    private String logDirectory;
    /**
     * Names each session's log file. Null, the default, names it after the session's qualified name, {@code group.name}.
     */
    private @Nullable ObjectRef<LogFileNaming> logFileName;
    /**
     * Precision of each line's time, from NANOSECONDS to SECONDS.
     */
    @NotNull
    @OneOf({"NANOSECONDS", "MICROSECONDS", "MILLISECONDS", "SECONDS"})
    @Builder.Default
    private TimeUnit logTimePrecision = TimeUnit.MICROSECONDS;
    /**
     * Unit of the compression period, compressFileValue, from MILLISECONDS to DAYS.
     */
    @NotNull
    @OneOf({"MILLISECONDS", "SECONDS", "MINUTES", "HOURS", "DAYS"})
    @Builder.Default
    private TimeUnit compressFileTimeUnit = TimeUnit.HOURS;
    /**
     * Compression period, counted in compressFileTimeUnit: HOURS and 2 compress the log every two hours.
     */
    @Positive
    @Builder.Default
    private int compressFileValue = 1;

    /**
     * Maximum number of compressed logs files to keep, 0 for unlimited count
     */
    @PositiveOrZero
    @Builder.Default
    private int maxCompressedFiles = 0;


    /**
     * The line formats the logger comes with.
     */
    public enum LineFormat {
        /**
         * The time, a prefix marking the direction, then the message; see {@link PlainFileLogLineFormat}.
         */
        PLAIN,
        /**
         * The time, the session, the direction and the message type as logfmt pairs, then the message; see
         * {@link LogfmtFileLogLineFormat}.
         */
        LOGFMT
    }
}