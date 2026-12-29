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
package org.lolaf.staffix.stores.messages.jdbc.spring;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.stores.messages.jdbc.JdbcMessageStoreSettings;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TestJdbcMessagesStoreAutoConfiguration {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JdbcMessagesStoreAutoConfiguration.class))
            .withBean("dataSource", DataSource.class, () -> mock(DataSource.class));

    @Test
    void bindsTheResourceCheckIntervalAndTheAlertClearDelay() {
        runner.withPropertyValues("staffix.messages-stores-jdbc.instances.MAIN.data-source-bean=dataSource",
                        "staffix.messages-stores-jdbc.instances.MAIN.resource-check-interval=2s",
                        "staffix.messages-stores-jdbc.instances.MAIN.alert-clear-delay=1m")
                .run(context -> {
                    FixMessagesStoreSettings settings = contribute(context.getBean(JdbcMessagesStoreContributor.class));

                    assertThat(settings.getResourceCheckInterval()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(settings.getAlertClearDelay()).isEqualTo(Duration.ofMinutes(1));
                });
    }

    @Test
    void defaultsTheResourceCheckIntervalAndTheAlertClearDelay() {
        runner.withPropertyValues("staffix.messages-stores-jdbc.instances.MAIN.data-source-bean=dataSource")
                .run(context -> {
                    FixMessagesStoreSettings settings = contribute(context.getBean(JdbcMessagesStoreContributor.class));

                    assertThat(settings.getResourceCheckInterval()).isEqualTo(FixMessagesStoreSettings.DEFAULT_RESOURCE_CHECK_INTERVAL);
                    assertThat(settings.getAlertClearDelay()).isEqualTo(FixMessagesStoreSettings.DEFAULT_ALERT_CLEAR_DELAY);
                });
    }

    @Test
    void namesTheDataSourceBean() {
        runner.withPropertyValues("staffix.messages-stores-jdbc.instances.MAIN.data-source-bean=dataSource")
                .run(context -> assertThat(((JdbcMessageStoreSettings) contribute(context.getBean(JdbcMessagesStoreContributor.class))).getDataSource())
                        .isEqualTo(ObjectRef.of("dataSource", DataSource.class)));
    }

    private static FixMessagesStoreSettings contribute(JdbcMessagesStoreContributor contributor) {
        Map<String, FixMessagesStoreSettings> registry = new HashMap<>();
        contributor.contribute(registry);
        return registry.get("MAIN");
    }
}
