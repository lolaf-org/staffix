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
package org.lolaf.staffix.stores.sessions.memory.spring;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.stores.sessions.memory.FixSessionSettingsDefaults;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

class TestMemorySessionsSettingsStoreAutoConfiguration {

    private static final String STORE = "staffix.sessions-settings-stores-memory.instances.MAIN.";
    private static final String[] DECLARED_SESSION = {
            STORE + "sessions[0].type=ACCEPTOR",
            STORE + "sessions[0].fix-session-id.name=declared",
            STORE + "sessions[0].fix-session-id.fix-version=FIX.4.4",
            STORE + "sessions[0].fix-session-id.sender-comp-id=US",
            STORE + "sessions[0].fix-session-id.target-comp-id=ALPHA"};

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MemorySessionsSettingsStoreAutoConfiguration.class));

    @Test
    void theDefaultsOfTheStoreAreABeanItsSettingsName() {
        runner.withPropertyValues(STORE + "defaults.fix-message-store-instance-id=shared").run(context -> {
            ObjectRef<FixSessionSettingsDefaults> ref = contribute(context.getBean(MemorySessionsSettingsStoreContributor.class)).getDefaultFixSessionSettings();

            assertThat(ref).isEqualTo(ObjectRef.of(STORE + "defaults", FixSessionSettingsDefaults.class));
            FixSessionSettings session = FixSessionSettings.builder().fixSessionType(FixSessionType.ACCEPTOR)
                    .fixSessionId(FixSessionId.of("trading", FixRegularVersion.VERSION_44, "US", "ALPHA")).build();
            assertThat(context.getBean(ref.getName(), FixSessionSettingsDefaults.class).apply(session, session.toBuilder()).build()
                    .getFixMessageStoreInstanceId()).isEqualTo("shared");
        });
    }

    @Test
    void aStoreWithoutDefaultsNamesNone() {
        runner.withPropertyValues(STORE + "sessions=").run(context -> {
            assertThat(contribute(context.getBean(MemorySessionsSettingsStoreContributor.class)).getDefaultFixSessionSettings()).isNull();
            assertThat(context).doesNotHaveBean(FixSessionSettingsDefaults.class);
        });
    }

    @Test
    void whatASessionSetsItselfWinsOverTheDefaults() {
        runner.withPropertyValues(DECLARED_SESSION).withPropertyValues(
                STORE + "defaults.fix-message-store-instance-id=shared",
                STORE + "defaults.fix-message-logger-instance-id=shared",
                STORE + "defaults.enabled-logon-next-expected-msg-seq-num=false",
                STORE + "defaults.allowed-addresses=10.0.0.1",
                STORE + "sessions[0].fix-message-store-instance-id=own",
                STORE + "sessions[0].enabled-logon-next-expected-msg-seq-num=true",
                STORE + "sessions[0].allowed-addresses=10.0.0.2").run(context -> {
            FixSessionSettings session = onlySession(store(context));

            assertThat(session.getFixMessageStoreInstanceId()).isEqualTo("own");
            assertThat(session.getFixMessageLoggerInstanceId()).isEqualTo("shared");
            assertThat(session.isEnabledLogonNextExpectedMsgSeqNum()).as("the engine's own default, set by the session").isTrue();
            assertThat(session.getAllowedAddresses()).extracting(InetAddress::getHostAddress).containsExactlyInAnyOrder("10.0.0.1", "10.0.0.2");
        });
    }

    @Test
    void defaultsLeaveTheLogonOptionsOfASessionOn() {
        runner.withPropertyValues(DECLARED_SESSION).withPropertyValues(
                STORE + "defaults.advertise-application-on-logon=true",
                STORE + "sessions[0].advertise-msg-type-grp-on-logon=true",
                STORE + "sessions[0].advertise-engine-on-logon=true").run(context -> {
            FixSessionSettings session = onlySession(store(context));

            assertThat(session.isAdvertiseMsgTypeGrpOnLogon()).isTrue();
            assertThat(session.isAdvertiseEngineOnLogon()).isTrue();
            assertThat(session.isAdvertiseApplicationOnLogon()).isTrue();
        });
    }

    @Test
    void groupsAndMapsOfASessionAreCompletedByTheDefaults() {
        runner.withPropertyValues(DECLARED_SESSION).withPropertyValues(
                STORE + "defaults.validation.validate-comp-id=true",
                STORE + "defaults.validation.max-message-size=1000",
                STORE + "defaults.cancel-on-disconnect.enabled=true",
                STORE + "defaults.application-session-settings.desk=shared",
                STORE + "defaults.application-session-settings.region=EMEA",
                STORE + "sessions[0].validation.max-message-size=2000",
                STORE + "sessions[0].validation.validate-checksum=false",
                STORE + "sessions[0].cancel-on-disconnect.cod-timeout-window=5s",
                STORE + "sessions[0].application-session-settings.desk=own").run(context -> {
            FixSessionSettings session = onlySession(store(context));

            assertThat(session.getValidationSettings().getMaxMessageSize()).isEqualTo(2000);
            assertThat(session.getValidationSettings().isValidateChecksum()).isFalse();
            assertThat(session.getValidationSettings().isValidateCompId()).isTrue();
            assertThat(session.getCancelOnDisconnectSettings().isEnabled()).isTrue();
            assertThat(session.getCancelOnDisconnectSettings().getCodTimeoutWindow()).isEqualTo(Duration.ofSeconds(5));
            assertThat(session.getFixApplicationSessionSettings()).containsOnly(
                    entry(FixApplicationSessionSettingDescriptor.of("desk"), "own"), entry(FixApplicationSessionSettingDescriptor.of("region"), "EMEA"));
        });
    }

    @Test
    void anUpdateOfADeclaredSessionIsUsedAsItIs() {
        runner.withPropertyValues(DECLARED_SESSION).withPropertyValues(
                STORE + "defaults.fix-message-store-instance-id=shared",
                STORE + "defaults.allowed-addresses=10.0.0.1").run(context -> {
            FixSessionsSettingsStore store = store(context);
            FixSessionSettings updated = onlySession(store).toBuilder().fixMessageStoreInstanceId("default").build();

            store.update(updated);

            assertThat(onlySession(store)).isEqualTo(updated);
        });
    }

    @Test
    void aSessionAddedAtRuntimeGetsTheDefaultsOfWhatItLeavesAtTheEnginesDefault() {
        runner.withPropertyValues(
                STORE + "defaults.fix-message-store-instance-id=shared",
                STORE + "defaults.fix-message-logger-instance-id=shared",
                STORE + "defaults.testing-mode=true",
                STORE + "defaults.allowed-addresses=10.0.0.1",
                STORE + "defaults.heartbeat.initiator-interval=7s").run(context -> {
            FixSessionsSettingsStore store = store(context);

            store.add(FixSessionSettings.builder().fixSessionType(FixSessionType.ACCEPTOR)
                    .fixSessionId(FixSessionId.of("added", FixRegularVersion.VERSION_44, "US", "ALPHA"))
                    .fixMessageStoreInstanceId("own").advertiseEngineOnLogon(true).build());

            FixSessionSettings session = onlySession(store);
            assertThat(session.getFixMessageStoreInstanceId()).isEqualTo("own");
            assertThat(session.isAdvertiseEngineOnLogon()).isTrue();
            assertThat(session.getFixMessageLoggerInstanceId()).isEqualTo("shared");
            assertThat(session.isTestingMode()).isTrue();
            assertThat(session.getAllowedAddresses()).extracting(InetAddress::getHostAddress).containsExactly("10.0.0.1");
            assertThat(session.getHeartBeatInterval().getInitiatorInterval()).isEqualTo(Duration.ofSeconds(7));
        });
    }

    @Test
    void theMapsOfASessionAddedAtRuntimeAreCompletedByTheDefaults() {
        runner.withPropertyValues(
                STORE + "defaults.application-session-settings.desk=shared",
                STORE + "defaults.application-session-settings.region=EMEA").run(context -> {
            FixSessionsSettingsStore store = store(context);

            store.add(FixSessionSettings.builder().fixSessionType(FixSessionType.ACCEPTOR)
                    .fixSessionId(FixSessionId.of("added", FixRegularVersion.VERSION_44, "US", "ALPHA"))
                    .fixApplicationSessionSetting(FixApplicationSessionSettingDescriptor.of("desk"), "own").build());

            assertThat(onlySession(store).getFixApplicationSessionSettings()).containsOnly(
                    entry(FixApplicationSessionSettingDescriptor.of("desk"), "own"), entry(FixApplicationSessionSettingDescriptor.of("region"), "EMEA"));
        });
    }

    @Test
    void theGroupOfASessionIsTheOneOfTheDefaultsUnlessItSetsItsOwn() {
        ApplicationContextRunner withGroup = runner.withPropertyValues(DECLARED_SESSION).withPropertyValues(STORE + "defaults.fix-session-id.group=partners");

        withGroup.run(context -> assertThat(onlySession(store(context)).getFixSessionId().getGroup()).isEqualTo("partners"));
        withGroup.withPropertyValues(STORE + "sessions[0].fix-session-id.group=own")
                .run(context -> assertThat(onlySession(store(context)).getFixSessionId().getGroup()).isEqualTo("own"));
        runner.withPropertyValues(DECLARED_SESSION)
                .run(context -> assertThat(onlySession(store(context)).getFixSessionId().getGroup()).isEqualTo(FixSessionId.DEFAULT_GROUP));
    }

    private static FixSessionsSettingsStore store(AssertableApplicationContext context) {
        FixSessionsSettingsStore store = contribute(context.getBean(MemorySessionsSettingsStoreContributor.class))
                .instance(ObjectRegistry.of(new HashMap<>(context.getBeansOfType(FixSessionSettingsDefaults.class))));
        store.bind("engine");
        store.start();
        return store;
    }

    private static FixSessionSettings onlySession(FixSessionsSettingsStore store) {
        assertThat(store.getSettings()).hasSize(1);
        return store.getSettings().iterator().next();
    }

    private static MemorySessionsSettingsStoreSettings contribute(MemorySessionsSettingsStoreContributor contributor) {
        Map<String, FixSessionsSettingsStoreSettings> registry = new HashMap<>();
        contributor.contribute(registry);
        return (MemorySessionsSettingsStoreSettings) registry.get("MAIN");
    }
}
