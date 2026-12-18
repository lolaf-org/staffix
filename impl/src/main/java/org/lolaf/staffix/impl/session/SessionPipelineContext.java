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
package org.lolaf.staffix.impl.session;

import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.ha.FixEngineHa;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.VoidMessageLogger;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.pipeline.MessagesPipelineContext;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.impl.FixSessionRuntimeDependencies;
import org.lolaf.staffix.impl.pipeline.ReplicatedStore;

/**
 * What one session gives its pipeline, with the guards and the replication the engine puts around its store and logger.
 */
@Getter
final class SessionPipelineContext implements MessagesPipelineContext {

    private final FixSessionId fixSessionId;
    private final MessageTypeRegistry messageTypeRegistry;
    private final Clock clock;
    private final Probes probes;
    private final FixSessionMessagesStore store;
    private final FixMessagesStoreSettings storeSettings;
    private final FixMessagesLogger.Logger logger;
    @Nullable
    private final FixMessagesLoggerSettings loggerSettings;
    private final FixSessionSettings fixSessionSettings;
    private final UnderlyingResourceChecker underlyingResourceChecker;
    private final FixEngineHa fixEngineHa;

    SessionPipelineContext(String fixInstanceId, FixSessionSettings settings, MessageTypeRegistry messageTypeRegistry, Clock clock,
                           Probes probes, FixSessionRuntimeDependencies runtimeDependencies) {
        this.fixSessionId = settings.getFixSessionId();
        this.messageTypeRegistry = messageTypeRegistry;
        this.clock = clock;
        this.probes = probes;
        this.store = runtimeDependencies.getFixMessagesStore().getStore(fixSessionId, probes);
        this.storeSettings = runtimeDependencies.getFixMessagesStoreSettings();
        this.logger = runtimeDependencies.getFixMessagesLogger() == null ? VoidMessageLogger.getInstance()
                : runtimeDependencies.getFixMessagesLogger().getLogger(runtimeDependencies.getEngineId(), fixInstanceId,
                fixSessionId, messageTypeRegistry, probes);
        this.loggerSettings = runtimeDependencies.getFixMessagesLoggerSettings();
        this.fixSessionSettings = settings;
        this.underlyingResourceChecker = runtimeDependencies.getUnderlyingResourceChecker();
        this.fixEngineHa = runtimeDependencies.getFixEngineHa();
    }

    @Override
    public FixSessionMessagesStore guard(FixSessionMessagesStore store) {
        GuardedFixSessionMessagesStore guard = new GuardedFixSessionMessagesStore(store, fixSessionId, storeSettings, underlyingResourceChecker);
        probes.add(guard.getProbe());
        probes.add(guard.getLostWritesProbe());
        return guard;
    }

    /**
     * The logger of a session configured with none is left as it is: it has nothing to fail at.
     */
    @Override
    public FixMessagesLogger.Logger guard(FixMessagesLogger.Logger logger) {
        if (loggerSettings == null) {
            return logger;
        }
        FailSafeFixMessagesLogger guard = new FailSafeFixMessagesLogger(logger, fixSessionId, loggerSettings, underlyingResourceChecker);
        probes.add(guard.getProbe());
        return guard;
    }

    @Override
    public ReplicationMode getReplicationMode() {
        return fixSessionSettings.getHighAvailability().getReplicationMode();
    }

    @Override
    public SessionReplication replication(FixSessionMessagesStore store) {
        return fixEngineHa.replication(fixSessionSettings, store, probes);
    }

    @Override
    public FixSessionMessagesStore replicated(FixSessionMessagesStore store, SessionReplication replication) {
        return new ReplicatedStore(store, replication);
    }
}
