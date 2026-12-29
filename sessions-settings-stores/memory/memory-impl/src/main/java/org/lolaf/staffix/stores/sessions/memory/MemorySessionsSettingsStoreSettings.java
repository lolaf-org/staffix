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

import lombok.Builder;
import lombok.Getter;
import lombok.Singular;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;

import java.util.List;

/**
 * The sessions an in-memory settings store serves.
 */
@NullMarked
@Getter
@Builder(toBuilder = true)
public class MemorySessionsSettingsStoreSettings implements FixSessionsSettingsStoreSettings {

    /**
     * Names this instance, so a session can select it by id when more than one is configured.
     */
    @Builder.Default
    private final String instanceId = DEFAULT_INSTANCE_ID;
    /**
     * Applied to every session, those declared here and those added or changed at runtime. Unset, they are used as they are.
     */
    private final @Nullable ObjectRef<FixSessionSettingsDefaults> defaultFixSessionSettings;
    /**
     * The sessions this store serves.
     */
    @Singular
    private List<FixSessionSettings> fixSessionSettings;
}