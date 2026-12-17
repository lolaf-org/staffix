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

import net.openhft.chronicle.queue.RollCycle;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.pipeline.async.LoggerReaderSettings;
import org.lolaf.staffix.pipeline.async.StoreReaderSettings;
import org.lolaf.staffix.spring.boot.spi.MessagesPipelineSettingsContributor;
import org.lolaf.staffix.stores.core.async.AsyncQueueSettings;
import org.lolaf.staffix.stores.core.async.AsyncReaderSettings;

import java.util.Map;

/**
 * Contributes the asynchronous messages pipelines to the engine being built, so a session can name one in configuration
 * rather than the application wiring it.
 */
public class AsyncMessagesPipelineContributor implements MessagesPipelineSettingsContributor {

    private static final String INSTANCES = "staffix.messages-pipelines-async.instances.";

    private final AsyncMessagesPipelineProps props;

    public AsyncMessagesPipelineContributor(AsyncMessagesPipelineProps props) {
        this.props = props;
    }

    @Override
    public void contribute(Map<String, MessagesPipelineSettings> registry) {
        props.getInstances().forEach((instanceId, p) -> {
            if (p.getQueue() == null || p.getQueue().getAsyncQueueDirectory() == null) {
                throw new IllegalArgumentException(INSTANCES + instanceId + ".queue.async-queue-directory is required");
            }
            if (registry.containsKey(instanceId)) {
                throw new IllegalArgumentException("Two messages pipelines are configured under the instance id '" + instanceId + "'");
            }
            AsyncMessagesPipelineSettings.AsyncMessagesPipelineSettingsBuilder<?, ?> b = AsyncMessagesPipelineSettings.builder()
                    .instanceId(instanceId)
                    .queue(queue(p.getQueue()));
            if (p.getStoreReader() != null) b.storeReader(storeReader(p.getStoreReader()));
            if (p.getLoggerReader() != null) b.loggerReader(loggerReader(p.getLoggerReader()));
            if (p.getMessageByteBufferSize() != null) b.messageByteBufferSize(p.getMessageByteBufferSize());
            if (p.getUseDirectByteBuffer() != null) b.useDirectByteBuffer(p.getUseDirectByteBuffer());
            registry.put(instanceId, b.build());
        });
    }

    private static AsyncQueueSettings queue(AsyncQueueProps p) {
        AsyncQueueSettings.AsyncQueueSettingsBuilder<?, ?> b = AsyncQueueSettings.builder()
                .asyncQueueDirectory(p.getAsyncQueueDirectory());
        RollCycle rollCycle = p.getRollCycle();
        if (rollCycle != null) b.rollCycleProvider(sid -> rollCycle);
        if (p.getPretouchInterval() != null) b.pretouchInterval(p.getPretouchInterval());
        if (p.getPretouchAheadTime() != null) b.pretouchAheadTime(p.getPretouchAheadTime());
        if (p.getPretouchMinAheadBytes() != null) b.pretouchMinAheadBytes(p.getPretouchMinAheadBytes());
        return b.build();
    }

    private static StoreReaderSettings storeReader(StoreReaderProps p) {
        StoreReaderSettings.StoreReaderSettingsBuilder<?, ?> b = reader(StoreReaderSettings.builder(), p);
        if (p.getFlushPendingMessagesOnStartupDelay() != null)
            b.flushPendingMessagesOnStartupDelay(p.getFlushPendingMessagesOnStartupDelay());
        if (p.getFindWaitForEmptyQueueTimeout() != null) b.findWaitForEmptyQueueTimeout(p.getFindWaitForEmptyQueueTimeout());
        return b.build();
    }

    private static LoggerReaderSettings loggerReader(LoggerReaderProps p) {
        LoggerReaderSettings.LoggerReaderSettingsBuilder<?, ?> b = reader(LoggerReaderSettings.builder(), p);
        if (p.getFlushPendingMessagesOnStartupDelay() != null)
            b.flushPendingMessagesOnStartupDelay(p.getFlushPendingMessagesOnStartupDelay());
        return b.build();
    }

    private static <B extends AsyncReaderSettings.AsyncReaderSettingsBuilder<?, ?>> B reader(B b, ReaderProps p) {
        if (p.getEventsBatching() != null) b.eventsBatching(p.getEventsBatching());
        if (p.getBatchingFlushInterval() != null) b.batchingFlushInterval(p.getBatchingFlushInterval());
        if (p.getReaderThreadsCount() != null) b.readerThreadsCount(p.getReaderThreadsCount());
        if (p.getReaderThreadMaxEventsProcessingPerStore() != null)
            b.readerThreadMaxEventsProcessingPerStore(p.getReaderThreadMaxEventsProcessingPerStore());
        return b;
    }
}
