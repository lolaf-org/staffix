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
package org.lolaf.staffix.settings.document;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.session.ConfigValueResolverChain;

import java.util.List;
import java.util.Map;
import java.util.Optional;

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
    void eachPlaceholderIsResolvedUnlessItsValueIsHeld() throws JsonProcessingException {
        JsonNode unresolved = json("{\"list\":[\"y\",{\"b\":\"${a}\"}],\"map\":{\"a/b\":\"x-${b}\"},\"held\":\"${c}\",\"n\":1}");
        JsonNode untouched = unresolved.deepCopy();
        ConfigValueResolverChain resolvers = ConfigValueResolverChain.of(List.of(placeholder -> Optional.of(placeholder.getKey().toUpperCase())));

        assertThat(DocumentPlaceholders.resolve(unresolved, resolvers, Map.of("held", json("5")), "doc"))
                .isEqualTo(json("{\"list\":[\"y\",{\"b\":\"A\"}],\"map\":{\"a/b\":\"x-B\"},\"held\":5,\"n\":1}"));
        assertThat(unresolved).isEqualTo(untouched);
    }

    @Test
    void theFirstPlaceholderThatCannotBeResolvedIsNamedByItsPlace() throws JsonProcessingException {
        JsonNode unresolved = json("{\"z\":[{\"b\":\"${a}\"}],\"y\":\"${b}\"}");
        ConfigValueResolverChain resolvers = ConfigValueResolverChain.of(List.of(placeholder -> Optional.empty()));

        assertThatThrownBy(() -> DocumentPlaceholders.resolve(unresolved, resolvers, Map.of(), "doc"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("doc at z[0].b");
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
                json("{\"timeout\":\"5\",\"list\":[2,{\"b\":\"x\"}],\"other\":1}"), place -> true, "the test"))
                .containsOnly(Map.entry("/timeout", "${a}"), Map.entry("/list/1/b", "${b}"));
    }

    @Test
    void aChangedValueIsRefusedNamingItsPlaceAndNoValue() throws JsonProcessingException {
        JsonNode current = json("{\"list\":[1,{\"a/b\":\"old-value\"}]}");
        JsonNode written = json("{\"list\":[1,{\"a/b\":\"new-value\"}]}");
        Map<String, String> held = Map.of("/list/1/a~1b", "${a}");

        assertThatThrownBy(() -> DocumentPlaceholders.keep(held, Map.of(), current, written, place -> true, "the test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("the test: list[1].a/b is configured as ${a}")
                .hasMessageNotContaining("old-value")
                .hasMessageNotContaining("new-value");
    }

    @Test
    void anElementOfAResizedListIsFoundByItsValue() throws JsonProcessingException {
        Map<String, String> held = Map.of("/list/0", "${a}", "/list/1", "${b}");

        assertThat(DocumentPlaceholders.keep(held, Map.of(), json("{\"list\":[\"x\",\"y\"]}"), json("{\"list\":[\"new\",\"y\",\"x\"]}"), place -> true, "the test"))
                .containsOnly(Map.entry("/list/2", "${a}"), Map.entry("/list/1", "${b}"));
        assertThat(DocumentPlaceholders.keep(held, Map.of(), json("{\"list\":[\"x\",\"y\"]}"), json("{\"list\":[\"y\"]}"), place -> true, "the test"))
                .containsOnly(Map.entry("/list/0", "${b}"));
    }

    @Test
    void aPlaceholderGivenInPlaceOfAnotherIsKeptInstead() throws JsonProcessingException {
        assertThat(DocumentPlaceholders.keep(Map.of("/a", "${a}"), Map.of("/a", "${b}", "/c", "${c}"), json("{\"a\":\"x\",\"c\":\"z\"}"),
                json("{\"a\":\"y\",\"c\":\"z\"}"), place -> true, "the test")).containsOnly(Map.entry("/a", "${b}"), Map.entry("/c", "${c}"));
    }

    @Test
    void aListIsReorderedWithItsPlaceholders() throws JsonProcessingException {
        Map<String, String> held = Map.of("/list/0", "${a}");
        JsonNode current = json("{\"list\":[\"x\",\"y\"]}");
        JsonNode reordered = json("{\"list\":[\"y\",\"x\"]}");

        assertThat(DocumentPlaceholders.keep(held, Map.of(), current, reordered, place -> true, "the test")).containsOnly(Map.entry("/list/1", "${a}"));
        assertThat(DocumentPlaceholders.keep(held, Map.of("/list/1", "${a}"), current, reordered, place -> true, "the test"))
                .containsOnly(Map.entry("/list/1", "${a}"));
        assertThat(DocumentPlaceholders.keep(held, Map.of("/list/0", "${b}"), current, json("{\"list\":[\"new\",\"y\",\"x\"]}"), place -> true, "the test"))
                .containsOnly(Map.entry("/list/0", "${b}"), Map.entry("/list/2", "${a}"));
    }

    @Test
    void aPlainValueDoesNotReplaceAPlaceholderInAListEither() throws JsonProcessingException {
        JsonNode current = json("{\"list\":[\"x\",\"y\"]}");
        JsonNode written = json("{\"list\":[\"new\",\"y\"]}");

        assertThatThrownBy(() -> DocumentPlaceholders.keep(Map.of("/list/0", "${a}"), Map.of(), current, written, place -> true, "the test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("list[0]");
    }

    @Test
    void aPlainValueReplacesAPlaceholderThatIsNotToBeKept() throws JsonProcessingException {
        JsonNode current = json("{\"plain\":\"x\",\"same\":\"x\",\"list\":[\"x\",\"y\"]}");
        JsonNode written = json("{\"plain\":\"new\",\"same\":\"x\",\"list\":[\"new\",\"y\"]}");
        Map<String, String> held = Map.of("/plain", "${a}", "/same", "${b}", "/list/0", "${c}");

        assertThat(DocumentPlaceholders.keep(held, Map.of(), current, written, place -> false, "the test")).containsOnly(Map.entry("/same", "${b}"));
    }

    @Test
    void onlyThePlaceholdersSentAsTheyWereHeldHaveTheirValues() throws JsonProcessingException {
        JsonNode sent = json("{\"a\":\"${A}\",\"b\":\"${NEW}\",\"c\":3,\"list\":[{\"n\":\"${L}\"}],\"gone\":\"${GONE}\"}");
        JsonNode current = json("{\"a\":1,\"b\":2,\"c\":3,\"list\":[{\"n\":\"l\"}]}");

        assertThat(DocumentPlaceholders.heldValues(sent,
                Map.of("/a", "${A}", "/b", "${B}", "/c", "${C}", "/list/0/n", "${L}", "/gone", "${GONE}"), current))
                .containsOnly(Map.entry("a", json("1")), Map.entry("list[0].n", json("\"l\"")));
    }

    @Test
    void aRefusalDoesNotShowAPlaceholderWhoseTextMayTellASecret() throws JsonProcessingException {
        JsonNode current = json("{\"a\":\"x\"}");
        JsonNode written = json("{\"a\":\"y\"}");

        assertThatThrownBy(() -> DocumentPlaceholders.keep(Map.of("/a", "${A:hunter2}"), Map.of(), current, written, place -> true, "the test"))
                .hasMessageContaining("a is configured as a placeholder and")
                .hasMessageNotContaining("hunter2");
    }
}
