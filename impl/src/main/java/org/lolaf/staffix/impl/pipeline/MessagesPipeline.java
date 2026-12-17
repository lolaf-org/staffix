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
package org.lolaf.staffix.impl.pipeline;

import lombok.AllArgsConstructor;
import lombok.Value;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.time.Clock;

/**
 * The three parts of one session's pipeline. Each scenario has its own implementation, picked here once, so that no
 * message pays for finding out how it is recorded.
 */
@Value
@AllArgsConstructor
public class MessagesPipeline {

    OutgoingMessagesPipeline outgoing;
    IncomingMessagesPipeline incoming;
    SessionPipeline session;

    /**
     * A pipeline writing to the store and the logger on the session's thread, for a session that is not replicated.
     *
     * @param store  the session's store
     * @param logger the session's logger
     * @param clock  the session's clock, which dates the sent messages in the log
     */
    public static MessagesPipeline direct(FixSessionMessagesStore store, FixMessagesLogger.Logger logger, Clock clock) {
        return direct(new DirectOutgoingMessagesPipeline(store, logger, clock), store, logger);
    }

    /**
     * As {@link #direct}, for a session replicated without waiting for its follower.
     *
     * @param store       the session's store, guarded
     * @param replication what replicates what the store has
     * @param logger      the session's logger
     * @param clock       the session's clock, which dates the sent messages in the log
     */
    public static MessagesPipeline directAsyncReplicated(FixSessionMessagesStore store, SessionReplication replication,
                                                         FixMessagesLogger.Logger logger, Clock clock) {
        ReplicatedStore replicated = new ReplicatedStore(store, replication);
        return direct(new AsyncReplicatedDirectOutgoingMessagesPipeline(replicated, logger, clock), replicated, logger);
    }

    /**
     * As {@link #direct}, for a session whose messages only go out once its follower has them.
     *
     * @param store       the session's store, guarded
     * @param replication what replicates what the store has
     * @param logger      the session's logger
     * @param clock       the session's clock, which dates the sent messages in the log
     */
    public static MessagesPipeline directSyncReplicated(FixSessionMessagesStore store, SessionReplication replication,
                                                        FixMessagesLogger.Logger logger, Clock clock) {
        ReplicatedStore replicated = new ReplicatedStore(store, replication);
        return direct(new SyncReplicatedDirectOutgoingMessagesPipeline(replicated, logger, clock), replicated, logger);
    }

    private static MessagesPipeline direct(OutgoingMessagesPipeline outgoing, FixSessionMessagesStore store,
                                           FixMessagesLogger.Logger logger) {
        return new MessagesPipeline(outgoing, new DirectIncomingMessagesPipeline(store, logger),
                new DirectSessionPipeline(store, logger));
    }
}
