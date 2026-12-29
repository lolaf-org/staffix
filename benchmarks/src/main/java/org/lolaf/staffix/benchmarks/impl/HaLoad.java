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
package org.lolaf.staffix.benchmarks.impl;

import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.HdrHistogram.Histogram;
import org.lolaf.betty.api.io.IOWorkersGroup;
import org.lolaf.replicos.ReplicationEncryptionSettings;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.*;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.ha.HaAdmin;
import org.lolaf.staffix.api.ha.HaStatus;
import org.lolaf.staffix.api.ha.LeaderElection.Role;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.ha.ReplicationHaSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.lolaf.staffix.benchmarks.impl.HaPair.*;

/**
 * A highly available pair answering {@link #sessions} counterparty sessions in an open loop: one generator thread
 * sends QuoteRequests round-robin over the sessions at {@link #rate} a second, whatever the answers, and each Quote's
 * latency is taken from the time its request was due, so a stalled engine shows as latency rather than as a lower
 * rate. Each iteration logs the latency percentiles, and with {@link #monitoring} the replication's meters over that
 * iteration.
 */
@Slf4j
@State(Scope.Benchmark)
public class HaLoad {

    private static final String APPLICATION = "app";
    private final List<Runnable> stops = new ArrayList<>();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final Map<Meter.Id, double[]> metersAtStart = new HashMap<>();
    @Param({"SESSIONS_1", "SESSIONS_4", "SESSIONS_16"})
    HaParams.Sessions sessions;
    /**
     * QuoteRequests a second, over every session.
     */
    @Param({"RATE_10000_PER_S", "RATE_50000_PER_S", "RATE_100000_PER_S", "RATE_200000_PER_S"})
    HaParams.Rate rate;
    @Param({"ASYNC", "SYNC_RECEIVED", "SYNC_APPLIED"})
    ReplicationMode mode;
    @Param({"FOLLOWER_MEMORY"})
    HaParams.FollowerStore followerStore;
    @Param({"LEADER_IO_THREADS_1"})
    HaParams.LeaderIoThreads leaderIoThreads;
    /**
     * The counterparty's IO threads, shared by its sessions, so that many sessions do not mean many spinning threads.
     */
    @Param({"COUNTERPARTY_IO_THREADS_2"})
    HaParams.CounterpartyIoThreads counterpartyIoThreads;
    @Param({"BACKOFF"})
    HaPair.ReplicationWaiting replicationWaiting;
    @Param({"SENDING_5_S"})
    HaParams.SendingTime sendingTime;
    /**
     * The sessions split over this many replication lanes, session {@code n} on lane {@code n} modulo the count.
     */
    @Param({"REPLICATION_LANES_1"})
    HaParams.ReplicationLanes replicationLanes;
    /**
     * With page cache writes, a FILE store writes to the page cache only, as every file store did before
     * {@code syncWrites} forced.
     */
    @Param({"FILE_SYNC_WRITES"})
    HaParams.FileWrites fileWrites;
    /**
     * Off by default, so the meters cost the hot paths nothing; on, each iteration logs the replication's meters.
     */
    @Param({"NO_MONITORING"})
    HaParams.Monitoring monitoring;
    /**
     * The replication's cipher, {@code CLEAR} by default; with {@code -p messageEncryption=UNENCRYPTED_MESSAGES}, an
     * encrypted lane only authenticates the sessions' messages.
     */
    @Param({"CLEAR"})
    CipherParams.Encryption encryption;
    @Param({"ENCRYPTED_MESSAGES"})
    HaParams.MessageEncryption messageEncryption;
    @Param({"PROVIDER_JDK"})
    CipherParams.CryptoProvider provider;
    private FollowerStorage followerStorage;
    private OpenLoop load;

    private static double[] cumulative(Meter meter) {
        if (meter instanceof Timer) {
            Timer timer = (Timer) meter;
            return new double[]{timer.count(), timer.totalTime(TimeUnit.NANOSECONDS)};
        }
        if (meter instanceof Counter) {
            return new double[]{((Counter) meter).count()};
        }
        if (meter instanceof FunctionCounter) {
            return new double[]{((FunctionCounter) meter).count()};
        }
        if (meter instanceof Gauge) {
            return new double[]{((Gauge) meter).value()};
        }
        return new double[0];
    }

    private static long micros(long nanos) {
        return TimeUnit.NANOSECONDS.toMicros(nanos);
    }

    private static String name(int session) {
        return "S" + session;
    }

    @Setup(Level.Trial)
    public void setup() throws GeneralSecurityException {
        ReplicationEncryptionSettings encryptionSettings = encryption.settings(provider.install());
        int fixPort = freePort();
        InetSocketAddress replicationA = new InetSocketAddress("localhost", freePort());
        InetSocketAddress replicationB = new InetSocketAddress("localhost", freePort());
        followerStorage = new FollowerStorage(followerStore.getKind(), fileWrites.isSync());
        haEngine("a", Role.LEADER, new FollowerStorage(FollowerStorage.Kind.MEMORY, false), replicationA, replicationB, encryptionSettings)
                .newAcceptor(FixAcceptorBuilder.builder().bindAddress(new InetSocketAddress("localhost", fixPort))
                        .ioWorkersGroup(busySpinning(leaderIoThreads.getCount())).build()).start();
        FixEngine followerEngine = haEngine("b", Role.FOLLOWER, followerStorage, replicationA, replicationB, encryptionSettings);
        // a follower knows the sessions its connectors register, and binds nothing until it leads
        followerEngine.newAcceptor(FixAcceptorBuilder.builder().bindAddress(new InetSocketAddress("localhost", freePort())).build()).start();
        HaAdmin follower = ((AdminApi) followerEngine).getHa().orElseThrow();

        load = new OpenLoop(sessions.getCount(), rate.getPerSecond());
        SimpleApplicationFactorySettings.SimpleApplicationFactorySettingsBuilder applications =
                SimpleApplicationFactorySettings.builder().instanceId(APPLICATION);
        MemorySessionsSettingsStoreSettings.MemorySessionsSettingsStoreSettingsBuilder initiators = MemorySessionsSettingsStoreSettings.builder();
        for (int i = 0; i < sessions.getCount(); i++) {
            applications.application(name(i), load.getSessions().get(i));
            initiators.fixSessionSetting(session(initiatorId(name(i)), FixSession.FixSessionType.INITIATOR, name(i), ReplicationMode.NONE));
        }
        FixEngine counterparty = start(engine("counterparty", MemoryMessageStoreSettings.builder().build())
                .fixApplicationFactory(applications.build())
                .fixSessionsSettingsStore(initiators.build())
                .build().instance());
        IOWorkersGroup counterpartyIo = busySpinning(counterpartyIoThreads.getCount());
        for (int i = 0; i < sessions.getCount(); i++) {
            counterparty.newInitiator(FixInitiatorBuilder.builder().instanceId(name(i)).ioWorkersGroup(counterpartyIo)
                    .mainTarget(FixInitiatorTarget.builder().fixSessionId(initiatorId(name(i)))
                            .connectAddress(new InetSocketAddress("localhost", fixPort)).build())
                    .build()).start();
        }

        await("logon", load::isConnected);
        await("follower in sync", () -> {
            HaStatus.Leader leader = follower.getStatus().getLeader();
            return leader != null && leader.isInSync();
        });
        log.info("HA load ready: {} sessions at {} msg/s, {} replication, {} follower store, replication waiting {}, leader IO threads {}, replication lanes {}",
                sessions.getCount(), rate.getPerSecond(), mode, followerStore.getKind(), replicationWaiting,
                leaderIoThreads.getCount(), replicationLanes.getCount());
    }

    @Setup(Level.Iteration)
    public void startIteration() {
        load.reset();
        metersAtStart.clear();
        for (Meter meter : meters.getMeters()) {
            metersAtStart.put(meter.getId(), cumulative(meter));
        }
    }

    /**
     * Sends at {@link #rate} for {@link #sendingTime}, each request due at its own time from the start.
     *
     * @return the requests sent
     */
    public long run() {
        return load.sendFor(sendingTime.getSeconds());
    }

    @TearDown(Level.Iteration)
    public void endIteration() {
        long unanswered = load.drain();
        Histogram latency = load.getLatency();
        log.info("HA load {} sessions, {} msg/s asked, {} achieved, {} unanswered; latency µs p50 {} p90 {} p99 {} p99.9 {} max {}",
                sessions.getCount(), rate.getPerSecond(), load.achievedRate(), unanswered,
                micros(latency.getValueAtPercentile(50)), micros(latency.getValueAtPercentile(90)),
                micros(latency.getValueAtPercentile(99)), micros(latency.getValueAtPercentile(99.9)), micros(latency.getMaxValue()));
        logReplicationMeters();
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        for (int i = stops.size() - 1; i >= 0; i--) {
            stops.get(i).run();
        }
        followerStorage.close();
    }

    private void logReplicationMeters() {
        StringBuilder line = new StringBuilder("HA load replication:");
        for (Meter meter : meters.getMeters()) {
            String name = meter.getId().getName();
            if (!name.startsWith("ha.") || name.endsWith(".percentile")) {
                continue;
            }
            double[] now = cumulative(meter);
            double[] atStart = metersAtStart.getOrDefault(meter.getId(), new double[now.length]);
            if (meter instanceof Timer) {
                long count = (long) (now[0] - atStart[0]);
                line.append(String.format(" %s count %d mean %d µs;", name, count,
                        count == 0 ? 0 : (long) ((now[1] - atStart[1]) / count / 1_000)));
            } else if (meter instanceof Counter || meter instanceof FunctionCounter) {
                line.append(String.format(" %s +%d;", name, (long) (now[0] - atStart[0])));
            } else if (meter instanceof Gauge) {
                line.append(String.format(" %s %d;", name, (long) now[0]));
            }
        }
        log.info("{}", line);
    }

    private FixEngine haEngine(String nodeId, Role role, FollowerStorage storage, InetSocketAddress replicationA,
                               InetSocketAddress replicationB, ReplicationEncryptionSettings encryptionSettings) {
        MemorySessionsSettingsStoreSettings.MemorySessionsSettingsStoreSettingsBuilder acceptors = MemorySessionsSettingsStoreSettings.builder();
        for (int i = 0; i < sessions.getCount(); i++) {
            acceptors.fixSessionSetting(session(acceptorId(name(i)), FixSession.FixSessionType.ACCEPTOR, APPLICATION, mode,
                    messageEncryption.getUnencryptedMessageTypes()));
        }
        FixEngineBuilder.FixEngineBuilderBuilder<?, ?> engine = (monitoring.isEnabled()
                ? engine(nodeId, storage.settings(), HaPair.monitoringSettings()) : engine(nodeId, storage.settings()))
                .objectRegistry(storage.objects())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().instanceId(APPLICATION)
                        .application(APPLICATION, new StaffixEngine.AcceptorApplication()).build())
                .fixSessionsSettingsStore(acceptors.build())
                .highAvailability(replicationWaiting(ReplicationHaSettings.builder(), replicationWaiting)
                        .nodeId(nodeId)
                        .replicationLanes(replicationLanes.getCount())
                        .peer("a", replicationA)
                        .peer("b", replicationB)
                        .encryption(encryptionSettings)
                        .monitoringInstanceId(monitoring.isEnabled() && nodeId.equals("a") ? HaPair.MONITORING_INSTANCE_ID : null)
                        .leaderElection(StaticLeaderElection.Settings.builder().role(role).leaderId("a").build())
                        .build());
        if (monitoring.isEnabled()) {
            engine.registerObject(HaPair.METERS, meters);
        }
        return start(engine.build().instance());
    }

    private FixEngine start(FixEngine engine) {
        engine.start();
        stops.add(() -> engine.stop(Deadline.of(Duration.ofSeconds(5))));
        return engine;
    }
}
