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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lolaf.primos.ClusterConfig;
import org.lolaf.primos.Leader;
import org.lolaf.primos.Peer;
import org.lolaf.primos.PrimosListener;
import org.lolaf.primos.PrimosNode;
import org.lolaf.primos.RoleAndTerm;
import org.lolaf.primos.store.MemoryStateStore;
import org.lolaf.primos.transport.UdpTransport;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ha.LeaderElection;
import org.lolaf.staffix.api.ha.LeaderElection.Role;
import org.lolaf.staffix.tests.TestPorts;
import org.lolaf.staffix.settings.constraints.SettingsChecker;
import org.mockito.ArgumentCaptor;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A three node primos cluster on localhost, each node run by staffix.
 */
class TestPrimosLeaderElection {

    private static final int NODES = 3;

    @TempDir
    Path state;

    private final int[] ports = new int[NODES + 1];
    private final List<LeaderElection> elections = new ArrayList<>();

    TestPrimosLeaderElection() {
        for (int id = 1; id <= NODES; id++) {
            ports[id] = TestPorts.findFree();
        }
    }

    private ClusterConfig cluster(int nodeId) {
        ClusterConfig.ClusterConfigBuilder builder = ClusterConfig.builder().applicationName("staffix-test").nodeId(nodeId);
        for (int id = 1; id <= NODES; id++) {
            if (id != nodeId) {
                builder.peer(Peer.application(id, "localhost", ports[id]));
            }
        }
        return builder.build();
    }

    private PrimosLeaderElectionSettings.PrimosLeaderElectionSettingsBuilder<?, ?> owned(int nodeId) {
        return PrimosLeaderElectionSettings.builder()
                .cluster(cluster(nodeId))
                .stateDirectory(state.resolve("node-" + nodeId))
                .bindAddress(new InetSocketAddress("localhost", ports[nodeId]))
                .clusterSecret("secret".getBytes(StandardCharsets.US_ASCII));
    }

    private List<LeaderElection> startCluster() {
        for (int id = 1; id <= NODES; id++) {
            LeaderElection election = owned(id).build().instance();
            election.start();
            elections.add(election);
        }
        return elections;
    }

    private static Optional<LeaderElection> leader(List<LeaderElection> elections) {
        List<LeaderElection> leaders = elections.stream().filter(e -> e.getRole() == Role.LEADER).collect(Collectors.toList());
        return leaders.size() == 1 ? Optional.of(leaders.get(0)) : Optional.empty();
    }

    @AfterEach
    void stop() {
        elections.forEach(election -> election.stop(Deadline.of(Duration.ofSeconds(5))));
    }

    @Test
    void oneNodeLeadsAndTheOthersFollowItByItsNodeIdAtItsEpoch() {
        List<LeaderElection> cluster = startCluster();

        await().until(() -> leader(cluster).isPresent()
                && cluster.stream().filter(e -> e.getRole() == Role.FOLLOWER).count() == NODES - 1);
        LeaderElection leader = leader(cluster).orElseThrow();
        String leaderId = leader.getLeaderId().orElseThrow();
        await().until(() -> cluster.stream().allMatch(e -> e.getLeaderId().equals(Optional.of(leaderId))
                && e.getEpoch() == leader.getEpoch()));
        await().until(leader::isLeadershipValid);
        assertThat(cluster.stream().filter(e -> e != leader)).noneMatch(LeaderElection::isLeadershipValid);
        assertThat(cluster).allMatch(e -> e.getPairName().equals(Optional.of("staffix-test")));
    }

    @Test
    void theLeaseEndsTheFencingMarginBeforeAnySuccessorCouldBeElected() {
        List<LeaderElection> cluster = startCluster();
        await().until(() -> leader(cluster).filter(LeaderElection::isLeadershipValid).isPresent());
        LeaderElection leader = leader(cluster).orElseThrow();
        long lease = cluster(1).timings().electionTimeoutMin().minus(Duration.ofMillis(50)).toNanos();

        long before = System.nanoTime();
        OptionalLong end = leader.getLeaseEndNanos();
        long after = System.nanoTime();

        assertThat(end).isPresent();
        assertThat(end.getAsLong()).isGreaterThan(after).isLessThanOrEqualTo(before + lease);
        assertThat(cluster.stream().filter(e -> e != leader)).allMatch(e -> e.getLeaseEndNanos().isEmpty());
    }

    @Test
    void aFencingMarginOfAWholeElectionTimeoutIsRefused() {
        Duration electionTimeoutMin = cluster(1).timings().electionTimeoutMin();

        assertThat(SettingsChecker.violations(owned(1).fencingMargin(electionTimeoutMin).build()))
                .containsExactly("fencingMargin must be less than the cluster's minimum election timeout");
        assertThat(SettingsChecker.violations(owned(1).build())).isEmpty();
    }

    @Test
    void aLeaderStoppingHandsOverToAnotherAtAHigherEpoch() {
        List<LeaderElection> cluster = startCluster();
        await().until(() -> leader(cluster).isPresent());
        LeaderElection first = leader(cluster).orElseThrow();
        long firstEpoch = first.getEpoch();
        List<String> changes = new CopyOnWriteArrayList<>();
        cluster.forEach(e -> e.addListener((previous, current, epoch) -> changes.add(previous + "->" + current)));

        first.stop(Deadline.of(Duration.ofSeconds(5)));
        List<LeaderElection> remaining = cluster.stream().filter(e -> e != first).collect(Collectors.toList());

        await().until(() -> leader(remaining).isPresent());
        assertThat(leader(remaining).orElseThrow().getEpoch()).isGreaterThan(firstEpoch);
        assertThat(changes).as("no leader known between the two").contains("FOLLOWER->UNKNOWN", "UNKNOWN->LEADER");
    }

    @Test
    void listenersHearTheRoleAndEpochOfEachEventEvenOnceTheNodeHasMovedOn() {
        PrimosNode node = mock(PrimosNode.class);
        when(node.config()).thenReturn(cluster(2));
        when(node.roleAndTerm()).thenReturn(new RoleAndTerm(org.lolaf.primos.Role.LEADER, 3));
        when(node.leader()).thenReturn(Optional.of(Leader.self(2)));
        LeaderElection election = PrimosLeaderElectionSettings.builder().node(node).fencingMargin(Duration.ZERO).build().instance();
        ArgumentCaptor<PrimosListener> primos = ArgumentCaptor.forClass(PrimosListener.class);
        verify(node).addListener(primos.capture());
        List<String> changes = new ArrayList<>();
        election.addListener((previous, current, epoch) -> changes.add(previous + "->" + current + "@" + epoch));

        primos.getValue().onLeaderChanged(Optional.of(Leader.byId(1)), 1);
        primos.getValue().onLeaderChanged(Optional.empty(), 1);
        primos.getValue().onRoleChanged(org.lolaf.primos.Role.FOLLOWER, org.lolaf.primos.Role.CANDIDATE, 2);
        primos.getValue().onRoleChanged(org.lolaf.primos.Role.CANDIDATE, org.lolaf.primos.Role.LEADER, 3);

        assertThat(changes).containsExactly("UNKNOWN->FOLLOWER@1", "FOLLOWER->UNKNOWN@1", "UNKNOWN->UNKNOWN@2",
                "UNKNOWN->LEADER@3");
    }

    @Test
    void aNodeTheApplicationRunsIsNeitherStartedNorStoppedByStaffix() {
        PrimosNode node = PrimosNode.builder()
                .clusterConfig(cluster(1))
                .store(MemoryStateStore::new)
                .transport(UdpTransport.builder()
                        .bindAddress(new InetSocketAddress("localhost", ports[1]))
                        .peers(cluster(1).allPeers())
                        .clusterName("staffix-test"))
                .build();
        LeaderElection election = PrimosLeaderElectionSettings.builder().node(node).build().instance();

        election.start();
        assertThat(node.isRunning()).isFalse();
        node.start();
        election.stop(Deadline.of(Duration.ofSeconds(5)));
        assertThat(node.isRunning()).isTrue();
        node.stop();
    }

    @Test
    void aLeaderTransfersLeadershipToTheNodeItNamesAndStaysAsAFollower() {
        List<LeaderElection> cluster = startCluster();
        await().atMost(Duration.ofSeconds(15)).until(() -> leader(cluster).isPresent()
                && cluster.stream().filter(e -> e.getRole() == Role.FOLLOWER).count() == NODES - 1);
        LeaderElection old = leader(cluster).get();
        long epoch = old.getEpoch();
        LeaderElection successor = cluster.get(cluster.get(NODES - 1) == old ? 0 : NODES - 1);
        String successorId = String.valueOf(cluster.indexOf(successor) + 1);
        assertThat(old.isTransferLeadershipSupported()).isTrue();

        assertThat(old.transferLeadership(successorId)).isTrue();

        await().atMost(Duration.ofSeconds(15)).until(() -> leader(cluster).filter(next -> next == successor).isPresent());
        assertThat(successor.getEpoch()).isGreaterThan(epoch);
        assertThat(old.getRole()).isEqualTo(Role.FOLLOWER);
        assertThat(old.isStarted()).isTrue();
    }

    @Test
    void aTransferToANodeIdPrimosCannotReadStartsNothing() {
        List<LeaderElection> cluster = startCluster();
        await().atMost(Duration.ofSeconds(15)).until(() -> leader(cluster).isPresent());

        assertThat(leader(cluster).get().transferLeadership("b")).isFalse();
    }

    @Test
    void aLeaderKnowsItCannotTransferLeadershipToAFollowerInMaintenance() {
        List<LeaderElection> cluster = startCluster();
        await().atMost(Duration.ofSeconds(15)).until(() -> leader(cluster).isPresent()
                && cluster.stream().filter(e -> e.getRole() == Role.FOLLOWER).count() == NODES - 1);
        LeaderElection leader = leader(cluster).get();
        LeaderElection follower = cluster.get(cluster.get(NODES - 1) == leader ? 0 : NODES - 1);
        String followerId = String.valueOf(cluster.indexOf(follower) + 1);
        await().atMost(Duration.ofSeconds(15)).until(() -> leader.canTransferLeadershipTo(followerId));

        follower.setElectable(false);

        await().atMost(Duration.ofSeconds(15)).until(() -> !leader.canTransferLeadershipTo(followerId));
        assertThat(leader.canTransferLeadershipTo("b")).as("not a primos node id").isFalse();
        assertThat(leader.getRole()).as("asking hands nothing over").isEqualTo(Role.LEADER);
    }

    @Test
    void aLeaderWithdrawingFromElectionsHandsOverAndNoLongerStands() {
        List<LeaderElection> cluster = startCluster();
        await().atMost(Duration.ofSeconds(15)).until(() -> leader(cluster).isPresent());
        LeaderElection old = leader(cluster).get();

        old.setElectable(false);

        await().atMost(Duration.ofSeconds(15)).until(() -> leader(cluster).filter(next -> next != old).isPresent());
        assertThat(old.isElectable()).isFalse();
    }

    @Test
    void theApplicationsNodeIsControlledOnlyWhenTheSettingsAllowIt() {
        PrimosNode node = PrimosNode.builder()
                .clusterConfig(cluster(1))
                .store(MemoryStateStore::new)
                .transport(UdpTransport.builder()
                        .bindAddress(new InetSocketAddress("localhost", ports[1]))
                        .peers(cluster(1).allPeers())
                        .clusterName("staffix-test"))
                .build();
        LeaderElection listening = PrimosLeaderElectionSettings.builder().node(node).build().instance();
        LeaderElection controlling = PrimosLeaderElectionSettings.builder().node(node).leadershipControl(true).build().instance();

        assertThat(listening.isTransferLeadershipSupported()).isFalse();
        assertThat(listening.isElectableSupported()).isFalse();
        assertThatThrownBy(() -> listening.transferLeadership("2")).isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("unless leadershipControl allows it");
        assertThatThrownBy(() -> listening.setElectable(false)).isInstanceOf(UnsupportedOperationException.class);

        assertThat(controlling.isElectableSupported()).isTrue();
        controlling.setElectable(false);
        assertThat(node.isElectable()).isFalse();
        assertThat(listening.isElectable()).as("reads the node, whoever may change it").isFalse();
    }

    @Test
    void exactlyOneOfANodeOrAClusterIsTaken() {
        assertThat(SettingsChecker.violations(PrimosLeaderElectionSettings.builder().build()))
                .containsExactly("node or cluster must be set, and only one of them");
        assertThat(SettingsChecker.violations(owned(1).node(mock(PrimosNode.class)).build()))
                .containsExactly("node or cluster must be set, and only one of them");
        assertThat(SettingsChecker.violations(owned(1).stateDirectory(null).bindAddress(null).build()))
                .containsExactly("stateDirectory must be set with cluster, to remember the node's term and vote across restarts",
                        "bindAddress must be set with cluster");
    }
}
