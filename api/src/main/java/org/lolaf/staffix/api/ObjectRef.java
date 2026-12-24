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
package org.lolaf.staffix.api;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;

/**
 * Names an object that a component's settings cannot hold as data, such as a {@code DataSource} or an executor. The
 * object itself is registered on the engine, and the component's {@link Factory} gets it from the
 * {@link ObjectRegistry}.
 *
 * @param <T> the type of the object
 */
@Value
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class ObjectRef<T> {

    String name;
    Class<T> type;

    /**
     * @param name the name the object is registered by, unique among all of the engine's objects whatever their type
     * @param type what the setting needs the object to be; the object may be of a subtype
     * @throws IllegalArgumentException if the name is blank
     */
    public static <T> ObjectRef<T> of(String name, Class<T> type) {
        if (name.isBlank()) {
            throw new IllegalArgumentException("The name of a " + type.getSimpleName() + " must not be blank");
        }
        return new ObjectRef<>(name, type);
    }
}
