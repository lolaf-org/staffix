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
package org.lolaf.staffix.settings.constraints;

import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.Singular;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.Secret;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TestSettingsConstraints {

    @Test
    void validSettingsBreakNothing() {
        assertThat(SettingsConstraints.violations(valid().build())).isEmpty();
    }

    @Test
    void everyViolationIsNamedByItsPath() {
        Outer settings = valid().timeout(Duration.ZERO)
                .nested(Inner.builder().build())
                .element(Inner.builder().name("a").build()).element(Inner.builder().name(" ").build())
                .entry("key", Inner.builder().build())
                .build();

        assertThat(SettingsConstraints.violations(settings)).containsExactlyInAnyOrder(
                "timeout must be positive, got PT0S",
                "nested.name must be set",
                "elements[1].name must be set, got ' '",
                "entries.key.name must be set");
    }

    @Test
    void aSettingThatMustBeSetIsRefusedWithoutAValue() {
        assertThat(SettingsConstraints.violations(valid().timeout(null).build())).containsExactly("timeout must be set");
    }

    @Test
    void anOptionalSettingIsOnlyCheckedWhenSet() {
        assertThat(SettingsConstraints.violations(valid().size(null).build())).isEmpty();
        assertThat(SettingsConstraints.violations(valid().size(-1).build())).containsExactly("size must be positive, got -1");
    }

    @Test
    void aSecretIsNotShown() {
        assertThat(SettingsConstraints.violations(valid().password(" ").build())).containsExactly("password must be set");
    }

    @Test
    void aValueFromAPlaceholderIsNamedByIt() {
        Outer settings = valid().timeout(Duration.ZERO).size(-1)
                .element(Inner.builder().name("a").build()).element(Inner.builder().name(" ").build())
                .build();

        assertThat(SettingsConstraints.violations(settings, Map.of("/timeout", "${env:TIMEOUT}", "/size", "${env:SIZE:-1}",
                "/elements/1/name", "${NAME}"))).containsExactlyInAnyOrder(
                "timeout must be positive, got what ${env:TIMEOUT} resolves to",
                "size must be positive, got what a placeholder resolves to",
                "elements[1].name must be set, got what ${NAME} resolves to");
    }

    @Test
    void anObjectNamedByAPlaceholderIsRefusedWithoutItsName() {
        Component settings = new Component(ObjectRef.of("hunter2", String.class), null, null);

        assertThat(SettingsConstraints.unusableObjects(settings, Map.of("/ref", "${env:NAME}"), ObjectRegistry.of(Map.of("text", ""))))
                .containsExactly("ref: what ${env:NAME} resolves to is not an object it can name, which are [text]");
    }

    private static Outer.OuterBuilder valid() {
        return Outer.builder().timeout(Duration.ofSeconds(1)).password("secret");
    }

    @Test
    void anObjectIsUsableByTheNearestComponentAroundTheSettingNamingIt() {
        ObjectRef<String> ref = ObjectRef.of("text", String.class);
        Component settings = new Component(ref, new Part(ref), new OtherComponent(ref));

        assertThat(SettingsConstraints.unusableObjects(settings, ObjectRegistry.of(Map.of("text", "")))).isEmpty();
        assertThat(SettingsConstraints.unusableObjects(settings, ObjectRegistry.ofRefs(Map.of(ref.forComponents(Component.class), ""))))
                .as("a kind of component").isEmpty();
        assertThat(SettingsConstraints.unusableObjects(settings, ObjectRegistry.ofRefs(Map.of(ref.forComponents(OtherComponent.class), "",
                ObjectRef.of("usable", String.class), "", ObjectRef.of("number", Integer.class), 1)))).containsExactly(
                "ref: 'text' is registered for OtherComponent, not for Component, which can name [usable]",
                "part.ref: 'text' is registered for OtherComponent, not for Component, which can name [usable]");
    }

    @Test
    void anObjectThatIsMissingOrOfAnotherTypeIsNotUsable() {
        Component settings = new Component(ObjectRef.of("text", String.class), null, new OtherComponent(ObjectRef.of("number", String.class)));

        assertThat(SettingsConstraints.unusableObjects(settings, ObjectRegistry.of(Map.of("number", 1)))).containsExactly(
                "ref: No object is registered as 'text', the String ones are []",
                "delegate.ref: 'number' is a java.lang.Integer, not a java.lang.String");
    }

    @Builder
    static final class Outer {

        @NotNull
        @Positive
        private final Duration timeout;
        @Positive
        private final Integer size;
        @Secret
        @NotBlank
        private final String password;
        private final Inner nested;
        @Singular
        private final List<Inner> elements;
        @Singular
        private final Map<String, Inner> entries;
    }

    @Builder
    static final class Inner {

        @NotBlank
        private final String name;
    }

    @RequiredArgsConstructor
    private static class Component implements InstanceProvider<Object> {

        private final ObjectRef<String> ref;
        private final Part part;
        private final Component delegate;

        @Override
        public String getInstanceId() {
            return DEFAULT_INSTANCE_ID;
        }

        @Override
        public Object instance(ObjectRegistry objects) {
            return this;
        }
    }

    private static final class OtherComponent extends Component {

        private OtherComponent(ObjectRef<String> ref) {
            super(ref, null, null);
        }
    }

    @Builder
    static final class Part {

        private final ObjectRef<String> ref;
    }
}
