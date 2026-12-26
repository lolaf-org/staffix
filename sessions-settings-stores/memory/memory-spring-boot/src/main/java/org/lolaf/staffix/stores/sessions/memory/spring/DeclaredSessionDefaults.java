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
package org.lolaf.staffix.stores.sessions.memory.spring;

import lombok.RequiredArgsConstructor;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.spring.boot.spi.ForComponents;
import org.lolaf.staffix.stores.sessions.memory.FixSessionSettingsDefaults;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.springframework.context.annotation.Description;

/**
 * The {@code defaults} properties of one store, registered as a bean for the store's settings to name.
 */
@RequiredArgsConstructor
@Description("The defaults declared in the application's properties")
@ForComponents(MemorySessionsSettingsStoreSettings.class)
class DeclaredSessionDefaults implements FixSessionSettingsDefaults {

    private final FixSessionSettingsProps defaults;

    @Override
    public FixSessionSettings.FixSessionSettingsBuilder<?, ?> apply(FixSessionSettings declared, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder) {
        return FixSessionSettingsMapper.applyTo(defaults, builder);
    }
}
