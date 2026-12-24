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
package org.lolaf.staffix.components.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.lolaf.staffix.components.document.ComponentDocuments.CURRENT_SCHEMA_VERSION;

class TestComponentDocumentUpgrader {

    private static JsonNode documentOfVersion(String version) throws IOException {
        return new ObjectMapper().readTree("{\"schemaVersion\": " + version + "}");
    }

    private static void refused(JsonNode document, String message) {
        assertThatThrownBy(() -> ComponentDocumentUpgrader.upgrade(document, "doc"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message);
    }

    @Test
    void everyEarlierVersionHasAnUpgrade() {
        assertThat(ComponentDocumentUpgrader.UPGRADES).hasSize(CURRENT_SCHEMA_VERSION - 1);
    }

    @Test
    void aCurrentDocumentIsReturnedAsIs() throws IOException {
        JsonNode document = documentOfVersion(String.valueOf(CURRENT_SCHEMA_VERSION));

        assertThat(ComponentDocumentUpgrader.upgrade(document, "doc")).isSameAs(document);
    }

    @Test
    void aDocumentWithoutAVersionIsRefused() throws IOException {
        refused(new ObjectMapper().readTree("{\"type\": \"MemoryMessageStoreSettings\"}"), "doc: schemaVersion is required");
        refused(documentOfVersion("null"), "doc: schemaVersion is required");
    }

    @Test
    void aDocumentOfANewerVersionIsRefused() throws IOException {
        refused(documentOfVersion(String.valueOf(CURRENT_SCHEMA_VERSION + 1)), "written for a newer staffix");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"1\"", "1.5", "0", "-1", "99999999999"})
    void aVersionThatIsNotAPositiveIntegerIsRefused(String version) throws IOException {
        refused(documentOfVersion(version), "must be a positive integer");
    }
}
