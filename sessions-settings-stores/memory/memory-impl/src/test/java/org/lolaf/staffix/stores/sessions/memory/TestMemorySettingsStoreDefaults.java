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
package org.lolaf.staffix.stores.sessions.memory;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.api.version.FixRegularVersion;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestMemorySettingsStoreDefaults {

    private static final ObjectRef<FixSessionSettingsDefaults> DEFAULTS = ObjectRef.of("defaults", FixSessionSettingsDefaults.class);

    private static FixSessionSettings session(String sender) {
        return FixSessionSettings.builder()
                .fixSessionId(FixSessionId.of(sender, FixRegularVersion.VERSION_44, sender, "TARGET"))
                .fixSessionType(FixSessionType.ACCEPTOR)
                .build();
    }

    @Test
    void theNamedDefaultsApplyToDeclaredAddedAndUpdatedSessions() {
        FixSessionSettingsDefaults defaults = (declared, builder) -> builder.fixMessageStoreInstanceId(declared.getFixSessionId().getQualifiedName());
        FixSessionsSettingsStore store = MemorySessionsSettingsStoreSettings.builder().fixSessionSetting(session("declared"))
                .defaultFixSessionSettings(DEFAULTS).build().instance(ObjectRegistry.of(Map.of("defaults", defaults)));
        store.bind("engine");
        store.start();

        store.add(session("added"));
        store.update(session("declared").toBuilder().fixMessageStoreInstanceId("changed").build());

        assertThat(store.getSettings()).extracting(FixSessionSettings::getFixMessageStoreInstanceId).containsExactlyInAnyOrder(
                session("declared").getFixSessionId().getQualifiedName(), session("added").getFixSessionId().getQualifiedName());
    }

    @Test
    void sessionsAreUsedAsTheyAreWithoutDefaults() {
        FixSessionSettings declared = session("declared");

        assertThat(MemorySessionsSettingsStoreSettings.builder().fixSessionSetting(declared).build().instance().getSettings()).containsExactly(declared);
    }

    @Test
    void defaultsThatAreNotRegisteredAreRefused() {
        MemorySessionsSettingsStoreSettings settings = MemorySessionsSettingsStoreSettings.builder().defaultFixSessionSettings(DEFAULTS).build();

        assertThatThrownBy(settings::instance).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("No object is registered as 'defaults'");
    }
}
