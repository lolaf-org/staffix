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
package org.lolaf.staffix.stores.components.jdbc.spring;

import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.spring.boot.spi.ComponentsStoreSettingsContributor;
import org.lolaf.staffix.spring.boot.spi.Contributions;
import org.lolaf.staffix.spring.boot.spi.SpringConfigValueResolvers;
import org.lolaf.staffix.stores.components.jdbc.JdbcComponentsStoreSettings;
import org.springframework.context.ApplicationContext;

import javax.sql.DataSource;
import java.util.Map;

/**
 * Contributes the JDBC components store to the engine being built, once its data source is configured.
 */
public class JdbcComponentsStoreContributor implements ComponentsStoreSettingsContributor {

    /**
     * The store's instance id, which the rows are keyed by. The starter's own store, filled from the properties, has the
     * default one.
     */
    public static final String INSTANCE_ID = "jdbc";

    private static final String PREFIX = "staffix.components-store-jdbc";

    private final JdbcComponentsStoreProps props;
    private final ApplicationContext context;

    public JdbcComponentsStoreContributor(JdbcComponentsStoreProps props, ApplicationContext context) {
        this.props = props;
        this.context = context;
    }

    @Override
    public void contribute(Map<String, ComponentsStoreSettings> registry) {
        if (props.getDataSourceBean() == null || props.getDataSourceBean().isBlank()) {
            if (props.getTablePrefix() != null) {
                throw new IllegalArgumentException(PREFIX + ".table-prefix is set without " + PREFIX + ".data-source-bean");
            }
            return;
        }
        JdbcComponentsStoreSettings.JdbcComponentsStoreSettingsBuilder settings = JdbcComponentsStoreSettings.builder()
                .instanceId(INSTANCE_ID)
                .dataSource(ObjectRef.of(props.getDataSourceBean(), DataSource.class))
                .configValueResolvers(SpringConfigValueResolvers.of(context, context.getEnvironment(), props.getConfigValueResolverBeans()));
        if (props.getTablePrefix() != null) {
            settings.tablePrefix(props.getTablePrefix());
        }
        Contributions.add(registry, INSTANCE_ID, settings.build(), PREFIX);
    }
}
