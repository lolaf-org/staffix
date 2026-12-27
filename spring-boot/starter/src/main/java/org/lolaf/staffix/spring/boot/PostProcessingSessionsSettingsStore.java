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
package org.lolaf.staffix.spring.boot;

import lombok.Getter;
import lombok.Value;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.session.*;
import org.lolaf.staffix.spring.boot.spi.FixSessionSettingsPostProcessor;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Decorates a {@link FixSessionsSettingsStore} so that every {@link FixSessionSettings} read out of it, or given to its
 * listeners, went through the configured {@link FixSessionSettingsPostProcessor}s. Used by the starter to give Spring
 * modules a single place to amend session settings (e.g. auto-attach a monitoring plugin id) without each store impl
 * having to know about it.
 * <p>
 * The decorated store holds the settings as they are in its source, and is given these back: it neither removes nor
 * recognizes as loaded settings that differ from its own.
 */
final class PostProcessingSessionsSettingsStore implements FixSessionsSettingsStore {

    private final FixSessionsSettingsStore delegate;
    private final List<FixSessionSettingsPostProcessor> postProcessors;
    private final Map<FixSessionSettings, FixSessionSettings> lastLoadedByProcessed;

    PostProcessingSessionsSettingsStore(FixSessionsSettingsStore delegate, List<FixSessionSettingsPostProcessor> postProcessors) {
        this.delegate = delegate;
        this.postProcessors = postProcessors;
        this.lastLoadedByProcessed = new ConcurrentHashMap<>();
    }

    private FixSessionSettings apply(FixSessionSettings s) {
        FixSessionSettings current = s;
        for (FixSessionSettingsPostProcessor p : postProcessors) {
            current = p.postProcess(current);
        }
        return current;
    }

    private FixSessionSettings held(FixSessionSettings processed) {
        return delegate.find(processed.getFixSessionId(), processed.getFixSessionType())
                .filter(held -> apply(held).equals(processed))
                .orElse(processed);
    }

    private FixSessionSettings loaded(FixSessionSettings processed) {
        FixSessionSettings loaded = lastLoadedByProcessed.remove(processed);
        return loaded != null && loaded.getPlaceholders().equals(processed.getPlaceholders()) ? loaded : processed;
    }

    @Override
    public Collection<FixSessionSettings> getSettings() {
        return delegate.getSettings().stream().map(this::apply).toList();
    }

    @Override
    public Optional<FixSessionSettings> find(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType) {
        return delegate.find(fixSessionId, fixSessionType).map(this::apply);
    }

    @Override
    public void add(FixSessionSettings settings) {
        delegate.add(loaded(settings));
    }

    @Override
    public void remove(FixSessionSettings settings) {
        delegate.remove(held(settings));
    }

    @Override
    public void forget(FixSessionSettings settings) {
        delegate.forget(held(settings));
    }

    @Override
    public void update(FixSessionSettings settings) {
        delegate.update(loaded(settings));
    }

    @Override
    public Set<FixSessionSettings> load() {
        Set<FixSessionSettings> loaded = delegate.load();
        lastLoadedByProcessed.clear();
        loaded.forEach(settings -> lastLoadedByProcessed.put(apply(settings), settings));
        return Set.copyOf(lastLoadedByProcessed.keySet());
    }

    @Override
    public Optional<String> getStorageIdentity() {
        return delegate.getStorageIdentity();
    }

    @Override
    public List<ConfigValueResolver> getConfigValueResolvers() {
        return delegate.getConfigValueResolvers();
    }

    @Override
    public boolean isPersistent() {
        return delegate.isPersistent();
    }

    @Override
    public void bind(String engineId) {
        delegate.bind(engineId);
    }

    @Override
    public void register(Listener listener) {
        delegate.register(new PostProcessingListener(this, listener));
    }

    @Override
    public void unregister(Listener listener) {
        delegate.unregister(new PostProcessingListener(this, listener));
    }

    @Override
    public String getInstanceId() {
        return delegate.getInstanceId();
    }

    @Override
    public boolean isStarted() {
        return delegate.isStarted();
    }

    @Override
    public FixSessionsSettingsStore start() {
        delegate.start();
        return this;
    }

    @Override
    public FixSessionsSettingsStore stop(Deadline deadline) {
        delegate.stop(deadline);
        return this;
    }

    /**
     * Two are equal for the same listener, which unregisters it.
     */
    @Value
    private static class PostProcessingListener implements Listener {

        PostProcessingSessionsSettingsStore store;
        Listener listener;

        @Override
        public void onAddedSession(FixSessionSettings settings) {
            listener.onAddedSession(store.apply(settings));
        }

        @Override
        public void onRemovedSession(FixSessionSettings settings) {
            listener.onRemovedSession(store.apply(settings));
        }

        @Override
        public void onUpdatedSession(FixSessionSettings oldSettings, FixSessionSettings newSettings) {
            listener.onUpdatedSession(store.apply(oldSettings), store.apply(newSettings));
        }
    }

    /**
     * Adapter {@link FixSessionsSettingsStoreSettings} that wraps another settings instance and,
     * when {@link #instance()} is called, decorates the resulting store with post-processors.
     */
    static final class Settings implements FixSessionsSettingsStoreSettings {

        @Getter
        private final FixSessionsSettingsStoreSettings delegate;
        private final List<FixSessionSettingsPostProcessor> postProcessors;

        Settings(FixSessionsSettingsStoreSettings delegate,
                 List<FixSessionSettingsPostProcessor> postProcessors) {
            this.delegate = delegate;
            this.postProcessors = postProcessors;
        }

        @Override
        public String getInstanceId() {
            return delegate.getInstanceId();
        }

        @Override
        public FixSessionsSettingsStore instance(ObjectRegistry objects) {
            return new PostProcessingSessionsSettingsStore(delegate.instance(objects), postProcessors);
        }
    }
}