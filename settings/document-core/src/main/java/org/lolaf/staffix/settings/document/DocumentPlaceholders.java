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

import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.session.ConfigValueResolverChain;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * The {@code ${...}} placeholders of a settings document, each by the JSON pointer of its place, and the rule every store
 * follows when it saves one again: a placeholder stays while its value does, and a secret's never gives way to a plain value.
 */
@UtilityClass
public class DocumentPlaceholders {

    /**
     * @param unresolved a document as written, before its placeholders are resolved
     * @return each placeholder's expression by its JSON pointer
     */
    public static Map<String, String> find(JsonNode unresolved) {
        return Map.copyOf(findInOrder(unresolved));
    }

    private static Map<String, String> findInOrder(JsonNode unresolved) {
        Map<String, String> placeholders = new LinkedHashMap<>();
        collect(unresolved, "", placeholders);
        return placeholders;
    }

    /**
     * Gives a document the values of its placeholders, before it is bound: on the tree, so a placeholder works in a field of
     * any type.
     *
     * @param unresolved the document as written, not modified
     * @param heldValues by path, those of the placeholders not to resolve, as {@link #heldValues} gives them
     * @param source     named in the failure
     * @return a copy with every placeholder replaced
     * @throws IllegalStateException if one cannot be resolved
     */
    public static JsonNode resolve(JsonNode unresolved, ConfigValueResolverChain resolvers, Map<String, JsonNode> heldValues, String source) {
        JsonNode resolved = unresolved.deepCopy();
        findInOrder(unresolved).forEach((pointer, expression) -> {
            JsonPointer place = JsonPointer.compile(pointer);
            String path = pathOf(place, unresolved);
            JsonNode held = heldValues.get(path);
            replace(resolved, place, held == null ? TextNode.valueOf(resolvers.resolve(expression, source + " at " + path)) : held);
        });
        return resolved;
    }

    /**
     * Leaves out a pointer the document does not hold, as a field the document cannot write back, such as a parsed
     * certificate, has nothing to overlay.
     *
     * @param resolved a document, not modified
     * @return a copy with the expressions in place of the values
     */
    public static JsonNode overlay(JsonNode resolved, Map<String, String> placeholders) {
        JsonNode overlaid = resolved.deepCopy();
        placeholders.forEach((pointer, expression) -> replace(overlaid, JsonPointer.compile(pointer), TextNode.valueOf(expression)));
        return overlaid;
    }

    /**
     * As {@link #overlay}, for a document that leaves the engine: a masked secret stays masked when its expression may tell it.
     *
     * @param masked a document with {@code mask} in place of each secret, not modified
     * @return a copy with the expressions in place of the values
     */
    public static JsonNode overlayMasked(JsonNode masked, Map<String, String> placeholders, String mask) {
        Map<String, String> shown = new HashMap<>(placeholders);
        shown.entrySet().removeIf(entry -> masked.at(entry.getKey()).asText().equals(mask) && !ConfigValueResolverChain.isLoneAndWithoutDefault(entry.getValue()));
        return overlay(masked, shown);
    }

    /**
     * Finds the values of the placeholders sent back unchanged. They are not to be resolved again: a source that changed since
     * would be taken for an edit, and a value may itself look like a placeholder.
     *
     * @param sent    a document with placeholders
     * @param held    the placeholders of the document it replaces
     * @param current the document it replaces, with its values
     * @return each value by the path of its setting, such as {@code list[0].name}
     */
    public static Map<String, JsonNode> heldValues(JsonNode sent, Map<String, String> held, JsonNode current) {
        Map<String, JsonNode> values = new HashMap<>();
        held.forEach((pointer, expression) -> {
            JsonPointer place = JsonPointer.compile(pointer);
            JsonNode value = current.at(place);
            if (!value.isMissingNode() && expression.equals(sent.at(place).textValue())) {
                values.put(pathOf(place, sent), value);
            }
        });
        return values;
    }

    /**
     * Tells which placeholders to save: those given, and those held whose value did not change. One whose place is gone is
     * left out. A list may have been reordered or resized, so a value in one is looked for in all of it, but not one inside
     * an element, which cannot be matched.
     *
     * @param held    the placeholders of the document it replaces
     * @param given   the new placeholders of the document about to be saved, which may replace those held
     * @param current the document it replaces, with the values they resolved to when it was read: a source that changed
     *                since is not an edit
     * @param written the document about to be saved, with its values
     * @param isKept  tells a place whose placeholder no plain value may replace, such as a secret's
     * @param where   named in the failure
     * @return those to {@link #overlay} on what is saved
     * @throws IllegalStateException if a plain value replaces one that is kept
     */
    public static Map<String, String> keep(Map<String, String> held, Map<String, String> given, JsonNode current, JsonNode written,
                                           Predicate<JsonPointer> isKept, String where) {
        Map<String, String> kept = new HashMap<>(given);
        held.forEach((pointer, expression) ->
                placeToKeep(JsonPointer.compile(pointer), expression, given, kept.keySet(), current, written, isKept, where)
                        .ifPresent(place -> kept.put(place, expression)));
        return kept;
    }

    private static Optional<String> placeToKeep(JsonPointer place, String expression, Map<String, String> given, Set<String> taken,
                                                JsonNode current, JsonNode written, Predicate<JsonPointer> isKept, String where) {
        JsonNode value = current.at(place);
        if (written.at(place.head()).isArray() && value.isValueNode()) {
            if (holdsInTheSameList(given, place, expression)) {
                return Optional.empty();
            }
            Optional<String> found = findInItsList(place, value, written, taken);
            if (found.isPresent()) {
                return found;
            }
        }
        if (given.containsKey(place.toString()) || isInAResizedList(place, current, written) || written.at(place).isMissingNode()) {
            return Optional.empty();
        }
        if (value.asText().equals(written.at(place).asText())) {
            return Optional.of(place.toString());
        }
        if (isKept.test(place)) {
            throw refused(place, expression, written, where);
        }
        return Optional.empty();
    }

    private static IllegalStateException refused(JsonPointer place, String expression, JsonNode written, String where) {
        // neither value is named, as it may be a secret and this message reaches logs and admin clients
        return new IllegalStateException("Refusing to write " + where + ": " + pathOf(place, written) + " is configured as "
                + ConfigValueResolverChain.describe(expression) + " and the value to write differs from what it resolved to. Give another"
                + " placeholder: a plain value is refused for a secret, and in settings that still hold the placeholder.");
    }

    private static boolean holdsInTheSameList(Map<String, String> given, JsonPointer place, String expression) {
        return given.entrySet().stream().anyMatch(entry -> entry.getValue().equals(expression)
                && JsonPointer.compile(entry.getKey()).head().equals(place.head()));
    }

    private static Optional<String> findInItsList(JsonPointer place, JsonNode value, JsonNode written, Set<String> taken) {
        JsonNode elements = written.at(place.head());
        return IntStream.concat(IntStream.of(place.last().getMatchingIndex()), IntStream.range(0, elements.size()))
                .filter(i -> elements.path(i).isValueNode() && elements.path(i).asText().equals(value.asText()))
                .mapToObj(i -> place.head() + "/" + i)
                .filter(found -> !taken.contains(found))
                .findFirst();
    }

    private static boolean isInAResizedList(JsonPointer place, JsonNode current, JsonNode written) {
        if (place.matches()) {
            return false;
        }
        return current.isArray() && written.isArray() && current.size() != written.size()
                || isInAResizedList(place.tail(), child(current, place), child(written, place));
    }

    /**
     * @param place    a JSON pointer
     * @param document the document it is in
     * @return the same place as a path, such as {@code list[0].name}
     */
    public static String pathOf(JsonPointer place, JsonNode document) {
        StringBuilder path = new StringBuilder();
        JsonNode parent = document;
        for (JsonPointer rest = place; !rest.matches(); rest = rest.tail()) {
            if (parent.isArray()) {
                path.append('[').append(rest.getMatchingIndex()).append(']');
            } else {
                path.append(path.length() == 0 ? "" : ".").append(rest.getMatchingProperty());
            }
            parent = child(parent, rest);
        }
        return path.toString();
    }

    private static JsonNode child(JsonNode parent, JsonPointer place) {
        return parent.isArray() ? parent.path(place.getMatchingIndex()) : parent.path(place.getMatchingProperty());
    }

    private static void collect(JsonNode node, String pointer, Map<String, String> placeholders) {
        if (node.isTextual() && ConfigValueResolverChain.holdsPlaceholder(node.textValue())) {
            placeholders.put(pointer, node.textValue());
        } else if (node.isObject()) {
            for (Iterator<Map.Entry<String, JsonNode>> fields = node.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                collect(field.getValue(), pointer + "/" + escape(field.getKey()), placeholders);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collect(node.get(i), pointer + "/" + i, placeholders);
            }
        }
    }

    private static String escape(String key) {
        return key.replace("~", "~0").replace("/", "~1");
    }

    private static void replace(JsonNode root, JsonPointer pointer, JsonNode value) {
        if (root.at(pointer).isMissingNode()) {
            return;
        }
        JsonNode parent = root.at(pointer.head());
        if (parent instanceof ObjectNode) {
            ((ObjectNode) parent).set(pointer.last().getMatchingProperty(), value);
        } else if (parent instanceof ArrayNode) {
            ((ArrayNode) parent).set(pointer.last().getMatchingIndex(), value);
        }
    }
}
