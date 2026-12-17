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
package org.lolaf.staffix.pipeline.async.spring;

import lombok.Data;
import lombok.EqualsAndHashCode;
import org.springframework.boot.context.properties.ConfigurationPropertiesSource;

import java.time.Duration;

/**
 * How the queues are read for the stores.
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ConfigurationPropertiesSource
public class StoreReaderProps extends ReaderProps {
    /**
     * How long a session's start waits for the writes a previous run left pending. Past it the start fails rather than
     * run on stale sequence numbers. 2 minutes by default.
     */
    private Duration flushPendingMessagesOnStartupDelay;
    /**
     * How long reading messages back, to answer a ResendRequest, waits for those sent before to be stored. Past it the
     * read fails rather than miss messages. 5 seconds by default.
     */
    private Duration findWaitForEmptyQueueTimeout;
}
