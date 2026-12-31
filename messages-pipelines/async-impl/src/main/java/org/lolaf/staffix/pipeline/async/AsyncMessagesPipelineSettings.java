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
import org.lolaf.ringos.threading.FastThreadLocalThread;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.metadata.JvmFlagSet;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.RequiresJvmFlags;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;

import java.util.concurrent.ThreadFactory;

/**
 * Stores and logs on threads of their own, whatever the session's store and logger: the session writes each message once
 * to a persistent queue and goes on. A store or a logger that is slow or down delays neither the session nor the other.
 */
@NullMarked
@RequiresJvmFlags(JvmFlagSet.CHRONICLE)
@Getter
@SuperBuilder(toBuilder = true)
public class AsyncMessagesPipelineSettings implements MessagesPipelineSettings {

    /**
     * What the sessions name this pipeline by. {@code default} also takes the sessions that name none.
     */
    @Builder.Default
    private String instanceId = ComponentSettings.DEFAULT_INSTANCE_ID;
    /**
     * Makes the threads reading the queues and the one readying their pages. Null, the default, makes each a
     * {@link FastThreadLocalThread}, which a factory of your own should too, for the fastest thread locals.
     */
    private @Nullable ObjectRef<ThreadFactory> threadFactory;
    /**
     * Each session's queue. Its directory is required, and must not be shared with another pipeline or engine.
     */
    @NotNull
    private AsyncQueueSettings queue;
    /**
     * How the queues are read for the stores.
     */
    @Builder.Default
    private StoreReaderSettings storeReader = StoreReaderSettings.builder().build();
    /**
     * How the queues are read for the loggers.
     */
    @Builder.Default
    private LoggerReaderSettings loggerReader = LoggerReaderSettings.builder().build();
    /**
     * The size of the buffers messages are read into. One grows when a message does not fit.
     */
    @Positive
    @Builder.Default
    private int messageByteBufferSize = 2048;
    /**
     * Whether those buffers are direct ones.
     */
    @Builder.Default
    private boolean useDirectByteBuffer = true;
}
