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
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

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
    void completesAReferenceWithWhatWasSaidWhenItsObjectWasRegistered() {
        ObjectRegistry objects = ObjectRegistry.ofRefs(Map.of(GREETING.describedAs("Says hello").forComponents(FixMessagesStoreSettings.class), "hello"));

        ObjectRef<CharSequence> described = objects.orElse(ObjectRegistry.of(Map.of("other", "text"))).describe(GREETING);

        assertThat(described).isEqualTo(GREETING);
        assertThat(described.getDescription()).isEqualTo("Says hello");
        assertThat(described.getComponents()).containsExactly(FixMessagesStoreSettings.class);
        assertThat(objects.describe(ObjectRef.of("other", String.class)).getDescription()).isNull();
    }

    @Test
    void aSecondRegistryDescribesItsOwnObjects() {
        ObjectRegistry both = ObjectRegistry.of(Map.of("greeting", "first")).orElse(ObjectRegistry.ofRefs(Map.of(
                GREETING.describedAs("hidden"), "second", ObjectRef.of("other", String.class).describedAs("Another"), "text")));

        assertThat(both.describe(GREETING).getDescription()).isNull();
        assertThat(both.describe(ObjectRef.of("other", String.class)).getDescription()).isEqualTo("Another");
    }

    @Test
    void anObjectIsForTheComponentsOfItsTargetsOrForAllWithoutOne() {
        ObjectRef<CharSequence> several = GREETING.forComponents(FixMessagesStoreSettings.class, FixAlertsPublisherSettings.class);

        assertThat(GREETING.isFor(FixMessagesLoggerSettings.class)).isTrue();
        assertThat(several.isFor(StoreSettings.class)).as("a target may be a kind of component").isTrue();
        assertThat(several.isFor(FixAlertsPublisherSettings.class)).isTrue();
        assertThat(several.isFor(FixMessagesLoggerSettings.class)).isFalse();
        assertThat(GREETING.forComponents(StoreSettings.class).isFor(FixMessagesStoreSettings.class)).as("another store").isFalse();
    }

    @Test
    void aTargetMustBeTheSettingsOfAComponent() {
        assertThatThrownBy(() -> GREETING.forComponents(FixMessagesStoreSettings.class, String.class)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("'greeting' cannot be for java.lang.String, which is not the settings class of a component");
    }

    @Test
    void listsWhatAComponentMayNameInOrder() {
        ObjectRegistry objects = ObjectRegistry.ofRefs(Map.of(
                ObjectRef.of("c", String.class).forComponents(FixMessagesStoreSettings.class), "text",
                ObjectRef.of("b", String.class).describedAs("For all"), "text",
                ObjectRef.of("a", String.class).forComponents(FixMessagesLoggerSettings.class), "text",
                ObjectRef.of("number", Integer.class), 1));

        assertThat(objects.getRefs(CharSequence.class, StoreSettings.class))
                .extracting(ObjectRef::getName, ObjectRef::getDescription).containsExactly(tuple("b", "For all"), tuple("c", null));
    }

    @Test
    void twoReferencesCannotShareAName() {
        Map<ObjectRef<?>, Object> sameName = Map.of(GREETING, "hello", ObjectRef.of("greeting", Integer.class), 1);

        assertThatThrownBy(() -> ObjectRegistry.ofRefs(sameName)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Two objects are registered as 'greeting'");
    }

    @Test
    void aNameMustNotBeBlank() {
        assertThatThrownBy(() -> ObjectRef.of(" ", String.class)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The name of a String must not be blank");
    }

    private interface StoreSettings extends FixMessagesStoreSettings {
    }
}
