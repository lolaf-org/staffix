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
package org.lolaf.staffix.stores.sessions.memory;

import org.lolaf.staffix.api.session.FixSessionSettings;

/**
 * Gives the sessions of an in-memory settings store what they have in common.
 */
@FunctionalInterface
public interface FixSessionSettingsDefaults {

    /**
     * Leaves the sessions as they are.
     */
    FixSessionSettingsDefaults NONE = (declared, builder) -> builder;

    /**
     * Sets a session's defaults, each time the store is given its settings.
     *
     * <p>What it sets replaces what the session declares, an entry of a map included: check {@code declared} first to keep it.
     *
     * @param declared the session's settings
     * @param builder  holds these settings already
     * @return the builder of the settings to use
     */
    FixSessionSettings.FixSessionSettingsBuilder<?, ?> apply(FixSessionSettings declared, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder);
}
