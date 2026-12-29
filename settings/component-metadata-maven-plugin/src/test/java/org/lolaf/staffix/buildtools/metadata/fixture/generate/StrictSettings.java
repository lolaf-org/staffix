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
package org.lolaf.staffix.buildtools.metadata.fixture.generate;

import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.metadata.Secret;

import java.util.Set;

@NullMarked
@Getter
@Builder
public class StrictSettings implements PluginSettings<String> {

    @NonNull
    private final String endpoint;

    @Builder.Default
    private final int retries = 3;

    @Secret
    private final @Nullable String token;

    @Override
    public Set<Class<?>> getPluginTypes() {
        return Set.of(String.class);
    }
}
