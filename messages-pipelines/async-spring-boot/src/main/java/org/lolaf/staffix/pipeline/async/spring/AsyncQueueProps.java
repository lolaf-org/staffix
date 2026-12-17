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
import net.openhft.chronicle.queue.RollCycles;
import org.springframework.boot.context.properties.ConfigurationPropertiesSource;

import java.time.Duration;

/**
 * Where each session's queue is, how its files roll, and how its pages are readied ahead of the writer.
 */
@Data
@ConfigurationPropertiesSource
public class AsyncQueueProps {
    /**
     * Directory holding each session's queue, which keeps queued messages across a restart. It must not be shared with
     * another pipeline or engine.
     */
    private String asyncQueueDirectory;
    /**
     * How often each queue starts a new file, for example five-minutely; a file is deleted once both readers are past
     * it. On tmpfs it bounds the memory a queue holds. Fast-hourly by default.
     */
    private RollCycles rollCycle;
    /**
     * How often a thread touches the pages ahead of each queue's writer, so that a write takes no page fault. Zero
     * turns pretouching off. 1 ms by default.
     */
    private Duration pretouchInterval;
    /**
     * How far ahead of each queue's writer pages are touched, as the time the writer takes to fill them at its recent
     * rate. Raise it when a session's {@code async.queue.pretouch.missed.pages} counter keeps rising. 40 ms by default.
     */
    private Duration pretouchAheadTime;
    /**
     * The least distance ahead of each queue's writer, in bytes, which covers a burst after an idle spell. 1 MB by
     * default.
     */
    private Long pretouchMinAheadBytes;
}
