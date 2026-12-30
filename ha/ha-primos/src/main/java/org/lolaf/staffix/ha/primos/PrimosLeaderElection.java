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
package org.lolaf.staffix.ha.primos;

import lombok.extern.slf4j.Slf4j;
import org.lolaf.primos.*;
import org.lolaf.primos.store.FileStateStore;
import org.lolaf.primos.transport.UdpTransport;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.ha.LeaderElection;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A primos node seen as a {@link LeaderElection}: its term is the epoch, its node id the leader id.
 *
 * <p>A follower that knows no leader, a candidate and a failed node are all {@link Role#UNKNOWN}: none can tell the
 * engine where to replicate from. Leadership is valid until the fencing margin before one minimum election timeout
 * after the latest heartbeat a quorum answered was sent, since no successor can be elected sooner. Listeners are also
 * called when the leader changes and the role does not, with the role and epoch primos reported for that event rather
 * than the node's current ones, which may already have moved on.
 */
@Slf4j
public final class PrimosLeaderElection implements LeaderElection {

    private final String instanceId;
    private final PrimosNode node;
    private final boolean owned;
    private final boolean leadershipControl;
    private final long leaseNanos;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private volatile org.lolaf.primos.Role lastEventRole;
    private volatile Optional<Leader> lastEventLeader;
    private volatile long lastEventTerm;
    private volatile boolean started;

    PrimosLeaderElection(String instanceId, PrimosNode node, boolean owned, boolean leadershipControl, Duration fencingMargin) {
        this.instanceId = instanceId;
        this.node = node;
        this.owned = owned;
        this.leadershipControl = owned || leadershipControl;
        Duration electionTimeoutMin = node.config().timings().electionTimeoutMin();
        if (fencingMargin.isNegative() || fencingMargin.compareTo(electionTimeoutMin) >= 0) {
            throw new IllegalArgumentException("The fencing margin " + fencingMargin + " must be at least zero and "
                    + "less than the minimum election timeout " + electionTimeoutMin);
        }
        this.leaseNanos = electionTimeoutMin.minus(fencingMargin).toNanos();
        this.lastEventRole = org.lolaf.primos.Role.FOLLOWER;
        this.lastEventLeader = Optional.empty();
        node.addListener(new PrimosListener() {
            @Override
            public void onRoleChanged(org.lolaf.primos.Role previous, org.lolaf.primos.Role current, long term) {
                if (current == org.lolaf.primos.Role.FAILED) {
                    log.error("primos node {} failed: this engine cannot lead until the process restarts", node.config().nodeId());
                }
                Role before = roleAtLastEvent();
                lastEventRole = current;
                lastEventTerm = term;
                tellListeners(before);
            }

            @Override
            public void onLeaderChanged(Optional<Leader> leader, long term) {
                Role before = roleAtLastEvent();
                lastEventLeader = leader;
                lastEventTerm = term;
                tellListeners(before);
            }
        });
    }

    private Role roleAtLastEvent() {
        return toRole(lastEventRole, lastEventLeader);
    }

    private void tellListeners(Role previous) {
        Role current = roleAtLastEvent();
        long epoch = lastEventTerm;
        listeners.forEach(listener -> listener.onRoleChanged(previous, current, epoch));
    }

    @Override
    public String getInstanceId() {
        return instanceId;
    }

    @Override
    public Role getRole() {
        return toRole(node.roleAndTerm().role(), node.leader());
    }

    private static Role toRole(org.lolaf.primos.Role role, Optional<Leader> leader) {
        switch (role) {
            case LEADER:
                return Role.LEADER;
            case FOLLOWER:
                return leader.filter(known -> !known.isSelf()).isPresent() ? Role.FOLLOWER : Role.UNKNOWN;
            default:
                return Role.UNKNOWN;
        }
    }

    @Override
    public long getEpoch() {
        return node.roleAndTerm().term();
    }

    @Override
    public Optional<String> getPairName() {
        return Optional.of(node.config().applicationName());
    }

    @Override
    public Optional<String> getLeaderId() {
        return node.leader().map(leader -> String.valueOf(leader.id()));
    }

    @Override
    public boolean isLeadershipValid() {
        OptionalLong confirmed = node.leadershipConfirmedNanos();
        return confirmed.isPresent() && System.nanoTime() - confirmed.getAsLong() < leaseNanos;
    }

    @Override
    public OptionalLong getLeaseEndNanos() {
        OptionalLong confirmed = node.leadershipConfirmedNanos();
        return confirmed.isPresent() && System.nanoTime() - confirmed.getAsLong() < leaseNanos
                ? OptionalLong.of(confirmed.getAsLong() + leaseNanos) : OptionalLong.empty();
    }

    @Override
    public boolean isTransferLeadershipSupported() {
        return leadershipControl;
    }

    /**
     * Primos's own transfer: this node keeps leading until its successor campaigns. A node id that is not a primos
     * one, a number, names no node to hand it to.
     */
    @Override
    public boolean transferLeadership(String nodeId) {
        requireLeadershipControl("transfer leadership");
        OptionalInt targetId = primosNodeId(nodeId);
        if (targetId.isEmpty()) {
            log.warn("primos cannot transfer leadership to {}, which is not a primos node id", nodeId);
            return false;
        }
        return node.transferLeadership(targetId.getAsInt());
    }

    /**
     * False for a node in maintenance, which primos learns from its heartbeat replies.
     */
    @Override
    public boolean canTransferLeadershipTo(String nodeId) {
        OptionalInt targetId = primosNodeId(nodeId);
        return leadershipControl && targetId.isPresent() && node.canTransferLeadershipTo(targetId.getAsInt());
    }

    private static OptionalInt primosNodeId(String nodeId) {
        try {
            return OptionalInt.of(Integer.parseInt(nodeId));
        } catch (NumberFormatException notPrimos) {
            return OptionalInt.empty();
        }
    }

    @Override
    public boolean isElectableSupported() {
        return leadershipControl;
    }

    @Override
    public boolean isElectable() {
        return node.isElectable();
    }

    @Override
    public void setElectable(boolean electable) {
        requireLeadershipControl("decline election");
        node.setElectable(electable);
    }

    private void requireLeadershipControl(String action) {
        if (!leadershipControl) {
            throw new UnsupportedOperationException("The application's primos node " + node.config().nodeId()
                    + " cannot " + action + " through staffix unless leadershipControl allows it");
        }
    }

    @Override
    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    @Override
    public LeaderElection start() {
        if (owned) {
            node.start();
        }
        started = true;
        return this;
    }

    /**
     * A leader staffix runs steps down by stopping, which hands leadership over; one the application runs is left
     * alone.
     */
    @Override
    public LeaderElection stop(Deadline stopDeadline) {
        if (owned) {
            node.stop();
        }
        started = false;
        return this;
    }

    @Override
    public boolean isStarted() {
        return started;
    }

    public static class PrimosLeaderElectionFactory implements ComponentFactory<LeaderElection, PrimosLeaderElectionSettings> {

        private static PrimosNode ownedNode(PrimosLeaderElectionSettings settings) {
            byte[] secret = settings.getClusterSecret();
            if (secret == null) {
                log.warn("primos cluster {} runs without a clusterSecret: its datagrams are neither signed nor checked",
                        settings.getCluster().applicationName());
            }
            PrimosNodeBuilder builder = PrimosNode.builder()
                    .clusterConfig(settings.getCluster())
                    .store(() -> new FileStateStore(settings.getStateDirectory()))
                    .transport(UdpTransport.builder()
                            .bindAddress(settings.getBindAddress())
                            .peers(settings.getCluster().allPeers())
                            .clusterName(settings.getCluster().applicationName())
                            // learning a peer's address from its traffic is safe only when it cannot be forged
                            .addressLearning(secret != null));
            if (secret != null) {
                builder.clusterSecret(secret);
            }
            return builder.build();
        }

        @Override
        public Class<PrimosLeaderElectionSettings> getSettingsClass() {
            return PrimosLeaderElectionSettings.class;
        }

        /**
         * @throws IllegalArgumentException unless exactly one of a node or a cluster is given, the latter with its
         *                                  state directory and bind address
         */
        @Override
        public LeaderElection newInstance(PrimosLeaderElectionSettings settings, ObjectRegistry objects) {
            if ((settings.getNode() == null) == (settings.getCluster() == null)) {
                throw new IllegalArgumentException("A primos leader election takes exactly one of a node, which the "
                        + "application runs, or a cluster, for a node staffix runs");
            }
            if (settings.getNode() != null) {
                return new PrimosLeaderElection(settings.getInstanceId(), settings.getNode(), false,
                        settings.isLeadershipControl(), settings.getFencingMargin());
            }
            if (settings.getStateDirectory() == null || settings.getBindAddress() == null) {
                throw new IllegalArgumentException("A primos node staffix runs needs a stateDirectory, to remember its "
                        + "term and vote across restarts, and a bindAddress");
            }
            return new PrimosLeaderElection(settings.getInstanceId(), ownedNode(settings), true, true, settings.getFencingMargin());
        }
    }
}
