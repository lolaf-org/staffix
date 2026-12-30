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
package org.lolaf.staffix.api.components;


import java.util.Map;
import java.util.Optional;

/**
 * One component of a {@link ComponentsStore}: its settings, and the document they come from.
 *
 * @param <S> the component's settings
 */
public interface ComponentDefinition<S extends ComponentSettings<?>> {

    /**
     * Defines a component by settings built in code.
     *
     * @param settings the component's settings
     * @param <S>      their type
     * @return a definition without a document
     */
    static <S extends ComponentSettings<?>> ComponentDefinition<S> of(S settings) {
        return new ComponentDefinitionImpl<>(settings, Optional.empty(), Map.of());
    }

    /**
     * Defines a component by a document and what it was read as.
     *
     * @param settings     the component's settings, with what the placeholders resolve to
     * @param document     the document, with its placeholders
     * @param placeholders those of the document, as {@link #getPlaceholders()} gives them
     * @param <S>          the type of the settings
     * @return a definition with that document
     */
    static <S extends ComponentSettings<?>> ComponentDefinition<S> of(S settings, String document, Map<String, String> placeholders) {
        return new ComponentDefinitionImpl<>(settings, Optional.of(document), Map.copyOf(placeholders));
    }

    /**
     * What the engine creates the component from.
     *
     * @return its settings
     */
    S getSettings();

    /**
     * The document the settings were read from or saved as, with its placeholders.
     *
     * @return the document, empty for settings built in code that no store wrote
     */
    Optional<String> getDocument();

    /**
     * The placeholders of the document, for the engine to name them in its errors rather than what they resolve to.
     *
     * @return each {@code ${...}} expression by the JSON pointer of its setting, empty without a document
     */
    default Map<String, String> getPlaceholders() {
        return Map.of();
    }
}
