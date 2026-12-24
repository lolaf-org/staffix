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

import lombok.Getter;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.session.*;

import java.util.*;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

/**
 * Holds session settings built in code, for an application that configures its sessions programmatically.
 */
public class MemoryFixSessionsSettingsStore extends FixSessionsSettingsStore.AbstractFixSessionSettingsStore {

    @Getter
    private final String instanceId;
    private final BiFunction<FixSessionSettings,
            FixSessionSettings.FixSessionSettingsBuilder<?, ?>,
            FixSessionSettings.FixSessionSettingsBuilder<?, ?>> defaults;

    protected MemoryFixSessionsSettingsStore(MemorySessionsSettingsStoreSettings settings) {
        this.defaults = settings.getDefaultFixSessionSettings();
        settings.getFixSessionSettings().stream().map(this::withDefaults).forEach(this::hold);
        this.instanceId = settings.getInstanceId();
    }

    private FixSessionSettings withDefaults(FixSessionSettings s) {
        return defaults.apply(s, s.toBuilder()).build();
    }

    @Override
    protected void startMe() throws StartStopException {
        // noting to do
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        // noting to do
    }

    @Override
    protected Set<FixSessionSettings> onLoad() {
        // in-memory settings have no external backing source to re-read; the currently held settings are returned
        return new HashSet<>(getSettings());
    }

    @Override
    public boolean isPersistent() {
        return false;
    }

    @Override
    protected FixSessionSettings onAdd(FixSessionSettings settings) {
        return withDefaults(settings);
    }

    @Override
    protected void onRemove(FixSessionSettings settings) {
        // nothing but the managed settings
    }

    @Override
    protected FixSessionSettings onUpdate(FixSessionSettings settings) {
        return withDefaults(settings);
    }

    public static class MemoryStoreFactoryImpl implements FixSessionsSettingsStoreSettings.FixSessionsStoreFactory<MemorySessionsSettingsStoreSettings> {

        @Override
        public FixSessionsSettingsStore newInstance(MemorySessionsSettingsStoreSettings settings, ObjectRegistry objects) {
            return new MemoryFixSessionsSettingsStore(settings);
        }

        @Override
        public Class<MemorySessionsSettingsStoreSettings> getSettingsClass() {
            return MemorySessionsSettingsStoreSettings.class;
        }
    }
}