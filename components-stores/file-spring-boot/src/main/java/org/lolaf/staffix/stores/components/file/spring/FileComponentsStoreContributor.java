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
package org.lolaf.staffix.stores.components.file.spring;

import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.spring.boot.spi.ComponentsStoreSettingsContributor;
import org.lolaf.staffix.spring.boot.spi.SpringConfigValueResolvers;
import org.lolaf.staffix.stores.components.file.FileComponentsStoreSettings;
import org.springframework.context.ApplicationContext;

import java.io.File;
import java.util.Map;

/**
 * Contributes the YAML components store to the engine being built, once its directory is configured.
 */
public class FileComponentsStoreContributor implements ComponentsStoreSettingsContributor {

    /**
     * The store's instance id. The starter's own store, filled from the properties, has the default one.
     */
    public static final String INSTANCE_ID = "file";

    private final FileComponentsStoreProps props;
    private final ApplicationContext context;

    public FileComponentsStoreContributor(FileComponentsStoreProps props, ApplicationContext context) {
        this.props = props;
        this.context = context;
    }

    @Override
    public void contribute(Map<String, ComponentsStoreSettings> registry) {
        if (props.getDirectory() == null || props.getDirectory().isBlank()) {
            return;
        }
        FileComponentsStoreSettings settings = FileComponentsStoreSettings.builder()
                .instanceId(INSTANCE_ID)
                .directory(new File(props.getDirectory()))
                .configValueResolvers(SpringConfigValueResolvers.of(context, context.getEnvironment(), props.getConfigValueResolverBeans()))
                .build();
        if (registry.putIfAbsent(INSTANCE_ID, settings) != null) {
            throw new IllegalStateException("staffix.components-store-file collides with another components store"
                    + " contributor for the key " + INSTANCE_ID);
        }
    }
}
