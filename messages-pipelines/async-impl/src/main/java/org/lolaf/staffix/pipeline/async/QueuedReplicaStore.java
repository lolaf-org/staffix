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
package org.lolaf.staffix.pipeline.async;

import lombok.experimental.Delegate;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;

/**
 * The store a follower writes its copy of a session to: through the session's queue, so that what this node left
 * pending there as a leader reaches the store first, and its acks wait for the queue only. Nothing is logged: what the
 * leader left for the logger is dropped, with a warning.
 */
@Slf4j
final class QueuedReplicaStore implements FixSessionMessagesStore {

    @Delegate(types = FixSessionMessagesStore.class, excludes = Lifecycle.class)
    private final QueuedStore store;
    private final AsyncSessionPipeline pipeline;
    private final TargetBacklog loggerBacklog;
    private final FixSessionId fixSessionId;

    /**
     * @param pipeline its start and stop, which drop the log records
     */
    QueuedReplicaStore(QueuedStore store, AsyncSessionPipeline pipeline, TargetBacklog loggerBacklog, FixSessionId fixSessionId) {
        this.store = store;
        this.pipeline = pipeline;
        this.loggerBacklog = loggerBacklog;
        this.fixSessionId = fixSessionId;
    }

    /**
     * The records counted for the logger at start are all the leader's, the copy writing none.
     */
    @Override
    public FixSessionMessagesStore start() {
        pipeline.start();
        long dropped = loggerBacklog.getOffered();
        if (dropped > 0) {
            log.warn("{} log records of FIX session {} were still queued from when this node led it; they are dropped, as its"
                    + " replica logs nothing", dropped, fixSessionId);
        }
        return this;
    }

    @Override
    public FixSessionMessagesStore stop(Deadline stopDeadline) {
        pipeline.stop(stopDeadline);
        return this;
    }

    private interface Lifecycle {

        FixSessionMessagesStore start();

        FixSessionMessagesStore stop(Deadline stopDeadline);
    }
}
