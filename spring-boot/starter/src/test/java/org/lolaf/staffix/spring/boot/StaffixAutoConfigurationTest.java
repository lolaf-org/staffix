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
package org.lolaf.staffix.spring.boot;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.FixAcceptor;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixInitiator;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.AlertEvent;
import org.lolaf.staffix.api.alerting.ProbeId;
import org.lolaf.staffix.api.alerting.FixAlertsPublisher;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionProbeScope;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.spring.boot.spi.FixAlertsPublisherSettingsContributor;
import org.lolaf.staffix.spring.boot.spi.FixMessagesStoreSettingsContributor;
import org.lolaf.staffix.spring.boot.spi.MessagesPipelineSettingsContributor;
import org.lolaf.staffix.spring.boot.spi.StaffixApplicationFactoryConstants;
import org.lolaf.staffix.spring.boot.testfixtures.CountingSingleThreadExecutor;
import org.lolaf.staffix.spring.boot.testfixtures.TestAlertsPublisherContributor;
import org.lolaf.staffix.spring.boot.testfixtures.TestLoggerContributor;
import org.lolaf.staffix.spring.boot.testfixtures.TestSessionsSettingsStoreContributor;
import org.lolaf.staffix.spring.boot.testfixtures.TestStoreContributor;
import org.lolaf.staffix.tests.TestingFixAlertsPublisherSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.pipeline.async.AsyncQueueSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = StaffixAutoConfigurationTest.TestApp.class)
class StaffixAutoConfigurationTest {

    private static final FixSessionId ACCEPTOR_SESSION_ID =
            FixSessionId.of("acceptor-1", FixRegularVersion.VERSION_44, "ACCEPTOR", "INITIATOR_1");
    private static final FixSessionId INITIATOR_SESSION_ID =
            FixSessionId.of("test", FixRegularVersion.VERSION_44, "INITIATOR_1", "ACCEPTOR");
    private static final FixSessionId BACKUP_SESSION_ID =
            FixSessionId.of("backup", FixRegularVersion.VERSION_44, "INITIATOR_1_DR", "ACCEPTOR_DR");
    /**
     * An acceptor session whose counterparty is never started, so the engine holds one session that stays down for
     * the whole run.
     */
    private static final FixSessionId NEVER_CONNECTED_SESSION_ID =
            FixSessionId.of("acceptor-2", FixRegularVersion.VERSION_44, "ACCEPTOR", "INITIATOR_2");
    /**
     * Never connected either, with a short session down delay so it raises an alert during the run.
     */
    private static final FixSessionId ALERTING_SESSION_ID =
            FixSessionId.of("acceptor-3", FixRegularVersion.VERSION_44, "ACCEPTOR", "INITIATOR_3");

    @Autowired
    private FixEngine fixEngine;

    @Autowired
    @Qualifier("fixAcceptor-primary")
    private FixAcceptor acceptor;

    @Autowired
    @Qualifier("fixInitiator-primary")
    private FixInitiator initiator;

    @Autowired
    @Qualifier("acceptorApp")
    private TestFixApplication acceptorApp;

    @Autowired
    @Qualifier("initiatorApp")
    private TestFixApplication initiatorApp;

    @Autowired
    private List<FixMessagesStoreSettingsContributor> storeContributors;

    @Autowired
    private CountingSingleThreadExecutor offlineSessionsExecutor;

    @Autowired
    private TestAlertsPublisherContributor alertsPublisherContributor;

    @Autowired
    private AsyncQueues asyncQueues;

    @Autowired
    private ObjectsRecordingSettings objectsRecordingSettings;

    @Test
    void initiatorLogsOnToAcceptor() {
        assertThat(fixEngine).isNotNull();
        assertThat(acceptor).isNotNull();
        assertThat(initiator).isNotNull();

        Awaitility.await().atMost(Duration.ofSeconds(10))
                .until(() -> initiator.isConnected()
                        && initiatorApp.getLogonCount().get() >= 1
                        && acceptorApp.getLogonCount().get() >= 1);

        assertThat(acceptor.getConnectedSessions()).hasSize(1);
    }

    @Test
    void initiatorHasTheTargetsFromItsProperties() {
        assertThat(initiator.getFixSessionIds()).containsExactly(INITIATOR_SESSION_ID, BACKUP_SESSION_ID);
    }

    /**
     * The engine runs the work of a session that has no connection on the executor the application named in
     * {@code staffix.engine.disconnected-sessions-executor-bean}, rather than on a thread of its own.
     */
    @Test
    void disconnectedSessionWorkRunsOnTheConfiguredExecutor() {
        FixSession offLineSession = fixEngine.getFixSessionRegistry().find(NEVER_CONNECTED_SESSION_ID)
                .orElseThrow(() -> new AssertionError(NEVER_CONNECTED_SESSION_ID + " is not in the FixSessionRegistry"));
        assertThat(offLineSession.isConnected()).isFalse();

        offLineSession.logout("a session with no connection logs out on its owner");

        Awaitility.await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(offlineSessionsExecutor.getExecutedTasksCount()).isPositive());
    }

    @Test
    void aContributedAlertsPublisherReceivesTheSessionsAlerts() {
        Awaitility.await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(alertsPublisherContributor.getSettings().getEvents())
                        .anySatisfy(event -> {
                            assertThat(event.getProbeId()).isEqualTo(ProbeId.of(FixSessionProbeScope.of(ALERTING_SESSION_ID), "session-down"));
                            assertThat(event.getType()).isEqualTo(AlertEvent.Type.RAISED);
                        }));
    }

    @Test
    void higherOrderContributorOverwritesEarlierEntry() {
        Map<String, FixMessagesStoreSettings> registry = new LinkedHashMap<>();
        storeContributors.stream()
                .sorted(Comparator.comparingInt(FixMessagesStoreSettingsContributor::order))
                .forEach(c -> c.contribute(registry));

        assertThat(registry).containsKey("OVERWRITTEN");
        FixMessagesStoreSettings entry = registry.get("OVERWRITTEN");
        assertThat(entry).isInstanceOf(TestingFixMessagesStoreSettings.class);
        assertThat(entry.getInstanceId()).isEqualTo("OVERWRITTEN");
    }

    @Test
    void aContributedPipelineCarriesTheSessionsNamingIt() {
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> initiatorApp.getLogonCount().get() >= 1);

        try (var queues = Files.list(asyncQueues.directory)) {
            assertThat(queues).isNotEmpty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void aContributedComponentFindsTheBeansItsSettingsName() {
        ObjectRef<CountingSingleThreadExecutor> executor = ObjectRef.of("offlineSessionsExecutor", CountingSingleThreadExecutor.class);

        assertThat(objectsRecordingSettings.objects.get(executor)).isSameAs(offlineSessionsExecutor);
    }

    static final class ObjectsRecordingSettings implements FixAlertsPublisherSettings {
        private volatile ObjectRegistry objects;

        @Override
        public String getInstanceId() {
            return "OBJECTS-RECORDING";
        }

        @Override
        public FixAlertsPublisher instance(ObjectRegistry objects) {
            this.objects = objects;
            return TestingFixAlertsPublisherSettings.builder().instanceId(getInstanceId()).build().instance(objects);
        }
    }

    static final class AsyncQueues {
        private final Path directory;

        AsyncQueues() {
            try {
                this.directory = Files.createTempDirectory(Path.of("target"), "async-pipeline-queues");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @SpringBootApplication
    static class TestApp {

        public static void main(String[] args) {
            new SpringApplicationBuilder(TestApp.class).run(args);
        }

        @Bean
        FixApplication acceptorApp() {
            return new TestFixApplication();
        }

        @Bean
        FixApplication initiatorApp() {
            return new TestFixApplication();
        }

        @Bean
        CountingSingleThreadExecutor offlineSessionsExecutor() {
            return new CountingSingleThreadExecutor();
        }

        @Bean
        TestStoreContributor acceptorStore() {
            return new TestStoreContributor("ACCEPTOR");
        }

        @Bean
        TestStoreContributor initiatorStore() {
            return new TestStoreContributor("INITIATOR");
        }

        @Bean
        TestStoreContributor baseOverwritableStore() {
            return new TestStoreContributor("OVERWRITTEN", 0);
        }

        @Bean
        FixMessagesStoreSettingsContributor wrapperContributor() {
            return new FixMessagesStoreSettingsContributor() {
                @Override
                public int order() {
                    return 10;
                }

                @Override
                public void contribute(Map<String, FixMessagesStoreSettings> registry) {
                    registry.put("OVERWRITTEN", TestingFixMessagesStoreSettings.builder()
                            .instanceId("OVERWRITTEN")
                            .testingFixSessionMessagesStore(new TestingFixSessionMessagesStore())
                            .build());
                }
            };
        }

        @Bean
        AsyncQueues asyncQueues() {
            return new AsyncQueues();
        }

        @Bean
        MessagesPipelineSettingsContributor asyncPipeline(AsyncQueues queues) {
            return registry -> registry.put("ASYNC", AsyncMessagesPipelineSettings.builder()
                    .instanceId("ASYNC")
                    .queue(AsyncQueueSettings.builder().directory(queues.directory.toString()).build())
                    .build());
        }

        @Bean
        TestLoggerContributor acceptorLogger() {
            return new TestLoggerContributor("ACCEPTOR");
        }

        @Bean
        TestLoggerContributor initiatorLogger() {
            return new TestLoggerContributor("INITIATOR");
        }

        @Bean
        TestAlertsPublisherContributor alertsPublisher() {
            return new TestAlertsPublisherContributor(FixAlertsPublisherSettings.DEFAULT_INSTANCE_ID);
        }

        @Bean
        ObjectsRecordingSettings objectsRecordingSettings() {
            return new ObjectsRecordingSettings();
        }

        @Bean
        FixAlertsPublisherSettingsContributor objectsRecordingPublisher(ObjectsRecordingSettings settings) {
            return registry -> registry.put(settings.getInstanceId(), settings);
        }

        @Bean
        TestSessionsSettingsStoreContributor sessionsStoreContributor() {
            FixSessionSettings acceptorSession = FixSessionSettings.builder()
                    .fixSessionId(ACCEPTOR_SESSION_ID)
                    .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
                    .fixMessageStoreInstanceId("ACCEPTOR")
                    .fixMessageLoggerInstanceId("ACCEPTOR")
                    .fixApplicationFactoryInstanceId(StaffixApplicationFactoryConstants.SPRING_FACTORY_INSTANCE_ID)
                    .fixApplicationInstanceId("acceptorApp")
                    .resetSeqNumOnLogon(true)
                    .build();
            FixSessionSettings initiatorSession = FixSessionSettings.builder()
                    .fixSessionId(INITIATOR_SESSION_ID)
                    .fixSessionType(FixSession.FixSessionType.INITIATOR)
                    .fixMessageStoreInstanceId("INITIATOR")
                    .fixMessageLoggerInstanceId("INITIATOR")
                    .fixMessagesPipelineInstanceId("ASYNC")
                    .fixApplicationFactoryInstanceId(StaffixApplicationFactoryConstants.SPRING_FACTORY_INSTANCE_ID)
                    .fixApplicationInstanceId("initiatorApp")
                    .resetSeqNumOnLogon(true)
                    .build();
            FixSessionSettings neverConnectedSession = FixSessionSettings.builder()
                    .fixSessionId(NEVER_CONNECTED_SESSION_ID)
                    .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
                    .fixMessageStoreInstanceId("ACCEPTOR")
                    .fixMessageLoggerInstanceId("ACCEPTOR")
                    .fixApplicationFactoryInstanceId(StaffixApplicationFactoryConstants.SPRING_FACTORY_INSTANCE_ID)
                    .fixApplicationInstanceId("acceptorApp")
                    .resetSeqNumOnLogon(true)
                    .build();
            FixSessionSettings alertingSession = neverConnectedSession.toBuilder()
                    .fixSessionId(ALERTING_SESSION_ID)
                    .sessionDownAlertDelay(Duration.ofSeconds(1))
                    .build();
            return new TestSessionsSettingsStoreContributor("ACCEPTOR",
                    List.of(acceptorSession, initiatorSession, neverConnectedSession, alertingSession));
        }
    }
}
