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
import org.springframework.boot.context.properties.ConfigurationPropertiesSource;

/**
 * One asynchronous messages pipeline.
 */
@Data
@ConfigurationPropertiesSource
public class AsyncPipelineEntryProps {
    /**
     * Each session's queue. Its directory is required.
     */
    private AsyncQueueProps queue;
    /**
     * How the queues are read for the stores.
     */
    private StoreReaderProps storeReader;
    /**
     * How the queues are read for the loggers.
     */
    private LoggerReaderProps loggerReader;
    /**
     * Size of the buffers messages are read into. One grows when a message does not fit. 2048 by default.
     */
    private Integer messageByteBufferSize;
    /**
     * Whether those buffers are off-heap. True by default.
     */
    private Boolean useDirectByteBuffer;
}
