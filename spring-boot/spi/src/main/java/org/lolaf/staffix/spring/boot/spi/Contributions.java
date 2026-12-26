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
package org.lolaf.staffix.spring.boot.spi;

import lombok.experimental.UtilityClass;

import java.util.Map;

/**
 * Registers what the contributors of this SPI provide.
 */
@UtilityClass
public class Contributions {

    /**
     * Adds a component to those contributed so far.
     *
     * @param registry   the components of its kind, by instance id
     * @param instanceId its instance id
     * @param settings   its settings
     * @param property   the property declaring it, named when it is refused
     * @throws IllegalStateException if a component of its kind already has this instance id
     */
    public static <S> void add(Map<String, S> registry, String instanceId, S settings, String property) {
        if (registry.putIfAbsent(instanceId, settings) != null) {
            throw new IllegalStateException(property + " collides with the component another contributor registered as '" + instanceId + "'");
        }
    }
}
