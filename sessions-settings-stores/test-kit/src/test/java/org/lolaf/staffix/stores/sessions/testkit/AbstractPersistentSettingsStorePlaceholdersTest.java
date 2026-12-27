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
package org.lolaf.staffix.stores.sessions.testkit;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * For a store that outlives the engine: what it saves holds the placeholders, never what they resolve to, also when its
 * settings come from code, without a word on placeholders.
 */
public abstract class AbstractPersistentSettingsStorePlaceholdersTest extends AbstractSettingsStorePlaceholdersTest {

    /**
     * @return what the store saved of its sessions, as text
     */
    protected abstract String savedSessions() throws Exception;

    private static FixSessionSettings withPassword(FixSessionSettings settings, String password) {
        return settings.toBuilder()
                .fixApplicationSessionSetting(FixApplicationSessionSettingDescriptor.of("password"), password)
                .build();
    }

    @Test
    void thePlaceholderIsSavedAndNeverItsValue() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();
        assertThat(savedSessions()).contains(HELD).doesNotContain("held-value");

        set(store, "/fixApplicationSessionSettings/account", OTHER);
        assertThat(savedSessions()).contains(HELD, OTHER).doesNotContain("held-value", "other-value");

        set(store, "/fixApplicationSessionSettings/password", OTHER);
        assertThat(savedSessions()).contains(OTHER).doesNotContain(HELD, "held-value", "other-value");
    }

    @Test
    void aStoreOpenedAgainResolvesAnew() throws Exception {
        openStoreWithASession();
        System.setProperty(HELD_PROPERTY, "rotated-value");

        FixSessionSettings reopened = held(openStore());

        assertThat(passwordOf(reopened)).isEqualTo("rotated-value");
        assertThat(reopened.getPlaceholders()).containsValue(HELD);
    }

    @Test
    void aReloadAdoptsWhatThePlaceholderResolvesToNow() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();
        System.setProperty(HELD_PROPERTY, "rotated-value");

        store.load().forEach(store::update);

        assertThat(passwordOf(held(store))).isEqualTo("rotated-value");
        assertThat(savedSessions()).contains(HELD).doesNotContain("rotated-value");
    }

    @Test
    void aPlaceholderThatChangesNoValueIsSavedAfterAReload() throws Exception {
        System.setProperty(OTHER_PROPERTY, "ACC-1");
        FixSessionsSettingsStore store = openStoreWithASession();
        store.load();

        set(store, "/fixApplicationSessionSettings/account", OTHER);

        assertThat(savedSessions()).contains(HELD, OTHER).doesNotContain("ACC-1");
    }

    @Test
    void settingsWithoutPlaceholdersKeepThoseOfTheSessionTheyReplace() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();

        store.update(held(store).toBuilder().placeholders(Map.of()).desiredSessionState(FixSessionDesiredState.LOGGED_OUT).build());

        assertThat(held(store).getDesiredSessionState()).isEqualTo(FixSessionDesiredState.LOGGED_OUT);
        assertThat(held(store).getPlaceholders()).containsValue(HELD);
        assertThat(savedSessions()).contains(HELD).doesNotContain("held-value");
    }

    @Test
    void aPlainValueThatReplacesAPlaceholderIsSaved() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();
        set(store, "/fixApplicationSessionSettings/account", OTHER);

        set(store, "/fixApplicationSessionSettings/account", "ACC-3");

        assertThat(savedSessions()).contains(HELD, "ACC-3").doesNotContain(OTHER, "held-value");
    }

    /**
     * The store cannot tell such settings from those of a placeholder whose source changed, whose value must not be saved.
     */
    @Test
    void aValueChangedInCodeReplacesAPlaceholderTheSettingsNoLongerHave() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();
        set(store, "/fixApplicationSessionSettings/account", OTHER);
        FixSessionSettings changed = held(store).toBuilder()
                .fixApplicationSessionSetting(FixApplicationSessionSettingDescriptor.of("account"), "ACC-3").build();

        assertThatThrownBy(() -> store.update(changed)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("account is configured as " + OTHER).hasMessageNotContaining("ACC-3");
        assertThat(savedSessions()).contains(OTHER);

        store.update(changed.toBuilder().placeholders(Map.of()).build());
        assertThat(savedSessions()).contains(HELD, "ACC-3").doesNotContain(OTHER, "held-value");
    }

    @Test
    void aValueChangedInCodeDoesNotReplaceThePlaceholderOfASecret() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();
        String before = savedSessions();
        FixSessionSettings changed = withPassword(held(store), "plain-secret");

        assertThatThrownBy(() -> store.update(changed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("a plain value is refused for a secret")
                .hasMessageNotContaining("held-value")
                .hasMessageNotContaining("plain-secret");
        assertThatThrownBy(() -> store.update(changed.toBuilder().placeholders(Map.of()).build()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(passwordOf(held(store))).isEqualTo("held-value");
        assertThat(savedSessions()).isEqualTo(before);
    }
}
