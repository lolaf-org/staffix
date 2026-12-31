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
package org.lolaf.staffix.api.stores;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

class TestDirectoryAccess {

    @TempDir
    private Path directory;

    @Test
    void aWritableDirectoryIsLeftEmpty() throws IOException {
        assertThat(DirectoryAccess.test(directory.toString())).isEqualTo("The directory can be written to");

        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void aMissingDirectoryIsNotCreated() throws IOException {
        Path missing = directory.resolve("fix/store");

        assertThat(DirectoryAccess.test(missing.toString())).isEqualTo("The directory does not exist yet and can be created");

        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void aFileIsRefusedAsTheDirectoryAndAsItsParent() throws IOException {
        Path file = Files.createFile(directory.resolve("file"));

        assertThatThrownBy(() -> DirectoryAccess.test(file.toString())).hasMessage(file + " is not a directory");
        assertThatThrownBy(() -> DirectoryAccess.test(file.resolve("store").toString())).hasMessage(file + " is not a directory");
    }

    @Test
    void aReadOnlyDirectoryIsRefusedAsTheDirectoryAndAsItsParent() {
        assertThat(directory.toFile().setWritable(false)).isTrue();
        try {
            assumeThat(Files.isWritable(directory)).as("root writes anywhere").isFalse();

            assertThatThrownBy(() -> DirectoryAccess.test(directory.toString())).hasMessage(directory + " cannot be written to");
            assertThatThrownBy(() -> DirectoryAccess.test(directory.resolve("store").toString())).hasMessage(directory + " cannot be written to");
        } finally {
            assertThat(directory.toFile().setWritable(true)).isTrue();
        }
    }
}
