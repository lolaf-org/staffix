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
package org.lolaf.staffix.ha.spring;

import org.junit.jupiter.api.Test;
import org.lolaf.betty.api.ss.BusyPollSelectStrategy;
import org.lolaf.betty.api.ss.IdleStrategySelectStrategy;
import org.lolaf.betty.api.ss.WakeupSelectStrategy;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.ringos.idling.BusySpinIdleStrategy;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.ha.HaSettings;
import org.lolaf.staffix.api.ha.LeaderElectionSettings;
import org.lolaf.replicos.EncryptionMode;
import org.lolaf.replicos.ReplicationEncryptionSettings;
import org.lolaf.staffix.ha.ReplicationFixEngineHa;
import org.lolaf.staffix.ha.ReplicationHaSettings;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class TestReplicationHaAutoConfiguration {

    private final LeaderElectionSettings election;
    private final ApplicationContextRunner runner;

    TestReplicationHaAutoConfiguration() {
        this.election = mock(LeaderElectionSettings.class);
        this.runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ReplicationHaAutoConfiguration.class));
    }

    @Test
    void bindsTheSettingsWithTheContextsLeaderElection() {
        runner.withBean(LeaderElectionSettings.class, () -> election)
                .withPropertyValues("staffix.ha-replication.node-id=1",
                        "staffix.ha-replication.peers.1=localhost:17101",
                        "staffix.ha-replication.peers.2=127.0.0.1:17102",
                        "staffix.ha-replication.log-capacity=1048576",
                        "staffix.ha-replication.replication-lanes=3",
                        "staffix.ha-replication.snapshot-chunk-bytes=16384",
                        "staffix.ha-replication.async-batch-delay=200us",
                        "staffix.ha-replication.async-ack-interval=5ms",
                        "staffix.ha-replication.hand-over-timeout=2s",
                        "staffix.ha-replication.switchover-timeout=20s",
                        "staffix.ha-replication.switchover-max-pending-writes=500",
                        "staffix.ha-replication.follower-check-interval=250ms",
                        "staffix.ha-replication.follower-lag-alert-threshold=2s",
                        "staffix.ha-replication.follower-stall-timeout=3s",
                        "staffix.ha-replication.log-full-timeout=500ms",
                        "staffix.ha-replication.slow-follower-hold-off=0s",
                        "staffix.ha-replication.pair-name=gateway",
                        "staffix.ha-replication.cluster-name=gateway-prod",
                        "staffix.ha-replication.monitoring-instance-id=metrics",
                        "staffix.ha-replication.alerts-publisher-instance-id=alerts")
                .run(context -> {
                    ReplicationHaSettings settings = contribute(context.getBean(ReplicationHaContributor.class));

                    assertThat(settings.getLeaderElection()).isSameAs(election);
                    assertThat(settings.getNodeId()).isEqualTo("1");
                    assertThat(settings.getPairName()).isEqualTo("gateway");
                    assertThat(settings.getClusterName()).isEqualTo("gateway-prod");
                    assertThat(settings.getPeers()).containsOnlyKeys("1", "2");
                    assertThat(settings.getPeers().get("2")).isEqualTo(new InetSocketAddress("127.0.0.1", 17102));
                    assertThat(settings.getLogCapacity()).isEqualTo(1 << 20);
                    assertThat(settings.getReplicationLanes()).isEqualTo(3);
                    assertThat(settings.getSnapshotChunkBytes()).isEqualTo(16384);
                    assertThat(settings.getAsyncBatchDelay()).isEqualTo(Duration.ofNanos(200_000));
                    assertThat(settings.getAsyncAckInterval()).isEqualTo(Duration.ofMillis(5));
                    assertThat(settings.getHandOverTimeout()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(settings.getSwitchoverTimeout()).isEqualTo(Duration.ofSeconds(20));
                    assertThat(settings.getSwitchoverMaxPendingWrites()).isEqualTo(500);
                    assertThat(settings.getFollowerCheckInterval()).isEqualTo(Duration.ofMillis(250));
                    assertThat(settings.getFollowerLagAlertThreshold()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(settings.getFollowerStallTimeout()).isEqualTo(Duration.ofSeconds(3));
                    assertThat(settings.getLogFullTimeout()).isEqualTo(Duration.ofMillis(500));
                    assertThat(settings.getSlowFollowerHoldOff()).isZero();
                    assertThat(settings.getMonitoringInstanceId()).isEqualTo("metrics");
                    assertThat(settings.getAlertsPublisherInstanceId()).isEqualTo("alerts");
                    assertThat(settings.getSendBuffers()).isEqualTo(ReplicationHaSettings.builder().build().getSendBuffers());
                    assertThat(settings.getSenderIdleStrategy().get()).isInstanceOf(BackoffIdleStrategy.class);
                    assertThat(settings.getSyncAckIdleStrategy().get()).isInstanceOf(BackoffIdleStrategy.class);
                    assertThat(settings.getSelectStrategy().get()).isInstanceOf(WakeupSelectStrategy.class);
                    assertThat(settings.getFollowerStoreWriterThreads()).as("writes on the network threads").isZero();
                    assertThat(settings.getFollowerStoreWriterIdleStrategy().get()).isInstanceOf(BackoffIdleStrategy.class);
                    assertThat(settings.getEncryption()).isEqualTo(ReplicationEncryptionSettings.builder().build());
                });
    }

    @Test
    void bindsTheEncryption() {
        runner.withBean(LeaderElectionSettings.class, () -> election)
                .withPropertyValues("staffix.ha-replication.node-id=1",
                        "staffix.ha-replication.encryption.mode=required",
                        "staffix.ha-replication.encryption.secret=0123456789abcdéf",
                        "staffix.ha-replication.encryption.cipher=AES/GCM/NoPadding",
                        "staffix.ha-replication.encryption.key-bits=128",
                        "staffix.ha-replication.encryption.mac=HmacSHA512",
                        "staffix.ha-replication.encryption.provider=SunJCE")
                .run(context -> {
                    ReplicationEncryptionSettings encryption = contribute(context.getBean(ReplicationHaContributor.class))
                            .getEncryption();

                    assertThat(encryption.getMode()).isEqualTo(EncryptionMode.REQUIRED);
                    assertThat(encryption.getSecret()).isEqualTo("0123456789abcdéf".getBytes(StandardCharsets.UTF_8));
                    assertThat(encryption.getCipher()).isEqualTo("AES/GCM/NoPadding");
                    assertThat(encryption.getKeyBits()).isEqualTo(128);
                    assertThat(encryption.getMac()).isEqualTo("HmacSHA512");
                    assertThat(encryption.getProvider()).isEqualTo("SunJCE");
                    assertThat(context.getBean(ReplicationHaProps.class).toString()).doesNotContain("0123456789abc");
                });
    }

    @Test
    void refusesToEncryptWithoutASecret() {
        runner.withBean(LeaderElectionSettings.class, () -> election)
                .withPropertyValues("staffix.ha-replication.node-id=1",
                        "staffix.ha-replication.encryption.mode=preferred",
                        "staffix.ha-replication.encryption.secret=")
                .run(context -> {
                    ReplicationHaSettings settings = contribute(context.getBean(ReplicationHaContributor.class));

                    assertThatThrownBy(() -> new ReplicationFixEngineHa(settings, ObjectRegistry.empty()))
                            .hasMessageContaining("encryption.secret");
                });
    }

    @Test
    void bindsTheReplicationThreadsBusySpinning() {
        runner.withBean(LeaderElectionSettings.class, () -> election)
                .withPropertyValues("staffix.ha-replication.node-id=1",
                        "staffix.ha-replication.sender-idle-strategy=busy-spin",
                        "staffix.ha-replication.sync-ack-idle-strategy=busy-spin",
                        "staffix.ha-replication.select-strategy=busy-spin",
                        "staffix.ha-replication.follower-store-writer-idle-strategy=busy-spin",
                        "staffix.ha-replication.follower-store-writer-threads=2",
                        "staffix.ha-replication.replicated-settings-stores=files,rows",
                        "staffix.ha-replication.sync-followers=1,2",
                        "staffix.ha-replication.session-settings-replicated=false")
                .run(context -> {
                    ReplicationHaSettings settings = contribute(context.getBean(ReplicationHaContributor.class));

                    assertThat(settings.getFollowerStoreWriterIdleStrategy().get()).isInstanceOf(BusySpinIdleStrategy.class);
                    assertThat(settings.getFollowerStoreWriterThreads()).isEqualTo(2);
                    assertThat(settings.getReplicatedSettingsStores()).containsExactly("files", "rows");
                    assertThat(settings.getSyncFollowers()).containsExactly("1", "2");
                    assertThat(settings.isSessionSettingsReplicated()).isFalse();
                    assertThat(settings.getSenderIdleStrategy().get()).isInstanceOf(BusySpinIdleStrategy.class);
                    assertThat(settings.getSyncAckIdleStrategy().get()).isInstanceOf(BusySpinIdleStrategy.class);
                    assertThat(settings.getSelectStrategy().get()).isInstanceOf(IdleStrategySelectStrategy.class);
                });
    }

    @Test
    void bindsTheReplicationNetworkThreadsBusyPolling() {
        runner.withBean(LeaderElectionSettings.class, () -> election)
                .withPropertyValues("staffix.ha-replication.node-id=1",
                        "staffix.ha-replication.select-strategy=busy-poll")
                .run(context -> {
                    ReplicationHaSettings settings = contribute(context.getBean(ReplicationHaContributor.class));

                    assertThat(settings.getSelectStrategy().get()).isInstanceOf(BusyPollSelectStrategy.class);
                });
    }

    @Test
    void refusesToStartWithoutALeaderElection() {
        runner.withPropertyValues("staffix.ha-replication.node-id=1")
                .run(context -> assertThat(context).getFailure()
                        .rootCause().hasMessageContaining("needs a LeaderElectionSettings bean"));
    }

    @Test
    void refusesAPeerThatIsNotHostAndPort() {
        runner.withBean(LeaderElectionSettings.class, () -> election)
                .withPropertyValues("staffix.ha-replication.node-id=1", "staffix.ha-replication.peers.2=localhost")
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(ReplicationHaContributor.class)))
                        .hasMessageContaining("staffix.ha-replication.peers.2='localhost' is not host:port"));
    }

    @Test
    void refusesAMissingNodeId() {
        runner.withBean(LeaderElectionSettings.class, () -> election)
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(ReplicationHaContributor.class)))
                        .hasMessageContaining("staffix.ha-replication.node-id is required"));
    }

    private static ReplicationHaSettings contribute(ReplicationHaContributor contributor) {
        List<HaSettings> contributed = new ArrayList<>();
        contributor.contribute(contributed::add);
        assertThat(contributed).hasSize(1);
        return (ReplicationHaSettings) contributed.get(0);
    }
}
