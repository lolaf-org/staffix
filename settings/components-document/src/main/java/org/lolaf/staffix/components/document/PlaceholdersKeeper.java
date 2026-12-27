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

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.lolaf.staffix.settings.document.DocumentPlaceholders;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Applies {@link DocumentPlaceholders#keep} to component documents. These leave out the defaults, so values are compared
 * between the settings, written whole.
 */
@RequiredArgsConstructor
final class PlaceholdersKeeper {

    private final ComponentTypes types;
    private final String source;

    JsonNode keep(JsonNode document, Object settings, JsonNode stored, Object storedSettings) {
        ObjectNode written = writeWhole(settings);
        ObjectNode current = writeWhole(storedSettings);
        Map<String, String> held = new HashMap<>(DocumentPlaceholders.find(stored));
        held.keySet().removeIf(pointer -> isInAComponentOfAnotherType(JsonPointer.compile(pointer), current, written));
        Set<String> secrets = new DocumentSecrets(types).find(current);
        Map<String, String> kept = DocumentPlaceholders.keep(held, DocumentPlaceholders.find(document), current, written,
                place -> secrets.contains(DocumentPlaceholders.pathOf(place, current)), source);
        JsonNode completed = document.deepCopy();
        kept.keySet().forEach(pointer -> addIfLeftOut(JsonPointer.compile(pointer), completed, written));
        return DocumentPlaceholders.overlay(completed, kept);
    }

    /**
     * Applies {@link DocumentPlaceholders#heldValues} to a document about to be read.
     */
    Map<String, JsonNode> heldValues(JsonNode document, JsonNode stored, Object storedSettings) {
        ObjectNode current = writeWhole(storedSettings);
        Map<String, String> held = new HashMap<>(DocumentPlaceholders.find(stored));
        held.keySet().removeIf(pointer -> isInAComponentOfAnotherType(JsonPointer.compile(pointer), current, document));
        return DocumentPlaceholders.heldValues(document, held, current);
    }

    private ObjectNode writeWhole(Object settings) {
        ObjectNode whole = JsonNodeFactory.instance.objectNode();
        new SettingsWriter(types, source, true).writeComponent(whole, settings, "");
        return whole;
    }

    /**
     * A setting of the same name is another setting there, as it is for the secrets of {@link DocumentSecrets}.
     */
    private static boolean isInAComponentOfAnotherType(JsonPointer place, JsonNode current, JsonNode written) {
        for (JsonPointer parent = place.head(); parent != null; parent = parent.head()) {
            if (!current.at(parent).path(ComponentDocuments.TYPE).equals(written.at(parent).path(ComponentDocuments.TYPE))) {
                return true;
            }
        }
        return false;
    }

    /**
     * A placeholder that resolves to its setting's default is not in a document written from settings.
     */
    private static void addIfLeftOut(JsonPointer place, JsonNode document, JsonNode written) {
        JsonPointer leftOut = place;
        while (document.at(leftOut.head()).isMissingNode()) {
            leftOut = leftOut.head();
        }
        if (document.at(leftOut).isMissingNode() && document.at(leftOut.head()) instanceof ObjectNode) {
            ((ObjectNode) document.at(leftOut.head())).set(leftOut.last().getMatchingProperty(), written.at(leftOut).deepCopy());
        }
    }
}
