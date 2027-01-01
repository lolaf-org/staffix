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

import org.lolaf.staffix.api.session.ConfigValueResolver;

import java.util.List;

/**
 * Holds the components an engine can change while it runs: message stores, message loggers, messages pipelines, alerts
 * publishers and session plugins.
 *
 * <p>The engine creates what {@link #load()} returns. It creates, starts and stops the components, which the store never
 * does.
 */
public interface ComponentsStore extends Component {

    /**
     * Called by the engine once, before {@link #load()}: a store several engines share, such as a database, keeps each
     * engine's components apart by it. Does nothing by default, for a store that is one engine's own.
     *
     * @param engineId the engine's {@link org.lolaf.staffix.api.FixEngineBuilder#getInstanceId() instance id}
     */
    default void bind(String engineId) {
    }

    /**
     * Reads the components, once, when the engine is built.
     *
     * @return the components, in the order the engine creates those of one kind
     * @throws IllegalArgumentException if one cannot be used, which stops the engine from being built
     */
    List<ComponentDefinition<?>> load();

    /**
     * Adds a component, or replaces the {@linkplain ComponentSettings#isSameComponent same} one. A persistent store keeps
     * the {@code ${...}} placeholders of the one it replaces where the value is unchanged, and never saves what one resolves
     * to in its place.
     *
     * @param definition what to keep
     * @param <S>        the component's settings
     * @return the component as saved, its document with the placeholders kept
     * @throws IllegalStateException if a plain value replaces the placeholder of a secret, which only another may
     */
    <S extends ComponentSettings<?>> ComponentDefinition<S> save(ComponentDefinition<S> definition);

    /**
     * Removes a component, if the store has it.
     *
     * @param definition the component, or one that {@linkplain ComponentSettings#isSameComponent is the same}
     */
    void remove(ComponentDefinition<?> definition);

    /**
     * Tells whether what is saved is still there once the application restarts.
     *
     * @return false when the store only keeps it in memory
     */
    boolean isPersistent();

    /**
     * Resolves the {@code ${...}} placeholders of the documents meant for this store.
     *
     * @return the resolvers, asked in order, empty to use the default ones
     */
    List<ConfigValueResolver> getConfigValueResolvers();
}
