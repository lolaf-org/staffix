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
package org.lolaf.staffix.stores.components.file;

import lombok.Builder;
import lombok.Getter;
import lombok.Singular;
import org.jspecify.annotations.NullMarked;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.session.ConfigValueResolver;

import java.io.File;
import java.util.List;

/**
 * Where the YAML files of the components are.
 */
@NullMarked
@Getter
@Builder(toBuilder = true)
public class FileComponentsStoreSettings implements ComponentsStoreSettings {

    /**
     * Names this store, when an engine has several.
     */
    @Builder.Default
    private final String instanceId = DEFAULT_INSTANCE_ID;
    /**
     * The directory of the YAML files, one per component. Created by the first component saved when it does not exist.
     */
    @NotNull
    private final File directory;
    /**
     * Resolve the {@code ${...}} placeholders of the files, asked in the order given. None uses the default ones, which
     * read system properties and environment variables.
     */
    @Singular
    private final List<ConfigValueResolver> configValueResolvers;
}
