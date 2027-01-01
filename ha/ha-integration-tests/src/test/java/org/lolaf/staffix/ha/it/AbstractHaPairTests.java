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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.provider.Arguments;
import org.lolaf.betty.api.settings.IOSettings;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixAcceptorBuilder;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.FixInitiatorBuilder;
import org.lolaf.staffix.api.FixInitiatorTarget;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.ha.HaAdmin;
import org.lolaf.staffix.api.ha.HaStatus;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.ha.ReplicationHaSettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestPorts;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingLogger;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A highly available pair, a leading and a following engine, and the counterparty they exchange messages with, built anew
 * for each test.
 */
abstract class AbstractHaPairTests {

    static final FixSessionId ACCEPTOR_ID = FixSessionId.of("ha", FixRegularVersion.VERSION_44, "ACCEPTOR", "INITIATOR");
    static final long JUMP = 10_000;
    private static final FixSessionId INITIATOR_ID = FixSessionId.of("ha", FixRegularVersion.VERSION_44, "INITIATOR", "ACCEPTOR");

    final SharedLeaderElection.Ballot ballot;
    final Counterparty counterparty;
    final TestingLogger counterpartyLog;
    private final List<Runnable> stops;
    @TempDir
    Path storageDirectory;
    HaAdmin a;
    HaAdmin b;
    AdminApi counterpartyEngine;
    FixSessionId counterpartySession;
    FixEngine leader;
    FixEngine follower;
    Supplier<FixEngine> startFollower;
    Echo followerApplication;
    boolean followerMissesTheSession;
    boolean sessionSettingsReplicated;
    Duration switchoverTimeout;
    Duration followerStallTimeout;
    Duration logFullTimeout;
    Duration slowFollowerHoldOff;
    Duration replicationAckTimeout;

    AbstractHaPairTests() {
        this.ballot = new SharedLeaderElection.Ballot("a");
        this.counterparty = new Counterparty();
        this.counterpartyLog = new TestingLogger("counterparty");
        this.stops = new ArrayList<>();
        this.sessionSettingsReplicated = true;
        this.switchoverTimeout = Duration.ofSeconds(30);
        this.followerStallTimeout = Duration.ofSeconds(10);
        this.logFullTimeout = Duration.ofSeconds(1);
        this.slowFollowerHoldOff = Duration.ofSeconds(1);
        this.replicationAckTimeout = Duration.ofSeconds(1);
    }

    static Stream<Arguments> pairsAndModes() {
        return Stream.of(Pair.values()).flatMap(pair -> Stream.of(ReplicationMode.ASYNC, ReplicationMode.SYNC_RECEIVED, ReplicationMode.SYNC_APPLIED)
                .map(mode -> Arguments.of(pair, mode)));
    }

    FixSessionSettings sessionSettings(FixSessionId id, FixSession.FixSessionType type, ReplicationMode mode) {
        return sessionSettings(id, type, mode, "app");
    }

    FixSessionSettings sessionSettings(FixSessionId id, FixSession.FixSessionType type, ReplicationMode mode,
                                       String applicationId) {
        return FixSessionSettings.builder()
                .fixSessionId(id)
                .fixSessionType(type)
                .fixApplicationFactoryInstanceId("app")
                .fixApplicationInstanceId(applicationId)
                .desiredSessionState(FixSessionDesiredState.LOGGED_IN)
                .highAvailability(HaSessionSettings.builder().replicationMode(mode).replicationAckTimeout(replicationAckTimeout).build())
                .build();
    }

    static FixEngineBuilder.FixEngineBuilderBuilder engine(String name, TestingLogger logger, FixApplication application,
                                                           FixSessionSettings settings, FixMessagesStoreSettings store) {
        return FixEngineBuilder.builder()
                .instanceId(name)
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(store)
                        .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().testingLogger(logger).build())
                        .build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().instanceId("app").application("app", application).build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().fixSessionSetting(settings).build());
    }

    static FixInitiatorBuilder initiator(FixSessionId id, InetSocketAddress... addresses) {
        FixInitiatorTarget.FixInitiatorTargetBuilder target = FixInitiatorTarget.builder().fixSessionId(id);
        for (InetSocketAddress address : addresses) {
            target.connectAddress(address);
        }
        // the counterparty receives a message of several MiB, past the 1 MiB betty grows its read buffer to by default
        return FixInitiatorBuilder.builder().connectionRetry(Duration.ofMillis(10)).mainTarget(target.build())
                .ioSettings(IOSettings.builder().maxReadBufferSize(8 << 20).build()).build();
    }

    /**
     * A fresh pair's first leader moved its sessions ahead as it took the lead, so the first Logon showed a gap.
     */
    static void countGapsFromHere(Counterparty counterparty) {
        assertThat(counterparty.resendRequests.get()).as("the boot jump").isEqualTo(1);
        counterparty.resendRequests.set(0);
    }

    void start(Pair pair, ReplicationMode mode) {
        startPair(pair, mode);
        await().until(() -> b.getStatus().getLeader() != null && b.getStatus().getLeader().isInSync());
        await().until(() -> a.getStatus().getFollowerConnections().stream().anyMatch(HaStatus.FollowerConnection::isInSync));
    }

    void startPair(Pair pair, ReplicationMode mode) {
        InetSocketAddress replicationA = new InetSocketAddress("localhost", TestPorts.findFree());
        InetSocketAddress replicationB = new InetSocketAddress("localhost", TestPorts.findFree());
        if (pair == Pair.ACCEPTORS) {
            InetSocketAddress fixA = new InetSocketAddress("localhost", TestPorts.findFree());
            InetSocketAddress fixB = new InetSocketAddress("localhost", TestPorts.findFree());
            FixEngine engineA = haEngine("a", sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, mode), replicationA, replicationB);
            engineA.newAcceptor(FixAcceptorBuilder.builder().bindAddress(fixA).build()).start();
            startFollower = () -> {
                FixEngine engineB = haEngine("b", sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, mode), replicationA, replicationB);
                if (followerMissesTheSession) {
                    engineB.getFixSessionsSettingsStores().get(0).remove(sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, mode));
                }
                engineB.newAcceptor(FixAcceptorBuilder.builder().bindAddress(fixB).build()).start();
                return engineB;
            };
            follower = startFollower.get();
            FixEngine counterpartyFixEngine = start(engine("counterparty", counterpartyLog, counterparty,
                    sessionSettings(INITIATOR_ID, FixSession.FixSessionType.INITIATOR, ReplicationMode.NONE),
                    MemoryMessageStoreSettings.builder().build()).build().instance());
            counterpartyFixEngine.newInitiator(initiator(INITIATOR_ID, fixA, fixB)).start();
            counterpartyEngine = (AdminApi) counterpartyFixEngine;
            counterpartySession = INITIATOR_ID;
        } else {
            InetSocketAddress fix = new InetSocketAddress("localhost", TestPorts.findFree());
            FixEngine counterpartyFixEngine = start(engine("counterparty", counterpartyLog, counterparty,
                    sessionSettings(ACCEPTOR_ID, FixSession.FixSessionType.ACCEPTOR, ReplicationMode.NONE),
                    MemoryMessageStoreSettings.builder().build()).build().instance());
            counterpartyFixEngine.newAcceptor(FixAcceptorBuilder.builder().bindAddress(fix).build()).start();
            counterpartyEngine = (AdminApi) counterpartyFixEngine;
            counterpartySession = ACCEPTOR_ID;
            haEngine("a", sessionSettings(INITIATOR_ID, FixSession.FixSessionType.INITIATOR, mode), replicationA, replicationB)
                    .newInitiator(initiator(INITIATOR_ID, fix)).start();
            startFollower = () -> {
                FixEngine engineB = haEngine("b", sessionSettings(INITIATOR_ID, FixSession.FixSessionType.INITIATOR, mode), replicationA, replicationB);
                engineB.newInitiator(initiator(INITIATOR_ID, fix)).start();
                return engineB;
            };
            follower = startFollower.get();
        }
        await().until(() -> counterparty.logons.get() == 1);
        counterparty.roundTrips(10);
        countGapsFromHere(counterparty);
    }

    FixEngine haEngine(String nodeId, FixSessionSettings settings, InetSocketAddress replicationA, InetSocketAddress replicationB) {
        return haEngine(nodeId, replicationA, replicationB, settings);
    }

    FixEngine haEngine(String nodeId, InetSocketAddress replicationA, InetSocketAddress replicationB,
                       FixSessionSettings... settings) {
        Echo echo = new Echo();
        if (nodeId.equals("b")) {
            followerApplication = echo;
        }
        FixEngineBuilder.FixEngineBuilderBuilder builder = engine(nodeId, new TestingLogger(nodeId), echo, settings[0], storeOf(nodeId));
        builder.clearFixSessionsSettingsStores()
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().fixSessionSettings(List.of(settings)).build());
        customize(builder, nodeId, settings);
        FixEngine engine = start(builder
                .highAvailability(ReplicationHaSettings.builder()
                        .sessionSettingsReplicated(sessionSettingsReplicated)
                        .nodeId(nodeId)
                        .peer("a", replicationA)
                        .peer("b", replicationB)
                        .heartbeatInterval(Duration.ofMillis(100))
                        .reconnectInterval(Duration.ofMillis(50))
                        .promotionOutgoingSeqNumJump(JUMP)
                        .switchoverTimeout(switchoverTimeout)
                        .followerStallTimeout(followerStallTimeout)
                        .followerCheckInterval(Duration.ofMillis(50))
                        .logFullTimeout(logFullTimeout)
                        .slowFollowerHoldOff(slowFollowerHoldOff)
                        .leaderElection(SharedLeaderElection.Settings.builder().ballot(ballot).nodeId(nodeId).build())
                        .build())
                .build().instance());
        HaAdmin ha = ((AdminApi) engine).getHa().orElseThrow();
        if (nodeId.equals("a")) {
            a = ha;
            leader = engine;
        } else {
            b = ha;
        }
        return engine;
    }

    /**
     * Changes what a node of the pair is built with, its high availability settings aside.
     */
    void customize(FixEngineBuilder.FixEngineBuilderBuilder engine, String nodeId, FixSessionSettings... settings) {
    }

    FixMessagesStoreSettings storeOf(String nodeId) {
        return MemoryMessageStoreSettings.builder().build();
    }

    FixEngine start(FixEngine engine) {
        engine.start();
        stops.add(() -> engine.stop(Deadline.of(Duration.ofSeconds(5))));
        return engine;
    }

    long counterpartyIncomingSeqNum() {
        return counterpartyEngine.getIncomingSeqNum(counterpartySession);
    }

    List<String> receivedSince(int index) {
        List<String> messages = counterpartyLog.getIncomingMessages();
        return messages.subList(index, messages.size()).stream()
                .map(message -> message.replace('\u0001', '|'))
                .collect(Collectors.toList());
    }

    @AfterEach
    void stop() {
        stops.forEach(Runnable::run);
    }

    /**
     * Which side of the session the highly available pair runs.
     */
    enum Pair {
        ACCEPTORS,
        INITIATORS
    }
}
