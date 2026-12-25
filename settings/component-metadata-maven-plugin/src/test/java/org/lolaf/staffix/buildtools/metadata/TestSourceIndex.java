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

import com.example.metadata.UserStoreSettings;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.buildtools.metadata.fixture.generate.StoreSettings;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestSourceIndex {

    @Test
    void readsTheJavadocOfAClassOfAnyPackage() {
        SourceIndex sources = new SourceIndex(List.of(Path.of("src/test/java")), false);

        assertThat(sources.describe(UserStoreSettings.class)).isEqualTo("A store of an application, outside staffix's packages.");
        assertThat(sources.describe(UserStoreSettings.class, "url")).isEqualTo("Where the store connects.");
    }

    @Test
    void aClassWithoutItsSourceHasNoDescription() {
        SourceIndex sources = new SourceIndex(List.of(), false);

        assertThat(sources.describe(StoreSettings.class)).isNull();
        assertThat(sources.describe(UserStoreSettings.class, "url")).isNull();
    }

    @Test
    void onlyAStaffixClassMustHaveItsSourceWhenStrict() {
        SourceIndex sources = new SourceIndex(List.of(), true);

        assertThat(sources.describe(UserStoreSettings.class)).isNull();
        assertThatThrownBy(() -> sources.describe(StoreSettings.class)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No source for " + StoreSettings.class.getName());
    }
}
