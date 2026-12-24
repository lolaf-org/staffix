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
import org.lolaf.staffix.settings.constraints.SettingsConstraints;

import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Refuses components whose settings break the constraints they declare or name an object that is not registered, before any
 * is created.
 */
@UtilityClass
class ComponentsSettingsValidator {

    /**
     * @throws IllegalArgumentException naming every setting that is refused, not only the first
     */
    static void validate(Collection<? extends InstanceProvider<?>> componentsSettings, ObjectRegistry objects) {
        List<String> refused = componentsSettings.stream()
                .flatMap(settings -> Stream.concat(SettingsConstraints.violations(settings).stream(), missingObjects(settings, objects))
                        .map(reason -> settings.getClass().getSimpleName() + " '" + settings.getInstanceId() + "': " + reason))
                .collect(Collectors.toList());
        if (!refused.isEmpty()) {
            throw new IllegalArgumentException("Invalid component settings: " + String.join("; ", refused));
        }
    }

    private static Stream<String> missingObjects(InstanceProvider<?> settings, ObjectRegistry objects) {
        return SettingsConstraints.references(settings).entrySet().stream().flatMap(reference -> {
            try {
                objects.get(reference.getValue());
                return Stream.empty();
            } catch (IllegalArgumentException e) {
                return Stream.of(reference.getKey() + ": " + e.getMessage());
            }
        });
    }
}
