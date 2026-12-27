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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.sessions.settings.document.FixSessionSettingsDocumentCodec;
import org.lolaf.staffix.sessions.settings.document.FixSessionSettingsDocumentMapper;
import org.lolaf.staffix.sessions.settings.document.ToFixSessionSettingsDocumentTransformer;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What becomes of the placeholders of a store's sessions when they are changed as the admin API changes them: with a
 * document, read with the store's own resolvers.
 */
public abstract class AbstractSettingsStorePlaceholdersTest {

    protected static final String HELD_PROPERTY = "staffix.test.settings.store.held";
    protected static final String OTHER_PROPERTY = "staffix.test.settings.store.other";
    protected static final String HELD = "${sysprop:" + HELD_PROPERTY + "}";
    protected static final String OTHER = "${sysprop:" + OTHER_PROPERTY + "}";
    private static final String TIMEOUT = "logInOrOutResponseTimeout";
    private static final String PASSWORD = "/fixApplicationSessionSettings/password";
    private static final String ACCOUNT = "/fixApplicationSessionSettings/account";
    private static final ObjectMapper JSON = FixSessionSettingsDocumentMapper.configure(new ObjectMapper());

    /**
     * @return a started store, bound to an engine, on the storage of this test, which is empty when it starts
     */
    protected abstract FixSessionsSettingsStore openStore() throws Exception;

    @BeforeEach
    void setProperties() {
        System.setProperty(HELD_PROPERTY, "held-value");
        System.setProperty(OTHER_PROPERTY, "other-value");
    }

    @AfterEach
    void clearProperties() {
        System.clearProperty(HELD_PROPERTY);
        System.clearProperty(OTHER_PROPERTY);
    }

    protected static FixSessionSettings held(FixSessionsSettingsStore store) {
        assertThat(store.getSettings()).hasSize(1);
        return store.getSettings().iterator().next();
    }

    protected static String passwordOf(FixSessionSettings settings) {
        return settings.getFixApplicationSessionSettings().get(FixApplicationSessionSettingDescriptor.of("password"));
    }

    private static String accountOf(FixSessionSettings settings) {
        return settings.getFixApplicationSessionSettings().get(FixApplicationSessionSettingDescriptor.of("account"));
    }

    private static FixSessionSettings read(FixSessionsSettingsStore store, JsonNode document, Optional<FixSessionSettings> current) {
        FixSessionSettingsDocumentCodec codec = new FixSessionSettingsDocumentCodec(JSON, store.getConfigValueResolvers());
        codec.refreshResolvers();
        FixSessionSettings sent = codec.toSettings(codec.read(document, "the test"), Optional.empty(), "the test");
        return codec.write(sent, current, "the test").getSettings();
    }

    /**
     * Opens the store with one session, whose password is {@link #HELD}.
     */
    protected final FixSessionsSettingsStore openStoreWithASession() throws Exception {
        FixSessionsSettingsStore store = openStore();
        store.add(read(store, JSON.readTree("{\"schemaVersion\":1,\"fixSessionType\":\"ACCEPTOR\",\"" + TIMEOUT + "\":\"PT30S\","
                + "\"fixSessionId\":{\"name\":\"alpha\",\"senderCompID\":\"SENDER\",\"targetCompID\":\"ALPHA\",\"fixVersion\":\"FIX.4.4\"},"
                + "\"fixApplicationSessionSettings\":{\"account\":\"ACC-1\",\"password\":\"" + HELD + "\"}}"), Optional.empty()));
        return store;
    }

    /**
     * @return the session's settings as the admin API serves them, without its placeholders
     */
    private static ObjectNode served(FixSessionsSettingsStore store) {
        return JSON.valueToTree(ToFixSessionSettingsDocumentTransformer.toDocument(held(store)));
    }

    protected static void set(FixSessionsSettingsStore store, String pointer, String value) {
        ObjectNode document = served(store);
        int name = pointer.lastIndexOf('/');
        ((ObjectNode) document.at(pointer.substring(0, name))).put(pointer.substring(name + 1), value);
        store.update(read(store, document, Optional.of(held(store))));
    }

    @Test
    void anAddedSessionRunsOnWhatItsPlaceholdersResolveToAndKeepsThem() throws Exception {
        FixSessionSettings added = held(openStoreWithASession());

        assertThat(passwordOf(added)).isEqualTo("held-value");
        assertThat(added.getPlaceholders()).containsOnlyKeys(PASSWORD).containsValue(HELD);
    }

    @Test
    void aPlaceholderTypedOverAPlainValueIsResolvedAndKept() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();

        set(store, ACCOUNT, OTHER);

        assertThat(accountOf(held(store))).isEqualTo("other-value");
        assertThat(held(store).getPlaceholders()).containsEntry(ACCOUNT, OTHER).containsEntry(PASSWORD, HELD);
    }

    @Test
    void aPlaceholderStandsForAValueOfAnyType() throws Exception {
        System.setProperty(OTHER_PROPERTY, "PT45S");
        FixSessionsSettingsStore store = openStoreWithASession();

        set(store, "/" + TIMEOUT, OTHER);

        assertThat(held(store).getLogInOrOutResponseTimeout()).isEqualTo(Duration.ofSeconds(45));
        assertThat(held(store).getPlaceholders()).containsEntry("/" + TIMEOUT, OTHER);
    }

    @Test
    void aChangeElsewhereKeepsThePlaceholder() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();

        set(store, ACCOUNT, "ACC-2");

        assertThat(accountOf(held(store))).isEqualTo("ACC-2");
        assertThat(passwordOf(held(store))).isEqualTo("held-value");
        assertThat(held(store).getPlaceholders()).containsOnlyKeys(PASSWORD).containsValue(HELD);
    }

    @Test
    void aPlaceholderGivesWayToAnother() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();

        set(store, PASSWORD, OTHER);

        assertThat(passwordOf(held(store))).isEqualTo("other-value");
        assertThat(held(store).getPlaceholders()).containsOnlyKeys(PASSWORD).containsValue(OTHER);
    }

    @Test
    void aPlainValueReplacesThePlaceholderOfASettingThatIsNoSecret() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();
        set(store, ACCOUNT, OTHER);

        set(store, ACCOUNT, "ACC-3");

        assertThat(accountOf(held(store))).isEqualTo("ACC-3");
        assertThat(held(store).getPlaceholders()).containsOnlyKeys(PASSWORD).containsValue(HELD);
    }

    @Test
    void aSettingLeftOutGoesBackToItsDefault() throws Exception {
        System.setProperty(OTHER_PROPERTY, "PT45S");
        FixSessionsSettingsStore store = openStoreWithASession();
        set(store, "/" + TIMEOUT, OTHER);
        ObjectNode document = served(store);
        document.remove(TIMEOUT);

        store.update(read(store, document, Optional.of(held(store))));

        assertThat(held(store).getLogInOrOutResponseTimeout()).isEqualTo(Duration.ofSeconds(10));
        assertThat(held(store).getPlaceholders()).containsOnlyKeys(PASSWORD);
    }

    @Test
    void aPlainValueDoesNotReplaceThePlaceholderOfASecret() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();

        assertThatThrownBy(() -> set(store, PASSWORD, "plain-secret"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("password is configured as " + HELD)
                .hasMessageNotContaining("held-value")
                .hasMessageNotContaining("plain-secret");

        assertThat(passwordOf(held(store))).isEqualTo("held-value");
        assertThat(held(store).getPlaceholders()).containsEntry(PASSWORD, HELD);
    }

    @Test
    void aPlaceholderThatNothingResolvesIsRefused() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();
        System.clearProperty(OTHER_PROPERTY);

        assertThatThrownBy(() -> set(store, ACCOUNT, OTHER)).hasMessageContaining(OTHER_PROPERTY);

        assertThat(accountOf(held(store))).isEqualTo("ACC-1");
    }

    @Test
    void aSessionGivenAnotherIdKeepsItsPlaceholders() throws Exception {
        FixSessionsSettingsStore store = openStoreWithASession();
        FixSessionSettings current = held(store);
        ObjectNode renamed = served(store);
        renamed.withObject("/fixSessionId").put("name", "beta");
        FixSessionSettings settings = read(store, renamed, Optional.of(current));

        store.remove(current);
        store.add(settings);

        assertThat(held(store).getFixSessionId().getName()).isEqualTo("beta");
        assertThat(held(store).getPlaceholders()).containsOnlyKeys(PASSWORD).containsValue(HELD);
    }
}
