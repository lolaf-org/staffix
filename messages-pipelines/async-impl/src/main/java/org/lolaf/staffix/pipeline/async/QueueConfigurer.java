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

import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder;
import org.lolaf.staffix.api.session.FixSessionId;

/**
 * Tunes the Chronicle queue of each session beyond what {@link AsyncQueueSettings} covers, such as its block size or a
 * roll cycle of its own.
 */
@FunctionalInterface
public interface QueueConfigurer {

    /**
     * Leaves the queue as the settings describe it.
     */
    QueueConfigurer NONE = (fixSessionId, queue) -> {
        // nothing to change
    };

    /**
     * Changes a session's queue before it is opened, each time the session starts.
     *
     * @param fixSessionId the session
     * @param queue        its queue, with the settings already applied
     */
    void configure(FixSessionId fixSessionId, SingleChronicleQueueBuilder queue);
}
