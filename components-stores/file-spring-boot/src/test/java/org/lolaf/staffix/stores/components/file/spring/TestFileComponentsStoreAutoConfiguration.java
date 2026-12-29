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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.spring.boot.StaffixAutoConfiguration;
import org.lolaf.staffix.spring.boot.spi.FixMessagesStoreSettingsContributor;
import org.lolaf.staffix.spring.boot.spi.FixSessionsSettingsStoreSettingsContributor;
import org.lolaf.staffix.stores.messages.jdbc.JdbcMessageStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TestFileComponentsStoreAutoConfiguration {

    @TempDir
    private Path directory;

    private final ApplicationContextRunner application = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(StaffixAutoConfiguration.class, FileComponentsStoreAutoConfiguration.class))
            .withUserConfiguration(Application.class);

    private static List<Object> messagesStores(FixEngine engine) {
        return ((AdminApi) engine).getComponentsSettings().stream()
                .filter(settings -> settings instanceof MemoryMessageStoreSettings || settings instanceof JdbcMessageStoreSettings)
                .map(Object.class::cast)
                .toList();
    }

    @Test
    void theComponentsOfTheFilesJoinThoseOfTheProperties() throws IOException {
        Files.writeString(directory.resolve("orders.yaml"),
                "schemaVersion: 1\ntype: JdbcMessageStoreSettings\ninstanceId: orders\ndataSource: ordersDb\ntablePrefix: ${orders.prefix}\n");

        application.withPropertyValues("staffix.components-store-file.directory=" + directory, "orders.prefix=eu_").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(messagesStores(context.getBean(FixEngine.class))).hasSize(2)
                    .last().isInstanceOfSatisfying(JdbcMessageStoreSettings.class, store -> {
                        assertThat(store.getInstanceId()).isEqualTo("orders");
                        assertThat(store.getTablePrefix()).isEqualTo("eu_");
                    });
        });
    }

    @Test
    void withoutADirectoryThereIsNoStore() {
        application.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(messagesStores(context.getBean(FixEngine.class))).hasSize(1);
        });
    }

    @Test
    void aFileThatCannotBeUsedStopsTheApplication() throws IOException {
        Path file = Files.writeString(directory.resolve("orders.yaml"), "schemaVersion: 1\ntype: Unknown\n");

        application.withPropertyValues("staffix.components-store-file.directory=" + directory).run(context ->
                assertThat(context).getFailure().hasStackTraceContaining(file + ": no component of type 'Unknown'"));
    }

    @Configuration(proxyBeanMethods = false)
    static class Application {

        @Bean
        FixMessagesStoreSettingsContributor messagesStore() {
            return registry -> registry.put("memory", MemoryMessageStoreSettings.builder().instanceId("memory").build());
        }

        @Bean
        FixSessionsSettingsStoreSettingsContributor sessionsSettingsStore() {
            return registry -> registry.put("default", MemorySessionsSettingsStoreSettings.builder().build());
        }

        @Bean
        DataSource ordersDb() {
            return mock(DataSource.class);
        }
    }
}
