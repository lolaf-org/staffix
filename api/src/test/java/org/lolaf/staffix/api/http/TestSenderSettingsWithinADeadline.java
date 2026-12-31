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
package org.lolaf.staffix.api.http;

import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.grpc.GrpcSenderSettings;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class TestSenderSettingsWithinADeadline {

    private static final Duration SHORT = Duration.ofMillis(200);
    private static final Duration LONG = Duration.ofHours(1);

    @Test
    void onlyTheTimeoutsLongerThanTheTimeLeftAreCut() {
        Deadline deadline = Deadline.of(Duration.ofSeconds(30));

        HttpSenderSettings http = HttpSenderSettings.builder().connectTimeout(SHORT).requestTimeout(LONG).build().within(deadline);
        GrpcSenderSettings grpc = GrpcSenderSettings.builder().connectTimeout(LONG).requestTimeout(SHORT).build().within(deadline);

        assertThat(http.getConnectTimeout()).isEqualTo(SHORT);
        assertThat(http.getRequestTimeout()).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(30));
        assertThat(grpc.getConnectTimeout()).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(30));
        assertThat(grpc.getRequestTimeout()).isEqualTo(SHORT);
    }

    @Test
    void noTimeLeftStillGivesTimeoutsTheClientsAccept() {
        assertThat(HttpSenderSettings.builder().build().within(Deadline.immediate()).getRequestTimeout()).isPositive();
        assertThat(GrpcSenderSettings.builder().build().within(Deadline.immediate()).getRequestTimeout()).isPositive();
    }
}
