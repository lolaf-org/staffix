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
package org.lolaf.staffix.api.ha;

import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionId;

import java.util.List;

/**
 * Where an engine's high availability stands, and what an operator can do with it, through
 * {@link org.lolaf.staffix.api.admin.AdminApi#getHa()}.
 */
public interface HaAdmin {

    HaStatus getStatus();

    /**
     * Every session configured with replication, whether this node leads or follows.
     */
    List<HaSessionStatus> getSessionStatuses();

    /**
     * Takes this node out of elections for maintenance, or back in; a leader first {@link #switchover() switches over}
     * when its election can transfer leadership, so its sessions move cleanly; see {@link LeaderElection#setElectable(boolean)}.
     *
     * @throws IllegalStateException when that switchover fails, this node staying electable, or when the leader
     *                               election cannot, as {@link HaStatus#isElectableSupported()} tells
     */
    void setElectable(boolean electable);

    /**
     * Replaces every follower's copy of every replicated session with a fresh one. Until a follower holds it again,
     * the session's {@code SYNC} sends do not wait for that follower.
     *
     * @throws IllegalStateException unless this node leads
     */
    void resync();

    /**
     * {@link #resync()} for one session.
     *
     * @throws IllegalArgumentException for a session this node does not replicate
     * @throws IllegalStateException    unless this node leads
     */
    void resync(FixSessionId fixSessionId, FixSessionType fixSessionType);

    /**
     * Hands leadership to a follower while this node keeps running, for planned maintenance: once a sync follower
     * holds every replicated session, this node logs its sessions out, sends its followers every write and tells them
     * so, which spares the successor the seqnum jump of a failover, then has the leader election transfer leadership to
     * that follower, the one with the fewest writes left to store. Blocks until it ends, at most the switchover timeout
     * of the implementation.
     *
     * @throws IllegalStateException unless this node leads, with a leader election that can transfer leadership
     */
    SwitchoverOutcome switchover();

    /**
     * {@link #switchover()} to the named follower, a disaster-recovery copy included, as it is given every write
     * first: waits for that one to be ready to lead, whatever the others are.
     *
     * @throws IllegalArgumentException for a node that is not a follower among the peers
     * @throws IllegalStateException unless this node leads, with a leader election that can transfer leadership
     */
    SwitchoverOutcome switchover(String nodeId);
}
