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

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.tracing.otlp.OtelTracingSettings;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * For a store that outlives the engine: what it saves holds the placeholders, never what they resolve to, also when it is
 * given settings without a document.
 */
public abstract class AbstractPersistentComponentsStorePlaceholdersTest extends AbstractComponentsStorePlaceholdersTest {

    /**
     * @return what the store saved of its components, as text
     */
    protected abstract String savedComponents() throws Exception;

    private static ComponentDefinition<?> withoutDocument(OtelTracingSettings settings) {
        return ComponentDefinition.of(settings);
    }

    @Test
    void thePlaceholderIsSavedAndNeverItsValue() throws Exception {
        ComponentsStore store = openStoreWithAComponent();
        assertThat(savedComponents()).contains(HELD).doesNotContain("held-value");

        ComponentDefinition<?> saved = set(store, held(store), URL, OTHER);
        assertThat(savedComponents()).contains(HELD, OTHER).doesNotContain("held-value", "other-value");

        set(store, saved, TOKEN, OTHER);
        assertThat(savedComponents()).contains(OTHER).doesNotContain(HELD, "held-value", "other-value");
    }

    @Test
    void aStoreOpenedAgainResolvesAnew() throws Exception {
        openStoreWithAComponent();
        System.setProperty(HELD_PROPERTY, "rotated-value");

        ComponentDefinition<?> reopened = held(openStore());

        assertThat(settingsOf(reopened).getHeaders()).containsEntry("token", "rotated-value");
        assertThat(documentOf(reopened).at(TOKEN).asText()).isEqualTo(HELD);
    }

    @Test
    void settingsWithoutADocumentKeepThePlaceholdersOfTheComponentTheyReplace() throws Exception {
        ComponentsStore store = openStoreWithAComponent();
        OtelTracingSettings changed = settingsOf(held(store)).toBuilder().otlpEndpointUrl("http://other:4318").build();

        ComponentDefinition<?> saved = store.save(withoutDocument(changed));

        assertThat(documentOf(saved).at(TOKEN).asText()).isEqualTo(HELD);
        assertThat(savedComponents()).contains(HELD, "http://other:4318").doesNotContain("held-value");
    }

    @Test
    void aSourceThatChangedSinceTheComponentWasReadIsNotAChange() throws Exception {
        ComponentsStore store = openStoreWithAComponent();
        OtelTracingSettings unchanged = settingsOf(held(store));
        System.setProperty(HELD_PROPERTY, "rotated-value");

        store.save(withoutDocument(unchanged));

        assertThat(savedComponents()).contains(HELD).doesNotContain("held-value", "rotated-value");
    }

    @Test
    void theStoreItselfRefusesADocumentWithAPlainValueForTheSecretInAPlaceholder() throws Exception {
        ComponentsStore store = openStoreWithAComponent();
        ComponentDefinition<?> held = held(store);
        String before = savedComponents();
        OtelTracingSettings changed = settingsOf(held).toBuilder().header("token", "plain-secret").build();
        String document = held.getDocument().orElseThrow().replace(HELD, "plain-secret");

        assertThatThrownBy(() -> store.save(ComponentDefinition.of(changed, document, Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("headers.token is configured as " + HELD)
                .hasMessageNotContaining("held-value")
                .hasMessageNotContaining("plain-secret");

        assertThat(savedComponents()).isEqualTo(before);
        assertThat(settingsOf(held(store)).getHeaders()).containsEntry("token", "held-value");
    }

    @Test
    void aValueChangedInCodeReplacesThePlaceholderOfASettingThatIsNoSecret() throws Exception {
        ComponentsStore store = openStoreWithAComponent();
        ComponentDefinition<?> withPlaceholder = set(store, held(store), URL, OTHER);

        store.save(withoutDocument(settingsOf(withPlaceholder).toBuilder().otlpEndpointUrl("http://plain:4318").build()));

        assertThat(savedComponents()).contains(HELD, "http://plain:4318").doesNotContain(OTHER, "held-value");
    }

    @Test
    void aValueChangedInCodeDoesNotReplaceThePlaceholderOfASecret() throws Exception {
        ComponentsStore store = openStoreWithAComponent();
        String before = savedComponents();
        OtelTracingSettings changed = settingsOf(held(store)).toBuilder().header("token", "plain-secret").build();

        assertThatThrownBy(() -> store.save(withoutDocument(changed)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("held-value")
                .hasMessageNotContaining("plain-secret");

        assertThat(savedComponents()).isEqualTo(before);
    }
}
