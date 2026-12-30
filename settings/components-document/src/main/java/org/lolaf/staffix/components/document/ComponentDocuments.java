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
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.ConfigValueResolverChain;
import org.lolaf.staffix.settings.document.DocumentPlaceholders;
import org.lolaf.staffix.settings.document.DocumentUpgrader;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;

/**
 * Reads and writes the documents of the components an engine can change while it runs: message stores and loggers,
 * messages pipelines, alerts publishers and session plugins.
 *
 * <p>A document only holds what was set, so a setting left out follows the default of the staffix version in use. Keep the
 * one settings were read from rather than writing them again, which would lose its placeholders.
 */
public final class ComponentDocuments {

    /**
     * The document's format version, required.
     */
    public static final String SCHEMA_VERSION = DocumentUpgrader.SCHEMA_VERSION;
    /**
     * The version this staffix writes. It reads the earlier ones too, upgraded as they are read.
     */
    public static final int CURRENT_SCHEMA_VERSION = 1;
    /**
     * Names the component by its settings class, also in a component nested in another.
     */
    public static final String TYPE = "type";
    /**
     * Stands for a secret in a masked document.
     */
    public static final String MASK = "******";

    /**
     * The version is shared by every component, so an upgrade checks the {@code type}, also of the components nested in the
     * document.
     */
    private static final DocumentUpgrader UPGRADER = new DocumentUpgrader(CURRENT_SCHEMA_VERSION, List.of());

    private final ComponentTypes types;
    private final ComponentTypes fixedTypes;
    private final ConfigValueResolverChain resolvers;

    /**
     * @param resolvers asked in order for each {@code ${...}} placeholder; empty falls back to system properties then
     *                  environment variables
     */
    public ComponentDocuments(List<ConfigValueResolver> resolvers) {
        this(new ComponentTypes(), ComponentTypes.fixed(), ConfigValueResolverChain.of(resolvers));
    }

    private ComponentDocuments(ComponentTypes types, ComponentTypes fixedTypes, ConfigValueResolverChain resolvers) {
        this.types = types;
        this.fixedTypes = fixedTypes;
        this.resolvers = resolvers;
    }

    /**
     * @param resolvers as given to the constructor
     * @return the documents of the same components, with other placeholder resolvers
     */
    public ComponentDocuments withResolvers(List<ConfigValueResolver> resolvers) {
        return new ComponentDocuments(types, fixedTypes, ConfigValueResolverChain.of(resolvers));
    }

    /**
     * Builds the settings a document describes. The limits they declare and the objects they name are left to the engine,
     * which checks them before it creates the component.
     *
     * @param document the document as parsed, which is not modified
     * @param source   where it comes from, named in the errors
     * @throws IllegalArgumentException when it names no known component or setting, or gives one a wrong value
     * @throws IllegalStateException    when a placeholder cannot be resolved
     */
    public ComponentSettings<?> toSettings(JsonNode document, String source) {
        return toSettings(UPGRADER.upgrade(document, source), Map.of(), source);
    }

    /**
     * As {@link #toSettings(JsonNode, String)}, for a document replacing another: a placeholder it leaves as it was gives the
     * value the component has, even if its source changed since.
     *
     * @param document       the document as parsed, which is not modified
     * @param stored         the document it replaces
     * @param storedSettings what that one was read as
     * @param source         named in the errors
     * @throws IllegalArgumentException when it names no known component or setting, or gives one a wrong value
     * @throws IllegalStateException    when a placeholder cannot be resolved
     */
    public ComponentSettings<?> toSettings(JsonNode document, JsonNode stored, ComponentSettings<?> storedSettings, String source) {
        JsonNode upgraded = UPGRADER.upgrade(document, source);
        return toSettings(upgraded, new PlaceholdersKeeper(types, source).heldValues(upgraded,
                UPGRADER.upgrade(stored, "the document stored for " + source), storedSettings), source);
    }

    private ComponentSettings<?> toSettings(JsonNode upgraded, Map<String, JsonNode> heldValues, String source) {
        return (ComponentSettings<?>) new SettingsBinder(types, resolvers, heldValues, source)
                .bindComponent(upgraded, null, Set.of(SCHEMA_VERSION, TYPE), "");
    }

    /**
     * Writes settings built in code as the document that {@link #toSettings} reads equal ones from. What has its default
     * value is left out, and secrets are written in clear: {@link #maskSecrets} hides them.
     *
     * @param settings the settings of a component documents describe
     * @throws IllegalArgumentException when a document cannot hold them: settings of an unknown component, or a text
     *                                  that would be read as a {@code ${...}} placeholder
     */
    public ObjectNode toDocument(ComponentSettings<?> settings) {
        ObjectNode document = JsonNodeFactory.instance.objectNode().put(SCHEMA_VERSION, CURRENT_SCHEMA_VERSION);
        new SettingsWriter(types, settings.getClass().getSimpleName() + " '" + settings.getInstanceId() + "'", false)
                .writeComponent(document, settings, "");
        return document;
    }

    /**
     * Puts back the placeholders of the document a component was read from into the one about to replace it, where the
     * value did not change. What it has instead is accepted, save a plain value for a secret, which would be saved in clear.
     *
     * @param document       the document about to be saved, which is not modified
     * @param settings       what it was read as, or was written from
     * @param stored         the document it replaces
     * @param storedSettings what that one was read as, so a source that changed since is not taken for a change
     * @param source         named in the errors
     * @return the document to save
     * @throws IllegalStateException if a plain value replaces the placeholder of a secret
     */
    public JsonNode keepPlaceholders(JsonNode document, ComponentSettings<?> settings, JsonNode stored,
                                     ComponentSettings<?> storedSettings, String source) {
        return new PlaceholdersKeeper(types, source).keep(UPGRADER.upgrade(document, source), settings,
                UPGRADER.upgrade(stored, "the document stored for " + source), storedSettings);
    }

    /**
     * Finds the {@code ${...}} placeholders of a document.
     *
     * @param document the document as parsed, which is not modified
     * @return each placeholder's expression by its JSON pointer
     */
    public static Map<String, String> getPlaceholders(JsonNode document) {
        return DocumentPlaceholders.find(UPGRADER.upgrade(document, "the document"));
    }

    /**
     * Hides the secrets of a document before it leaves the engine. A placeholder stays, unless it has a default.
     *
     * @param document a document this reads, which is not modified
     * @return a copy with {@link #MASK} in place of each secret, at the current version
     * @throws IllegalArgumentException when it names no known component, or is of a version this staffix cannot read
     */
    public ObjectNode maskSecrets(JsonNode document) {
        return new DocumentSecrets(types).mask(UPGRADER.upgrade(document, "the document"));
    }

    /**
     * Puts back the secrets of a document that was read masked and is sent again.
     *
     * @param document the document sent, which is not modified
     * @param stored   the one it replaces, unmasked
     * @param source   named in the errors
     * @return a copy with each {@link #MASK} replaced by the secret stored for it
     * @throws IllegalArgumentException when none is stored, as for a new setting or a component of another type
     */
    public ObjectNode restoreSecrets(JsonNode document, JsonNode stored, String source) {
        return new DocumentSecrets(types).restore(UPGRADER.upgrade(document, source),
                UPGRADER.upgrade(stored, "the document stored for " + source), source);
    }

    /**
     * Checks that a document about to be added holds no {@link #MASK}, for want of a stored secret to put in its place.
     *
     * @param document the document sent
     * @param source   named in the errors
     * @throws IllegalArgumentException when it holds one
     */
    public void requireNoMask(JsonNode document, String source) {
        new DocumentSecrets(types).restore(UPGRADER.upgrade(document, source), MissingNode.getInstance(), source);
    }

    /**
     * Gives the kind of a component, such as {@code messages-store}.
     *
     * @param settings the component's settings
     * @throws IllegalArgumentException when they are not the settings of a component
     */
    public static String getKind(ComponentSettings<?> settings) {
        return ComponentTypes.kindOf(settings.getClass()).orElseThrow(() ->
                new IllegalArgumentException(settings.getClass().getName() + " is not the settings class of a component"));
    }

    /**
     * Names a component for a log or an error, such as {@code messages-store 'default'}.
     *
     * @param component a component of the engine or of a store
     * @throws IllegalArgumentException when it does not have the settings of a component
     */
    public static String describe(ComponentDefinition component) {
        return getKind(component.getSettings()) + " '" + component.getSettings().getInstanceId() + "'";
    }

    /**
     * @return the types of the components on the classpath that a document can describe, by kind then name
     */
    public List<ComponentType> getTypes() {
        return types.all();
    }

    /**
     * Gives the schema of a component's documents for a form: without placeholders, and with the objects to choose from in
     * each setting naming one of the application's, as {@code x-staffix-objects}: a name, and a description if it has one. A
     * component an engine only takes when it is built has one too, to show its settings: no document can describe it.
     *
     * @param type       the component's settings class, as a document names it
     * @param objectRefs gives the objects of a type that the settings of a class can name
     * @return the JSON Schema, empty for a component whose jar holds no staffix metadata
     * @throws IllegalArgumentException when no component is of that type
     */
    public Optional<ObjectNode> getFormSchema(String type, BiFunction<Class<?>, Class<?>, List<ObjectRef<?>>> objectRefs) {
        ComponentTypes holding = fixedTypes.has(type) ? fixedTypes : types;
        Class<?> settingsClass = holding.find(type, null);
        return ComponentSchemas.ofDocument(settingsClass, holding.nameOf(settingsClass), types, false)
                .map(schema -> ComponentSchemas.withObjects(schema, settingsClass, objectRefs));
    }

    /**
     * @param type         the component's settings class, as a document names it
     * @param placeholders whether the schema accepts {@code ${...}} placeholders, as a file may hold; without them it suits
     *                     a form
     * @return the JSON Schema of the component's documents, empty for one whose jar holds no staffix metadata
     * @throws IllegalArgumentException when no component is of that type
     */
    public Optional<ObjectNode> getSchema(String type, boolean placeholders) {
        Class<?> settingsClass = types.find(type, null);
        return ComponentSchemas.ofDocument(settingsClass, types.nameOf(settingsClass), types, placeholders);
    }
}
