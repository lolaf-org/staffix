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

import java.util.Optional;
import java.util.Set;

/**
 * The objects a component's document names because it cannot hold them, such as a {@code DataSource} or an
 * {@code SSLContext}: those registered on the engine, or an application context's beans.
 */
public interface NamedObjects {

    /**
     * Looks an object up.
     *
     * @param name the name a document refers to it by
     * @return the object, empty when nothing has that name
     */
    Optional<Object> find(String name);

    /**
     * Lists what a setting of a type may refer to, for a form to offer.
     *
     * @param type the setting's type
     * @return the names of the objects of that type
     */
    Set<String> getNames(Class<?> type);
}
