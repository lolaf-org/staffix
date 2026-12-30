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
package org.lolaf.staffix.api.pipeline;

import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.metadata.SelectedBy;

/**
 * How the sessions naming it store and log their messages, such as on a thread of its own. A session whose pipeline has
 * no settings does both on its own thread.
 *
 * <p>Implemented by staffix only: what a pipeline is made of can change in any release. To keep or log messages some
 * other way, write a {@link org.lolaf.staffix.api.stores.FixMessagesStore} or a
 * {@link org.lolaf.staffix.api.logging.FixMessagesLogger}.
 */
@ComponentKind(value = "messages-pipeline", changeableAtRuntime = true)
@SelectedBy(setting = "fixMessagesPipelineInstanceId", whenUnnamed = SelectedBy.WhenUnnamed.DEFAULT_INSTANCE_IF_REGISTERED,
        whenUnknown = SelectedBy.WhenUnknown.REFUSED)
public interface MessagesPipelineSettings extends ComponentSettings<MessagesPipelines> {

    @Override
    default MessagesPipelines instance(ObjectRegistry objects) {
        return (MessagesPipelines) ComponentSettings.getSpiInstance(this, MessagesPipelines.MessagesPipelinesFactory.class, objects);
    }
}
