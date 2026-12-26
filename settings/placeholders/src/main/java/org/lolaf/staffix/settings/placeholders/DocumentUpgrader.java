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
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.Consumer;

/**
 * Brings the documents of one format from an earlier schema version to the current one, so whatever reads them only knows
 * the current shape.
 */
public final class DocumentUpgrader {

    /**
     * The field a document gives its version in.
     */
    public static final String SCHEMA_VERSION = "schemaVersion";

    private final int currentVersion;
    private final List<Consumer<ObjectNode>> upgrades;

    /**
     * @param upgrades the one at index {@code i} upgrades a document of version {@code i + 1} to version {@code i + 2}, in
     *                 place
     * @throws IllegalArgumentException when a version before the current one has no upgrade
     */
    public DocumentUpgrader(int currentVersion, List<Consumer<ObjectNode>> upgrades) {
        if (upgrades.size() != currentVersion - 1) {
            throw new IllegalArgumentException("Version " + currentVersion + " needs " + (currentVersion - 1) + " upgrades, got "
                    + upgrades.size());
        }
        this.currentVersion = currentVersion;
        this.upgrades = List.copyOf(upgrades);
    }

    /**
     * @param document the document as parsed, which is not modified
     * @param source   where it came from, named in the error
     * @return the document at the current version: itself when already there, otherwise an upgraded copy
     * @throws IllegalArgumentException when the document has no schema version, or one this staffix cannot read
     */
    public JsonNode upgrade(JsonNode document, String source) {
        int version = schemaVersion(document, source);
        if (version == currentVersion) {
            return document;
        }
        ObjectNode upgraded = document.deepCopy();
        upgrades.subList(version - 1, upgrades.size()).forEach(upgrade -> upgrade.accept(upgraded));
        return upgraded.put(SCHEMA_VERSION, currentVersion);
    }

    private int schemaVersion(JsonNode document, String source) {
        JsonNode version = document.path(SCHEMA_VERSION);
        if (version.isMissingNode() || version.isNull()) {
            throw new IllegalArgumentException(source + " has no " + SCHEMA_VERSION + "; a document written for this"
                    + " staffix declares " + SCHEMA_VERSION + ": " + currentVersion);
        }
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() < 1) {
            throw new IllegalArgumentException(source + " has " + SCHEMA_VERSION + " " + version
                    + ", which is not a schema version: expected a positive integer");
        }
        if (version.intValue() > currentVersion) {
            throw new IllegalArgumentException(source + " is of " + SCHEMA_VERSION + " " + version.intValue()
                    + ", but this staffix reads up to " + currentVersion + ": it was written by a newer staffix");
        }
        return version.intValue();
    }
}
