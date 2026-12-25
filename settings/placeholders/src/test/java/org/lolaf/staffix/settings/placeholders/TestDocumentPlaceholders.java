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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestDocumentPlaceholders {

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode json(String json) throws JsonProcessingException {
        return mapper.readTree(json);
    }

    @Test
    void findsPlaceholdersInObjectsListsAndKeysThatNeedEscaping() throws JsonProcessingException {
        assertThat(DocumentPlaceholders.find(json(
                "{\"plain\":\"x\",\"timeout\":\"${a}\",\"list\":[\"y\",\"p-${b}\"],\"map\":{\"a/b~c\":\"${c}\"},\"n\":1}")))
                .containsOnly(Map.entry("/timeout", "${a}"), Map.entry("/list/1", "p-${b}"), Map.entry("/map/a~1b~0c", "${c}"));
    }

    @Test
    void anOverlayGivesBackTheDocumentAsWrittenAndLeavesTheResolvedOneAlone() throws JsonProcessingException {
        JsonNode unresolved = json("{\"timeout\":\"${a}\",\"list\":[\"y\",\"${b}\"],\"map\":{\"a/b\":\"${c}\"},\"n\":1}");
        JsonNode resolved = json("{\"timeout\":\"PT1S\",\"list\":[\"y\",\"z\"],\"map\":{\"a/b\":\"v\"},\"n\":1}");
        JsonNode untouched = resolved.deepCopy();

        assertThat(DocumentPlaceholders.overlay(resolved, DocumentPlaceholders.find(unresolved))).isEqualTo(unresolved);
        assertThat(resolved).isEqualTo(untouched);
    }

    @Test
    void thePlaceholdersFoundCannotBeChanged() throws JsonProcessingException {
        Map<String, String> found = DocumentPlaceholders.find(json("{\"timeout\":\"${a}\"}"));

        assertThatThrownBy(() -> found.put("/other", "${b}")).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void aPointerTheDocumentDoesNotHoldIsLeftOut() throws JsonProcessingException {
        JsonNode resolved = json("{\"n\":1,\"list\":[\"y\"]}");

        assertThat(DocumentPlaceholders.overlay(resolved, Map.of("/gone", "${a}", "/list/4", "${b}", "/n/x", "${c}"))).isEqualTo(resolved);
    }

    @Test
    void keepsThePlaceholdersWhoseValueIsUnchanged() throws JsonProcessingException {
        Map<String, String> held = Map.of("/timeout", "${a}", "/list/1/b", "${b}", "/gone", "${c}");

        assertThat(DocumentPlaceholders.keep(held, Map.of(), json("{\"timeout\":5,\"list\":[1,{\"b\":\"x\"}],\"gone\":1}"),
                json("{\"timeout\":\"5\",\"list\":[2,{\"b\":\"x\"}],\"other\":1}"), "the test"))
                .containsOnly(Map.entry("/timeout", "${a}"), Map.entry("/list/1/b", "${b}"));
    }

    @Test
    void aChangedValueIsRefusedNamingItsPlaceAndNoValue() throws JsonProcessingException {
        JsonNode current = json("{\"list\":[1,{\"a/b\":\"old-value\"}]}");
        JsonNode written = json("{\"list\":[1,{\"a/b\":\"new-value\"}]}");
        Map<String, String> held = Map.of("/list/1/a~1b", "${a}");

        assertThatThrownBy(() -> DocumentPlaceholders.keep(held, Map.of(), current, written, "the test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the test: list[1].a/b is configured as ${a}")
                .hasMessageNotContaining("old-value")
                .hasMessageNotContaining("new-value");
    }

    @Test
    void anElementOfAResizedListIsFoundByItsValue() throws JsonProcessingException {
        Map<String, String> held = Map.of("/list/0", "${a}", "/list/1", "${b}");

        assertThat(DocumentPlaceholders.keep(held, Map.of(), json("{\"list\":[\"x\",\"y\"]}"), json("{\"list\":[\"new\",\"y\",\"x\"]}"), "the test"))
                .containsOnly(Map.entry("/list/2", "${a}"), Map.entry("/list/1", "${b}"));
        assertThat(DocumentPlaceholders.keep(held, Map.of(), json("{\"list\":[\"x\",\"y\"]}"), json("{\"list\":[\"y\"]}"), "the test"))
                .containsOnly(Map.entry("/list/0", "${b}"));
    }

    @Test
    void aPlaceholderGivenInPlaceOfAnotherIsKeptInstead() throws JsonProcessingException {
        assertThat(DocumentPlaceholders.keep(Map.of("/a", "${a}"), Map.of("/a", "${b}", "/c", "${c}"), json("{\"a\":\"x\",\"c\":\"z\"}"),
                json("{\"a\":\"y\",\"c\":\"z\"}"), "the test")).containsOnly(Map.entry("/a", "${b}"), Map.entry("/c", "${c}"));
    }

    @Test
    void aListIsReorderedWithItsPlaceholders() throws JsonProcessingException {
        Map<String, String> held = Map.of("/list/0", "${a}");
        JsonNode current = json("{\"list\":[\"x\",\"y\"]}");
        JsonNode reordered = json("{\"list\":[\"y\",\"x\"]}");

        assertThat(DocumentPlaceholders.keep(held, Map.of(), current, reordered, "the test")).containsOnly(Map.entry("/list/1", "${a}"));
        assertThat(DocumentPlaceholders.keep(held, Map.of("/list/1", "${a}"), current, reordered, "the test"))
                .containsOnly(Map.entry("/list/1", "${a}"));
        assertThat(DocumentPlaceholders.keep(held, Map.of("/list/0", "${b}"), current, json("{\"list\":[\"new\",\"y\",\"x\"]}"), "the test"))
                .containsOnly(Map.entry("/list/0", "${b}"), Map.entry("/list/2", "${a}"));
    }

    @Test
    void aPlainValueDoesNotReplaceAPlaceholderInAListEither() throws JsonProcessingException {
        JsonNode current = json("{\"list\":[\"x\",\"y\"]}");
        JsonNode written = json("{\"list\":[\"new\",\"y\"]}");

        assertThatThrownBy(() -> DocumentPlaceholders.keep(Map.of("/list/0", "${a}"), Map.of(), current, written, "the test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("list[0]");
    }

    @ParameterizedTest
    @CsvSource({"${KEY},true", "${env:KEY},true", "${sysprop:a.key},true", "${KEY:default},false", "${env:KEY:default},false",
            "prefix${KEY},false", "${A}${B},false", "plain,false"})
    void onlyALonePlaceholderWithoutADefaultTellsNothingOfItsValue(String expression, boolean tellsNothing) {
        assertThat(DocumentPlaceholders.isLoneAndWithoutDefault(expression)).isEqualTo(tellsNothing);
    }

    @Test
    void valuesAreGivenBackToThePlaceholdersSentAsTheyWereHeld() throws JsonProcessingException {
        JsonNode sent = json("{\"a\":\"${A}\",\"b\":\"${NEW}\",\"c\":3,\"list\":[\"${L}\"],\"gone\":\"${GONE}\"}");
        JsonNode current = json("{\"a\":1,\"b\":2,\"c\":3,\"list\":[\"l\"]}");

        JsonNode withValues = DocumentPlaceholders.withHeldValues(sent,
                Map.of("/a", "${A}", "/b", "${B}", "/c", "${C}", "/list/0", "${L}", "/gone", "${GONE}"), current);

        assertThat(withValues).isEqualTo(json("{\"a\":1,\"b\":\"${NEW}\",\"c\":3,\"list\":[\"l\"],\"gone\":\"${GONE}\"}"));
        assertThat(sent.path("a").asText()).isEqualTo("${A}");
    }
}
