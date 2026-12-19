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

import lombok.RequiredArgsConstructor;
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

import java.util.List;

/**
 * A session without replication whose store and logger are used unguarded, over {@link NoOpMessagesStore}.
 */
@RequiredArgsConstructor
class NotReplicatedContext implements MessagesPipelineContext {

    static final Probes NO_PROBES = new NoProbes();

    private final FixSessionId fixSessionId;
    private final MessageTypeRegistry messageTypeRegistry;
    private final Clock clock;
    private final FixSessionMessagesStore store;
    private final FixMessagesLogger.Logger logger;
    private final FixMessagesLoggerSettings loggerSettings;

    @Override
    public FixSessionId getFixSessionId() {
        return fixSessionId;
    }

    @Override
    public MessageTypeRegistry getMessageTypeRegistry() {
        return messageTypeRegistry;
    }

    @Override
    public Clock getClock() {
        return clock;
    }

    @Override
    public Probes getProbes() {
        return NO_PROBES;
    }

    @Override
    public FixSessionMessagesStore getStore() {
        return store;
    }

    @Override
    public FixMessagesStoreSettings getStoreSettings() {
        return NoOpMessagesStore.Settings.INSTANCE;
    }

    @Override
    public FixMessagesLogger.Logger getLogger() {
        return logger;
    }

    @Override
    public FixMessagesLoggerSettings getLoggerSettings() {
        return loggerSettings;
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
    public SessionReplication replication(FixSessionMessagesStore store) {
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
