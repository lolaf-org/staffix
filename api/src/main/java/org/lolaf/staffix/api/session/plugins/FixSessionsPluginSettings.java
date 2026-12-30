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
package org.lolaf.staffix.api.session.plugins;

import org.lolaf.staffix.api.Factory;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.metadata.SelectedBy;

import java.util.Set;

/**
 * Settings for a session plugin, resolved through the {@link org.lolaf.staffix.api.Factory} SPI.
 *
 * <p>The async and throttling wrappers implement this too, reporting the delegate's instance id and plugin
 * class, which is how they stay invisible to a session's configuration.
 */
@ComponentKind(value = "session-plugin", changeableAtRuntime = true)
@SelectedBy(setting = "fixSessionPluginsInstanceIds", whenUnnamed = SelectedBy.WhenUnnamed.NONE,
        whenUnknown = SelectedBy.WhenUnknown.REFUSED_ONCE_ANY_REGISTERED)
public interface FixSessionsPluginSettings<T extends FixSessionsPlugin<?>> extends ComponentSettings<T> {

    /**
     * The plugin types this serves, as a session names them in
     * {@link org.lolaf.staffix.api.session.FixSessionSettings#getFixSessionPluginsInstanceIds()}. Defaults to the
     * declared type argument; a wrapper adds its delegate's.
     */
    default Set<Class<? extends FixSessionsPlugin<?>>> getPluginTypes() {
        return Set.of(PluginTypes.declaredBy(getClass()));
    }

    /**
     * Two session plugins of different types may share an instance id, as a session names a plugin by both.
     */
    @Override
    default boolean isSameComponent(ComponentSettings<?> other) {
        return getClass() == other.getClass() && getInstanceId().equals(other.getInstanceId());
    }

    @Override
    default T instance(ObjectRegistry objects) {
        return (T) ComponentSettings.getSpiInstance(this, FixSessionsPluginFactory.class, objects);
    }

    /**
     * The service provider that builds a sessions plugin from its settings class; see {@link Factory}.
     *
     * @param <S> the settings class it serves
     */
    interface FixSessionsPluginFactory<S> extends Factory<FixSessionsPlugin<?>, S> {

    }
}