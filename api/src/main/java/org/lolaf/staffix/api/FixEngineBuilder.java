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
import lombok.Builder;
import lombok.Getter;
import lombok.Singular;
import lombok.experimental.SuperBuilder;
import org.lolaf.staffix.api.admin.AdminApiExporterSettings;
import org.lolaf.staffix.api.application.FixApplicationFactorySettings;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.ha.HaSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;

/**
 * Declares what a {@link FixEngine} owns before it is built: the session settings stores it reads sessions from, the
 * application factories, and the components stores holding the message stores, message loggers, messages pipelines, alerts
 * publishers and session plugins its sessions may name.
 *
 * <p>There can be several of each because a session names the one it wants by instance id, so an engine can run a file
 * store for one counterparty and an in-memory store for another.
 */
@Getter
@SuperBuilder(toBuilder = true)
public class FixEngineBuilder implements InstanceIdSupplier {
    /**
     * Names this engine, so more than one can run in a process and be told apart in metrics and logs.
     */
    @Builder.Default
    private final String instanceId = ComponentSettings.DEFAULT_INSTANCE_ID;
    /**
     * The admin API to expose the engine through, if any. JMX is the shipped implementation.
     */
    private AdminApiExporterSettings adminApiExporter;
    /**
     * Replicates the sessions' stores to a follower engine that takes over when it is elected leader. Without it, a
     * session asking for replication is refused.
     */
    private HaSettings highAvailability;
    /**
     * Where sessions are read from. More than one is allowed, so sessions built in code can sit beside sessions
     * loaded from files.
     */
    @Singular
    private List<FixSessionsSettingsStoreSettings> fixSessionsSettingsStores;
    /**
     * Where the message stores, message loggers, messages pipelines, alerts publishers and session plugins come from,
     * which sessions name by instance id. With more than one store, an instance id is unique across them all.
     */
    @Singular
    private List<ComponentsStoreSettings> componentsStores;
    /**
     * The application factories available to sessions, named the same way.
     */
    @Singular
    private List<FixApplicationFactorySettings> fixApplicationFactories;
    /**
     * Runs the work of sessions that are disconnected, for every initiator and acceptor of this engine.
     *
     * <p>A connected session is owned by the IO thread of its connection, which is what lets the engine touch a
     * session's state without locking. A disconnected session has no such thread, so this one stands in for it:
     * sending while down, a timer firing on a session that is already gone, an event to log. Sharing one thread
     * across every session costs nothing, that work being rare and small, and keeps the guarantee whole.
     *
     * <p>Left unset, the engine creates a single daemon thread and shuts it down with itself. Supply one to pool it
     * with the rest of the application's threads; the engine then never shuts it down.
     *
     * <p>A supplied executor <b>must be single threaded</b>. It stands in for the one IO thread that owns a
     * connected session, and two of its threads running a session's work at once would be exactly the concurrency
     * this exists to remove: sequence numbers taken twice, state written from both sides.
     */
    private ExecutorService disconnectedSessionsExecutor;
    /**
     * The objects that components' settings name with an {@link ObjectRef}. See
     * {@link FixEngineBuilderBuilder#registerObject}.
     */
    @Getter(AccessLevel.NONE)
    private Map<ObjectRef<?>, Object> registeredObjects;
    /**
     * Gives the objects that are not registered on this builder, such as an application context's beans.
     */
    @Builder.Default
    private ObjectRegistry objectRegistry = ObjectRegistry.empty();

    /**
     * Everything components' settings may name.
     *
     * @return the objects registered on this builder, then those of the registry it was given
     */
    public ObjectRegistry getObjectRegistry() {
        return registeredObjects == null ? objectRegistry : ObjectRegistry.ofRefs(registeredObjects).orElse(objectRegistry);
    }

    /**
     * Builds the engine, which is not started.
     *
     * @throws IllegalArgumentException if a component's settings are not valid
     * @throws IllegalStateException    if a kind of component the engine needs is missing
     */
    public FixEngine instance() {
        return ComponentSettings.getSpiInstance(this, FixEngine.FixEngineFactory.class, getObjectRegistry());
    }

    public abstract static class FixEngineBuilderBuilder<C extends FixEngineBuilder, B extends FixEngineBuilderBuilder<C, B>> {

        /**
         * Registers an object that components' settings may name.
         *
         * @param ref    what the settings name it by, with its description and the components it is for, if any
         * @param object the object, which the engine never closes
         * @throws IllegalArgumentException if another object has that name
         */
        public <T> B registerObject(ObjectRef<T> ref, T object) {
            Map<ObjectRef<?>, Object> objects = registeredObjects == null ? new HashMap<>() : new HashMap<>(registeredObjects);
            if (objects.keySet().stream().anyMatch(registered -> registered.getName().equals(ref.getName()))) {
                throw new IllegalArgumentException("Two objects are registered as '" + ref.getName() + "'");
            }
            objects.put(ref, Objects.requireNonNull(object, ref.getName()));
            return registeredObjects(objects);
        }

        private B registeredObjects(Map<ObjectRef<?>, Object> registeredObjects) {
            this.registeredObjects = registeredObjects;
            return self();
        }
    }
}