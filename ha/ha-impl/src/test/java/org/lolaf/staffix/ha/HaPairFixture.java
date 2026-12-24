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

import org.junit.jupiter.api.AfterEach;
import org.lolaf.replicos.FollowerLaneStatus;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.ha.LeaderElection.Role;
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.ha.ReplicationHaSettings.ReplicationHaSettingsBuilder;
import org.lolaf.staffix.tests.TestPorts;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

import static org.awaitility.Awaitility.await;

/**
 * Two nodes, or three, each an engine's high availability with an election the test decides, replicating over TCP, the follower
 * writing on its network threads or on a store writer thread.
 */
abstract class HaPairFixture {

    static final FixSessionSettings MAIN = RecordingEngine.session("main", FixSessionType.ACCEPTOR);
    static final FixSessionSettings OTHER = RecordingEngine.session("other", FixSessionType.ACCEPTOR);
    final InetSocketAddress addressA = new InetSocketAddress("localhost", TestPorts.findFree());
    final InetSocketAddress addressB = new InetSocketAddress("localhost", TestPorts.findFree());
    final InetSocketAddress addressC = new InetSocketAddress("localhost", TestPorts.findFree());
    final List<ReplicationFixEngineHa> started = new ArrayList<>();
    /**
     * One per lane, so a stalled lane holds back no other.
     */
    final boolean storeWriterThreads;
    Node a;
    Node b;
    /**
     * Only once {@link #threeNodes} made it.
     */
    Node c;

    HaPairFixture(boolean storeWriterThreads) {
        this.storeWriterThreads = storeWriterThreads;
        a = new Node("a");
        b = new Node("b");
    }

    static boolean listening(InetSocketAddress address) {
        try (Socket socket = new Socket(address.getHostString(), address.getPort())) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    final class Node {

        final FakeLeaderElection election = new FakeLeaderElection();
        final RecordingEngine engine;
        final ReplicationFixEngineHa ha;
        final RecordingProbes sessionProbes = new RecordingProbes();
        final ReplicatingTestStore store;
        ReplicatingTestStore other;

        Node(String nodeId) {
            this(nodeId, new RecordingEngine().with(MAIN));
        }

        Node(String nodeId, RecordingEngine engine) {
            this(nodeId, engine, Duration.ofMillis(50));
        }

        Node(String nodeId, RecordingEngine engine, Duration heartbeatInterval) {
            this(nodeId, engine, heartbeatInterval, 1);
        }

        Node(String nodeId, RecordingEngine engine, Duration heartbeatInterval, int replicationLanes) {
            this(nodeId, engine, heartbeatInterval, replicationLanes, settings -> settings);
        }

        Node(String nodeId, RecordingEngine engine, Duration heartbeatInterval, int replicationLanes,
             UnaryOperator<ReplicationHaSettingsBuilder> tuning) {
            this.engine = engine;
            ha = new ReplicationFixEngineHa(tuning.apply(ReplicationHaSettings.builder()
                    .nodeId(nodeId)
                    .peer("a", addressA)
                    .peer("b", addressB)
                    .logCapacity(1 << 16)
                    .replicationLanes(replicationLanes)
                    .followerStoreWriterThreads(storeWriterThreads ? replicationLanes : 0)
                    .heartbeatInterval(heartbeatInterval)
                    .reconnectInterval(Duration.ofMillis(50))
                    .switchoverTimeout(Duration.ofSeconds(2))
                    .followerCheckInterval(Duration.ofMillis(50))
                    .followerLagAlertThreshold(Duration.ofMillis(200))
                    .leaderElection(FakeLeaderElection.Settings.builder().election(election).build())
                    .monitoringInstanceId("monitoring")
                    .alertsPublisherInstanceId("alerts"))
                    .build(), ObjectRegistry.empty());
            ha.bind(engine);
            store = ReplicatingTestStore.of(ha, MAIN, new RecordingEngine.RecordingStore(), sessionProbes);
            store.start();
        }

        /**
         * Registers {@link #OTHER} after {@link #MAIN}, so with two lanes each has a lane of its own.
         */
        Node withOther() {
            other = ReplicatingTestStore.of(ha, OTHER, new RecordingEngine.RecordingStore(), new RecordingProbes());
            other.start();
            return this;
        }

        Node start() {
            ha.start();
            started.add(ha);
            return this;
        }
    }

    @AfterEach
    void stop() {
        started.forEach(ha -> ha.stop(Deadline.of(Duration.ofSeconds(2))));
    }

    /**
     * Starts a as leader and b as its follower, returning once both count b in sync: until then a write is not
     * streamed to b, and a sync write waits for no ack.
     */
    void startPairInSync() {
        a.election.elect(Role.LEADER, 3, "a");
        b.election.elect(Role.FOLLOWER, 3, "a");
        a.start();
        b.start();
        await().until(() -> a.engine.activity.contains("activate, stores open 0"));
        await().until(() -> b.engine.store(MAIN) != null && b.ha.getReplicaSessions().isInSync());
        await().until(() -> a.engine.meters.read("ha.followers.in.sync") == 1);
    }

    /**
     * Makes a, b and c anew, each naming the three as peers.
     */
    void threeNodes(UnaryOperator<ReplicationHaSettingsBuilder> tuning) {
        UnaryOperator<ReplicationHaSettingsBuilder> withC = settings -> tuning.apply(settings.peer("c", addressC));
        a = tuned("a", withC);
        b = tuned("b", withC);
        c = tuned("c", withC);
    }

    /**
     * {@link #startPairInSync()} with c following a too, returning once a has both in sync.
     */
    void startThreeInSync() {
        a.election.elect(Role.LEADER, 3, "a");
        b.election.elect(Role.FOLLOWER, 3, "a");
        c.election.elect(Role.FOLLOWER, 3, "a");
        a.start();
        b.start();
        c.start();
        await().until(() -> a.engine.activity.contains("activate, stores open 0"));
        await().until(() -> a.ha.getNode().followers().getLaneStatuses().stream().filter(FollowerLaneStatus::isInSync).count() == 2);
    }

    long pendingWritesOn(Node leader, String follower) {
        return leader.ha.getNode().followers().getLaneStatuses().stream()
                .filter(lane -> follower.equals(lane.getNodeId())).mapToLong(FollowerLaneStatus::getPendingWrites).sum();
    }

    Node notWaitingToSwitchOver(String nodeId) {
        return switchingOverWithin(nodeId, Duration.ZERO);
    }

    Node switchingOverWithin(String nodeId, Duration switchoverTimeout) {
        return tuned(nodeId, settings -> settings.switchoverTimeout(switchoverTimeout));
    }

    Node tuned(String nodeId, UnaryOperator<ReplicationHaSettingsBuilder> tuning) {
        return new Node(nodeId, new RecordingEngine().with(MAIN), Duration.ofMillis(50), 1, tuning);
    }
}
