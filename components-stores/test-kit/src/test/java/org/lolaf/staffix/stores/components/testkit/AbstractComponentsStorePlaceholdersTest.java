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
package org.lolaf.staffix.stores.components.testkit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.components.document.ComponentDocuments;
import org.lolaf.staffix.tracing.otlp.OtelTracingSettings;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What becomes of the placeholders of a store's components when they are changed with a document, read with the store's
 * own resolvers. The component is a tracing plugin, whose headers are secret.
 */
public abstract class AbstractComponentsStorePlaceholdersTest {

    protected static final String HELD_PROPERTY = "staffix.test.components.store.held";
    protected static final String OTHER_PROPERTY = "staffix.test.components.store.other";
    protected static final String HELD = "${sysprop:" + HELD_PROPERTY + "}";
    protected static final String OTHER = "${sysprop:" + OTHER_PROPERTY + "}";
    protected static final String TOKEN = "/headers/token";
    protected static final String URL = "/otlpEndpointUrl";
    protected static final String FIELD_CODE = "/w3cTraceFieldCode";
    private static final ObjectMapper YAML = new YAMLMapper();

    /**
     * @return a store on the storage of this test, which is empty when it starts
     */
    protected abstract ComponentsStore openStore();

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

    protected static OtelTracingSettings settingsOf(ComponentDefinition<?> component) {
        return (OtelTracingSettings) component.getSettings();
    }

    protected static JsonNode documentOf(ComponentDefinition<?> component) throws JsonProcessingException {
        return YAML.readTree(component.getDocument().orElseThrow());
    }

    /**
     * Opens the store with one component, whose token is {@link #HELD}.
     */
    protected final ComponentsStore openStoreWithAComponent() throws JsonProcessingException {
        ComponentsStore store = openStore();
        store.load();
        JsonNode document = YAML.readTree("{schemaVersion: 1, type: OtelTracingSettings, otlpEndpointUrl: 'http://collector:4318',"
                + " headers: {tenant: staffix, token: '" + HELD + "'}}");
        store.save(ComponentDefinition.of(new ComponentDocuments(store.getConfigValueResolvers()).toSettings(document, "the test"),
                YAML.writeValueAsString(document), Map.of()));
        return store;
    }

    /**
     * Sends the component's document with one value changed, or left out if null, and the others as they resolved.
     */
    protected static ComponentDefinition<?> set(ComponentsStore store, ComponentDefinition<?> current, String pointer, Object value)
            throws JsonProcessingException {
        ComponentDocuments documents = new ComponentDocuments(store.getConfigValueResolvers());
        ObjectNode document = documents.toDocument(current.getSettings());
        int name = pointer.lastIndexOf('/');
        ObjectNode parent = (ObjectNode) document.at(pointer.substring(0, name));
        if (value == null) {
            parent.remove(pointer.substring(name + 1));
        } else {
            parent.putPOJO(pointer.substring(name + 1), value);
        }
        JsonNode sent = YAML.readTree(YAML.writeValueAsString(document));
        ComponentSettings<?> settings = documents.toSettings(sent, "the test");
        JsonNode kept = documents.keepPlaceholders(sent, settings, documentOf(current), current.getSettings(), "the test");
        return store.save(ComponentDefinition.of(settings, YAML.writeValueAsString(kept), Map.of()));
    }

    protected static ComponentDefinition<?> held(ComponentsStore store) {
        assertThat(store.load()).hasSize(1);
        return store.load().get(0);
    }

    @Test
    void anAddedComponentRunsOnWhatItsPlaceholdersResolveToAndKeepsThem() throws Exception {
        ComponentDefinition<?> added = held(openStoreWithAComponent());

        assertThat(settingsOf(added).getHeaders()).containsEntry("token", "held-value");
        assertThat(documentOf(added).at(TOKEN).asText()).isEqualTo(HELD);
    }

    @Test
    void aPlaceholderTypedOverAPlainValueIsResolvedAndKept() throws Exception {
        ComponentsStore store = openStoreWithAComponent();

        ComponentDefinition<?> saved = set(store, held(store), URL, OTHER);

        assertThat(settingsOf(saved).getOtlpEndpointUrl()).isEqualTo("other-value");
        assertThat(documentOf(saved).at(URL).asText()).isEqualTo(OTHER);
        assertThat(documentOf(saved).at(TOKEN).asText()).isEqualTo(HELD);
        assertThat(documentOf(held(store))).isEqualTo(documentOf(saved));
    }

    @Test
    void aPlaceholderStandsForAValueOfAnyType() throws Exception {
        System.setProperty(OTHER_PROPERTY, "8888");
        ComponentsStore store = openStoreWithAComponent();

        ComponentDefinition<?> saved = set(store, held(store), FIELD_CODE, OTHER);

        assertThat(settingsOf(saved).getW3cTraceFieldCode()).isEqualTo(8888);
        assertThat(documentOf(saved).at(FIELD_CODE).asText()).isEqualTo(OTHER);
    }

    @Test
    void aChangeElsewhereKeepsThePlaceholder() throws Exception {
        ComponentsStore store = openStoreWithAComponent();

        ComponentDefinition<?> saved = set(store, held(store), URL, "http://other:4318");

        assertThat(settingsOf(saved).getOtlpEndpointUrl()).isEqualTo("http://other:4318");
        assertThat(settingsOf(saved).getHeaders()).containsEntry("token", "held-value");
        assertThat(documentOf(saved).at(TOKEN).asText()).isEqualTo(HELD);
    }

    @Test
    void aPlaceholderThatResolvesToTheDefaultIsKept() throws Exception {
        System.setProperty(OTHER_PROPERTY, "7777");
        ComponentsStore store = openStoreWithAComponent();
        ComponentDefinition<?> withTheDefault = set(store, held(store), FIELD_CODE, OTHER);

        ComponentDefinition<?> saved = set(store, withTheDefault, URL, "http://other:4318");

        assertThat(documentOf(saved).at(FIELD_CODE).asText()).isEqualTo(OTHER);
    }

    @Test
    void aPlaceholderGivesWayToAnother() throws Exception {
        ComponentsStore store = openStoreWithAComponent();

        ComponentDefinition<?> saved = set(store, held(store), TOKEN, OTHER);

        assertThat(settingsOf(saved).getHeaders()).containsEntry("token", "other-value");
        assertThat(documentOf(saved).at(TOKEN).asText()).isEqualTo(OTHER);
    }

    @Test
    void aPlainValueReplacesThePlaceholderOfASettingThatIsNoSecret() throws Exception {
        ComponentsStore store = openStoreWithAComponent();
        ComponentDefinition<?> withPlaceholder = set(store, held(store), URL, OTHER);

        ComponentDefinition<?> saved = set(store, withPlaceholder, URL, "http://plain:4318");

        assertThat(settingsOf(saved).getOtlpEndpointUrl()).isEqualTo("http://plain:4318");
        assertThat(documentOf(held(store)).at(URL).asText()).isEqualTo("http://plain:4318");
        assertThat(documentOf(held(store)).at(TOKEN).asText()).isEqualTo(HELD);
    }

    @Test
    void aSettingLeftOutGoesBackToItsDefault() throws Exception {
        System.setProperty(OTHER_PROPERTY, "8888");
        ComponentsStore store = openStoreWithAComponent();
        ComponentDefinition<?> withPlaceholder = set(store, held(store), FIELD_CODE, OTHER);

        ComponentDefinition<?> saved = set(store, withPlaceholder, FIELD_CODE, null);

        assertThat(settingsOf(saved).getW3cTraceFieldCode()).isNotEqualTo(8888);
        assertThat(documentOf(held(store)).at(FIELD_CODE).isMissingNode()).isTrue();
    }

    @Test
    void aPlainValueDoesNotReplaceThePlaceholderOfASecret() throws Exception {
        ComponentsStore store = openStoreWithAComponent();

        assertThatThrownBy(() -> set(store, held(store), TOKEN, "plain-secret"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("headers.token is configured as " + HELD)
                .hasMessageNotContaining("held-value")
                .hasMessageNotContaining("plain-secret");

        assertThat(settingsOf(held(store)).getHeaders()).containsEntry("token", "held-value");
        assertThat(documentOf(held(store)).at(TOKEN).asText()).isEqualTo(HELD);
    }

    @Test
    void aPlaceholderThatNothingResolvesIsRefused() throws Exception {
        ComponentsStore store = openStoreWithAComponent();
        System.clearProperty(OTHER_PROPERTY);

        assertThatThrownBy(() -> set(store, held(store), URL, OTHER)).hasMessageContaining(OTHER_PROPERTY);

        assertThat(settingsOf(held(store)).getOtlpEndpointUrl()).isEqualTo("http://collector:4318");
    }
}
