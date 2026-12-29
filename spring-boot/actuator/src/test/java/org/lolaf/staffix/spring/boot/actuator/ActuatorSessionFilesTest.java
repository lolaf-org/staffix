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
package org.lolaf.staffix.spring.boot.actuator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.spring.boot.actuator.testfixtures.TestStoreContributor;
import org.lolaf.staffix.spring.boot.spi.StaffixApplicationFactoryConstants;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Actuator gives every session its monitoring plugin, which the files of a session settings store must not suffer from.
 */
class ActuatorSessionFilesTest {

    private static final String STORE_ID = "sessions";

    @TempDir
    private Path directory;
    private ConfigurableApplicationContext application;

    @BeforeEach
    void startOnOneSession() throws IOException {
        writeSession("alpha", "PT10S");
        startTheApplication();
    }

    @AfterEach
    void stopTheApplication() {
        application.close();
    }

    private void startTheApplication() {
        application = new SpringApplicationBuilder(TestApp.class)
                .web(WebApplicationType.NONE)
                .properties("spring.config.name=none",
                        "staffix.engine.instance-id=engine",
                        "staffix.acceptors.primary.instance-id=acceptor",
                        "staffix.acceptors.primary.bind-address=localhost:0",
                        "staffix.acceptors.primary.target-sessions-settings-store-instance-ids=" + STORE_ID,
                        "staffix.sessions-settings-stores-file.instances." + STORE_ID + ".directory=" + directory)
                .run();
    }

    private void writeSession(String name, String timeout) throws IOException {
        Files.writeString(file(name), "schemaVersion: 1\n"
                + "fixSessionId:\n"
                + "  name: " + name + "\n"
                + "  senderCompID: SENDER\n"
                + "  targetCompID: TARGET\n"
                + "  fixVersion: FIX.4.4\n"
                + "fixSessionType: ACCEPTOR\n"
                + "desiredSessionState: LOGGED_OUT\n"
                + "fixMessageStoreInstanceId: messages\n"
                + "fixApplicationFactoryInstanceId: " + StaffixApplicationFactoryConstants.SPRING_FACTORY_INSTANCE_ID + "\n"
                + "fixApplicationInstanceId: fixApplication\n"
                + "logInOrOutResponseTimeout: " + timeout + "\n");
    }

    private Path file(String name) {
        return directory.resolve(name + ".yaml");
    }

    private AdminApi admin() {
        return (AdminApi) application.getBean(FixEngine.class);
    }

    private static FixSessionId id(String name) {
        return FixSessionId.of(name, FixRegularVersion.VERSION_44, "SENDER", "TARGET");
    }

    @Test
    void aRemovedSessionDoesNotComeBackAtTheNextStart() {
        admin().removeFixSessionSettings(id("alpha"), FixSession.FixSessionType.ACCEPTOR);

        assertThat(file("alpha")).doesNotExist();
        application.close();
        startTheApplication();
        assertThat(admin().getManagedFixSessionsSettings()).isEmpty();
    }

    @Test
    void aReloadLeavesTheFilesAsTheyWereEdited() throws IOException {
        writeSession("alpha", "PT20S");
        writeSession("beta", "PT20S");
        String alpha = Files.readString(file("alpha"));
        String beta = Files.readString(file("beta"));

        admin().reloadFixSessionsSettingsStore(STORE_ID, false);

        assertThat(file("alpha")).hasContent(alpha);
        assertThat(file("beta")).hasContent(beta);
        assertThat(admin().getManagedFixSessionsSettings()).hasSize(2)
                .allSatisfy(session -> assertThat(session.getFixSessionPluginsInstanceIds()).containsKey(ActuatorMonitoringManager.class));
    }

    @Test
    void aSessionAddedAtRuntimeIsMonitoredAndSavedWithoutThePlugin() {
        FixSessionSettings alpha = admin().getManagedFixSessionsSettings().get(0);

        admin().addFixSessionSettings(STORE_ID, FixSessionSettings.builder()
                .fixSessionId(id("beta"))
                .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
                .desiredSessionState(FixSessionDesiredState.LOGGED_OUT)
                .fixMessageStoreInstanceId(alpha.getFixMessageStoreInstanceId())
                .fixApplicationFactoryInstanceId(alpha.getFixApplicationFactoryInstanceId())
                .fixApplicationInstanceId(alpha.getFixApplicationInstanceId())
                .build());

        assertThat(directory).isDirectoryContaining(file -> file.toString().contains("beta"));
        assertThat(directory.toFile().listFiles((dir, name) -> name.endsWith(".yaml")))
                .allSatisfy(file -> assertThat(file).content().doesNotContain("ActuatorMonitoringManager"));
        assertThat(admin().getManagedFixSessionsSettings()).hasSize(2)
                .allSatisfy(session -> assertThat(session.getFixSessionPluginsInstanceIds()).containsKey(ActuatorMonitoringManager.class));
    }

    @Test
    void aSettingChangedAtRuntimeIsKeptAtTheNextStart() {
        FixSessionSettings alpha = admin().getManagedFixSessionsSettings().get(0);

        admin().updateFixSessionSettings(id("alpha"), alpha.toBuilder().maxMessagesResentPerRequest(7).build(), false);

        application.close();
        startTheApplication();
        assertThat(admin().getManagedFixSessionsSettings())
                .singleElement().extracting(FixSessionSettings::getMaxMessagesResentPerRequest).isEqualTo(7);
    }

    @EnableAutoConfiguration
    static class TestApp {

        @Bean
        FixApplication fixApplication() {
            return new TestFixApplication();
        }

        @Bean
        TestStoreContributor messages() {
            return new TestStoreContributor("messages");
        }
    }
}
