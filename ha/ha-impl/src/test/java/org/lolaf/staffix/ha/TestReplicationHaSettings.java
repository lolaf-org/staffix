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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.replicos.EncryptionMode;
import org.lolaf.replicos.ReplicationEncryptionSettings;
import org.lolaf.staffix.settings.constraints.SettingsConstraints;

import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class TestReplicationHaSettings {

    private static void assertRefused(ReplicationHaSettings settings, String setting) {
        assertThat(SettingsConstraints.violations(settings)).singleElement().asString().startsWith(setting);
    }

    @Test
    void thereIsAtLeastOneReplicationLane() {
        assertRefused(ReplicationHaSettings.builder().replicationLanes(0).build(), "replicationLanes");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3, 6})
    void sendBuffersMustBeAPowerOfTwoOfAtLeastTwo(int sendBuffers) {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().sendBuffers(sendBuffers).build();

        assertRefused(settings, "sendBuffers");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT-1S"})
    void theLogFullTimeoutMustBePositive(String logFullTimeout) {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().logFullTimeout(Duration.parse(logFullTimeout))
                .build();

        assertRefused(settings, "logFullTimeout");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT-1S"})
    void theHeartbeatIntervalMustBePositive(String heartbeatInterval) {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().heartbeatInterval(Duration.parse(heartbeatInterval))
                .build();

        assertRefused(settings, "heartbeatInterval");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PT0S", "PT-1S"})
    void theReconnectIntervalMustBePositive(String reconnectInterval) {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().reconnectInterval(Duration.parse(reconnectInterval))
                .build();

        assertRefused(settings, "reconnectInterval");
    }

    @Test
    void aSyncFollowerMustBeAPeer() {
        ReplicationHaSettings settings = ReplicationHaSettings.builder()
                .peer("1", new InetSocketAddress("localhost", 17101))
                .peer("2", new InetSocketAddress("localhost", 17102))
                .syncFollower("1").syncFollower("3")
                .build();
        assertRefused(settings, "syncFollowers names 3");
    }

    @Test
    void theSnapshotChunkBytesMustBePositive() {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().snapshotChunkBytes(0).build();

        assertRefused(settings, "snapshotChunkBytes");
    }

    @Test
    void theAsyncBatchDelayMustNotBeNegative() {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().asyncBatchDelay(Duration.ofMillis(-1)).build();

        assertRefused(settings, "asyncBatchDelay");
    }

    @Test
    void theAsyncAckIntervalMustNotBeNegative() {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().asyncAckInterval(Duration.ofMillis(-1)).build();

        assertRefused(settings, "asyncAckInterval");
    }

    @Test
    void followerStoreWriterThreadsMustNotBeNegative() {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().followerStoreWriterThreads(-1).build();

        assertRefused(settings, "followerStoreWriterThreads");
    }

    @Test
    void theSlowFollowerHoldOffMustNotBeNegative() {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().slowFollowerHoldOff(Duration.ofSeconds(-1)).build();

        assertRefused(settings, "slowFollowerHoldOff");
    }

    @Test
    void timeoutsMustBeWhatASwitchoverCanRunOn() {
        assertRefused(ReplicationHaSettings.builder().switchoverTimeout(Duration.ofSeconds(-1)).build(), "switchoverTimeout");
        assertRefused(ReplicationHaSettings.builder().handOverTimeout(Duration.ZERO).build(), "handOverTimeout");
    }

    @Test
    void followerCheckIntervalMustBePositive() {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().followerCheckInterval(Duration.ZERO).build();

        assertRefused(settings, "followerCheckInterval");
    }

    @Test
    void switchoverMaxPendingWritesMustNotBeNegative() {
        ReplicationHaSettings settings = ReplicationHaSettings.builder().switchoverMaxPendingWrites(-1).build();

        assertRefused(settings, "switchoverMaxPendingWrites");
    }

    @Test
    void theClusterIsStaffixUnlessNamed() {
        assertThat(ReplicationHaSettings.builder().build().getClusterName()).isEqualTo("staffix");
        assertThat(ReplicationHaSettings.builder().clusterName("gateway-prod").build().getClusterName())
                .isEqualTo("gateway-prod");
    }

    @Test
    void theEngineSettingsCheckTheirEncryption() {
        ReplicationHaSettings settings = ReplicationHaSettings.builder()
                .encryption(ReplicationEncryptionSettings.builder().mode(EncryptionMode.PREFERRED).build()).build();

        assertRefused(settings, "encryption.secret");
    }

    @Test
    void encryptionIsDisabledByDefaultAndItsSecretNeverShown() {
        String secret = "s3cr3t-0123456789";
        ReplicationEncryptionSettings encryption = ReplicationEncryptionSettings.builder().mode(EncryptionMode.REQUIRED)
                .secret(secret.getBytes(StandardCharsets.UTF_8)).build();

        assertThat(ReplicationHaSettings.builder().build().getEncryption().getMode()).isEqualTo(EncryptionMode.DISABLED);
        assertThat(ReplicationHaSettings.builder().encryption(encryption).toString()).doesNotContain(secret);
    }
}
