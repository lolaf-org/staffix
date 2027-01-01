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
import org.lolaf.staffix.api.FixAcceptorBuilder;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.ha.SwitchoverOutcome;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.file.FileMessageStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestPorts;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingLogger;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The switchovers and failovers of a pair with the default messages pipeline.
 */
class TestSwitchover extends AbstractSwitchoverTests {

    private boolean sharedStorage;

    @Override
    FixMessagesStoreSettings storeOf(String nodeId) {
        return sharedStorage
                ? FileMessageStoreSettings.builder().storageDirectoryPath(storageDirectory.toString()).syncWrites(false).build()
                : super.storeOf(nodeId);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pairsAndModes")
    void aLeaderStoppingCleanlyLogsTheCounterpartyOutAndItsFollowerCarriesOnWithoutAJump(Pair pair, ReplicationMode mode) {
        start(pair, mode);
        long expected = counterpartyIncomingSeqNum();

        leader.stop(Deadline.of(Duration.ofSeconds(5)));

        await().until(() -> counterparty.logons.get() == 2);
        assertThat(counterparty.logoutsReceived.get()).as("a Logout from the stopping leader").isEqualTo(1);
        counterparty.roundTrips(10);
        assertThat(counterparty.resendRequests.get()).as("no gap: a handed over every write as it stopped").isZero();
        assertThat(counterpartyIncomingSeqNum()).as("a's Logout, b's Logon and ten answers").isEqualTo(expected + 12);
    }

    @ParameterizedTest
    @EnumSource(value = ReplicationMode.class, names = {"ASYNC", "SYNC_RECEIVED", "SYNC_APPLIED"})
    void aMessageLongerThanALogFrameReachesTheFollowerWholeAndTheNewLeaderResendsIt(ReplicationMode mode) {
        start(Pair.ACCEPTORS, mode);
        long bigSeqNum = counterpartyIncomingSeqNum();
        counterparty.bigRoundTrip();
        assertThat(counterparty.lastTextLength.get()).isEqualTo(Counterparty.BIG_ANSWER_LENGTH);

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);
        await().until(() -> counterparty.logons.get() == 2);
        counterpartyEngine.setIncomingSeqNum(counterpartySession, bigSeqNum);
        counterparty.roundTrips(1);

        await().atMost(Duration.ofSeconds(30)).until(() -> counterparty.longestPossibleDuplicate.get() == Counterparty.BIG_ANSWER_LENGTH);
        await().alias("a, now following, is caught up by a snapshot carrying the big message in fragments")
                .until(() -> a.getStatus().getLeader() != null && a.getStatus().getLeader().isInSync());
    }

    /**
     * Replicating into the leader's own storage would rewrite its data, so the follower refuses it: nothing is in sync
     * to switch over to, and a failover takes the session over from the storage, moving its seqnums ahead.
     */
    @Test
    void aStorageSharedWithTheLeaderIsRefusedAndAFailoverStillMovesTheSequenceNumbersAhead() {
        sharedStorage = true;
        switchoverTimeout = Duration.ofMillis(500);
        startPair(Pair.ACCEPTORS, ReplicationMode.SYNC_APPLIED);
        await().untilAsserted(() -> assertThat(a.getSessionStatuses()).singleElement().satisfies(session -> {
            assertThat(session.isInSync()).isFalse();
            assertThat(session.getNotReplicatedReason()).isEqualTo("SHARED_STORAGE");
        }));
        assertThat(b.getSessionStatuses()).singleElement()
                .satisfies(session -> assertThat(session.getNotReplicatedReason()).isEqualTo("SHARED_STORAGE"));

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.NO_FOLLOWER_IN_SYNC);
        counterparty.roundTrips(10);
        long expected = counterpartyIncomingSeqNum();

        ballot.elect("b");

        await().until(() -> counterparty.logons.get() == 2);
        await().until(() -> counterparty.resendRequests.get() == 1);
        counterparty.roundTrips(10);
        assertThat(counterpartyIncomingSeqNum()).as("past the jump").isGreaterThan(expected + JUMP);
    }

    /**
     * One pair of acceptors serving three sessions: the replicated ones move together. The one that is not starts on the
     * new leader from that node's own empty store: its counterparty refuses its Logons as MsgSeqNum too low until the
     * refused Logons have carried its seqnum past the counterparty's, then the new leader asks for everything from 1 and
     * its application receives again what the old leader already processed.
     */
    @Test
    void severalSessionsSwitchOverTogetherAndOnlyTheUnreplicatedOneIsRefused() {
        ReplicationMode[] modes = {ReplicationMode.ASYNC, ReplicationMode.SYNC_APPLIED, ReplicationMode.NONE};
        InetSocketAddress replicationA = new InetSocketAddress("localhost", TestPorts.findFree());
        InetSocketAddress replicationB = new InetSocketAddress("localhost", TestPorts.findFree());
        InetSocketAddress fixA = new InetSocketAddress("localhost", TestPorts.findFree());
        InetSocketAddress fixB = new InetSocketAddress("localhost", TestPorts.findFree());
        FixSessionSettings[] pairSessions = new FixSessionSettings[modes.length];
        FixSessionSettings[] counterpartySessions = new FixSessionSettings[modes.length];
        Counterparty[] counterparties = new Counterparty[modes.length];
        SimpleApplicationFactorySettings.SimpleApplicationFactorySettingsBuilder applications =
                SimpleApplicationFactorySettings.builder().instanceId("app");
        for (int i = 0; i < modes.length; i++) {
            String name = modes[i].name().toLowerCase();
            pairSessions[i] = sessionSettings(FixSessionId.of(name, FixRegularVersion.VERSION_44, "ACCEPTOR", name.toUpperCase()),
                    FixSession.FixSessionType.ACCEPTOR, modes[i]);
            counterpartySessions[i] = sessionSettings(FixSessionId.of(name, FixRegularVersion.VERSION_44, name.toUpperCase(), "ACCEPTOR"),
                    FixSession.FixSessionType.INITIATOR, ReplicationMode.NONE, name);
            counterparties[i] = new Counterparty();
            applications.application(name, counterparties[i]);
        }
        haEngine("a", replicationA, replicationB, pairSessions).newAcceptor(FixAcceptorBuilder.builder().bindAddress(fixA).build()).start();
        haEngine("b", replicationA, replicationB, pairSessions).newAcceptor(FixAcceptorBuilder.builder().bindAddress(fixB).build()).start();
        FixEngine counterpartyFixEngine = start(FixEngineBuilder.builder()
                .instanceId("counterparty")
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().build())
                        .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().testingLogger(new TestingLogger("counterparty")).build())
                        .build())
                .fixApplicationFactory(applications.build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().fixSessionSettings(List.of(counterpartySessions)).build())
                .build().instance());
        for (FixSessionSettings session : counterpartySessions) {
            counterpartyFixEngine.newInitiator(initiator(session.getFixSessionId(), fixA, fixB).toBuilder()
                    .instanceId(session.getFixSessionId().getName()).build()).start();
        }
        AdminApi counterpartyAdmin = (AdminApi) counterpartyFixEngine;
        for (Counterparty counterparty : counterparties) {
            await().until(() -> counterparty.logons.get() == 1);
            counterparty.roundTrips(10);
        }
        countGapsFromHere(counterparties[0]);
        countGapsFromHere(counterparties[1]);
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        assertThat(b.getSessionStatuses()).as("the session not replicated is not listed").hasSize(2);
        long[] expected = new long[modes.length];
        for (int i = 0; i < modes.length; i++) {
            expected[i] = counterpartyAdmin.getIncomingSeqNum(counterpartySessions[i].getFixSessionId());
        }

        assertThat(a.switchover()).isEqualTo(SwitchoverOutcome.TRANSFERRED);

        Counterparty unreplicated = counterparties[2];
        await().until(() -> counterparties[0].logons.get() == 2 && counterparties[1].logons.get() == 2);
        assertThat(unreplicated.logons.get()).as("b's Logons are refused as MsgSeqNum too low, its store being empty")
                .isEqualTo(1);
        for (int i = 0; i < 2; i++) {
            Counterparty counterparty = counterparties[i];
            counterparty.roundTrips(10);
            assertThat(counterparty.resendRequests.get()).as("%s: no gap", modes[i]).isZero();
            assertThat(counterpartyAdmin.getIncomingSeqNum(counterpartySessions[i].getFixSessionId()))
                    .as("%s: a's Logout, b's Logon and ten answers", modes[i]).isEqualTo(expected[i] + 12);
        }
        assertThat(unreplicated.logoutsReceived.get()).as("logged out cleanly by a, like the others").isEqualTo(1);
        await().until(() -> unreplicated.logons.get() == 2);
        await().untilAsserted(() -> assertThat(followerApplication.possibleDuplicates.get("none")).as("b's seqnums climbed past "
                + "the counterparty's through the refused Logons, then b asked it to resend from 1: the counterparty's old "
                + "messages, which a already processed, reach b's application again").hasValueGreaterThanOrEqualTo(10));
        assertThat(followerApplication.possibleDuplicates.get("async")).hasValue(0);
        assertThat(followerApplication.possibleDuplicates.get("sync_applied")).hasValue(0);
    }
}
