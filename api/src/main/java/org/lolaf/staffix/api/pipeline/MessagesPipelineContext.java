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
package org.lolaf.staffix.api.pipeline;

import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.time.Clock;

/**
 * What a session gives the pipeline being made for it.
 */
public interface MessagesPipelineContext {

    /**
     * The session the pipeline is made for.
     */
    FixSessionId getFixSessionId();

    /**
     * The message types of the session's dictionary.
     */
    MessageTypeRegistry getMessageTypeRegistry();

    /**
     * The session's clock, which dates the sent messages in the log.
     */
    Clock getClock();

    /**
     * The session's probes, where a pipeline adds what is worth watching.
     */
    Probes getProbes();

    /**
     * The session's store as its module made it: its failures are thrown, so a pipeline can write again what failed.
     */
    FixSessionMessagesStore getStore();

    /**
     * The settings of {@link #getStore()}, whose resource check and alert delay a pipeline that writes to it applies.
     */
    FixMessagesStoreSettings getStoreSettings();

    /**
     * The session's logger as its module made it, throwing its failures; one that logs nothing when it has none.
     */
    FixMessagesLogger.Logger getLogger();

    /**
     * Null for a session without a logger.
     */
    @Nullable
    FixMessagesLoggerSettings getLoggerSettings();

    /**
     * Wraps the store the session calls, so that its failures raise the session's alerts instead of reaching it, and
     * its messages are only read while it is started. Called once at most, as it adds its probes to the session's.
     *
     * @param store the store as the session should see it
     */
    FixSessionMessagesStore guard(FixSessionMessagesStore store);

    /**
     * As {@link #guard(FixSessionMessagesStore)}, for a logger. Called once at most.
     *
     * @param logger the logger as the session should see it
     */
    FixMessagesLogger.Logger guard(FixMessagesLogger.Logger logger);

    /**
     * How the session is replicated; {@link ReplicationMode#NONE} for not at all.
     */
    ReplicationMode getReplicationMode();

    /**
     * Makes the replication of a replicated session. Called once at most, as it adds its probes to the session's.
     *
     * @param store the session's store, guarded, which the replication reads for the snapshots of its followers
     */
    SessionReplication replication(FixSessionMessagesStore store);

    /**
     * Wraps a store so that each of its writes is replicated once stored, and that the replication starts and stops
     * with it.
     *
     * @param store       the session's store, guarded: the replication goes on while its storage is down
     * @param replication what {@link #replication} returned for that store
     */
    FixSessionMessagesStore replicated(FixSessionMessagesStore store, SessionReplication replication);
}
