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

import org.lolaf.staffix.api.Factory;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.metadata.ComponentKind;

/**
 * Settings of a {@link ComponentsStore}.
 */
@ComponentKind(value = "components-store", cardinality = ComponentKind.Cardinality.AT_LEAST_ONE)
public interface ComponentsStoreSettings extends InstanceProvider<ComponentsStore> {

    @Override
    default ComponentsStore instance(ObjectRegistry objects) {
        return (ComponentsStore) InstanceProvider.getSpiInstance(this, ComponentsStoreFactory.class, objects);
    }

    /**
     * The service provider that builds a components store from its settings class; see {@link Factory}.
     *
     * @param <S> the settings class it serves
     */
    interface ComponentsStoreFactory<S> extends Factory<ComponentsStore, S> {

    }
}
