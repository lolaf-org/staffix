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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestDocumentUpgrader {

    private static final int CURRENT = 3;

    private final DocumentUpgrader upgrader;

    TestDocumentUpgrader() {
        this.upgrader = new DocumentUpgrader(CURRENT, List.of(
                document -> document.set("timeout", document.remove("delay")),
                document -> document.put("unit", "ms")));
    }

    private static JsonNode json(String document) throws IOException {
        return new ObjectMapper().readTree(document);
    }

    private void refused(String document, String message) throws IOException {
        JsonNode parsed = json(document);

        assertThatThrownBy(() -> upgrader.upgrade(parsed, "doc")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(message);
    }

    @Test
    void anEarlierDocumentGoesThroughEveryUpgradeFromItsVersion() throws IOException {
        JsonNode first = json("{\"schemaVersion\": 1, \"delay\": 5}");
        JsonNode current = json("{\"schemaVersion\": 3, \"timeout\": 5, \"unit\": \"ms\"}");

        assertThat(upgrader.upgrade(first, "doc")).isEqualTo(current);
        assertThat(first).isEqualTo(json("{\"schemaVersion\": 1, \"delay\": 5}"));
        assertThat(upgrader.upgrade(json("{\"schemaVersion\": 2, \"timeout\": 5}"), "doc")).isEqualTo(current);
    }

    @Test
    void aCurrentDocumentIsReturnedAsIs() throws IOException {
        JsonNode document = json("{\"schemaVersion\": " + CURRENT + "}");

        assertThat(upgrader.upgrade(document, "doc")).isSameAs(document);
    }

    @Test
    void everyEarlierVersionNeedsAnUpgrade() {
        assertThatThrownBy(() -> new DocumentUpgrader(2, List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aDocumentWithoutAVersionIsRefused() throws IOException {
        refused("{\"type\": \"MemoryMessageStoreSettings\"}", "doc has no schemaVersion");
        refused("{\"schemaVersion\": null}", "doc has no schemaVersion");
    }

    @Test
    void aDocumentOfANewerVersionIsRefused() throws IOException {
        refused("{\"schemaVersion\": " + (CURRENT + 1) + "}", "written by a newer staffix");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"1\"", "1.5", "0", "-1", "99999999999"})
    void aVersionThatIsNotAPositiveIntegerIsRefused(String version) throws IOException {
        refused("{\"schemaVersion\": " + version + "}", "not a schema version");
    }
}
