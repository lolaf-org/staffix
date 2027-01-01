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
package org.lolaf.staffix.stores.components.file;

import org.junit.jupiter.api.io.TempDir;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.stores.components.testkit.AbstractPersistentComponentsStorePlaceholdersTest;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

class TestFileComponentsStorePlaceholders extends AbstractPersistentComponentsStorePlaceholdersTest {

    @TempDir
    private Path directory;

    @Override
    protected ComponentsStore openStore() {
        return FileComponentsStoreSettings.builder().directory(directory.toFile()).build().instance();
    }

    @Override
    protected String savedComponents() throws IOException {
        StringBuilder saved = new StringBuilder();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.yaml")) {
            for (Path file : files) {
                saved.append(Files.readString(file));
            }
        }
        return saved.toString();
    }
}
