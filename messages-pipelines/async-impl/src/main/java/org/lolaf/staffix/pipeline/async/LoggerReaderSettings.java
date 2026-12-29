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
package org.lolaf.staffix.pipeline.async;

import lombok.Builder;
import lombok.Getter;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.metadata.PositiveOrZero;

import java.time.Duration;

/**
 * How the queues are read for the loggers.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public class LoggerReaderSettings extends AsyncReaderSettings {

    /**
     * The longest a session's start waits for the logs a previous run left pending. Past it the session starts, and
     * they are logged before its own. {@code null} does not wait.
     */
    @Builder.Default
    @Nullable
    @PositiveOrZero
    private Duration flushPendingMessagesOnStartupDelay = Duration.ofSeconds(60);
}
