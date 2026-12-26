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
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.stores.sessions.memory.FixSessionSettingsDefaults;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TestMemorySessionsSettingsStoreAutoConfiguration {

    private static final String STORE = "staffix.sessions-settings-stores-memory.instances.MAIN.";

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

    private static MemorySessionsSettingsStoreSettings contribute(MemorySessionsSettingsStoreContributor contributor) {
        Map<String, FixSessionsSettingsStoreSettings> registry = new HashMap<>();
        contributor.contribute(registry);
        return (MemorySessionsSettingsStoreSettings) registry.get("MAIN");
    }
}
