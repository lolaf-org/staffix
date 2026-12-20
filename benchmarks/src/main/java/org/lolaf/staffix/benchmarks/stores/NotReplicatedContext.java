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
package org.lolaf.staffix.benchmarks.stores;

import lombok.Getter;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.pipeline.MessagesPipelineContext;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.benchmarks.impl.NoOpMessagesLogger;
import org.lolaf.staffix.impl.session.ClockImpl;

import java.util.List;

/**
 * A session without replication whose store and logger are used unguarded, over {@link NoOpMessagesStore}.
 */
@Getter
class NotReplicatedContext implements MessagesPipelineContext {

    static final Probes NO_PROBES = new NoProbes();

    private final FixSessionId fixSessionId;
    private final MessageTypeRegistry messageTypeRegistry;
    private final Clock clock;
    private final Probes probes;
    private final FixSessionMessagesStore store;
    private final FixMessagesStoreSettings storeSettings;
    private final FixMessagesLogger.Logger logger;
    private final FixMessagesLoggerSettings loggerSettings;

    NotReplicatedContext(NoOpMessagesLogger messagesLogger) {
        this.fixSessionId = FixSessionId.of("benchmark", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
        this.messageTypeRegistry = MessageTypeRegistry.Registry.getInstance(FixDictionaryId.of("benchmarks", FixRegularVersion.VERSION_44));
        this.clock = ClockImpl.get();
        this.probes = NO_PROBES;
        this.store = new NoOpMessagesStore().getStore(fixSessionId, probes);
        this.storeSettings = NoOpMessagesStore.Settings.INSTANCE;
        this.logger = messagesLogger.getLogger("engine", "instance", fixSessionId, messageTypeRegistry, probes);
        this.loggerSettings = messagesLogger.settings();
    }

    @Override
    public FixSessionMessagesStore guard(FixSessionMessagesStore store) {
        return store;
    }

    @Override
    public FixMessagesLogger.Logger guard(FixMessagesLogger.Logger logger) {
        return logger;
    }

    @Override
    public ReplicationMode getReplicationMode() {
        return ReplicationMode.NONE;
    }

    @Override
    public SessionReplication newReplication(FixSessionMessagesStore store) {
        throw new UnsupportedOperationException("Not replicated");
    }

    private static class NoProbes implements Probes {

        @Override
        public void add(Probe probe) {
            // nothing to do
        }

        @Override
        public boolean remove(String name) {
            return false;
        }

        @Override
        public List<Probe> list() {
            return List.of();
        }
    }
}
