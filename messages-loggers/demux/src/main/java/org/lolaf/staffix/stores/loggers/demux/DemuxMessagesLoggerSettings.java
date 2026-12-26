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
package org.lolaf.staffix.stores.loggers.demux;

import lombok.Getter;
import lombok.Singular;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.lolaf.staffix.api.logging.AbstractFixMessageLoggerSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.metadata.NotEmpty;

import java.util.List;

/**
 * The loggers a demultiplexing logger feeds. Its own filter, obfuscators and choice of what is logged apply to all of them,
 * on top of theirs.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public class DemuxMessagesLoggerSettings extends AbstractFixMessageLoggerSettings {

    /**
     * The loggers every message goes to, which this logger creates, starts and stops. Their instance ids are not used.
     */
    @NotEmpty
    @Singular
    private final List<FixMessagesLoggerSettings> demuxedLoggers;

}