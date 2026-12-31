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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.replicos.EncryptionMode;
import org.lolaf.replicos.ReplicationEncryptionSettings;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.nio.charset.StandardCharsets;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class TestReplicationHaSettings {

    private static void assertRefused(ReplicationHaSettings settings, String setting) {
        assertThat(SettingsChecker.violations(settings)).singleElement().asString().startsWith(setting);
    }

    private static Arguments refused(UnaryOperator<ReplicationHaSettings.ReplicationHaSettingsBuilder<?, ?>> change, String violation) {
        return Arguments.of(change.apply(ReplicationHaSettings.builder()).build(), violation);
    }

    static Stream<Arguments> refusedSettings() {
        return Stream.of(
                refused(b -> b.replicationLanes(0), "replicationLanes must be positive, got 0"),
                refused(b -> b.sendBuffers(1), "sendBuffers must be at least 2, got 1"),
                refused(b -> b.sendBuffers(6), "sendBuffers must be a power of two, got 6"),
                refused(b -> b.logFullTimeout(Duration.ZERO), "logFullTimeout must be positive, got PT0S"),
                refused(b -> b.heartbeatInterval(Duration.ZERO), "heartbeatInterval must be positive, got PT0S"),
                refused(b -> b.reconnectInterval(Duration.ZERO), "reconnectInterval must be positive, got PT0S"),
                refused(b -> b.snapshotChunkBytes(0), "snapshotChunkBytes must be positive, got 0"),
                refused(b -> b.asyncBatchDelay(Duration.ofMillis(-1)), "asyncBatchDelay must not be negative, got PT-0.001S"),
                refused(b -> b.asyncAckInterval(Duration.ofMillis(-1)), "asyncAckInterval must not be negative, got PT-0.001S"),
                refused(b -> b.followerStoreWriterThreads(-1), "followerStoreWriterThreads must not be negative, got -1"),
                refused(b -> b.slowFollowerHoldOff(Duration.ofSeconds(-1)), "slowFollowerHoldOff must not be negative, got PT-1S"),
                refused(b -> b.switchoverTimeout(Duration.ofSeconds(-1)), "switchoverTimeout must not be negative, got PT-1S"),
                refused(b -> b.handOverTimeout(Duration.ZERO), "handOverTimeout must be positive, got PT0S"),
                refused(b -> b.followerCheckInterval(Duration.ZERO), "followerCheckInterval must be positive, got PT0S"),
                refused(b -> b.switchoverMaxPendingWrites(-1), "switchoverMaxPendingWrites must not be negative, got -1"));
    }

    @ParameterizedTest
    @MethodSource
    void refusedSettings(ReplicationHaSettings settings, String violation) {
        assertThat(SettingsChecker.violations(settings)).containsExactly(violation);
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
