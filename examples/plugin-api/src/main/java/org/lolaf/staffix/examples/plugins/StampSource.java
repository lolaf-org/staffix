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
package org.lolaf.staffix.examples.plugins;

import org.jspecify.annotations.Nullable;

/**
 * Produces the value {@link StampingFixSessionsPlugin} stamps on a message. Settings are only data, so they name the
 * source with an {@link org.lolaf.staffix.api.ObjectRef}, and the application registers the source itself on the engine.
 *
 * <p>One source is shared by every session and called from whatever application thread is sending, so it must be
 * thread-safe.
 */
@FunctionalInterface
public interface StampSource {

    /**
     * Called on the thread that produced the message, so that the stamp can depend on what only that thread knows, such
     * as a thread local or the current span.
     *
     * @return the stamp, or null to leave this message alone
     */
    @Nullable String stamp();
}
