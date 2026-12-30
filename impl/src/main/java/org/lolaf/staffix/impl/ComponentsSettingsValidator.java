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
import org.lolaf.staffix.settings.constraints.SettingsConstraints;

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
class ComponentsSettingsValidator {

    private static final List<Class<?>> KINDS = List.of(ComponentsStoreSettings.class, FixApplicationFactorySettings.class,
            FixMessagesStoreSettings.class, FixSessionsSettingsStoreSettings.class, FixSessionsPluginSettings.class,
            FixMessagesLoggerSettings.class, MessagesPipelineSettings.class, FixAlertsPublisherSettings.class,
            AdminApiExporterSettings.class, HaSettings.class);

    /**
     * @param componentsSettings those of all the engine's components
     * @throws IllegalStateException if there is none of a kind the engine needs
     */
    static void requireNeededKinds(Collection<? extends ComponentSettings<?>> componentsSettings) {
        KINDS.stream()
                .filter(kind -> kind.getAnnotation(ComponentKind.class).cardinality() == ComponentKind.Cardinality.AT_LEAST_ONE)
                .filter(kind -> componentsSettings.stream().noneMatch(kind::isInstance))
                .findFirst()
                .ifPresent(kind -> {
                    throw new IllegalStateException("Provide at least one " + kind.getSimpleName());
                });
    }

    /**
     * @param componentsSettings those of the components set when the engine is built
     * @param definitions        those of the components stores
     * @throws IllegalArgumentException naming every setting that is refused, not only the first
     */
    static void validate(Collection<? extends ComponentSettings<?>> componentsSettings, Collection<? extends ComponentDefinition<?>> definitions,
                         ObjectRegistry objects) {
        requireNone(Stream.concat(
                componentsSettings.stream().flatMap(settings -> refusals(settings, Map.of(), objects)),
                definitions.stream().flatMap(definition -> refusals(definition.getSettings(), definition.getPlaceholders(), objects))));
    }

    /**
     * Only checks the objects named: the components a store holds are checked as the definitions it gives.
     *
     * @throws IllegalArgumentException naming every setting that is refused, not only the first
     */
    static void validateStores(Collection<ComponentsStoreSettings> stores, ObjectRegistry objects) {
        requireNone(stores.stream().flatMap(settings -> namingComponent(settings, SettingsConstraints.unusableObjects(settings, objects))));
    }

    private static Stream<String> refusals(ComponentSettings<?> settings, Map<String, String> placeholders, ObjectRegistry objects) {
        return Stream.concat(namingComponent(settings, SettingsConstraints.violations(settings, placeholders)),
                namingComponent(settings, SettingsConstraints.unusableObjects(settings, placeholders, objects)));
    }

    private static Stream<String> namingComponent(ComponentSettings<?> settings, List<String> reasons) {
        return reasons.stream().map(reason -> settings.getClass().getSimpleName() + " '" + settings.getInstanceId() + "': " + reason);
    }

    private static void requireNone(Stream<String> refusals) {
        List<String> refused = refusals.collect(Collectors.toList());
        if (!refused.isEmpty()) {
            throw new IllegalArgumentException("Invalid component settings: " + String.join("; ", refused));
        }
    }
}
