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
package org.lolaf.staffix.impl.pipeline;

import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.pipeline.MessagesPipeline;
import org.lolaf.staffix.api.pipeline.MessagesPipelineContext;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;

/**
 * Pipelines storing and logging on the session's own thread, what {@code default} means until an engine registers
 * another one under that name.
 */
public final class DirectMessagesPipelines extends Startable.VoidStartable<MessagesPipelines> implements MessagesPipelines {

    @Override
    public String getInstanceId() {
        return ComponentSettings.DEFAULT_INSTANCE_ID;
    }

    @Override
    public MessagesPipeline newPipeline(MessagesPipelineContext context) {
        FixSessionMessagesStore store = context.guard(context.getStore());
        FixMessagesLogger.Logger logger = context.guard(context.getLogger());
        ReplicationMode replicationMode = context.getReplicationMode();
        if (replicationMode == ReplicationMode.NONE) {
            return DirectMessagesPipeline.notReplicated(store, logger, context.getClock());
        }
        return replicationMode.isSync()
                ? DirectMessagesPipeline.syncReplicated(store, context.newReplication(store), logger, context.getClock())
                : DirectMessagesPipeline.asyncReplicated(store, context.newReplication(store), logger, context.getClock());
    }
}
