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
package org.lolaf.staffix.ha;

import lombok.Builder;
import lombok.Getter;
import lombok.Singular;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.lolaf.betty.api.ss.SelectStrategy;
import org.lolaf.betty.api.ss.WakeupSelectStrategy;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.ringos.idling.IdleStrategy;
import org.lolaf.staffix.api.ha.HaSettings;
import org.lolaf.staffix.api.ha.LeaderElectionSettings;
import org.lolaf.staffix.api.metadata.Min;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.api.metadata.PowerOfTwo;
import org.lolaf.replicos.ReplicationEncryptionSettings;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Replicates the stores of the sessions asking for it to a follower engine over TCP.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public class ReplicationHaSettings extends HaSettings {

    public static final String DEFAULT_CLUSTER_NAME = "staffix";

    /**
     * Decides which engine leads, and so which one runs the sessions while the other replicates.
     */
    private final @Nullable LeaderElectionSettings leaderElection;

    /**
     * Names the pair in the status, the same on both nodes; unset takes the leader election's name, such as primos's
     * application name.
     */
    private final @Nullable String pairName;

    /**
     * The instance id of the engine's monitoring manager publishing the replication's meters; none when unset.
     */
    private final @Nullable String monitoringInstanceId;

    /**
     * The instance id of the engine's alerts publisher publishing the replication's probes, of component {@code ha};
     * none when unset. The probes of the replicated sessions go to each session's own publisher regardless.
     */
    private final @Nullable String alertsPublisherInstanceId;

    /**
     * Bytes of off-heap memory holding the store events not yet sent to the follower, a power of two. A follower this
     * far behind makes writes wait for it, at most {@link #getLogFullTimeout() logFullTimeout}; the largest message
     * replicated is half of it, past an eighth in fragments. Size it to several times the largest message, which
     * otherwise takes most of the log.
     */
    @PowerOfTwo
    @Builder.Default
    private final int logCapacity = 16 << 20;

    /**
     * How many lanes the sessions are split over, each with its own {@link #getLogCapacity() logCapacity} log, sender
     * thread and connection per follower: a snapshot, or a follower too slow for one lane, then holds back only that
     * lane's sessions, and the follower applies the lanes in parallel. Costs a log, a thread and a connection each.
     * Read on the leader, which tells its followers.
     */
    @Positive
    @Builder.Default
    private final int replicationLanes = 1;

    /**
     * Encrypts the replication with a secret both nodes share; off by default.
     */
    @Builder.Default
    private final ReplicationEncryptionSettings encryption = ReplicationEncryptionSettings.builder().build();

    /**
     * Names this engine to its peer in the replication handshake, and in their logs.
     */
    @NotBlank
    @Builder.Default
    private final String nodeId = "default";

    /**
     * The replication cluster this engine belongs to, the same on all its peers: a peer of another cluster is refused.
     * The default keeps staffix apart from other applications only; name each environment's cluster to keep, say, a
     * test engine from following a production leader.
     */
    @NotBlank
    @Builder.Default
    private final String clusterName = DEFAULT_CLUSTER_NAME;

    /**
     * Where each node accepts replication while it leads, by {@link #getNodeId() node id}, the same map on every node:
     * a node binds its own entry, and connects to the leader's. A leader election that advertises the leader's
     * endpoint overrides the leader's entry.
     */
    @Singular
    private final Map<String, InetSocketAddress> peers;

    /**
     * The {@link #getPeers() peers} a {@code SYNC} session's send waits for: those a failover goes to, not a
     * disaster-recovery copy, which then replicates as if {@code ASYNC}. The same set on every node, its own id included.
     * Empty, the default, makes every follower one.
     */
    @Singular
    private final Set<String> syncFollowers;

    /**
     * False stops the leader changing the follower's session settings stores: they are only compared.
     */
    @Builder.Default
    private final boolean sessionSettingsReplicated = true;

    /**
     * Instance ids of the session settings stores the leader replicates to the follower; empty replicates every store
     * that can be, those with a storage identity. The others are only compared. Change a replicated store through the
     * leader only.
     */
    @Singular
    private final List<String> replicatedSettingsStores;

    /**
     * How long a follower waits between two attempts to connect to its leader.
     */
    @Positive
    @Builder.Default
    private final Duration reconnectInterval = Duration.ofSeconds(1);

    /**
     * How often a leader with nothing to send tells its follower where the log ends, so the follower can tell an idle
     * leader from a dead connection and measure how far behind it is.
     */
    @Positive
    @Builder.Default
    private final Duration heartbeatInterval = Duration.ofSeconds(1);

    /**
     * How the leader's sender, a thread per follower, waits for writes to send. The default backs off from spinning to
     * parking, and a write wakes it; a busy spin, at the cost of a core per follower, saves the wake-up. A strategy
     * that ignores {@code wakeup()} parks its whole period, which a {@code SYNC} send then waits on.
     */
    @Builder.Default
    private final Supplier<IdleStrategy> senderIdleStrategy = BackoffIdleStrategy::new;

    /**
     * How a {@code SYNC} send waits for its follower's ack, on the session's thread. The default backs off as the
     * sender's does, and the ack wakes it; a busy spin sees the ack at once, at the cost of the session thread's core
     * while it waits.
     */
    @Builder.Default
    private final Supplier<IdleStrategy> syncAckIdleStrategy = BackoffIdleStrategy::new;

    /**
     * Threads writing what a follower receives into its stores, its lanes spread over them; 0 writes on each lane's
     * network thread. With store writer threads the network thread keeps reading while a store writes, so a
     * {@code SYNC_RECEIVED} send is acknowledged without waiting for the write before it: worth it with a durable
     * follower store, while a memory one pays the hand-off for nothing. Lanes sharing a thread wait for each other's
     * writes, so give one per lane.
     */
    @PositiveOrZero
    @Builder.Default
    private final int followerStoreWriterThreads = 0;

    /**
     * How a follower's store writer thread waits for what to write, woken by the network thread that read it.
     */
    @Builder.Default
    private final Supplier<IdleStrategy> followerStoreWriterIdleStrategy = BackoffIdleStrategy::new;

    /**
     * How the replication's network threads wait, the leader's and the follower's: betty's default blocks in the
     * selector, woken by a system call; busy spinning on an {@code IdleStrategySelectStrategy} saves it, at the cost of
     * a core on each node.
     */
    @Builder.Default
    private final Supplier<SelectStrategy> selectStrategy = () -> new WakeupSelectStrategy(10);

    /**
     * The leader's write buffers per follower, a power of two of at least 2, carrying batches of writes not yet taken by
     * the socket; with all of them in flight the sender waits for one. More help a follower far away; each costs
     * off-heap memory per follower, allocated as first needed: the largest event frame, 64 KiB at least, about 2 MiB
     * with the default {@link #getLogCapacity() logCapacity}.
     */
    @Min(2)
    @PowerOfTwo
    @Builder.Default
    private final int sendBuffers = 4;

    /**
     * The most bytes of a snapshot the leader sends between two batches of the other sessions' writes, a session's
     * longer message going whole anyway. The sender reads each chunk from the session's store, the cost of a snapshot,
     * while the lane's live writes wait. Larger finishes a snapshot sooner under load, smaller delays the other
     * sessions less. Capped at the largest event frame's batch.
     */
    @Positive
    @Builder.Default
    private final int snapshotChunkBytes = 64 << 10;

    /**
     * How long the leader may hold the writes of {@code ASYNC} sessions, to send more of them at once: less CPU on both
     * nodes under load, for a follower up to the delay further behind, so a failover may lose up to the delay more of
     * them. A {@code SYNC} send is never held, and takes along what is. Zero sends every write at once.
     */
    @PositiveOrZero
    @Builder.Default
    private final Duration asyncBatchDelay = Duration.ZERO;

    /**
     * How often the leader asks a follower to acknowledge the writes of {@code ASYNC} sessions, which no send waits for:
     * longer spares CPU on both nodes, and the leader sees a follower fall behind up to the interval later. Never longer
     * than {@link #getHeartbeatInterval() heartbeatInterval}, nor than half of
     * {@link #getFollowerStallTimeout() followerStallTimeout}. Zero asks with every batch of writes.
     */
    @PositiveOrZero
    @Builder.Default
    private final Duration asyncAckInterval = Duration.ofMillis(1);

    /**
     * How far a node that becomes leader moves the outgoing MsgSeqNum(34) of every replicated session: past what the
     * old leader may have sent without this node receiving it, which the counterparty would refuse as too low. It
     * then asks for the gap and gets a gap fill. Must exceed the messages a session can send while unreplicated; 0
     * disables it.
     */
    @PositiveOrZero
    @Builder.Default
    private final long promotionOutgoingSeqNumJump = 10_000;

    /**
     * How long a leader stopping cleanly waits to send its follower every event before telling it so, which lets the
     * follower take over without moving its seqnums ahead. A follower not reached in time takes over with the jump.
     */
    @Positive
    @Builder.Default
    private final Duration handOverTimeout = Duration.ofSeconds(5);

    /**
     * How long a switchover waits for a follower ready to lead, its sessions running meanwhile; once it has one, how long
     * it may take from logging them out to leadership leaving this node, past which this node leads them again. Zero does
     * not wait: a follower not ready now is refused, and {@link #getHandOverTimeout() handOverTimeout} bounds the rest.
     */
    @PositiveOrZero
    @Builder.Default
    private final Duration switchoverTimeout = Duration.ofSeconds(30);

    /**
     * The most a follower may have left to store for a switchover to go ahead: it must store all of it before it can
     * lead, with the sessions down. Never 0 under traffic, whose writes are always in flight.
     */
    @PositiveOrZero
    @Builder.Default
    private final long switchoverMaxPendingWrites = 1_000;

    /**
     * How often a follower checks again two things: how many writes its stores still have to make, which it reports to
     * the leader for a switchover to wait on, and whether it can now accept a session it refused because its settings
     * were missing or differed from the leader's. Each check looks at every session of a lane.
     */
    @Positive
    @Builder.Default
    private final Duration followerCheckInterval = Duration.ofSeconds(1);

    /**
     * How long a connected follower may go without applying a write before the {@code ha-followers} probe raises a
     * major alert: a failover then loses what it has not applied. Well above a healthy lag, so it means a stalled or
     * overloaded follower rather than a busy one.
     */
    @PositiveOrZero
    @Builder.Default
    private final Duration followerLagAlertThreshold = Duration.ofSeconds(5);

    /**
     * How long a follower owing an acknowledgement may stay silent before the leader drops it as hung; it reconnects
     * and is caught up. A slow follower still acknowledges what it applied, so this does not drop one that keeps up badly.
     * Zero never drops.
     */
    @PositiveOrZero
    @Builder.Default
    private final Duration followerStallTimeout = Duration.ofSeconds(10);

    /**
     * How long a write waits for a follower a whole {@link #getLogCapacity() log} behind before that follower is
     * dropped as too slow and caught up by snapshot. The wait holds the FIX IO thread writing, and every session on
     * it, so it stays short; positive, since a log that never waits would lap its followers.
     */
    @Positive
    @Builder.Default
    private final Duration logFullTimeout = Duration.ofSeconds(1);

    /**
     * How long a follower dropped as too slow is refused before it may resync, since catching it up adds to the load
     * that made it too slow; doubled at each drop up to a minute, and started over once it stayed in sync that long.
     * Zero never holds a follower off.
     */
    @PositiveOrZero
    @Builder.Default
    private final Duration slowFollowerHoldOff = Duration.ofSeconds(1);

    /**
     * @throws IllegalArgumentException for a setting out of its range
     */
    void validate() {
        encryption.validate();
        for (String syncFollower : syncFollowers) {
            if (!peers.containsKey(syncFollower)) {
                throw new IllegalArgumentException("syncFollowers names " + syncFollower + ", which is not among the peers "
                        + peers.keySet() + ": a node a failover goes to must have its own address to lead from");
            }
        }
        if (replicationLanes < 1) {
            throw new IllegalArgumentException("replicationLanes must be at least 1, got " + replicationLanes);
        }
        if (heartbeatInterval.isNegative() || heartbeatInterval.isZero()) {
            throw new IllegalArgumentException("heartbeatInterval must be positive, got " + heartbeatInterval);
        }
        if (reconnectInterval.isNegative() || reconnectInterval.isZero()) {
            throw new IllegalArgumentException("reconnectInterval must be positive, got " + reconnectInterval);
        }
        if (sendBuffers < 2 || Integer.bitCount(sendBuffers) != 1) {
            throw new IllegalArgumentException("sendBuffers must be a power of two of at least 2, got " + sendBuffers);
        }
        if (followerStoreWriterThreads < 0) {
            throw new IllegalArgumentException("followerStoreWriterThreads must not be negative, got "
                    + followerStoreWriterThreads);
        }
        if (switchoverTimeout.isNegative()) {
            throw new IllegalArgumentException("switchoverTimeout must not be negative, got " + switchoverTimeout);
        }
        if (handOverTimeout.isNegative() || handOverTimeout.isZero()) {
            throw new IllegalArgumentException("handOverTimeout must be positive, got " + handOverTimeout);
        }
        if (switchoverMaxPendingWrites < 0) {
            throw new IllegalArgumentException("switchoverMaxPendingWrites must not be negative, got "
                    + switchoverMaxPendingWrites);
        }
        if (followerCheckInterval.isNegative() || followerCheckInterval.isZero()) {
            throw new IllegalArgumentException("followerCheckInterval must be positive, got " + followerCheckInterval);
        }
        if (snapshotChunkBytes < 1) {
            throw new IllegalArgumentException("snapshotChunkBytes must be positive, got " + snapshotChunkBytes);
        }
        if (asyncBatchDelay.isNegative()) {
            throw new IllegalArgumentException("asyncBatchDelay must not be negative, got " + asyncBatchDelay);
        }
        if (asyncAckInterval.isNegative()) {
            throw new IllegalArgumentException("asyncAckInterval must not be negative, got " + asyncAckInterval);
        }
        if (logFullTimeout.isNegative() || logFullTimeout.isZero()) {
            throw new IllegalArgumentException("logFullTimeout must be positive, got " + logFullTimeout);
        }
        if (slowFollowerHoldOff.isNegative()) {
            throw new IllegalArgumentException("slowFollowerHoldOff must not be negative, got "
                    + slowFollowerHoldOff);
        }
    }

    /**
     * How long a switchover has from its follower ready to lead to leadership leaving this node: its
     * {@link #getSwitchoverTimeout() switchoverTimeout}, or the {@link #getHandOverTimeout() handOverTimeout} when
     * that is zero.
     */
    Duration switchingTimeout() {
        return switchoverTimeout.isZero() ? handOverTimeout : switchoverTimeout;
    }

    /**
     * The longest a switchover takes: waiting for a follower ready to lead, then switching.
     */
    Duration switchoverMaxDuration() {
        return switchoverTimeout.plus(switchingTimeout());
    }
}
