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
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.ConfigValueResolverChain;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.components.document.ComponentDocuments;
import org.lolaf.staffix.components.document.SecretNames;
import org.lolaf.staffix.sessions.settings.document.*;
import org.lolaf.staffix.settings.placeholders.DocumentPlaceholders;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A session's settings as the JSON document of the settings schema, with its {@code ${...}} placeholders rather than what
 * they resolve to and application settings that are secret masked, and back: a masked value sent back keeps the one the
 * session has.
 */
public final class SessionSettingsDocuments {

    private static final String REQUEST = "the request";
    private static final ObjectMapper MAPPER = FixSessionSettingsDocumentMapper.configure(new ObjectMapper());

    private SessionSettingsDocuments() {
    }

    public static byte[] write(FixSessionSettings settings) {
        FixSessionSettingsDocument document = ToFixSessionSettingsDocumentTransformer.toDocument(settings);
        Map<String, String> applicationSettings = document.getFixApplicationSessionSettings();
        if (applicationSettings != null) {
            Map<String, String> masked = new HashMap<>(applicationSettings);
            masked.replaceAll((id, value) -> isSecret(id) ? ComponentDocuments.MASK : value);
            document.setFixApplicationSessionSettings(masked);
        }
        try {
            return MAPPER.writeValueAsBytes(DocumentPlaceholders.overlayMasked(MAPPER.valueToTree(document), settings.getPlaceholders(), ComponentDocuments.MASK));
        } catch (JsonProcessingException e) {
            // the engine's own settings failed to write: its fault, not the request's
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Reads the settings sent for a session, with what {@code ${...}} placeholders resolve to and the placeholders to save.
     *
     * @param current   the settings the session has, whose secrets, certificates and placeholders are kept where a value is
     *                  masked, absent or unchanged; null for a new session
     * @param resolvers those of the store the session is in
     * @throws HttpProblemException  400 when the document is invalid or a placeholder resolves to nothing
     * @throws IllegalStateException when a plain value replaces a placeholder
     */
    public static FixSessionSettings read(InputStream body, FixSessionSettings current, List<ConfigValueResolver> resolvers) throws IOException {
        FixSessionSettingsDocumentCodec codec = new FixSessionSettingsDocumentCodec(MAPPER, resolvers);
        codec.refreshResolvers();
        FixSessionSettings settings = toSettings(MAPPER.readValue(body, JsonNode.class), current, codec);
        return codec.write(settings, Optional.ofNullable(current), "session " + settings.getFixSessionId().getQualifiedName()).getSettings();
    }

    private static FixSessionSettings toSettings(JsonNode sent, FixSessionSettings current, FixSessionSettingsDocumentCodec codec) {
        try {
            FixSessionSettingsDocumentCodec.ReadDocument read = codec.read(sent, current == null ? Map.of() : heldValues(sent, current), REQUEST);
            restoreMaskedSecrets(read.getDocument(), current);
            FixSessionSettings settings = codec.toSettings(read, Optional.empty(), REQUEST);
            // a certificate cannot be written as a document, so the ones the session has stay
            return current == null || read.getDocument().getAllowedCertificates() != null
                    ? settings
                    : settings.toBuilder().allowedCertificates(current.getAllowedCertificates()).build();
        } catch (HttpProblemException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new HttpProblemException(400, "Invalid session settings: "
                    + (e.getCause() instanceof JsonMappingException ? reasonOf((JsonMappingException) e.getCause(), sent) : e.getMessage()));
        }
    }

    private static Map<String, JsonNode> heldValues(JsonNode sent, FixSessionSettings current) {
        return DocumentPlaceholders.heldValues(sent, current.getPlaceholders(),
                MAPPER.valueToTree(ToFixSessionSettingsDocumentTransformer.toDocument(current)));
    }

    /**
     * Jackson's message shows the value, which for a placeholder is what it resolved to and may be a secret.
     */
    private static String reasonOf(JsonMappingException notBound, JsonNode sent) {
        JsonNode value = sent;
        for (JsonMappingException.Reference step : notBound.getPath()) {
            value = step.getFieldName() == null ? value.path(step.getIndex()) : value.path(step.getFieldName());
        }
        return value.isTextual() && ConfigValueResolverChain.holdsPlaceholder(value.textValue())
                ? value.textValue() + " resolves to a value its setting cannot have"
                : notBound.getOriginalMessage();
    }

    public static boolean isSecret(String applicationSettingId) {
        return FixApplicationSessionSettingDescriptor.of(applicationSettingId).isSecret()
                || SecretNames.looksSecret(applicationSettingId);
    }

    private static void restoreMaskedSecrets(FixSessionSettingsDocument document, FixSessionSettings current) {
        Map<String, String> applicationSettings = document.getFixApplicationSessionSettings();
        if (applicationSettings == null || !applicationSettings.containsValue(ComponentDocuments.MASK)) {
            return;
        }
        Map<String, String> restored = new HashMap<>(applicationSettings);
        restored.replaceAll((id, value) -> {
            if (!ComponentDocuments.MASK.equals(value)) {
                return value;
            }
            String stored = current == null ? null
                    : current.getFixApplicationSessionSettings().get(FixApplicationSessionSettingDescriptor.of(id));
            if (stored == null) {
                throw new HttpProblemException(400, "Application setting " + id + " is masked but the session has no value for it");
            }
            return stored;
        });
        document.setFixApplicationSessionSettings(restored);
    }
}