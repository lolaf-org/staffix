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
import lombok.Singular;
import org.junit.jupiter.api.Test;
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

    private static Outer.OuterBuilder valid() {
        return Outer.builder().timeout(Duration.ofSeconds(1)).password("secret");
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
}
