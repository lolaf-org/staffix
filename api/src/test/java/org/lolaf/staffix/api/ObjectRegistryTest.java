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
package org.lolaf.staffix.api;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ObjectRegistryTest {

    private static final ObjectRef<CharSequence> GREETING = ObjectRef.of("greeting", CharSequence.class);

    @Test
    void getsAnObjectOfASubtype() {
        assertThat(ObjectRegistry.of(Map.of("greeting", "hello")).get(GREETING)).isEqualTo("hello");
    }

    @Test
    void refusesANameThatIsNotRegisteredAndListsTheOnesOfItsType() {
        ObjectRegistry objects = ObjectRegistry.of(Map.of("b", "text", "a", "text", "number", 1));

        assertThatThrownBy(() -> objects.get(GREETING)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No object is registered as 'greeting', the CharSequence ones are [a, b]");
    }

    @Test
    void refusesAnObjectOfAnotherType() {
        ObjectRegistry objects = ObjectRegistry.of(Map.of("greeting", 1));

        assertThatThrownBy(() -> objects.get(GREETING)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'greeting' is a java.lang.Integer, not a java.lang.CharSequence");
    }

    @Test
    void anOptionalSettingMayBeUnsetButNotNameAMissingObject() {
        assertThat(ObjectRegistry.empty().getOptional(null)).isEmpty();
        assertThat(ObjectRegistry.of(Map.of("greeting", "hello")).getOptional(GREETING)).contains("hello");
        assertThatThrownBy(() -> ObjectRegistry.empty().getOptional(GREETING)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void asksTheSecondRegistryForWhatTheFirstDoesNotHold() {
        ObjectRegistry both = ObjectRegistry.of(Map.of("greeting", "first", "shared", 1))
                .orElse(ObjectRegistry.of(Map.of("greeting", "second", "shared", "hidden", "other", "text")));

        assertThat(both.get(GREETING)).isEqualTo("first");
        assertThat(both.find("other")).contains("text");
        assertThat(both.getNames(String.class)).containsExactlyInAnyOrder("greeting", "other");
    }

    @Test
    void aNameMustNotBeBlank() {
        assertThatThrownBy(() -> ObjectRef.of(" ", String.class)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The name of a String must not be blank");
    }
}
