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
package org.lolaf.staffix.plugins.async;

import lombok.Builder;
import lombok.Getter;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.idling.TimerSlackAwareBackoffIdleStrategy;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.executor.IdleStrategyFactory;
import org.lolaf.staffix.api.metadata.Min;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PowerOfTwo;
import org.lolaf.staffix.api.metadata.Wrapped;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Settings for {@link AsyncFixSessionsPlugin}, the wrapper that runs another plugin's fire-and-forget
 * callbacks on a dedicated consumer thread pool off the latency-critical path.
 *
 * <p>Register this <em>instead of</em> the wrapped plugin's own settings in the components store, passing
 * the wrapped plugin's settings as {@link #delegateSettings}. The wrapper is transparent to session
 * configuration: it reports the delegate's {@code instanceId} and matches the delegate's plugin class,
 * so existing {@code fixSessionPluginsInstanceId(DelegatePlugin.class, id)} references keep working
 * unchanged.
 *
 * <pre>{@code
 * .fixSessionsPlugin(AsyncFixSessionsPluginSettings.builder()
 *         .delegateSettings(MicrometerMonitoringManagerSettings.builder().build())
 *         .queueSize(2048)
 *         .build())
 * }</pre>
 */
@NullMarked
@Getter
@Builder(toBuilder = true)
public class AsyncFixSessionsPluginSettings implements FixSessionsPluginSettings<AsyncFixSessionsPlugin<?>> {

    /**
     * Settings of the plugin being wrapped. Required.
     */
    @NotNull
    @Wrapped
    private final FixSessionsPluginSettings<?> delegateSettings;

    /**
     * Number of consumer threads draining per-session queues, round-robin-assigned. Defaults to {@code 1}.
     */
    @Positive
    @Builder.Default
    private final int consumerThreadPoolSize = 1;

    /**
     * Capacity of each per-session ring buffer. Must be a power of two. Defaults to {@code 1024}.
     */
    @Min(2)
    @PowerOfTwo
    @Builder.Default
    private final int queueSize = 1024;

    /**
     * Behaviour when a session queue is full. Defaults to {@link BackpressurePolicy#DROP}.
     */
    @Builder.Default
    private final BackpressurePolicy backpressurePolicy = BackpressurePolicy.DROP;

    /**
     * Idle strategy for the consumer threads. Null, the default, is a {@link TimerSlackAwareBackoffIdleStrategy}.
     */
    private final @Nullable ObjectRef<IdleStrategyFactory> consumerIdleStrategy;

    /**
     * Idle strategy used by a producing thread to wait for a free slot. Used for every publish under the
     * {@link BackpressurePolicy#BLOCK} policy, and always for the terminal {@code onSessionDestroyed}
     * event (which must never be dropped). Null, the default, is a {@link TimerSlackAwareBackoffIdleStrategy}.
     */
    private final @Nullable ObjectRef<IdleStrategyFactory> producerIdleStrategy;

    /**
     * A session naming the delegate's type resolves to this wrapper, as {@link AsyncFixSessionsPlugin} matches it.
     */
    @Override
    public Set<Class<? extends FixSessionsPlugin<?>>> getPluginTypes() {
        Set<Class<? extends FixSessionsPlugin<?>>> types = new LinkedHashSet<>(FixSessionsPluginSettings.super.getPluginTypes());
        types.addAll(delegateSettings.getPluginTypes());
        return types;
    }
    /**
     * The wrapper is transparent to session configuration and always reports the wrapped plugin's
     * instance id, so a session that referenced the delegate keeps matching through the wrapper.
     * Without a wrapped plugin, which is refused, it is the default one, to name these settings in the refusal.
     */
    @Override
    public String getInstanceId() {
        return delegateSettings == null ? DEFAULT_INSTANCE_ID : delegateSettings.getInstanceId();
    }

    public static class AsyncFixSessionsPluginFactoryImpl implements ComponentFactory<AsyncFixSessionsPlugin<?>, AsyncFixSessionsPluginSettings> {

        @Override
        public Class<AsyncFixSessionsPluginSettings> getSettingsClass() {
            return AsyncFixSessionsPluginSettings.class;
        }

        @Override
        public AsyncFixSessionsPlugin<?> newInstance(AsyncFixSessionsPluginSettings settings, ObjectRegistry objects) {
            return new AsyncFixSessionsPlugin<>(settings, objects);
        }
    }
}
