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

import java.time.Duration;

/**
 * How the queues are read for one target, the stores or the loggers.
 */
@Data
public abstract class ReaderProps {
    /**
     * Maximum messages handed over in one write, to a store or a logger that takes batches. Zero, the default, hands
     * them over one by one.
     */
    private Integer eventsBatching;
    /**
     * With batching, how long messages wait for a full batch before they are handed over anyway. 100 ms by default.
     */
    private Duration batchingFlushInterval;
    /**
     * Threads sharing the sessions between them, each session read by one of them. Raise it when a slow write for one
     * session holds back the others. 1 by default.
     */
    private Integer readerThreadsCount;
    /**
     * Without batching, the most messages a thread reads from one session before moving to the next. 1024 by default.
     */
    private Integer readerThreadMaxEventsPerSession;
}
