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

/**
 * The definition of a component a running engine can change, with the components store holding it.
 */
public interface StoredComponentDefinition extends ComponentDefinition {

    /**
     * Names the components store that holds this component.
     *
     * @return the store's instance id
     */
    String getComponentsStoreInstanceId();
}
