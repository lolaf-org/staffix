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
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.experimental.UtilityClass;

import java.util.List;
import java.util.function.Consumer;

import static org.lolaf.staffix.components.document.ComponentDocuments.CURRENT_SCHEMA_VERSION;
import static org.lolaf.staffix.components.document.ComponentDocuments.SCHEMA_VERSION;

/**
 * Brings a document of an earlier schema version to the current one, so the rest of the package only knows the current
 * settings.
 */
@UtilityClass
class ComponentDocumentUpgrader {

    /**
     * Index {@code i} upgrades a document of version {@code i + 1} to version {@code i + 2}, in place. The version is
     * shared by every component, so an upgrade checks the {@code type}, also of the components nested in the document.
     */
    static final List<Consumer<ObjectNode>> UPGRADES = List.of();

    /**
     * @param source where the document came from, named in the error
     * @return the document at the current version: itself when already there, otherwise an upgraded copy
     * @throws IllegalArgumentException when the document has no schema version, or one this staffix cannot read
     */
    static JsonNode upgrade(JsonNode document, String source) {
        int version = schemaVersion(document, source);
        if (version == CURRENT_SCHEMA_VERSION) {
            return document;
        }
        ObjectNode upgraded = document.deepCopy();
        UPGRADES.subList(version - 1, UPGRADES.size()).forEach(upgrade -> upgrade.accept(upgraded));
        return upgraded.put(SCHEMA_VERSION, CURRENT_SCHEMA_VERSION);
    }

    private static int schemaVersion(JsonNode document, String source) {
        JsonNode version = document.path(SCHEMA_VERSION);
        if (version.isMissingNode() || version.isNull()) {
            throw new IllegalArgumentException(source + ": " + SCHEMA_VERSION + " is required, " + CURRENT_SCHEMA_VERSION
                    + " for a document written for this staffix");
        }
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() < 1) {
            throw new IllegalArgumentException(source + ": " + SCHEMA_VERSION + " must be a positive integer, got " + version);
        }
        if (version.intValue() > CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException(source + ": " + SCHEMA_VERSION + " is " + version + ", but this staffix reads up to "
                    + CURRENT_SCHEMA_VERSION + ": the document was written for a newer staffix");
        }
        return version.intValue();
    }
}
