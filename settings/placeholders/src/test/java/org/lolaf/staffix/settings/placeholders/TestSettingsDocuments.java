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
package org.lolaf.staffix.settings.placeholders;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestSettingsDocuments {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    @TempDir
    Path directory;

    @Test
    void aWrongDocumentIsRefusedSayingWhereAndNotQuotingIt() {
        assertThatThrownBy(() -> SettingsDocuments.parse(MAPPER, "{\n\"password\": secret}", "a row"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("a row is not valid JSON, at line 2, column ")
                .hasMessageNotContaining("secret")
                .hasNoCause();
    }

    @Test
    void aKeyGivenTwiceIsNamed() {
        assertThatThrownBy(() -> SettingsDocuments.parse(MAPPER, "{\"a\": 1, \"a\": 2}", "a row"))
                .hasMessageStartingWith("a row: Duplicate field 'a'")
                .hasNoCause();
    }

    @Test
    void aFileReachedThroughALinkIsReplacedWhereItIs() throws IOException {
        Path file = Files.writeString(Files.createDirectory(directory.resolve("elsewhere")).resolve("a.yaml"), "old");
        Path link = Files.createSymbolicLink(directory.resolve("a.yaml"), file);

        SettingsDocuments.write(link, "new");

        assertThat(link).isSymbolicLink().hasContent("new");
        assertThat(file).hasContent("new");
    }

    @Test
    void aFailedWriteLeavesNothingBehind() throws IOException {
        Path notAFile = Files.createDirectory(directory.resolve("a.yaml"));
        Files.writeString(notAFile.resolve("content"), "");

        assertThatThrownBy(() -> SettingsDocuments.write(notAFile, "new")).isInstanceOf(IOException.class);

        assertThat(directory).isDirectoryNotContaining("glob:**.tmp");
    }
}
