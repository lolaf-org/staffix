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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.ProbeScope;
import org.lolaf.staffix.api.ha.HaStatus;
import org.lolaf.staffix.api.ha.SwitchoverOutcome;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.impl.alerting.ProbesImpl;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessagesStore;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A follower that missed part of what the leader did is caught up while the session runs, and can then take over.
 */
class TestFollowerCatchUp extends AbstractHaPairTests {

    private HoldableStore leaderStore;
    private HoldableStore followerStore;

    private static HoldableStore holdableStore(String name) {
        return new HoldableStore(new MemoryMessagesStore.Factory()
                .newInstance(MemoryMessageStoreSettings.builder().build(), ObjectRegistry.empty()).getStore(ACCEPTOR_ID, new ProbesImpl(ProbeScope.builder().type("session").name(name).build())));
    }

    @Override
    FixMessagesStoreSettings storeOf(String nodeId) {
        HoldableStore store = nodeId.equals("a") ? leaderStore : followerStore;
        return store != null ? TestingFixMessagesStoreSettings.builder().testingFixSessionMessagesStore(store).build() : super.storeOf(nodeId);
    }

    /**
     * The session's writes during the snapshot reach the follower through it, and its end carries the seqnums they
     * moved.
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aFollowerRestartedWhileTheCounterpartyKeepsTradingIsCaughtUpAndTakesOverCleanly(Pair pair, ReplicationMode mode)
            throws InterruptedException {
        start(pair, mode);
        counterparty.roundTrips(100);
        follower.stop(Deadline.of(Duration.ofSeconds(5)));
        AtomicBoolean trading = new AtomicBoolean(true);
        Thread trader = new Thread(() -> {
            while (trading.get()) {
                counterparty.roundTrips(1);
            }
        });
        trader.start();

        follower = startFollower.get();
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        trading.set(false);
        trader.join();
        long expected = counterpartyIncomingSeqNum();

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 2);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: the snapshot gave b all of a's state").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
    }

    /**
     * The message has its seqnum but is not in the leader's store yet, so the snapshot does not carry it: it must reach
     * the follower once stored, or the new leader gap fills it.
     */
    @ParameterizedTest
    @EnumSource(value = ReplicationMode.class, names = {"ASYNC", "SYNC_RECEIVED", "SYNC_APPLIED"})
    void aMessageBeingSentWhileAFollowerIsCaughtUpIsResentByTheNewLeader(ReplicationMode mode) {
        leaderStore = holdableStore("leader");
        start(Pair.ACCEPTORS, mode);
        follower.stop(Deadline.of(Duration.ofSeconds(5)));
        await().until(() -> a.getStatus().getFollowerConnections().stream().noneMatch(HaStatus.FollowerConnection::isInSync));
        long heldSeqNum = counterpartyIncomingSeqNum();

        leaderStore.hold();
        String answer;
        try {
            answer = counterparty.request();
            await().until(leaderStore::isHoldingAMessage);
            follower = startFollower.get();
            await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        } finally {
            leaderStore.release();
        }
        counterparty.awaitAnswer(answer);

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);
        await().until(() -> counterparty.logons.get() == 2);
        int receivedBefore = counterpartyLog.getIncomingMessages().size();
        counterpartyEngine.setIncomingSeqNum(counterpartySession, heldSeqNum);
        counterparty.roundTrips(1);

        await().untilAsserted(() -> assertThat(receivedSince(receivedBefore)).as("resent, not gap filled")
                .anyMatch(message -> message.contains("|34=" + heldSeqNum + "|") && message.contains("|43=Y|")
                        && message.contains("|147=" + answer + "|")));
    }

    /**
     * Unlike a restarted follower, a dropped one keeps its copy, which a snapshot completes with only what it missed,
     * under a running session.
     */
    @ParameterizedTest
    @EnumSource(value = ReplicationMode.class, names = {"ASYNC", "SYNC_RECEIVED", "SYNC_APPLIED"})
    void aFollowerDroppedAsTooSlowIsCaughtUpAndTakesOverCleanly(ReplicationMode mode) {
        followerStore = holdableStore("follower");
        followerStallTimeout = Duration.ZERO;
        logFullTimeout = Duration.ofMillis(200);
        slowFollowerHoldOff = Duration.ofMillis(100);
        replicationAckTimeout = Duration.ofMillis(200);
        start(Pair.ACCEPTORS, mode);

        int resetsBefore = followerStore.resets();
        followerStore.hold();
        try {
            for (int answers = 0; a.getStatus().getDroppedFollowers().isEmpty(); answers++) {
                assertThat(answers).as("big answers before the log filled up").isLessThan(20);
                counterparty.bigRoundTrip();
            }
            assertThat(counterparty.logons.get()).as("the writes waited, the session stayed up").isEqualTo(1);
        } finally {
            followerStore.release();
        }

        await().atMost(Duration.ofSeconds(60)).until(() -> a.getStatus().getDroppedFollowers().isEmpty());
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        assertThat(followerStore.resets()).as("the snapshot kept the follower's copy").isEqualTo(resetsBefore);
        counterparty.roundTrips(10);
        long expected = counterpartyIncomingSeqNum();

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        await().until(() -> counterparty.logons.get() == 2);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: the snapshot gave b all of a's state").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
    }

    @Test
    void aSessionAddedToTheFollowersSettingsStoreIsReplicatedWithoutARestart() {
        followerMissesTheSession = true;
        startPair(Pair.ACCEPTORS, ReplicationMode.ASYNC);
        await().untilAsserted(() -> assertThat(a.getSessionStatuses()).singleElement().satisfies(session -> {
            assertThat(session.isInSync()).isFalse();
            assertThat(session.getNotReplicatedReason()).isEqualTo("UNKNOWN_SESSION");
        }));

        follower.getFixSessionsSettingsStores().get(0).add(sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, ReplicationMode.ASYNC));

        await().untilAsserted(() -> assertThat(a.getSessionStatuses()).singleElement().satisfies(session -> {
            assertThat(session.isInSync()).isTrue();
            assertThat(session.getNotReplicatedReason()).isNull();
        }));
    }
}
