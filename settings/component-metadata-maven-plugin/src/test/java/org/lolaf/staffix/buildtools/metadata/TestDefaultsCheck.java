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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.staffix.buildtools.metadata.fixture.constraints.BoundedSettings;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TestDefaultsCheck {

    private final ObjectMapper json = new ObjectMapper();

    private ObjectNode schemaOf(String setting) throws IOException {
        return (ObjectNode) json.readTree("{\"properties\":{\"setting\":" + setting + "}}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\":\"integer\",\"exclusiveMinimum\":0,\"default\":1}",
            "{\"type\":\"integer\",\"x-staffix-powerOfTwo\":true,\"default\":512}",
            "{\"type\":\"string\",\"x-staffix-minimum\":\"PT0S\",\"default\":\"PT0S\"}",
            "{\"type\":\"string\",\"x-staffix-exclusiveMinimum\":\"PT0S\",\"default\":\"PT0.001S\"}",
            "{\"type\":\"integer\",\"exclusiveMinimum\":0}"
    })
    void acceptsADefaultWithinItsConstraintsAndASettingWithoutOne(String setting) throws IOException {
        assertThat(DefaultsCheck.problems(schemaOf(setting))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"type\":\"integer\",\"minimum\":2,\"default\":1}                                    | minimum",
            "{\"type\":\"integer\",\"maximum\":5,\"default\":6}                                    | maximum",
            "{\"type\":\"string\",\"pattern\":\"^(?:rw)$\",\"default\":\"r\"}                        | pattern",
            "{\"type\":\"string\",\"enum\":[\"A\"],\"default\":\"B\"}                                | enumeration",
            "{\"type\":\"integer\",\"default\":\"1\"}                                              | integer",
            "{\"type\":\"integer\",\"x-staffix-powerOfTwo\":true,\"default\":3}                     | must be a power of two",
            "{\"type\":\"string\",\"x-staffix-minimum\":\"PT0S\",\"default\":\"PT-1S\"}              | must not be negative",
            "{\"type\":\"string\",\"x-staffix-exclusiveMinimum\":\"PT0S\",\"default\":\"PT0S\"}      | must be positive"
    })
    void reportsADefaultItsSettingRefuses(String setting, String reason) throws IOException {
        assertThat(DefaultsCheck.problems(schemaOf(setting))).singleElement().asString()
                .startsWith("setting defaults to " + json.readTree(setting).get("default") + ", which its schema refuses: ")
                .contains(reason);
    }

    @Test
    void reportsTheUnsetPrimitivesOfASettingsClassItsNestedSettingsIncluded() {
        ObjectNode schema = new ComponentSchemaGenerator(new SourceIndex(List.of(Path.of("src/test/java")), true))
                .generate(new Component(BoundedSettings.class, "fixture-store"), "org.lolaf.staffix", "fixture-impl");
        ((ObjectNode) schema.at("/$defs/QueueSettings/properties/rollInterval")).put("default", "PT0S");

        assertThat(DefaultsCheck.problems(schema)).satisfiesExactly(
                threads -> assertThat(threads).startsWith("threads defaults to 0"),
                queueSize -> assertThat(queueSize).startsWith("queueSize defaults to 0"),
                queueSize -> assertThat(queueSize).startsWith("queueSize defaults to 0").endsWith("must be a power of two"),
                nested -> assertThat(nested).startsWith("QueueSettings.rollInterval defaults to \"PT0S\""));
    }

    @Test
    void aDefaultMayReferToTheDefinitions() throws IOException {
        ObjectNode schema = (ObjectNode) json.readTree("{\"properties\":{\"entries\":{\"type\":\"array\","
                + "\"items\":{\"$ref\":\"#/$defs/Entry\"},\"default\":[{\"size\":0}]}},"
                + "\"$defs\":{\"Entry\":{\"type\":\"object\",\"properties\":{\"size\":{\"type\":\"integer\",\"minimum\":1}}}}}");

        assertThat(DefaultsCheck.problems(schema)).singleElement().asString().startsWith("entries defaults to [{\"size\":0}]");
    }
}
