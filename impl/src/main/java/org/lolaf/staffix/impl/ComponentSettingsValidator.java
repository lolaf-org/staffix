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
package org.lolaf.staffix.impl;

import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.admin.AdminApiExporterSettings;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.application.FixApplicationFactorySettings;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.ha.HaSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Refuses components whose settings break the constraints they declare, or name an object that is not registered or is for
 * other components, before any is created.
 */
@UtilityClass
class ComponentSettingsValidator {

    private static final List<Class<?>> KINDS = List.of(ComponentsStoreSettings.class, FixApplicationFactorySettings.class,
            FixMessagesStoreSettings.class, FixSessionsSettingsStoreSettings.class, FixSessionsPluginSettings.class,
            FixMessagesLoggerSettings.class, MessagesPipelineSettings.class, FixAlertsPublisherSettings.class,
            AdminApiExporterSettings.class, HaSettings.class);

    /**
     * @param definitions those of all the engine's components
     * @throws IllegalStateException if there is none of a kind the engine needs
     */
    static void requireNeededKinds(Collection<? extends ComponentDefinition<?>> definitions) {
        KINDS.stream()
                .filter(kind -> kind.getAnnotation(ComponentKind.class).cardinality() == ComponentKind.Cardinality.AT_LEAST_ONE)
                .filter(kind -> definitions.stream().map(ComponentDefinition::getSettings).noneMatch(kind::isInstance))
                .findFirst()
                .ifPresent(kind -> {
                    throw new IllegalStateException("Provide at least one " + kind.getSimpleName());
                });
    }

    /**
     * @throws IllegalArgumentException naming every setting that is refused, not only the first
     */
    static void requireValid(Collection<? extends ComponentDefinition<?>> definitions, ObjectRegistry objects) {
        List<String> refused = definitions.stream().flatMap(definition -> refusals(definition, objects)).collect(Collectors.toList());
        if (!refused.isEmpty()) {
            throw new IllegalArgumentException("Invalid component settings: " + String.join("; ", refused));
        }
    }

    private static Stream<String> refusals(ComponentDefinition<?> definition, ObjectRegistry objects) {
        ComponentSettings<?> settings = definition.getSettings();
        Map<String, String> placeholders = definition.getPlaceholders();
        return Stream.concat(namingComponent(settings, SettingsChecker.violations(settings, placeholders)),
                namingComponent(settings, SettingsChecker.unusableObjects(settings, placeholders, objects)));
    }

    private static Stream<String> namingComponent(ComponentSettings<?> settings, List<String> reasons) {
        return reasons.stream().map(reason -> settings.getClass().getSimpleName() + " '" + settings.getInstanceId() + "': " + reason);
    }
}
