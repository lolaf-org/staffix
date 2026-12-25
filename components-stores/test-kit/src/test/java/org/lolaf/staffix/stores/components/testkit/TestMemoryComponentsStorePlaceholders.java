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
package org.lolaf.staffix.stores.components.testkit;

import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;

/**
 * Here rather than with the memory store: tests of the document module use that store, so it cannot depend on this kit.
 */
class TestMemoryComponentsStorePlaceholders extends AbstractComponentsStorePlaceholdersTest {

    @Override
    protected ComponentsStore openStore() {
        return MemoryComponentsStoreSettings.builder().build().instance();
    }
}
