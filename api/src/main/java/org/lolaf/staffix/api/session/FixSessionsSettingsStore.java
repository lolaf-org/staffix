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
package org.lolaf.staffix.api.session;

import lombok.Value;
import org.lolaf.staffix.api.InstanceIdSupplier;
import org.lolaf.staffix.api.Startable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Consumer;

/**
 * Holds the {@link FixSessionSettings} the engine manages and acts as the bridge between an external configuration
 * source (a directory of files, a database, plain in-memory configuration, ...) and the running engine.
 * <p>
 * A store keeps an in-memory <em>managed</em> collection (exposed through {@link #getSettings()} and {@link #find}) that
 * mirrors the sessions the engine currently knows about. Mutating that collection through {@link #add},
 * {@link #remove} and {@link #update} both updates the backing source (where applicable) and notifies registered
 * {@link Listener}s so that initiators and acceptors can create, tear down or refresh the corresponding sessions.
 * <p>
 * {@link #load()} is deliberately kept separate from those mutators: it only <em>reads</em> the backing source and
 * returns what it finds, leaving reconciliation against the managed collection to the caller (the engine), which
 * computes the difference keyed by {@link FixSessionId} and applies it through {@link #add}/{@link #forget}/
 * {@link #update}.
 * <p>
 * Each store is identified by its {@link #getInstanceId() instance id} and follows the {@link Startable} lifecycle;
 * implementations are typically started by the engine before their settings are consumed.
 */
public interface FixSessionsSettingsStore extends InstanceIdSupplier, Startable<FixSessionsSettingsStore> {

    /**
     * Returns the settings the store currently manages in memory.
     *
     * @return the managed settings; never {@code null}, possibly empty
     */
    Collection<FixSessionSettings> getSettings();

    /**
     * Looks up a managed {@link FixSessionSettings} by its {@link FixSessionId} and {@link FixSession.FixSessionType}.
     * Both are required to match because the same {@link FixSessionId} may be configured for both an initiator and an
     * acceptor session.
     *
     * @param fixSessionId   the id to look up
     * @param fixSessionType whether to look up the initiator or the acceptor session for that id
     * @return the matching settings, or {@link Optional#empty()} if none is managed for that id and type
     */
    Optional<FixSessionSettings> find(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType);

    /**
     * Adds new settings to the managed collection, persisting them to the backing source where applicable, and
     * notifies registered {@link Listener}s via {@link Listener#onAddedSession(FixSessionSettings)}.
     *
     * @param settings the settings to add
     */
    void add(FixSessionSettings settings);

    /**
     * Removes settings from the managed collection, deleting them from the backing source where applicable, and
     * notifies registered {@link Listener}s via {@link Listener#onRemovedSession(FixSessionSettings)}.
     *
     * @param settings the settings to remove
     */
    void remove(FixSessionSettings settings);

    /**
     * Removes settings the last {@link #load} no longer found from the managed collection, as {@link #remove} does but
     * leaving the backing source alone: what held them there may hold another session by now, as when a session's id was
     * edited in its file.
     *
     * @param settings the settings to remove
     */
    void forget(FixSessionSettings settings);

    /**
     * Replaces the managed settings sharing the same {@link FixSessionId} as the given value, persisting the change to
     * the backing source where applicable, and notifies registered {@link Listener}s via
     * {@link Listener#onUpdatedSession(FixSessionSettings, FixSessionSettings)}.
     *
     * @param settings the new value, whose {@link FixSessionId} identifies the managed entry to replace
     */
    void update(FixSessionSettings settings);

    /**
     * Reads and parses the backing source (e.g. disk, database, or in-memory configuration) and returns the
     * {@link FixSessionSettings} discovered there.
     * <p>
     * Implementations <strong>must not</strong> mutate the in-memory managed collection returned by
     * {@link #getSettings()}, and <strong>must not</strong> fire any {@link Listener} callbacks. Reconciling the
     * returned set against the currently managed settings (adding, removing or updating entries) is the
     * responsibility of the caller, which applies the differences through {@link #add(FixSessionSettings)},
     * {@link #forget(FixSessionSettings)} and {@link #update(FixSessionSettings)} so that listeners are notified.
     *
     * @return the settings read from the backing source; never {@code null}
     */
    Set<FixSessionSettings> load();

    /**
     * Whether a change made through {@link #add}, {@link #update} or {@link #remove} survives a restart: false when
     * the store only holds it in memory.
     */
    boolean isPersistent();

    /**
     * What resolves the placeholders of this store's sessions, so settings it did not read itself can be resolved alike.
     * Empty means the {@linkplain ConfigValueResolverChain#defaultChain() default chain}.
     */
    default List<ConfigValueResolver> getConfigValueResolvers() {
        return List.of();
    }

    /**
     * Tells apart the data this store reads: two stores with equal identities see the same sessions, so a change made
     * through one is already in the other.
     *
     * @return empty when the store cannot tell
     */
    default Optional<String> getStorageIdentity() {
        return Optional.empty();
    }

    /**
     * Called by the engine once, right after building the store and before {@link #start()}: a store several engines
     * share, such as a database, keeps each engine's sessions apart by it.
     *
     * @param engineId the engine's {@link org.lolaf.staffix.api.FixEngineBuilder#getInstanceId() instance id}
     * @throws IllegalStateException if the store is already bound to another engine
     */
    void bind(String engineId);

    /**
     * Registers a listener to be notified of changes to the managed settings.
     *
     * @param listener the listener to register
     */
    void register(Listener listener);

    /**
     * Unregisters a previously {@link #register(Listener) registered} listener.
     *
     * @param listener the listener to remove
     */
    void unregister(Listener listener);

    /**
     * Callback contract notified whenever the managed settings of a {@link FixSessionsSettingsStore} change, so that
     * the engine can keep its initiators and acceptors in sync with the configured sessions.
     */
    interface Listener {
        /**
         * Invoked when settings for a new {@link FixSessionId} are added to the store.
         *
         * @param settings the newly added settings
         */
        void onAddedSession(FixSessionSettings settings);

        /**
         * Invoked when settings are removed from the store.
         *
         * @param settings the removed settings
         */
        void onRemovedSession(FixSessionSettings settings);

        /**
         * Invoked when a reload yields a {@link FixSessionSettings} whose {@link FixSessionId} matches an already
         * managed entry but whose value differs from it.
         *
         * @param oldSettings the previously managed settings
         * @param newSettings the reloaded settings replacing it (same {@link FixSessionId}, different value)
         */
        void onUpdatedSession(FixSessionSettings oldSettings, FixSessionSettings newSettings);
    }

    /**
     * Base class for {@link FixSessionsSettingsStore} implementations that centralizes listener bookkeeping and the
     * notification ordering.
     * <p>
     * It implements {@link #add}, {@link #remove} and {@link #update} as a backing-source mutation (delegated to the
     * {@link #onAdd}, {@link #onRemove} and {@link #onUpdate} hooks subclasses provide) followed by the matching
     * {@link Listener} notification. Subclasses therefore only have to manage their storage and need not deal with
     * listeners.
     */
    abstract class AbstractFixSessionSettingsStore extends Startable.SimpleStartable<FixSessionsSettingsStore> implements FixSessionsSettingsStore {

        private final Set<Listener> listeners = new CopyOnWriteArraySet<>();
        private final Map<HeldKey, FixSessionSettings> held = new ConcurrentHashMap<>();
        private final Map<HeldKey, FixSessionSettings> lastLoaded = new ConcurrentHashMap<>();
        private String engineId;

        @Override
        public void bind(String engineId) {
            Objects.requireNonNull(engineId, "engineId");
            if (this.engineId != null && !this.engineId.equals(engineId)) {
                throw new IllegalStateException(getInstanceId() + " is already bound to engine " + this.engineId
                        + ", not " + engineId);
            }
            this.engineId = engineId;
        }

        /**
         * @return the id the engine {@link #bind bound} this store to
         * @throws IllegalStateException if it has not been bound yet
         */
        protected String getEngineId() {
            if (engineId == null) {
                throw new IllegalStateException(getInstanceId() + " is not bound to an engine");
            }
            return engineId;
        }

        /**
         * @return the live set of registered listeners, for subclasses that need to notify them directly
         */
        protected Set<Listener> getListeners() {
            return listeners;
        }

        @Override
        public final Collection<FixSessionSettings> getSettings() {
            return Collections.unmodifiableCollection(held.values());
        }

        @Override
        public final Optional<FixSessionSettings> find(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType) {
            return Optional.ofNullable(held.get(new HeldKey(fixSessionId, fixSessionType)));
        }

        /**
         * Adds to the managed settings without touching the backing source or notifying anyone, for what the store
         * finds at start.
         */
        protected final void hold(FixSessionSettings settings) {
            held.put(HeldKey.of(settings), settings);
        }

        /**
         * Persists new settings, where applicable. Not called for settings the last load read, see {@link #onAdopt}.
         *
         * @return the settings to manage, which listeners are given
         */
        protected abstract FixSessionSettings onAdd(FixSessionSettings settings);

        /**
         * Deletes settings from the backing source, where applicable.
         */
        protected abstract void onRemove(FixSessionSettings settings);

        /**
         * Called instead of {@link #onRemove} for settings the last load no longer found. It does nothing by default.
         *
         * @param settings the settings managed no more
         */
        protected void onForget(FixSessionSettings settings) {
            // nothing to delete
        }

        /**
         * Persists the replacement of the managed entry with the same id and type, where applicable. Not called for settings
         * the last load read, see {@link #onAdopt}.
         *
         * @return the settings to manage, which listeners are given
         */
        protected abstract FixSessionSettings onUpdate(FixSessionSettings settings);

        /**
         * Called instead of {@link #onAdd} and {@link #onUpdate} for settings the last load read, which the backing source
         * has already. It does nothing by default.
         *
         * @param settings the settings to manage from now on
         */
        protected void onAdopt(FixSessionSettings settings) {
            // nothing to persist
        }

        private boolean adoptLoaded(FixSessionSettings settings) {
            FixSessionSettings loaded = lastLoaded.remove(HeldKey.of(settings));
            if (!settings.equals(loaded) || !settings.getPlaceholders().equals(loaded.getPlaceholders())) {
                return false;
            }
            onAdopt(settings);
            return true;
        }

        /**
         * Reads the backing source, without changing the managed settings or notifying anyone.
         */
        protected abstract Set<FixSessionSettings> onLoad();

        @Override
        public void add(FixSessionSettings settings) {
            FixSessionSettings added = adoptLoaded(settings) ? settings : onAdd(settings);
            hold(added);
            for (Listener l : listeners) {
                l.onAddedSession(added);
            }
        }

        @Override
        public void remove(FixSessionSettings settings) {
            remove(settings, this::onRemove);
        }

        @Override
        public void forget(FixSessionSettings settings) {
            remove(settings, this::onForget);
        }

        private void remove(FixSessionSettings settings, Consumer<FixSessionSettings> fromSource) {
            if (settings.equals(held.get(HeldKey.of(settings)))) {
                fromSource.accept(settings);
                held.remove(HeldKey.of(settings));
                lastLoaded.remove(HeldKey.of(settings));
            }
            for (Listener l : listeners) {
                l.onRemovedSession(settings);
            }
        }

        @Override
        public void update(FixSessionSettings settings) {
            FixSessionSettings oldSettings = find(settings.getFixSessionId(), settings.getFixSessionType())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Cannot update unknown FIX session settings " + settings.getFixSessionId()));
            FixSessionSettings updated = adoptLoaded(settings) ? settings : onUpdate(settings);
            hold(updated);
            for (Listener l : listeners) {
                l.onUpdatedSession(oldSettings, updated);
            }
        }

        /**
         * Equal settings are not reconciled, so what equality leaves out, their placeholders, is picked up here.
         */
        @Override
        public Set<FixSessionSettings> load() {
            Set<FixSessionSettings> loaded = onLoad();
            lastLoaded.clear();
            loaded.forEach(settings -> lastLoaded.put(HeldKey.of(settings), settings));
            loaded.forEach(settings -> held.computeIfPresent(HeldKey.of(settings), (key, current) -> current.equals(settings) ? settings : current));
            return loaded;
        }

        @Value
        private static class HeldKey {
            FixSessionId fixSessionId;
            FixSession.FixSessionType fixSessionType;

            static HeldKey of(FixSessionSettings settings) {
                return new HeldKey(settings.getFixSessionId(), settings.getFixSessionType());
            }
        }

        @Override
        public void register(Listener listener) {
            listeners.add(listener);
        }

        @Override
        public void unregister(Listener listener) {
            listeners.remove(listener);
        }
    }
}