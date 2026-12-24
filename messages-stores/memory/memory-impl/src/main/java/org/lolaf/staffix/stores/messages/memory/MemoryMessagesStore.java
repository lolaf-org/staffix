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
package org.lolaf.staffix.stores.messages.memory;

import lombok.Getter;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.stores.StoredMessageFilter;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps messages and sequence numbers in memory only - the fastest store, and the one that loses everything on
 * restart.
 */
public class MemoryMessagesStore extends Startable.SimpleStartable<FixMessagesStore> implements FixMessagesStore {

    private final MemoryMessageStoreSettings settings;
    private final StoredMessageFilter messageFilter;
    private final Map<FixSessionId, FixSessionMessagesStore> memoryFixSessionStoreContext;
    @Getter
    private final String instanceId;

    protected MemoryMessagesStore(MemoryMessageStoreSettings settings, ObjectRegistry objects) {
        this.settings = settings;
        this.messageFilter = objects.getOptional(settings.getMessageFilter()).orElse(StoredMessageFilter.NONE);
        this.memoryFixSessionStoreContext = new ConcurrentHashMap<>();
        this.instanceId = settings.getInstanceId();
    }

    @Override
    public FixSessionMessagesStore getStore(FixSessionId fixSessionId, Probes probes) {
        return memoryFixSessionStoreContext.computeIfAbsent(fixSessionId, sid -> new MemoryFixSessionMessagesStore(
                settings.getMaxEntriesInMemory(), settings.isUseDirectMemory(), messageFilter));
    }

    @Override
    protected void startMe() throws StartStopException {
        // nothing to do
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        memoryFixSessionStoreContext.clear();
    }

    public static class MemoryStoreFactoryImpl implements FixMessagesStoreSettings.FixMessagesStoreFactory<MemoryMessageStoreSettings> {

        @Override
        public FixMessagesStore newInstance(MemoryMessageStoreSettings settings, ObjectRegistry objects) {
            return new MemoryMessagesStore(settings, objects);
        }

        @Override
        public Class<MemoryMessageStoreSettings> getSettingsClass() {
            return MemoryMessageStoreSettings.class;
        }
    }
}