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
package org.lolaf.staffix.buildtools.metadata;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The nested classes a schema describes in its {@code $defs}: by simple name, or by full name when another class of the
 * schema has the simple one.
 */
final class Definitions {

    private final ObjectNode definitions;
    private final Map<Class<?>, String> names;
    private final String rootName;

    /**
     * @param root the class the schema itself describes, whose simple name no other takes
     */
    Definitions(Class<?> root) {
        this.definitions = JsonTypes.NODES.objectNode();
        this.names = new HashMap<>();
        this.rootName = root.getSimpleName();
    }

    /**
     * @param describe fills the definition of a class not met before
     * @return a reference to the definition of the class
     */
    ObjectNode reference(Class<?> type, Consumer<ObjectNode> describe) {
        String name = names.get(type);
        if (name == null) {
            name = isTaken(type.getSimpleName()) ? type.getName() : type.getSimpleName();
            names.put(type, name);
            describe.accept(definitions.putObject(name));
        }
        return JsonTypes.NODES.objectNode().put("$ref", "#/$defs/" + name);
    }

    private boolean isTaken(String simpleName) {
        return simpleName.equals(rootName) || definitions.has(simpleName);
    }

    void putIn(ObjectNode schema) {
        if (!definitions.isEmpty()) {
            schema.set("$defs", definitions);
        }
    }
}
