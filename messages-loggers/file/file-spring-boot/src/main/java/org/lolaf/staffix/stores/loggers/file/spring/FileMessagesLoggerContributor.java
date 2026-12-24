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
package org.lolaf.staffix.stores.loggers.file.spring;

import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.spring.boot.spi.BeanRef;
import org.lolaf.staffix.spring.boot.spi.FixMessagesLoggerSettingsContributor;
import org.lolaf.staffix.stores.loggers.file.FileMessagesLoggerSettings;
import org.lolaf.staffix.stores.loggers.file.FileLogLineFormat;
import org.lolaf.staffix.stores.loggers.file.LogFileNaming;
import org.lolaf.staffix.stores.loggers.file.LogfmtFileLogLineFormat;
import org.lolaf.staffix.stores.loggers.file.PlainFileLogLineFormat;

import java.util.Map;

/**
 * Contributes the file message logger's settings to the engine being built, so a session can name it in
 * configuration rather than the application wiring it.
 */
public class FileMessagesLoggerContributor implements FixMessagesLoggerSettingsContributor {

    private final FileMessagesLoggerProps props;

    public FileMessagesLoggerContributor(FileMessagesLoggerProps props) {
        this.props = props;
    }

    @Override
    public void contribute(Map<String, FixMessagesLoggerSettings> registry) {
        props.getInstances().forEach((key, p) -> {
            if (registry.putIfAbsent(key, build(key, p)) != null) {
                throw new IllegalStateException("staffix.messages-loggers-file.instances." + key
                        + " collides with another logger contributor for the same key");
            }
        });
    }

    private static PlainFileLogLineFormat plain(FileLoggerEntryProps.PlainProps p) {
        PlainFileLogLineFormat.PlainFileLogLineFormatBuilder plain = PlainFileLogLineFormat.builder();
        if (p.getLogEventPrefix() != null) plain.logEventPrefix(p.getLogEventPrefix());
        if (p.getLogOutPrefix() != null) plain.logOutPrefix(p.getLogOutPrefix());
        if (p.getLogInPrefix() != null) plain.logInPrefix(p.getLogInPrefix());
        return plain.build();
    }

    private static LogfmtFileLogLineFormat logfmt(FileLoggerEntryProps.LogfmtProps p, String prefix) {
        LogfmtFileLogLineFormat.LogfmtFileLogLineFormatBuilder logfmt = LogfmtFileLogLineFormat.builder();
        String delimiter = p.getFixMessageFieldsDelimiter();
        if (delimiter != null) {
            if (delimiter.length() > 1) {
                throw new IllegalArgumentException(prefix + "logfmt.fix-message-fields-delimiter must be one"
                        + " character, or empty to keep the SOH, not " + delimiter);
            }
            logfmt.fixMessageFieldsDelimiter(delimiter.isEmpty() ? null : delimiter.charAt(0));
        }
        return logfmt.build();
    }

    private static FixMessagesLoggerSettings build(String mapKey, FileLoggerEntryProps p) {
        String prefix = "staffix.messages-loggers-file.instances." + mapKey + ".";
        if (p.getLogDirectory() == null) {
            throw new IllegalArgumentException(prefix + "log-directory is required");
        }
        if (p.getLineFormat() != null && p.getLineFormatBean() != null) {
            throw new IllegalArgumentException(prefix + "line-format and " + prefix
                    + "line-format-bean both choose the line format: set one");
        }
        FileMessagesLoggerSettings.FileMessagesLoggerSettingsBuilder<?, ?> b = FileMessagesLoggerSettings.builder()
                .instanceId(mapKey)
                .logDirectory(p.getLogDirectory());
        if (p.getLogIncoming() != null) b.logIncoming(p.getLogIncoming());
        if (p.getLogOutgoing() != null) b.logOutgoing(p.getLogOutgoing());
        if (p.getLogEvents() != null) b.logEvents(p.getLogEvents());
        if (p.getLineFormat() != null) b.lineFormat(p.getLineFormat());
        b.plain(plain(p.getPlain()));
        b.logfmt(logfmt(p.getLogfmt(), prefix));
        BeanRef.optional(p.getLineFormatBean(), FileLogLineFormat.class).ifPresent(b::customLineFormat);
        if (p.getWriteMode() != null) b.writeMode(p.getWriteMode());
        if (p.getLogTimePrecision() != null) b.logTimePrecision(p.getLogTimePrecision());
        if (p.getCompressFileTimeUnit() != null) b.compressFileTimeUnit(p.getCompressFileTimeUnit());
        if (p.getCompressFileValue() != null) b.compressFileValue(p.getCompressFileValue());
        if (p.getMaxCompressedFiles() != null) b.maxCompressedFiles(p.getMaxCompressedFiles());
        if (p.getResourceCheckInterval() != null) b.resourceCheckInterval(p.getResourceCheckInterval());
        if (p.getAlertClearDelay() != null) b.alertClearDelay(p.getAlertClearDelay());
        BeanRef.optional(p.getLogFileNameBean(), LogFileNaming.class).ifPresent(b::logFileName);
        return b.build();
    }
}
