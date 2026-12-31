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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lolaf.staffix.api.metadata.OneOf;
import org.lolaf.staffix.buildtools.metadata.fixture.constraints.BoundedProps;
import org.lolaf.staffix.buildtools.metadata.fixture.constraints.BoundedSettings;
import org.lolaf.staffix.buildtools.schema.ConstraintKeywords;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestConstraintKeywords {

    private final ObjectMapper json = new ObjectMapper();
    private final SourceIndex sources = new SourceIndex(List.of(Path.of("src/test/java")), true);
    private final ObjectNode component = new ComponentSchemaGenerator(sources)
            .generate(new Component(BoundedSettings.class, "fixture-store"), "org.lolaf.staffix", "fixture-impl");

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "threads     | {\"type\":\"integer\",\"exclusiveMinimum\":0,\"default\":0}",
            "port        | {\"type\":\"integer\",\"minimum\":0,\"maximum\":65535,\"default\":0}",
            "queueSize   | {\"type\":\"integer\",\"minimum\":2,\"x-staffix-powerOfTwo\":true,\"default\":0}",
            "blockSize   | {\"type\":\"integer\",\"multipleOf\":8,\"default\":0}",
            "unit        | {\"type\":\"string\",\"enum\":[\"MILLISECONDS\",\"SECONDS\"]}",
            "directory   | {\"type\":\"string\",\"minLength\":1,\"pattern\":\"\\\\S\"}",
            "tablePrefix | {\"type\":\"string\",\"pattern\":\"^(?:\\\\w*)$\"}",
            "endpoint    | {\"type\":\"string\",\"pattern\":\"^https?://[^\\\\s/]\\\\S*$\"}",
            "unbounded   | {\"type\":\"integer\",\"default\":0}",
    })
    void writesTheConstraintsOfASetting(String setting, String expected) throws IOException {
        assertThat(component.path("properties").path(setting)).hasToString(json.readTree(expected).toString());
    }

    @Test
    void aSettingThatCannotBeUnsetIsRequired() {
        assertThat(component.path("required")).extracting(JsonNode::asText).contains("directory").doesNotContain("tablePrefix");
    }

    @Test
    void writesTheConstraintsOfACollection() {
        assertThat(component.at("/properties/urls/minItems").asInt()).isEqualTo(1);
        assertThat(component.at("/properties/urls/items/pattern").asText()).isEqualTo("^https?://[^\\s/]\\S*$");
        assertThat(component.at("/properties/peers/minProperties").asInt()).isEqualTo(1);
    }

    @Test
    void aBoundOnADurationIsWrittenBesideItsPattern() {
        JsonNode interval = component.at("/properties/interval");

        assertThat(interval.path("x-staffix-exclusiveMinimum").asText()).isEqualTo("PT0S");
        assertThat(interval.path("format").asText()).isEqualTo("duration");
        assertThat(interval.path("pattern").asText()).isNotEmpty();
        assertThat(component.at("/properties/delay/x-staffix-minimum").asText()).isEqualTo("PT0S");
    }

    @Test
    void aSpringPropertyTakesTheConstraintsOfTheSettingItFills() {
        JsonNode properties = new SpringComponentGenerator(sources)
                .generate(BoundedProps.class, component, "org.lolaf.staffix", "fixture-spring-boot").at("/properties/properties");

        assertThat(properties.path("queue-size"))
                .hasToString("{\"type\":\"integer\",\"minimum\":2,\"x-staffix-powerOfTwo\":true}");
        assertThat(properties.path("block-size")).hasToString("{\"type\":\"integer\",\"multipleOf\":8}");
        assertThat(properties.path("unit")).hasToString("{\"type\":\"string\",\"enum\":[\"MILLISECONDS\",\"SECONDS\"]}");
        assertThat(properties.path("table-prefix").path("pattern").asText()).isEqualTo("^(?:\\w*)$");
        assertThat(properties.path("roll-interval").path("x-staffix-exclusiveMinimum").asText())
                .as("a setting nested in the component's")
                .isEqualTo("PT0S");
        assertThat(properties.path("roll-interval").path("pattern").asText())
                .as("Spring reads durations its own way")
                .isNotEqualTo(component.at("/$defs/QueueSettings/properties/rollInterval/pattern").asText());
        assertThat(properties.path("announce-interval").path("x-staffix-exclusiveMinimum").asText())
                .as("a property named otherwise than its setting declares its own")
                .isEqualTo("PT0S");
    }

    @Test
    void aSpringPropertyTakesNoConstraintThatMayNotBeItsOwn() {
        JsonNode properties = new SpringComponentGenerator(sources)
                .generate(BoundedProps.class, component, "org.lolaf.staffix", "fixture-spring-boot").at("/properties/properties");

        assertThat(properties.path("threads")).as("two settings of that name differ")
                .hasToString("{\"type\":\"integer\"}");
        assertThat(properties.path("port")).as("the setting of that name has another type")
                .hasToString("{\"type\":\"string\"}");
        assertThat(properties.path("precision")).as("the setting of that name is an enum, this one is text")
                .hasToString("{\"type\":\"string\"}");
    }

    @Test
    void aConstantTheEnumDoesNotHaveIsRefused() throws NoSuchFieldException {
        Field misspelt = MisspeltSettings.class.getDeclaredField("unit");
        ObjectNode property = json.createObjectNode();

        assertThatThrownBy(() -> ConstraintKeywords.put(property, misspelt))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("@OneOf names SECOND on ");
    }

    private static final class MisspeltSettings {

        @OneOf("SECOND")
        private TimeUnit unit;
    }
}
