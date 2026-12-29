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
package org.lolaf.staffix.stores.sessions.file;

import org.junit.jupiter.api.io.TempDir;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.stores.sessions.testkit.AbstractPersistentSettingsStorePlaceholdersTest;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

class TestFileSettingsStorePlaceholders extends AbstractPersistentSettingsStorePlaceholdersTest {

    @TempDir
    private Path directory;

    @Override
    protected FixSessionsSettingsStore openStore() {
        FixSessionsSettingsStore store = FileSessionsSettingsStoreSettings.builder()
                .fixSessionSettingsDirectory(directory.toFile())
                .build()
                .instance(ObjectRegistry.empty());
        store.bind("engine");
        store.start();
        return store;
    }

    @Override
    protected String savedSessions() throws IOException {
        StringBuilder saved = new StringBuilder();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.yaml")) {
            for (Path file : files) {
                saved.append(Files.readString(file));
            }
        }
        return saved.toString();
    }
}
