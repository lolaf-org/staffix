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
import lombok.NonNull;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.metadata.PositiveOrZero;

import java.time.Duration;

/**
 * How the queues are read for the stores.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public class StoreReaderSettings extends AsyncReaderSettings {

    /**
     * The longest a session's start waits for the writes a previous run left pending. Past it the start fails, rather
     * than run on stale sequence numbers. {@code null} does not wait, so any pending write fails the start.
     */
    @Builder.Default
    @Nullable
    @PositiveOrZero
    private Duration flushPendingMessagesOnStartupDelay = Duration.ofSeconds(120);
    /**
     * The longest reading messages back, to answer a ResendRequest, waits for the ones sent before to be stored. Past
     * it the read fails, rather than miss messages.
     */
    @Builder.Default
    @NonNull
    @PositiveOrZero
    private Duration findWaitTimeout = Duration.ofSeconds(5);
}
