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
 * A session's store, written through its queue while the session does not run, so that what it left pending there
 * reaches the store first. Nothing is logged: what the session left for its logger is dropped, with a warning.
 */
@Slf4j
final class StandaloneAsyncSessionStore implements FixSessionMessagesStore {

    @Delegate(types = FixSessionMessagesStore.class, excludes = Lifecycle.class)
    private final AsyncSessionStore store;
    private final AsyncSessionPipeline pipeline;
    private final TargetBacklog loggerBacklog;
    private final FixSessionId fixSessionId;

    /**
     * @param pipeline its start and stop, which drop the log entries
     */
    StandaloneAsyncSessionStore(AsyncSessionStore store, AsyncSessionPipeline pipeline, TargetBacklog loggerBacklog, FixSessionId fixSessionId) {
        this.store = store;
        this.pipeline = pipeline;
        this.loggerBacklog = loggerBacklog;
        this.fixSessionId = fixSessionId;
    }

    /**
     * The entries counted for the logger at start are all the session's, this store writing none.
     */
    @Override
    public FixSessionMessagesStore start() {
        pipeline.start();
        long dropped = loggerBacklog.getOffered();
        if (dropped > 0) {
            log.warn("{} log entries of FIX session {} were still queued from its last run; they are dropped, as only its"
                    + " store is opened", dropped, fixSessionId);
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
