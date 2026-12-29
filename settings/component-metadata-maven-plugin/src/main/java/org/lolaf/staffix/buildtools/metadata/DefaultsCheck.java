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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialect;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.keyword.NonValidationKeyword;
import lombok.experimental.UtilityClass;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.lolaf.staffix.buildtools.schema.ConstraintKeywords;

/**
 * Checks that every default satisfies the schema of its own setting, so a component never refuses what it is given when
 * nothing is set.
 */
@UtilityClass
class DefaultsCheck {

    private static final String DEFINITIONS = "$defs";
    private static final String DEFAULT = "default";
    /**
     * Takes the {@code x-staffix-} keywords as known: the validator logs a warning for any other.
     */
    private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDefaultDialect(
            Dialect.builder(Dialects.getDraft202012())
                    .unknownKeywordFactory((keyword, context) -> new NonValidationKeyword(keyword)).build());

    /**
     * @param schema a component's schema, or the properties of a Spring component
     * @return each default its setting would refuse, empty when there is none
     */
    static List<String> problems(ObjectNode schema) {
        JsonNode definitions = schema.path(DEFINITIONS);
        List<String> problems = new ArrayList<>(problems(schema, "", definitions));
        definitions.fields().forEachRemaining(definition ->
                problems.addAll(problems(definition.getValue(), definition.getKey() + ".", definitions)));
        return problems;
    }

    private static List<String> problems(JsonNode object, String path, JsonNode definitions) {
        List<String> problems = new ArrayList<>();
        object.path("properties").fields().forEachRemaining(property -> {
            JsonNode setting = property.getValue();
            if (setting.has(DEFAULT)) {
                refusals((ObjectNode) setting, definitions).forEach(refusal -> problems.add(path + property.getKey()
                        + " defaults to " + setting.get(DEFAULT) + ", which its schema refuses: " + refusal));
            }
        });
        return problems;
    }

    private static List<String> refusals(ObjectNode setting, JsonNode definitions) {
        JsonNode value = setting.get(DEFAULT);
        ObjectNode schema = setting.deepCopy();
        if (definitions.isObject()) {
            schema.set(DEFINITIONS, definitions);
        }
        List<String> refusals = SCHEMAS.getSchema(schema.toString())
                .validate(value.toString(), InputFormat.JSON).stream().map(Error::getMessage).collect(Collectors.toCollection(ArrayList::new));
        if (setting.has(ConstraintKeywords.DURATION_MINIMUM) && duration(value).isNegative()) {
            refusals.add("must not be negative");
        }
        if (setting.has(ConstraintKeywords.DURATION_EXCLUSIVE_MINIMUM)
                && (duration(value).isNegative() || duration(value).isZero())) {
            refusals.add("must be positive");
        }
        if (setting.has(ConstraintKeywords.POWER_OF_TWO) && (value.asLong() < 1 || Long.bitCount(value.asLong()) != 1)) {
            refusals.add("must be a power of two");
        }
        return refusals;
    }

    private static Duration duration(JsonNode value) {
        return Duration.parse(value.asText());
    }
}
