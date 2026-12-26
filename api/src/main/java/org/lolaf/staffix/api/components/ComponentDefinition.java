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

import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * One component of a {@link ComponentsStore}.
 */
public interface ComponentDefinition {

    /**
     * What the engine creates the component from.
     *
     * @return its settings
     */
    InstanceProvider<?> getSettings();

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

    /**
     * Tells whether both define the same component, one replacing the other. Two session plugins of different types may
     * share an instance id; components of another kind may not.
     *
     * @param other the definition to compare this one with
     * @return true when both have the same kind and instance id, and for session plugins the same type
     */
    default boolean isSameComponent(ComponentDefinition other) {
        InstanceProvider<?> settings = getSettings();
        InstanceProvider<?> otherSettings = other.getSettings();
        return settings.getInstanceId().equals(otherSettings.getInstanceId())
                && (settings.getClass() == otherSettings.getClass()
                || Stream.of(FixMessagesStoreSettings.class, FixMessagesLoggerSettings.class, MessagesPipelineSettings.class,
                FixAlertsPublisherSettings.class).anyMatch(kind -> kind.isInstance(settings) && kind.isInstance(otherSettings)));
    }
}
