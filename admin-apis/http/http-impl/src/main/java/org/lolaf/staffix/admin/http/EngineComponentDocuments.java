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
package org.lolaf.staffix.admin.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.components.document.ComponentDocuments;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Exchanges the engine's components as the documents a components store holds, as JSON and with their secrets masked.
 */
@RequiredArgsConstructor
public final class EngineComponentDocuments {

    private static final String REQUEST = "the request";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final ObjectMapper YAML = new YAMLMapper();

    private final ComponentDocuments documents;

    /**
     * The parser's own message quotes the document, secrets included, so it goes no further.
     */
    static JsonNode parse(String document, ComponentDefinition component) {
        try {
            return YAML.readTree(document);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Unable to read the document of " + describe(component));
        }
    }

    /**
     * Names a component for a log or an error, such as {@code messages-store 'default'}.
     */
    public static String describe(ComponentDefinition component) {
        return ComponentDocuments.getKind(component.getSettings()) + " '" + component.getSettings().getInstanceId() + "'";
    }

    /**
     * @throws HttpProblemException 409 when the component was built in code with settings no document can hold
     */
    public byte[] write(ComponentDefinition component) {
        try {
            return JSON.writeValueAsBytes(documents.mask(storedDocument(component)));
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Reads the document sent for a new component.
     *
     * @param resolvers those of the store it is added to
     * @throws HttpProblemException     400 when a placeholder resolves to nothing
     * @throws IllegalArgumentException when the document is invalid, or holds a masked secret
     */
    public ComponentDefinition readNew(InputStream body, List<ConfigValueResolver> resolvers) throws IOException {
        JsonNode sent = JSON.readTree(body);
        documents.requireNoMask(sent, REQUEST);
        ComponentDocuments resolving = resolvingWith(resolvers);
        return new Definition(resolved(() -> resolving.toSettings(sent, REQUEST)), YAML.writeValueAsString(sent),
                ComponentDocuments.getPlaceholders(sent));
    }

    /**
     * Reads the document sent to replace a component, whose secrets and placeholders are kept where a value is masked or
     * unchanged.
     *
     * @param resolvers those of the store the component is in
     * @throws HttpProblemException     400 when a placeholder resolves to nothing, or the document is another component's
     * @throws IllegalArgumentException when the document is invalid, or holds a masked secret the component has not
     * @throws IllegalStateException    when a plain value replaces a placeholder
     */
    public ComponentDefinition readReplacement(InputStream body, ComponentDefinition current, List<ConfigValueResolver> resolvers)
            throws IOException {
        JsonNode stored = storedDocument(current);
        JsonNode sent = documents.restoreSecrets(JSON.readTree(body), stored, REQUEST);
        ComponentDocuments resolving = resolvingWith(resolvers);
        InstanceProvider<?> settings = resolved(() -> resolving.toSettings(sent, stored, current.getSettings(), REQUEST));
        requireSameComponent(settings, current.getSettings());
        JsonNode kept = resolving.keepPlaceholders(sent, settings, stored, current.getSettings(), describe(current));
        return new Definition(settings, YAML.writeValueAsString(kept), ComponentDocuments.getPlaceholders(kept));
    }

    private JsonNode storedDocument(ComponentDefinition component) {
        if (component.getDocument().isPresent()) {
            return parse(component.getDocument().get(), component);
        }
        try {
            return documents.toDocument(component.getSettings());
        } catch (IllegalArgumentException e) {
            throw new HttpProblemException(409, "The application built this component with settings a document cannot hold: " + e.getMessage());
        }
    }

    private ComponentDocuments resolvingWith(List<ConfigValueResolver> resolvers) {
        resolvers.forEach(ConfigValueResolver::refresh);
        return documents.withResolvers(resolvers);
    }

    private static InstanceProvider<?> resolved(Supplier<InstanceProvider<?>> settings) {
        try {
            return settings.get();
        } catch (IllegalStateException unresolvedPlaceholder) {
            throw new HttpProblemException(400, unresolvedPlaceholder.getMessage());
        }
    }

    private static void requireSameComponent(InstanceProvider<?> sent, InstanceProvider<?> current) {
        if (sent.getClass() != current.getClass() || !sent.getInstanceId().equals(current.getInstanceId())) {
            throw new HttpProblemException(400, "The document is that of the " + sent.getClass().getSimpleName() + " '" + sent.getInstanceId()
                    + "', which cannot replace the " + current.getClass().getSimpleName() + " '" + current.getInstanceId() + "': add it instead");
        }
    }

    @Value
    private static class Definition implements ComponentDefinition {

        InstanceProvider<?> settings;
        String content;
        Map<String, String> placeholders;

        @Override
        public Optional<String> getDocument() {
            return Optional.ofNullable(content);
        }
    }
}
