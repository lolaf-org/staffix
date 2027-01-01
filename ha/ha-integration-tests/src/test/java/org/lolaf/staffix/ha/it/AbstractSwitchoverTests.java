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
package org.lolaf.staffix.ha.it;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ha.LeaderElection.Role;
import org.lolaf.staffix.api.ha.SwitchoverOutcome;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Leadership moving by a switchover or by a failover, as the counterparty sees it, whichever side of the session the pair
 * runs and in every replication mode. Each subclass runs them on another messages pipeline.
 */
abstract class AbstractSwitchoverTests extends AbstractHaPairTests {

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aSwitchoverLogsTheCounterpartyOutAndTheNewLeaderCarriesOnFromTheSameSequenceNumbers(Pair pair, ReplicationMode mode) {
        start(pair, mode);
        long expected = counterpartyIncomingSeqNum();

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 2);
        assertThat(counterparty.logoutsReceived.get()).as("a Logout from the old leader").isEqualTo(1);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: b took over where a left").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
        assertThat(b.getStatus().getRole()).isEqualTo(Role.LEADER);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aFailoverDropsTheCounterpartyWithoutALogoutAndTheNewLeaderMovesItsSequenceNumbersAhead(Pair pair, ReplicationMode mode) {
        start(pair, mode);
        long expected = counterpartyIncomingSeqNum();

        ballot.elect("b");

        await().until(() -> counterparty.logons.get() == 2);
        assertThat(counterparty.logoutsReceived.get()).as("the old leader stopped without a Logout").isZero();
        await().until(() -> counterparty.resendRequests.get() == 1);
        counterparty.roundTrips(10);
        assertThat(counterpartyIncomingSeqNum()).as("past the jump").isGreaterThan(expected + JUMP);
    }

    /**
     * A restarted follower holds nothing, its replica being in memory: only a full snapshot lets it take over without
     * a jump.
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aFollowerRestartedWhileTheLeaderTradesIsCaughtUpAndTakesOverCleanly(Pair pair, ReplicationMode mode) {
        start(pair, mode);

        follower.stop(Deadline.of(Duration.ofSeconds(5)));
        counterparty.roundTrips(10);
        follower = startFollower.get();
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        counterparty.roundTrips(10);
        long expected = counterpartyIncomingSeqNum();

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 2);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: the snapshot gave b all of a's state").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aPairThatFailedOverFailsBackCleanlyOnceTheOldLeaderCaughtUp(Pair pair, ReplicationMode mode) {
        start(pair, mode);
        ballot.elect("b");
        await().until(() -> counterparty.logons.get() == 2 && counterparty.resendRequests.get() == 1);
        counterparty.roundTrips(10);
        await().until(() -> a.getStatus().getLeader() != null && a.getStatus().getLeader().isInSync());
        long expected = counterpartyIncomingSeqNum();
        int receivedBefore = counterpartyLog.getIncomingMessages().size();

        assertThat(b.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 3);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("only the failover's gap: a caught up on b, newer epoch included")
                .isEqualTo(1);
        assertThat(counterpartyIncomingSeqNum()).as(() -> "b's Logout, a's Logon and ten answers, received "
                + receivedSince(receivedBefore)).isEqualTo(expected + 12);
        assertThat(a.getStatus().getRole()).isEqualTo(Role.LEADER);
    }
}
