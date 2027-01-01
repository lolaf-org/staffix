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

import lombok.Data;
import org.lolaf.staffix.api.metadata.ConfiguresComponent;
import org.lolaf.staffix.stores.components.jdbc.JdbcComponentsStoreSettings;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code staffix.*} properties for the JDBC components store.
 */
@ConfiguresComponent(JdbcComponentsStoreSettings.class)
@Data
@ConfigurationProperties(prefix = "staffix.components-store-jdbc")
public class JdbcComponentsStoreProps {

    /**
     * Spring bean name of the DataSource holding the fix_components table. Without it, the engine has no such store.
     */
    private String dataSourceBean;

    /**
     * Prefix on the table name, letters, digits and underscores only.
     */
    private String tablePrefix;

    /**
     * Bean names of extra ConfigValueResolver beans for the ${...} placeholders of the rows, asked after the system
     * property and environment resolvers and before Spring's own Environment.
     */
    private List<String> configValueResolverBeans = new ArrayList<>();
}
