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

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.pipeline.IncomingMessagesPipeline;
import org.lolaf.staffix.api.pipeline.MessagesPipeline;
import org.lolaf.staffix.api.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.api.pipeline.SessionPipeline;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.time.Clock;

/**
 * One session's pipeline storing and logging on the session's thread. Each scenario has its own implementation, picked
 * here once, so that no message pays for finding out how it is recorded.
 */
@Value
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class DirectMessagesPipeline implements MessagesPipeline {

    OutgoingMessagesPipeline outgoing;
    IncomingMessagesPipeline incoming;
    SessionPipeline session;

    /**
     * For a session that is not replicated.
     *
     * @param store  the session's store
     * @param logger the session's logger
     * @param clock  the session's clock, which dates the sent messages in the log
     */
    public static DirectMessagesPipeline notReplicated(FixSessionMessagesStore store, FixMessagesLogger.Logger logger, Clock clock) {
        return direct(new DirectOutgoingMessagesPipeline(store, logger, clock), store, logger);
    }

    /**
     * As {@link #notReplicated}, for a session replicated without waiting for its follower.
     *
     * @param store       the session's store, guarded
     * @param replication what replicates what the store has
     * @param logger      the session's logger
     * @param clock       the session's clock, which dates the sent messages in the log
     */
    public static DirectMessagesPipeline asyncReplicated(FixSessionMessagesStore store, SessionReplication replication,
                                                         FixMessagesLogger.Logger logger, Clock clock) {
        ReplicatedStore replicated = new ReplicatedStore(store, replication);
        return direct(new ReplicatedDirectOutgoingMessagesPipeline(replicated, logger, clock), replicated, logger);
    }

    /**
     * As {@link #notReplicated}, for a session whose messages only go out once its follower has them.
     *
     * @param store       the session's store, guarded
     * @param replication what replicates what the store has
     * @param logger      the session's logger
     * @param clock       the session's clock, which dates the sent messages in the log
     */
    public static DirectMessagesPipeline syncReplicated(FixSessionMessagesStore store, SessionReplication replication,
                                                        FixMessagesLogger.Logger logger, Clock clock) {
        ReplicatedStore replicated = new ReplicatedStore(store, replication);
        return direct(new SyncReplicatedDirectOutgoingMessagesPipeline(replicated, logger, clock), replicated, logger);
    }

    private static DirectMessagesPipeline direct(OutgoingMessagesPipeline outgoing, FixSessionMessagesStore store,
                                                 FixMessagesLogger.Logger logger) {
        return new DirectMessagesPipeline(outgoing, new DirectIncomingMessagesPipeline(store, logger),
                new DirectSessionPipeline(store, logger));
    }
}
