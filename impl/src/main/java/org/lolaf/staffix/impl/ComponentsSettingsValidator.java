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
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentDefinition;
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

    /**
     * @param componentsSettings those of the components set when the engine is built
     * @param definitions        those of the components stores
     * @throws IllegalArgumentException naming every setting that is refused, not only the first
     */
    static void validate(Collection<? extends InstanceProvider<?>> componentsSettings, Collection<? extends ComponentDefinition> definitions,
                         ObjectRegistry objects) {
        requireNone(Stream.concat(
                componentsSettings.stream().flatMap(settings -> refusals(settings, Map.of(), objects)),
                definitions.stream().flatMap(definition -> refusals(definition.getSettings(), definition.getPlaceholders(), objects))));
    }

    /**
     * Only checks the objects named, for components that may hold sessions' settings: these are checked on their own, once
     * they have their defaults.
     *
     * @throws IllegalArgumentException naming every setting that is refused, not only the first
     */
    static void validateObjects(Collection<? extends InstanceProvider<?>> componentsSettings, ObjectRegistry objects) {
        requireNone(componentsSettings.stream().flatMap(settings -> namingComponent(settings, SettingsConstraints.unusableObjects(settings, objects))));
    }

    private static Stream<String> refusals(InstanceProvider<?> settings, Map<String, String> placeholders, ObjectRegistry objects) {
        return Stream.concat(namingComponent(settings, SettingsConstraints.violations(settings, placeholders)),
                namingComponent(settings, SettingsConstraints.unusableObjects(settings, placeholders, objects)));
    }

    private static Stream<String> namingComponent(InstanceProvider<?> settings, List<String> reasons) {
        return reasons.stream().map(reason -> settings.getClass().getSimpleName() + " '" + settings.getInstanceId() + "': " + reason);
    }

    private static void requireNone(Stream<String> refusals) {
        List<String> refused = refusals.collect(Collectors.toList());
        if (!refused.isEmpty()) {
            throw new IllegalArgumentException("Invalid component settings: " + String.join("; ", refused));
        }
    }
}
