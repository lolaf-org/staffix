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
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Refuses components whose settings break the constraints they declare, or name an object that is not registered or is for
 * other components, before any is created.
 */
@UtilityClass
class ComponentsSettingsValidator {

    /**
     * @throws IllegalArgumentException naming every setting that is refused, not only the first
     */
    static void validate(Collection<? extends InstanceProvider<?>> componentsSettings, ObjectRegistry objects) {
        requireNoneRefused(componentsSettings, settings -> Stream.concat(SettingsConstraints.violations(settings).stream(),
                SettingsConstraints.unusableObjects(settings, objects).stream()));
    }

    /**
     * Only checks the objects named, for components that may hold sessions' settings: these are checked on their own, once
     * they have their defaults.
     *
     * @throws IllegalArgumentException naming every setting that is refused, not only the first
     */
    static void validateObjects(Collection<? extends InstanceProvider<?>> componentsSettings, ObjectRegistry objects) {
        requireNoneRefused(componentsSettings, settings -> SettingsConstraints.unusableObjects(settings, objects).stream());
    }

    private static void requireNoneRefused(Collection<? extends InstanceProvider<?>> componentsSettings, Function<InstanceProvider<?>, Stream<String>> refusals) {
        List<String> refused = componentsSettings.stream()
                .flatMap(settings -> refusals.apply(settings)
                        .map(reason -> settings.getClass().getSimpleName() + " '" + settings.getInstanceId() + "': " + reason))
                .collect(Collectors.toList());
        if (!refused.isEmpty()) {
            throw new IllegalArgumentException("Invalid component settings: " + String.join("; ", refused));
        }
    }
}
