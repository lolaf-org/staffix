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
package org.lolaf.staffix.ha.it;

import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.pipeline.async.AsyncQueueSettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;

/**
 * The switchovers and failovers of a pair whose stores and replication run behind the async messages pipeline: failing
 * back, the old leader follows through the queue it led with, then leads from it again.
 */
class TestSwitchoverAsyncPipeline extends AbstractSwitchoverTests {

    @Override
    void customize(FixEngineBuilder.FixEngineBuilderBuilder engine, String nodeId, FixSessionSettings... settings) {
        engine.componentsStore(MemoryComponentsStoreSettings.builder().instanceId("pipeline")
                .messagesPipeline(AsyncMessagesPipelineSettings.builder()
                        .queue(AsyncQueueSettings.builder().directory(storageDirectory.resolve("queues-" + nodeId).toString()).build())
                        .build())
                .build());
    }
}
