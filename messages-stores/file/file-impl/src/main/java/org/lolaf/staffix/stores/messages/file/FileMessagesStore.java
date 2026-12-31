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
package org.lolaf.staffix.stores.messages.file;

import lombok.Getter;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.DirectoryAccess;
import org.lolaf.staffix.api.stores.DirectoryStorageIdentity;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.StoredMessageFilter;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persists messages and sequence numbers to files, so a restarted session can still answer a ResendRequest.
 */
public class FileMessagesStore extends Startable.SimpleStartable<FixMessagesStore> implements FixMessagesStore {

    private final FileMessageStoreSettings settings;
    private final StoredMessageFilter messageFilter;
    private final Map<FixSessionId, FixSessionMessagesStore> fileFixSessionStoreContext;
    @Getter
    private final String instanceId;
    private volatile String storageIdentity;

    protected FileMessagesStore(FileMessageStoreSettings settings, ObjectRegistry objects) {
        this.settings = settings;
        this.messageFilter = objects.getOptional(settings.getMessageFilter()).orElse(StoredMessageFilter.NONE);
        this.fileFixSessionStoreContext = new ConcurrentHashMap<>();
        this.instanceId = settings.getInstanceId();
    }

    @Override
    public FixSessionMessagesStore getStore(FixSessionId fixSessionId, Probes probes) {
        return fileFixSessionStoreContext.computeIfAbsent(fixSessionId, sid -> new FileFixSessionMessagesStore(settings, messageFilter, fixSessionId, storageIdentity));
    }

    @Override
    public Optional<String> test(Deadline deadline) throws IOException {
        return Optional.of(DirectoryAccess.test(settings.getStorageDirectoryPath()));
    }

    @Override
    protected void startMe() throws StartStopException {
        File directory = new File(settings.getStorageDirectoryPath());
        if (directory.exists() && !directory.isDirectory()) {
            throw new IllegalArgumentException(directory.getPath() + " is not a directory");
        }
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IllegalArgumentException("Cannot create directory " + directory.getPath());
        }
        try {
            storageIdentity = DirectoryStorageIdentity.of(directory.toPath());
        } catch (IOException e) {
            throw new StartStopException("Cannot read the storage identity of " + directory.getPath(), e);
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        fileFixSessionStoreContext.clear();
    }

    public static class FileStoreFactoryImpl implements ComponentFactory<FixMessagesStore, FileMessageStoreSettings> {

        @Override
        public FixMessagesStore newInstance(FileMessageStoreSettings settings, ObjectRegistry objects) {
            return new FileMessagesStore(settings, objects);
        }

        @Override
        public Class<FileMessageStoreSettings> getSettingsClass() {
            return FileMessageStoreSettings.class;
        }
    }
}