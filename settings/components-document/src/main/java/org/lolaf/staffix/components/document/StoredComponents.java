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
package org.lolaf.staffix.components.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.settings.document.SettingsDocuments;

import java.util.List;
import java.util.Optional;

/**
 * What the components stores that outlive the engine have in common, wherever they keep the documents.
 */
public final class StoredComponents {

    private final ObjectMapper mapper;
    private final ComponentDocuments documents;

    /**
     * @param mapper    of the format of the documents in the definitions
     * @param resolvers as for {@link ComponentDocuments}
     */
    public StoredComponents(ObjectMapper mapper, List<ConfigValueResolver> resolvers) {
        this.mapper = mapper;
        this.documents = new ComponentDocuments(resolvers);
    }

    /**
     * Names a component as no other of an engine: two components have the same name when one
     * {@linkplain ComponentSettings#isSameComponent replaces} the other.
     *
     * @param settings the component's settings
     * @return such as {@code messages-store.orders}, with the type in between for a session plugin
     */
    public static String nameOf(ComponentSettings<?> settings) {
        String type = settings instanceof FixSessionsPluginSettings ? "." + settings.getClass().getSimpleName() : "";
        return settings.kind() + type + "." + settings.getInstanceId();
    }

    /**
     * Describes a component for a log or an error, with its type.
     *
     * @param definition the component
     * @return such as {@code messages-store 'orders' (JdbcMessageStoreSettings)}
     */
    public static String describe(ComponentDefinition<?> definition) {
        return definition.getSettings().describe() + " (" + definition.getSettings().getClass().getSimpleName() + ")";
    }

    /**
     * Parses the document of a definition.
     *
     * @param document the document
     * @param source   named in the errors
     * @return the document as parsed
     * @throws IllegalArgumentException if it is not a valid document, never quoting it
     */
    public JsonNode parse(String document, String source) {
        return SettingsDocuments.parse(mapper, document, source);
    }

    /**
     * Defines the component a stored document describes.
     *
     * @param parsed   the document as parsed
     * @param document the document, as the definition is to give it
     * @param source   where it is stored, named in the errors
     * @return the component
     * @throws IllegalArgumentException if it cannot be used, also when a placeholder cannot be resolved
     */
    public ComponentDefinition<?> read(JsonNode parsed, String document, String source) {
        try {
            return ComponentDefinition.of(documents.toSettings(parsed, source), document, ComponentDocuments.getPlaceholders(parsed));
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /**
     * Gives the document to save for a component, with the placeholders of the one it replaces where the value is
     * unchanged.
     *
     * @param definition the component to save
     * @param replaced   the component it replaces, as the store holds it
     * @param source     named in the errors
     * @return the document, equal to that of the definition when no placeholder is put back
     * @throws IllegalStateException if a plain value replaces the placeholder of a secret
     */
    public JsonNode documentToSave(ComponentDefinition<?> definition, Optional<? extends ComponentDefinition<?>> replaced, String source) {
        ComponentSettings<?> settings = definition.getSettings();
        JsonNode sent = definition.getDocument().isPresent() ? parse(definition.getDocument().get(), source) : documents.toDocument(settings);
        return replaced.isEmpty() ? sent
                : documents.keepPlaceholders(sent, settings, parse(replaced.get().getDocument().orElseThrow(), source), replaced.get().getSettings(), source);
    }
}
