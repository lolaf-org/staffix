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
package org.lolaf.staffix.api.components;

import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.InstanceIdSupplier;
import org.lolaf.staffix.api.Startable;

import java.util.Optional;

/**
 * What an engine is assembled from: a message store, a logger, a plugin. The engine creates each from its
 * {@link ComponentSettings}, and starts and stops those that are {@link Startable}.
 */
public interface Component extends InstanceIdSupplier {

    /**
     * Tries what the component depends on, such as its database, for an administrator to know whether its settings work.
     * It is called on a component created for it, which is never started nor stopped, maybe while another one of the same
     * instance id runs: it must release what it opens and leave nothing behind.
     *
     * @param deadline when to give up; the thread is interrupted a little after
     * @return what was tried and works, in a few words; empty, the default, when there is nothing to try
     * @throws Exception if it does not work, its message telling why
     */
    default Optional<String> test(Deadline deadline) throws Exception {
        return Optional.empty();
    }
}
