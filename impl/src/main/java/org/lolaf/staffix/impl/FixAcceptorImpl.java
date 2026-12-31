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
package org.lolaf.staffix.impl;

import lombok.Builder;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.betty.api.Server;
import org.lolaf.betty.api.ServerBuilder;
import org.lolaf.betty.api.io.IOEventsListener;
import org.lolaf.betty.api.io.IOSession;
import org.lolaf.betty.api.io.IOWorkersGroup;
import org.lolaf.betty.api.io.ReadBufferFullException;
import org.lolaf.betty.api.settings.IOBufferPoolSettings;
import org.lolaf.betty.api.settings.IOSettings;
import org.lolaf.betty.api.settings.IOWorkersGroupSettings;
import org.lolaf.betty.api.stats.IOStats;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.ringos.idling.IdleStrategy;
import org.lolaf.staffix.api.FixAcceptor;
import org.lolaf.staffix.api.FixAcceptorBuilder;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.admin.AdminApi.ResetFixSessionMode;
import org.lolaf.staffix.api.admin.FixAcceptorSessions;
import org.lolaf.staffix.api.codec.FixMessageEncoder;
import org.lolaf.staffix.api.codec.FixMessageEncodersPool;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.fields.CoreFields;
import org.lolaf.staffix.api.serde.SerDe;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionDesiredState;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixApplVerID;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.api.version.FixVersion;
import org.lolaf.staffix.api.version.FixtVersion;
import org.lolaf.staffix.codec.serde.IntSerde;
import org.lolaf.staffix.impl.executor.MessageExecutorsRuntime;
import org.lolaf.staffix.impl.session.FixSessionImpl;

import javax.net.ssl.SSLHandshakeException;
import java.net.SocketOption;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The acceptor: one listening socket, and a session per counterparty that logs on to it.
 *
 * <p>An inbound connection is anonymous until its Logon arrives, so the CompIDs are read straight out of the
 * raw bytes to find which configured session it is - before any decoder exists for it.
 */
@Slf4j
@SuppressWarnings("java:S3077")
public class FixAcceptorImpl extends Startable.SimpleStartable<FixAcceptor> implements FixAcceptor, FixSessionAdminControl, RunsWhileLeading, FixSessionsSettingsStore.Listener {

    // short window to let a best-effort rejection reply (Logout) flush before the connection is torn down
    private static final Duration REJECTION_REPLY_FLUSH_DELAY = Duration.ofSeconds(1);

    private static final int DEFAULT_BUFFERED_WRITES_BUFFER_SIZE = Integer.parseInt(System.getProperty("staffix.DefaultBufferedWritesBufferSize", "8192"));
    private static final int DEFAULT_BUFFERED_WRITES_POOL_SIZE = Integer.parseInt(System.getProperty("staffix.DefaultBufferedWritesPoolSize", "4"));

    private final Set<FixSessionImpl> connectedSessions;
    /**
     * Synchronized, and synchronized on for compound operations: the settings store's listener changes it while
     * admin calls read it.
     */
    private final Set<FixSessionSettings> configuredSessionsSettings;
    private final Map<FixSessionId, FixSessionImpl> configuredSessions;
    /**
     * Settings updated while their session was live and kept off it: the session is rebuilt on them when its peer
     * next logs on.
     */
    private final Map<FixSessionId, FixSessionSettings> pendingSettings;
    /**
     * The sessions that failed to start while the acceptor runs.
     */
    private final Map<FixSessionId, FailedStart> failedStarts;
    /**
     * Held while a session is replaced, so a store change and a logon applying pending settings cannot interleave.
     */
    private final Object sessionsLock = new Object();
    private final Map<Class<?>, String> encodersPoolIdsForBroadCasting;
    private final MessageExecutorsRuntime messageExecutorsRuntime;
    private final FixAcceptorBuilder fixAcceptorBuilder;
    private final IdleStrategy broadcastMessageIdleStrategy;
    private final Function<FixSessionSettings, FixSessionRuntimeDependencies> fixRuntimeDependenciesSupplier;
    private final Collection<FixSessionsSettingsStore> fixSessionsSettingsStores;
    private final FixSessionsObserver fixSessionsObserver;
    private final Map<IOSession, ScheduledFuture<?>> logonTimeouts;
    private final Object lifecycleLock = new Object();
    private final BooleanSupplier engineActive;
    private final FixSessionsSettingsStore.Listener managedSettingsTracker;
    private volatile FixSessionImpl[] connectedSessionsArray;
    private volatile FixAcceptorSessions fixAcceptorSessions;
    private ScheduledExecutorService scheduledExecutorService;
    private Server ioServer;
    private boolean shuttingDown;
    private boolean running;
    /**
     * Between a successful {@code startMe} and {@code stopMe}, under the lifecycle lock: {@link #isStarted()} turns
     * true only after {@code startMe} returns, too late for an {@link #activate()} that ran in between.
     */
    private boolean startedUnderLock;

    /**
     * @param engineActive false while the engine does not lead: no session is built and nothing is bound until it is
     *                     true
     */
    FixAcceptorImpl(FixAcceptorBuilder fixAcceptorBuilder, Function<FixSessionSettings, FixSessionRuntimeDependencies> fixRuntimeDependenciesSupplier,
                    Collection<FixSessionsSettingsStore> fixSessionsSettingsStores, FixSessionsObserver fixSessionsObserver,
                    BooleanSupplier engineActive) {
        this.engineActive = engineActive;
        this.configuredSessionsSettings = Collections.synchronizedSet(new HashSet<>());
        this.managedSettingsTracker = new ManagedSettingsTracker();
        this.connectedSessions = Collections.synchronizedSet(new HashSet<>());
        this.connectedSessionsArray = connectedSessions.toArray(new FixSessionImpl[0]);
        this.configuredSessions = new ConcurrentHashMap<>();
        this.pendingSettings = new ConcurrentHashMap<>();
        this.failedStarts = new ConcurrentHashMap<>();
        this.encodersPoolIdsForBroadCasting = new IdentityHashMap<>();
        this.fixAcceptorBuilder = fixAcceptorBuilder;
        this.fixRuntimeDependenciesSupplier = fixRuntimeDependenciesSupplier;
        this.fixSessionsObserver = fixSessionsObserver;
        this.logonTimeouts = new ConcurrentHashMap<>();
        refreshFixAcceptorSessions();

        this.broadcastMessageIdleStrategy = new BackoffIdleStrategy();
        this.messageExecutorsRuntime = new MessageExecutorsRuntime(fixAcceptorBuilder.getMessageExecutorSettings().toBuilder()
                .instanceId(fixAcceptorBuilder.getInstanceId())
                .build());

        List<String> targetFixSessionsSettingsStores = fixAcceptorBuilder.getTargetFixSessionsSettingsStoreInstancesIds();
        if (targetFixSessionsSettingsStores.isEmpty()) {
            targetFixSessionsSettingsStores = List.of(ComponentSettings.DEFAULT_INSTANCE_ID);
        }
        this.fixSessionsSettingsStores = new ArrayList<>();
        for (String instanceId : targetFixSessionsSettingsStores) {
            this.fixSessionsSettingsStores.add(fixSessionsSettingsStores.stream().filter(s -> s.getInstanceId().equals(instanceId))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Unable to find a FixSessionsSettingsStore instance id " + instanceId)));
        }
    }

    static IOBufferPoolSettings addBufferedWritesPoolZoneIfNeeded(IOSettings ioSettings) {
        IOBufferPoolSettings ioBufferPoolSettings = ioSettings.getWriteIoBufferPoolSettings();
        if (ioBufferPoolSettings.getZones().stream().anyMatch(z -> z.getBufferSize() >= DEFAULT_BUFFERED_WRITES_BUFFER_SIZE)) {
            return ioBufferPoolSettings;
        }
        return ioSettings.getWriteIoBufferPoolSettings().toBuilder()
                .zone(IOBufferPoolSettings.IOBufferPoolZone.builder()
                        .bufferSize(DEFAULT_BUFFERED_WRITES_BUFFER_SIZE)
                        .poolSize(DEFAULT_BUFFERED_WRITES_POOL_SIZE)
                        .build()).build();
    }

    static Map<SocketOption, Object> addTcpOptionsIfNeeded(IOSettings ioSettings) {
        Map<SocketOption, Object> opts = ioSettings.getSocketOptions();
        if (!opts.isEmpty() && !opts.containsKey(StandardSocketOptions.TCP_NODELAY)) {
            log.info("Provided socket options settings does not contain TCP_NODELAY, enable it for optimal network latency");
        }
        return opts.isEmpty() ? Map.of(StandardSocketOptions.TCP_NODELAY, true) : opts;
    }

    static void stopOwnSchedulerIfNeeded(ScheduledExecutorService ownScheduler, String instanceId, Deadline deadline) {
        if (ownScheduler == null) {
            return;
        }
        ownScheduler.shutdownNow();
        try {
            // Deadline floors at zero and awaitTermination(0) does not wait at all
            if (!ownScheduler.awaitTermination(Math.max(1L, deadline.getRemainingTime().toMillis()), TimeUnit.MILLISECONDS)) {
                log.warn("Timed out waiting for the scheduler of {} to stop", instanceId);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * @return whether the settings describe a session this acceptor manages, as opposed to the other end of one that
     * happens to share the settings store.
     */
    private static boolean isAcceptorSession(FixSessionSettings settings) {
        return settings.getFixSessionType() == FixSession.FixSessionType.ACCEPTOR;
    }

    @Override
    protected void startMe() throws StartStopException {
        synchronized (lifecycleLock) {
            if (engineActive.getAsBoolean()) {
                startAcceptor();
            } else {
                log.info("Started FIX server {} on an engine that does not lead: it binds once the engine leads", fixAcceptorBuilder.getInstanceId());
                listSessionsWithoutBuilding();
            }
            startedUnderLock = true;
        }
    }

    @Override
    public void activate() {
        synchronized (lifecycleLock) {
            if (startedUnderLock && !running) {
                log.info("Engine leads, starting FIX server {}", fixAcceptorBuilder.getInstanceId());
                try {
                    startAcceptor();
                } catch (RuntimeException | Error failure) {
                    listSessionsWithoutBuilding();
                    throw failure;
                }
            }
        }
    }

    @Override
    public void deactivate(Deadline deadline, boolean logout) {
        synchronized (lifecycleLock) {
            if (running) {
                log.info("Engine {} the sessions of FIX server {}", logout ? "hands leadership over, logging out"
                        : "no longer leads, dropping", fixAcceptorBuilder.getInstanceId());
                stopAcceptor(deadline, logout);
                listSessionsWithoutBuilding();
            }
        }
    }

    @Override
    public Deadline dropDeadline() {
        return Deadline.of(fixAcceptorBuilder.getShutdownMaxDelay());
    }

    /**
     * Lists the settings of this acceptor's sessions without building any, for an engine not leading whose high availability
     * replicates them before the acceptor runs one. Followed afterwards, as a session the leader refused to replicate
     * for want of settings here must be bound once they appear.
     */
    private void listSessionsWithoutBuilding() {
        fixSessionsSettingsStores.forEach(store -> store.register(managedSettingsTracker));
        synchronized (configuredSessionsSettings) {
            configuredSessionsSettings.clear();
            fixSessionsSettingsStores.forEach(store -> store.getSettings().stream()
                    .filter(FixAcceptorImpl::isAcceptorSession)
                    .forEach(configuredSessionsSettings::add));
        }
    }

    private void startAcceptor() {
        try {
            startSessionsThenListen();
        } catch (RuntimeException | Error failure) {
            releaseFailedStart(failure);
            throw failure;
        }
        running = true;
    }

    /**
     * A failed start never reaches {@link #stopMe}.
     */
    private void releaseFailedStart(Throwable failure) {
        Deadline deadline = dropDeadline();
        if (ioServer != null) {
            ioServer.stopListening();
        }
        fixSessionsSettingsStores.forEach(store -> store.unregister(this));
        configuredSessions.values().forEach(session -> {
            fixSessionsObserver.onSessionUnregistered(session);
            release(session, failure);
        });
        releaseThreadsAndSessions(deadline);
    }

    private void startSessionsThenListen() {
        fixSessionsSettingsStores.forEach(store -> store.unregister(managedSettingsTracker));
        if (fixAcceptorBuilder.getScheduledExecutorService() == null) {
            scheduledExecutorService = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "Staffix-server-scheduler-" + fixAcceptorBuilder.getInstanceId());
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((t1, e) -> log.error("Uncaught exception occurred in thread {}", t1, e));
                return t;
            });
        }
        messageExecutorsRuntime.start();
        fixSessionsSettingsStores.forEach(store -> {
            // Only this acceptor's own sessions: a store may hold both ends of a session - JvmWarmup and the Spring
            // Boot starter both run a loopback pair off one store - and an acceptor standing up the INITIATOR-typed
            // entries too would build a full FixSessionImpl for each, decoders, logger and plugins included, that
            // nothing ever connects and that then shows up in getSessions() and broadcast. The type is already the
            // contract elsewhere: FixInitiatorImpl resolves its settings with find(id, INITIATOR), and
            // findTargetSession looks a connection up with find(id, ACCEPTOR).
            List<FixSessionSettings> settings = store.getSettings().stream()
                    .filter(FixAcceptorImpl::isAcceptorSession)
                    .collect(Collectors.toList());
            configuredSessionsSettings.addAll(settings);
            settings.forEach(s -> setupNewFixSession(s, s.getDesiredSessionState()));
            store.register(this);
        });
        refreshFixAcceptorSessions();

        IOWorkersGroup ioWorkerGroup = fixAcceptorBuilder.getIoWorkersGroup();
        if (ioWorkerGroup == null) {
            ioWorkerGroup = IOWorkersGroupSettings.builder()
                    .id(fixAcceptorBuilder.getInstanceId())
                    .build().newInstance();
        }

        boolean monitoringEnabled = configuredSessions.values().stream().anyMatch(FixSessionImpl::hasConfiguredPluginsWithTimeMeasurementRequired);
        ioServer = ServerBuilder.builder()
                .id(fixAcceptorBuilder.getInstanceId())
                .ioSettings(fixAcceptorBuilder.getIoSettings().toBuilder()
                        .readDirectBuffer(false) // make sure we don't use direct buffer as we need access to underlying byte array when parsing message for perfs reason
                        .writeIoBufferPoolSettings(addBufferedWritesPoolZoneIfNeeded(fixAcceptorBuilder.getIoSettings()))
                        .socketOptions(addTcpOptionsIfNeeded(fixAcceptorBuilder.getIoSettings()))
                        .trackReceiveTime(monitoringEnabled)
                        .build())
                .bindAddress(fixAcceptorBuilder.getBindAddress())
                .serverSSLSettings(fixAcceptorBuilder.getServerSSLSettings())
                .ioWorkersGroup(ioWorkerGroup)
                .acceptorIoWorkerGroup(fixAcceptorBuilder.getAcceptorIoWorkerGroup())
                .ioEventsListener(new IOEventsListenerImpl())
                .ioStatsProvider(getIoStatsProvider(monitoringEnabled))
                .build().newInstance();
        shuttingDown = false;
        ioServer.start();
    }

    private IOStats.IOStatsProvider getIoStatsProvider(boolean monitoringEnabled) {
        if (!monitoringEnabled) {
            return newIoSession -> new IOStats() {
                @Override
                public long getTimeInNanos(Operation operation) {
                    return 0;
                }

                @Override
                public void onMessageSent(IOSession ioSession, ByteBuffer sentMessage, Object messageSendingContext, long localSendingStartTimeInNanos) {
                    FixSessionImpl fixSession = ioSession.getAttachment();
                    fixSession.onMessageSent(sentMessage, messageSendingContext, localSendingStartTimeInNanos);
                }
            };
        }
        return newIoSession -> new IOStats() {
            @Override
            public long getTimeInNanos(Operation operation) {
                if (operation.equals(Operation.IO_MESSAGE_WRITE)) {
                    return System.nanoTime();
                }
                return 0;
            }

            @Override
            public void onMessageSent(IOSession ioSession, ByteBuffer sentMessage, Object messageSendingContext, long localSendingStartTimeInNanos) {
                FixSessionImpl fixSession = ioSession.getAttachment();
                fixSession.onMessageSent(sentMessage, messageSendingContext, localSendingStartTimeInNanos);
            }
        };
    }

    private ScheduledExecutorService getScheduler() {
        return fixAcceptorBuilder.getScheduledExecutorService() != null ? fixAcceptorBuilder.getScheduledExecutorService() : scheduledExecutorService;
    }

    private void setupNewFixSession(FixSessionSettings settings, FixSessionDesiredState desiredState) {
        FixSessionRuntimeDependencies runtimeDependencies = fixRuntimeDependenciesSupplier.apply(settings);
        FixSessionImpl fixSessionImpl = new FixSessionImpl(fixAcceptorBuilder.getInstanceId(), settings, desiredState,
                runtimeDependencies, getScheduler(), fixAcceptorBuilder.getIoSettings(), messageExecutorsRuntime, fixAcceptorBuilder.getClock());
        try {
            fixSessionImpl.start(runtimeDependencies);
        } catch (RuntimeException | Error failure) {
            release(fixSessionImpl, failure);
            throw failure;
        }
        configuredSessions.put(settings.getFixSessionId(), fixSessionImpl);
        fixSessionsObserver.onSessionRegistered(fixSessionImpl);
    }

    private static void release(FixSessionImpl session, Throwable failure) {
        try {
            session.onSessionRemoved();
        } catch (RuntimeException | Error releaseFailure) {
            failure.addSuppressed(releaseFailure);
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        synchronized (lifecycleLock) {
            startedUnderLock = false;
            fixSessionsSettingsStores.forEach(store -> store.unregister(managedSettingsTracker));
            if (running) {
                stopAcceptor(stopDeadline, true);
            }
        }
    }

    private void stopAcceptor(Deadline stopDeadline, boolean logout) {
        running = false;
        shuttingDown = true;
        ioServer.stopListening();
        fixSessionsSettingsStores.forEach(s -> s.unregister(this));
        configuredSessions.values().forEach(fixSessionsObserver::onSessionUnregistered);

        stopSessionsProtocol(stopDeadline, logout);
        ioServer.stop(stopDeadline.fromRemainingTime(0.8));
        configuredSessions.values().forEach(fixSession -> fixSession.releaseResources(stopDeadline));
        releaseThreadsAndSessions(stopDeadline);
        log.info("FIX server {} is stopped", fixAcceptorBuilder.getInstanceId());
    }

    private void releaseThreadsAndSessions(Deadline stopDeadline) {
        stopOwnSchedulerIfNeeded(scheduledExecutorService, fixAcceptorBuilder.getInstanceId(),
                stopDeadline.fromRemainingTime(0.3));
        scheduledExecutorService = null;
        messageExecutorsRuntime.stop(stopDeadline);

        ioServer = null;
        synchronized (connectedSessions) {
            connectedSessions.clear();
            connectedSessionsArray = connectedSessions.toArray(new FixSessionImpl[0]);
        }
        configuredSessions.clear();
        pendingSettings.clear();
        failedStarts.clear();
        configuredSessionsSettings.clear();
        refreshFixAcceptorSessions();
    }

    /**
     * Logs every session out, or drops it without a Logout, and takes its connection down: the stores and the loggers
     * stay open until the IO server is stopped and each session has released its own resources, so a message still
     * being delivered while this runs is recorded rather than written into released memory.
     */
    private void stopSessionsProtocol(Deadline stopDeadline, boolean logout) {
        if (configuredSessions.isEmpty()) {
            return;
        }
        ExecutorService sessionsStopService = Executors.newFixedThreadPool(
                Math.min(configuredSessions.size(), Runtime.getRuntime().availableProcessors()),
                r -> new Thread(r, "FIX-server-sessions-parallel-shutdown"));
        Deadline sessionStopDeadline = stopDeadline.fromRemainingTime(0.7);
        CountDownLatch countDownLatch = new CountDownLatch(configuredSessions.size());
        log.info("FIX server stopping {} FIX sessions", configuredSessions.size());
        configuredSessions.values().forEach(fixSession ->
                sessionsStopService.submit(() -> {
                    try {
                        if (logout) {
                            fixSession.stopProtocol("FIX server stop", sessionStopDeadline);
                        } else {
                            fixSession.dropProtocol("FIX engine no longer leads", sessionStopDeadline);
                        }
                    } finally {
                        countDownLatch.countDown();
                    }
                }));
        try {
            Duration remainingTime = sessionStopDeadline.getRemainingTime();
            if (countDownLatch.await(remainingTime.toMillis(), TimeUnit.MILLISECONDS)) {
                log.info("FIX server sessions are stopped");
            } else {
                log.warn("FIX server sessions hare still not stopped after {} ms, continuing shutdown sequence", remainingTime.toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        sessionsStopService.shutdown();
    }

    @Override
    public FixAcceptor stop() {
        return stop(Deadline.of(fixAcceptorBuilder.getShutdownMaxDelay()));
    }

    @Override
    public Set<FixSession> getConnectedSessions() {
        return new HashSet<>(Arrays.asList(connectedSessionsArray));
    }

    @Override
    public Set<FixSession> getSessions() {
        return new HashSet<>(configuredSessions.values());
    }

    @Override
    public void broadcast(FixMessageEncoder<?> encoder, UTCTime sendingTime, Predicate<FixSession> fixSessionPredicate, boolean connectedSessionsOnly) {
        Stream<FixSessionImpl> targetSessions = connectedSessionsOnly ? Arrays.stream(connectedSessionsArray) : configuredSessions.values().stream();
        String poolId = encodersPoolIdsForBroadCasting.get(encoder.getClass());
        if (poolId == null) {
            poolId = "broadcast_" + encoder.getClass().getSimpleName();
            encodersPoolIdsForBroadCasting.put(encoder.getClass(), poolId);
        }
        String poolIdFinal = poolId;
        if (fixSessionPredicate == null) {
            targetSessions.forEach(s -> sendBroadcastedMessage(poolIdFinal, encoder, sendingTime, s));
        } else {
            targetSessions.forEach(s -> {
                if (fixSessionPredicate.test(s)) {
                    sendBroadcastedMessage(poolIdFinal, encoder, sendingTime, s);
                }
            });
        }
        encoder.release();
    }

    private void sendBroadcastedMessage(String poolId, FixMessageEncoder<?> encoder, UTCTime sendingTime, FixSessionImpl s) {
        FixMessageEncodersPool<?> pool = s.newEncodersPool(poolId, false, encoder.getClass());
        s.send(pool.borrowBlocking(broadcastMessageIdleStrategy).begin().copy(encoder), sendingTime);
    }

    @Override
    public Set<FixSessionSettings> getConfiguredSessionsSettings() {
        synchronized (configuredSessionsSettings) {
            return Set.copyOf(configuredSessionsSettings);
        }
    }

    @Override
    public void onAddedSession(FixSessionSettings settings) {
        synchronized (sessionsLock) {
            addSession(settings, settings.getDesiredSessionState());
        }
    }

    private void addSession(FixSessionSettings settings, FixSessionDesiredState desiredState) {
        // Same filter as the initial load: a store adding an initiator session at runtime is not this acceptor's.
        if (isAcceptorSession(settings)) {
            // Kept in step with onRemovedSession, which takes the settings back out: without this a session added
            // after start up was managed but absent from getConfiguredSessionsSettings().
            configuredSessionsSettings.add(settings);
            refreshFixAcceptorSessions();
            failedStarts.remove(settings.getFixSessionId());
            try {
                setupNewFixSession(settings, desiredState);
            } catch (RuntimeException | Error failure) {
                failedStarts.put(settings.getFixSessionId(), new FailedStart(settings, desiredState));
                throw failure;
            }
        }
    }

    @Override
    public void onRemovedSession(FixSessionSettings settings) {
        synchronized (sessionsLock) {
            stopManaging(settings);
        }
    }

    /**
     * A live session keeps running on its settings until its peer next logs on, or until {@link #applyPendingSettings}.
     */
    @Override
    public void onUpdatedSession(FixSessionSettings oldSettings, FixSessionSettings newSettings) {
        if (!isAcceptorSession(oldSettings) && !isAcceptorSession(newSettings)) {
            return;
        }
        synchronized (sessionsLock) {
            FixSessionImpl oldSession = configuredSessions.get(oldSettings.getFixSessionId());
            if (oldSession == null || !oldSession.isConnected()) {
                FailedStart failedStart = failedStarts.get(oldSettings.getFixSessionId());
                stopManaging(oldSettings);
                addSession(newSettings, desiredStateAfterUpdate(oldSession, failedStart, newSettings));
                FixSessionImpl rebuilt = configuredSessions.get(newSettings.getFixSessionId());
                if (oldSession != null && rebuilt != null) {
                    rebuilt.logEvent("Rebuilt on updated settings");
                }
                return;
            }
            pendingSettings.put(newSettings.getFixSessionId(), newSettings);
            oldSession.markPendingSettingsUpdate();
            synchronized (configuredSessionsSettings) {
                configuredSessionsSettings.remove(oldSettings);
                configuredSessionsSettings.add(newSettings);
            }
            refreshFixAcceptorSessions();
        }
    }

    private static FixSessionDesiredState desiredStateAfterUpdate(@Nullable FixSessionImpl oldSession, @Nullable FailedStart failedStart,
                                                                  FixSessionSettings newSettings) {
        if (oldSession != null) {
            return oldSession.desiredStateAfterUpdateTo(newSettings);
        }
        return failedStart == null ? newSettings.getDesiredSessionState()
                : FixSessionImpl.desiredStateAfterUpdate(failedStart.getSettings(), failedStart.getDesiredState(), newSettings);
    }

    @Override
    public void applyPendingSettings(FixSessionSettings settings) {
        if (!isAcceptorSession(settings)) {
            return;
        }
        synchronized (sessionsLock) {
            FixSessionImpl session = configuredSessions.get(settings.getFixSessionId());
            if (session != null && session.hasPendingSettingsUpdate()) {
                replaceOnPendingSettings(session, "Restarted by the admin API on its pending settings");
            }
        }
    }

    /**
     * Under the lifecycle lock too, as a start builds its sessions without the sessions one.
     */
    @Override
    public void refreshSessionComponents(FixSessionId fixSessionId) {
        synchronized (lifecycleLock) {
            synchronized (sessionsLock) {
                FixSessionImpl session = configuredSessions.get(fixSessionId);
                FailedStart failedStart = failedStarts.get(fixSessionId);
                if (session != null) {
                    FixSessionSettings settings = pendingSettings.getOrDefault(fixSessionId, session.getFixSessionSettings());
                    onUpdatedSession(settings, settings);
                } else if (failedStart != null) {
                    addSession(failedStart.getSettings(), failedStart.getDesiredState());
                }
            }
        }
    }

    private FixSessionImpl withPendingSettingsApplied(FixSessionImpl session) {
        if (!session.hasPendingSettingsUpdate()) {
            return session;
        }
        synchronized (sessionsLock) {
            FixSessionImpl current = configuredSessions.get(session.getFixSessionId());
            if (current == null) {
                return session;
            }
            if (current.isConnected() || !current.hasPendingSettingsUpdate()) {
                return current;
            }
            return replaceOnPendingSettings(current, "Rebuilt on its pending settings");
        }
    }

    private FixSessionImpl replaceOnPendingSettings(FixSessionImpl session, String event) {
        FixSessionSettings pending = pendingSettings.get(session.getFixSessionId());
        stopManaging(pending);
        addSession(pending, session.desiredStateAfterUpdateTo(pending));
        FixSessionImpl rebuilt = configuredSessions.get(session.getFixSessionId());
        rebuilt.logEvent(event);
        return rebuilt;
    }

    private void stopManaging(FixSessionSettings settings) {
        configuredSessionsSettings.remove(settings);
        refreshFixAcceptorSessions();
        pendingSettings.remove(settings.getFixSessionId());
        failedStarts.remove(settings.getFixSessionId());
        FixSessionImpl fixSession = configuredSessions.remove(settings.getFixSessionId());
        if (fixSession != null) {
            fixSessionsObserver.onSessionUnregistered(fixSession);
            fixSession.onSessionRemoved();
        }
    }

    private FixSessionImpl findSession(FixSessionId fixSessionId) {
        FixSessionImpl session = configuredSessions.get(fixSessionId);
        if (session == null) {
            throw new IllegalArgumentException("Unknown session ID: " + fixSessionId
                    + ", managed sessions are: " + configuredSessions.keySet());
        }
        return session;
    }

    @Override
    public void logonSession(FixSessionId fixSessionId) {
        findSession(fixSessionId).logon();
    }

    @Override
    public void logoutSession(FixSessionId fixSessionId) {
        findSession(fixSessionId).logoutPermanently("Admin API logout");
    }

    @Override
    public void resetSession(FixSessionId fixSessionId, ResetFixSessionMode resetFixSessionMode) {
        findSession(fixSessionId).adminResetSequence(resetFixSessionMode);
    }

    @Override
    public void setIncomingSeqNum(FixSessionId fixSessionId, long incomingSeqNum) {
        findSession(fixSessionId).adminSetIncomingSeqNum(incomingSeqNum);
    }

    @Override
    public void setOutgoingSeqNum(FixSessionId fixSessionId, long outgoingSeqNum) {
        findSession(fixSessionId).adminSetOutgoingSeqNum(outgoingSeqNum);
    }

    @Override
    public void sendFixMessage(FixSessionId fixSessionId, String fixMessage, char separator, boolean possDupFlag) {
        findSession(fixSessionId).adminSendFixMessage(fixMessage, separator, possDupFlag);
    }

    @Override
    public long getIncomingSeqNum(FixSessionId fixSessionId) {
        return findSession(fixSessionId).adminGetIncomingSeqNum();
    }

    @Override
    public long getOutgoingSeqNum(FixSessionId fixSessionId) {
        return findSession(fixSessionId).adminGetOutgoingSeqNum();
    }

    @Override
    public List<FixSessionSettings> getManagedFixSessionsSettings() {
        synchronized (configuredSessionsSettings) {
            return new ArrayList<>(configuredSessionsSettings);
        }
    }

    @Override
    public void forEachManagedFixSessionSettings(Consumer<FixSessionSettings> action) {
        configuredSessionsSettings.forEach(action);
    }

    @Override
    public boolean managesFixSession(FixSessionId fixSessionId) {
        return configuredSessions.containsKey(fixSessionId);
    }

    FixAcceptorSessions getFixAcceptorSessions() {
        return fixAcceptorSessions;
    }

    private void refreshFixAcceptorSessions() {
        // under the lock, so the last refresh to run publishes the latest set whatever order concurrent changes ran in
        synchronized (configuredSessionsSettings) {
            fixAcceptorSessions = FixAcceptorSessions.builder()
                    .instanceId(fixAcceptorBuilder.getInstanceId())
                    .fixSessionIds(configuredSessionsSettings.stream()
                            .map(FixSessionSettings::getFixSessionId)
                            .collect(Collectors.toList()))
                    .build();
        }
        fixSessionsObserver.onAcceptorSessionsChanged();
    }

    @Override
    public List<FixSession> getManagedFixSessions() {
        List<FixSession> sessions = new ArrayList<>(configuredSessions.size());
        addManagedFixSessions(sessions);
        return sessions;
    }

    @Override
    public int getManagedFixSessionsSize() {
        return configuredSessions.size();
    }

    @Override
    public void addManagedFixSessions(List<FixSession> sessions) {
        // not addAll: it copies the values into a temporary array first, on every status call
        for (FixSessionImpl session : configuredSessions.values()) {
            sessions.add(session);
        }
    }

    @Override
    public boolean isInitiator() {
        return false;
    }

    @Value
    private static class FailedStart {

        FixSessionSettings settings;
        FixSessionDesiredState desiredState;
    }

    @Slf4j
    private static class FixSessionIdFixMessageParser {

        static final int INCOMPLETE = -1;
        private static final byte EQUALS = '=';
        private static final byte[] BEGIN_STRING_TAG = (CoreFields.BEGIN_STRING + "=").getBytes(StandardCharsets.US_ASCII);
        private static final byte[] BODY_LENGTH_TAG = (CoreFields.BODY_LENGTH + "=").getBytes(StandardCharsets.US_ASCII);
        private static final int CHECKSUM_FIELD_LENGTH = (CoreFields.CHECKSUM + "=000" + CoreFields.FIELD_SEPARATOR).length();
        private static final int MAX_HEADER_VALUE_LENGTH = 16;

        /**
         * Where the first message ends, framed by its BodyLength(9) rather than by looking for CheckSum(10), which a
         * Logon's RawData(96) may contain: {@link #INCOMPLETE} until it is all there.
         *
         * @throws UnknownFixSessionException for bytes that cannot start a FIX message, or one larger than the buffer
         */
        public static int firstMessageEnd(ByteBuffer message) throws UnknownFixSessionException {
            byte[] content = message.array();
            int limit = message.limit();
            int beginStringEnd = headerValueEnd(content, message.position(), limit, BEGIN_STRING_TAG);
            if (beginStringEnd == INCOMPLETE) {
                return INCOMPLETE;
            }
            int bodyLengthEnd = headerValueEnd(content, beginStringEnd + 1, limit, BODY_LENGTH_TAG);
            if (bodyLengthEnd == INCOMPLETE) {
                return INCOMPLETE;
            }
            long messageEnd = bodyLengthEnd + 1 + bodyLength(content, beginStringEnd + 1 + BODY_LENGTH_TAG.length, bodyLengthEnd)
                    + CHECKSUM_FIELD_LENGTH;
            if (messageEnd - message.position() > message.capacity()) {
                throw new UnknownFixSessionException();
            }
            return messageEnd <= limit ? (int) messageEnd : INCOMPLETE;
        }

        private static int headerValueEnd(byte[] content, int fieldStart, int limit, byte[] tag) throws UnknownFixSessionException {
            for (int i = 0; i < tag.length; i++) {
                if (fieldStart + i >= limit) {
                    return INCOMPLETE;
                }
                if (content[fieldStart + i] != tag[i]) {
                    throw new UnknownFixSessionException();
                }
            }
            int valueStart = fieldStart + tag.length;
            int valueEnd = findNextPosition(content, valueStart, Math.min(limit, valueStart + MAX_HEADER_VALUE_LENGTH + 1),
                    CoreFields.FIELD_SEPARATOR_BYTE);
            if (valueEnd == -1 && limit > valueStart + MAX_HEADER_VALUE_LENGTH) {
                throw new UnknownFixSessionException();
            }
            return valueEnd == -1 ? INCOMPLETE : valueEnd;
        }

        private static long bodyLength(byte[] content, int start, int end) throws UnknownFixSessionException {
            if (start == end) {
                throw new UnknownFixSessionException();
            }
            long bodyLength = 0;
            for (int i = start; i < end; i++) {
                if (content[i] < '0' || content[i] > '9') {
                    throw new UnknownFixSessionException();
                }
                bodyLength = bodyLength * 10 + content[i] - '0';
            }
            return bodyLength;
        }

        public static ReceivedFixSessionId receivedFixSessionId(ByteBuffer message, int limit) throws RejectedSessionException {
            ReceivedFixSessionId.ReceivedFixSessionIdBuilder sessionIdBuilder = ReceivedFixSessionId.builder();
            int startPosition = message.position();
            byte[] messageContent = message.array();
            int currentPosition = startPosition;
            while (currentPosition < limit) {
                int nextEqualsPosition = findNextPosition(messageContent, currentPosition, limit, EQUALS);
                if (nextEqualsPosition == -1) {
                    throw new UnknownFixSessionException();
                }
                int messageTagLen = nextEqualsPosition - currentPosition;
                int messageTag = IntSerde.deserializeUnsigned(messageContent, currentPosition, messageTagLen);
                int nextDelimiterPosition = findNextPosition(messageContent, nextEqualsPosition, limit, CoreFields.FIELD_SEPARATOR_BYTE);
                if (nextDelimiterPosition == -1) {
                    throw new UnknownFixSessionException();
                }
                int valueStartOffset = nextEqualsPosition + 1;
                int valueLength = nextDelimiterPosition - nextEqualsPosition - 1;
                String tagValue = new String(messageContent, valueStartOffset, valueLength, SerDe.CHARSET);
                if (messageTag == CoreFields.BEGIN_STRING) {
                    FixRegularVersion fixVersion = FixRegularVersion.fromString(tagValue).orElse(null);
                    sessionIdBuilder.fixVersion(fixVersion);
                    if (fixVersion == null) {
                        sessionIdBuilder.fixtVersion(FixtVersion.fromString(tagValue).orElse(null));
                    }
                    if (sessionIdBuilder.fixVersion == null && sessionIdBuilder.fixtVersion == null) {
                        throw new UnsupportedFixVersionException(tagValue);
                    }
                } else if (messageTag == CoreFields.DEFAULT_APPL_VER_ID) {
                    // do not fail on an unknown/unsupported DefaultApplVerID(1137): keep the raw value so the session can
                    // still be resolved by comp ids and answered with an INVALID_UNSUPPORTED_APPL_VER reject
                    sessionIdBuilder.defaultApplVerId(tagValue);
                    FixApplVerID.forCode(tagValue).ifPresent(sessionIdBuilder::fixApplVerId);
                } else if (messageTag == CoreFields.SENDER_COMP_ID) {
                    sessionIdBuilder.targetCompID(tagValue);  // inverted
                } else if (messageTag == CoreFields.SENDER_SUB_ID) {
                    sessionIdBuilder.targetSubID(tagValue);  // inverted
                } else if (messageTag == CoreFields.SENDER_LOCATION_ID) {
                    sessionIdBuilder.targetLocationID(tagValue);  // inverted
                } else if (messageTag == CoreFields.TARGET_COMP_ID) {
                    sessionIdBuilder.senderCompID(tagValue); // inverted
                } else if (messageTag == CoreFields.TARGET_SUB_ID) {
                    sessionIdBuilder.senderSubID(tagValue); // inverted
                } else if (messageTag == CoreFields.TARGET_LOCATION_ID) {
                    sessionIdBuilder.senderLocationID(tagValue); // inverted
                }
                if (log.isDebugEnabled()) {
                    log.debug("Processing {}={}", messageTag, new String(messageContent, valueStartOffset, valueLength, SerDe.CHARSET));
                }
                currentPosition = nextDelimiterPosition + 1;
            }
            return sessionIdBuilder.build();
        }

        private static int findNextPosition(byte[] messageContent, int startPosition, int limit, byte toFind) {
            for (int i = startPosition; i < limit; i++) {
                if (messageContent[i] == toFind) {
                    return i;
                }
            }
            return -1;
        }
    }

    @Value
    @Builder
    private static class ReceivedFixSessionId {
        FixRegularVersion fixVersion;
        FixtVersion fixtVersion;
        FixApplVerID fixApplVerId;
        String defaultApplVerId;
        String senderCompID;
        String senderSubID;
        String senderLocationID;
        String targetCompID;
        String targetSubID;
        String targetLocationID;

        @Override
        public String toString() {
            StringBuilder builder = new StringBuilder();
            if (fixVersion != null) {
                builder.append(fixVersion);
            }
            if (fixtVersion != null) {
                builder.append(fixtVersion);
            }
            addIfProvided(builder, senderCompID);
            addIfProvided(builder, senderSubID);
            addIfProvided(builder, senderLocationID);
            addIfProvided(builder, targetCompID);
            addIfProvided(builder, targetSubID);
            addIfProvided(builder, targetLocationID);
            return builder.toString();
        }

        private void addIfProvided(StringBuilder sb, String value) {
            if (value != null) {
                sb.append(":").append(value);
            }
        }
    }

    private class ManagedSettingsTracker implements FixSessionsSettingsStore.Listener {

        @Override
        public void onAddedSession(FixSessionSettings settings) {
            if (isAcceptorSession(settings)) {
                configuredSessionsSettings.add(settings);
            }
        }

        @Override
        public void onRemovedSession(FixSessionSettings settings) {
            configuredSessionsSettings.remove(settings);
        }

        @Override
        public void onUpdatedSession(FixSessionSettings oldSettings, FixSessionSettings newSettings) {
            synchronized (configuredSessionsSettings) {
                onRemovedSession(oldSettings);
                onAddedSession(newSettings);
            }
        }
    }

    private class IOEventsListenerImpl implements IOEventsListener {

        private List<Certificate> remotePeerCertificates;

        @Override
        public void onConnected(IOSession session) {
            if (shuttingDown) {
                log.info("Disconnecting session {} as server is shutting down", session.getSocketAddress());
                session.stop(Deadline.immediate());
                return;
            }
            scheduleLogonTimeout(session);
        }

        private void scheduleLogonTimeout(IOSession session) {
            Duration logonTimeout = fixAcceptorBuilder.getLogonTimeout();
            if (logonTimeout.isZero()) {
                return;
            }
            // a connection gone before its timeout ran needs no closing, hence the callback ignoring the refusal
            logonTimeouts.put(session, getScheduler().schedule(
                    () -> session.processTask(() -> closeIfNoLogon(session, logonTimeout),
                            (task, error) -> {
                                // don't care
                            }),
                    logonTimeout.toNanos(), TimeUnit.NANOSECONDS));
        }

        // bound is not enough: a ResendRequest(35=2) may come before the Logon, CodecsComponent letting it through
        private void closeIfNoLogon(IOSession session, Duration logonTimeout) {
            logonTimeouts.remove(session);
            FixSessionImpl fixSession = session.getAttachment();
            if ((fixSession == null || !fixSession.isLogonReceived()) && session.isStarted()) {
                log.warn("Closing the connection from {}: no Logon within {}", session.getSocketAddress(), logonTimeout);
                session.stop(Deadline.immediate());
            }
        }

        private void cancelLogonTimeout(IOSession session) {
            ScheduledFuture<?> logonTimeout = logonTimeouts.remove(session);
            if (logonTimeout != null) {
                logonTimeout.cancel(false);
            }
        }

        @Override
        public void onDisconnected(IOSession session) {
            cancelLogonTimeout(session);
            FixSessionImpl fixSession = session.getAttachment();
            if (fixSession != null) {
                fixSession.onDisconnection();
                session.setAttachment(null);
                synchronized (connectedSessions) {
                    connectedSessions.remove(fixSession);
                    connectedSessionsArray = connectedSessions.toArray(new FixSessionImpl[0]);
                }
            }
        }

        @Override
        public void onSSLHandshake(IOSession session, Certificate[] remotePeerCertificates) {
            if (remotePeerCertificates != null) {
                this.remotePeerCertificates = Arrays.asList(remotePeerCertificates);
            }
        }

        @Override
        public void onFailedSSLHandshake(IOSession session, SSLHandshakeException exception) {
            fixAcceptorBuilder.getFixSessionEventsListener().onFailedSSLHandshake(session.getSocketAddress(), exception);
        }

        @Override
        public void onTask(IOSession session, Runnable task, BiConsumer<Runnable, Exception> taskCallback) {
            FixSessionImpl fixSession = session.getAttachment();
            if (fixSession == null) {
                IOEventsListener.super.onTask(session, task, taskCallback);
                return;
            }
            fixSession.onIOThreadTask(task, taskCallback);
        }

        @Override
        public void onError(IOSession session, Exception error) {
            FixSessionImpl fixSession = session.getAttachment();
            if (fixSession != null && error instanceof ReadBufferFullException) {
                fixSession.onReadBufferFull((ReadBufferFullException) error);
                return;
            }
            IOEventsListener.super.onError(session, error);
        }

        @Override
        public void onRead(IOSession session, ByteBuffer message, long localReceiveTimeInNanos) {
            FixSessionImpl fixSession = session.getAttachment();
            if (fixSession == null) {
                int logonEnd;
                try {
                    logonEnd = FixSessionIdFixMessageParser.firstMessageEnd(message);
                } catch (RejectedSessionException ex) {
                    refuseConnection(session, message, null, null, ex);
                    return;
                }
                if (logonEnd == FixSessionIdFixMessageParser.INCOMPLETE) {
                    // betty keeps what is left unread and appends the next read to it
                    return;
                }
                AtomicReference<FixSessionId> detectedFixSession = new AtomicReference<>();
                AtomicReference<ReceivedFixSessionId> receivedFixSession = new AtomicReference<>();
                try {
                    fixSession = findTargetSession(session, message, logonEnd, detectedFixSession, receivedFixSession);
                    session.setAttachment(fixSession);
                    synchronized (connectedSessions) {
                        connectedSessions.add(fixSession);
                        connectedSessionsArray = connectedSessions.toArray(new FixSessionImpl[0]);
                    }
                    if (!fixSession.onConnection(session, remotePeerCertificates)) {
                        throw new SessionNotAcceptingConnectionsException();
                    }
                    fixAcceptorBuilder.getFixSessionEventsListener().onFixSessionAccepted(detectedFixSession.get());
                } catch (RejectedSessionException ex) {
                    refuseConnection(session, message, detectedFixSession.get(), receivedFixSession.get(), ex);
                    return;
                } catch (Exception ex) {
                    log.error("Failed to create session, abnormal situation", ex);
                    message.clear();
                    session.stop(Deadline.immediate());
                    return;
                } finally {
                    remotePeerCertificates = null;
                }
            }
            fixSession.onMessageRead(message, localReceiveTimeInNanos);
        }

        private void refuseConnection(IOSession session, ByteBuffer message, FixSessionId detectedFixSession,
                                      ReceivedFixSessionId receivedFixSession, RejectedSessionException ex) {
            fixAcceptorBuilder.getFixSessionEventsListener().onFixSessionRejected(detectedFixSession, ex);
            message.clear();
            respondToRejectionAndClose(session, receivedFixSession, ex);
        }

        @Override
        public void onWatermarkEvent(IOSession session, boolean highWatermarkReached, long bytesLeftToWrite) {
            session.<FixSessionImpl>getAttachment().onWatermarkEvent(highWatermarkReached, bytesLeftToWrite);
        }

        private FixSessionId resolveMatchedSessionId(ReceivedFixSessionId receivedFixSessionId, FixVersion fixVersion) {
            FixSessionId matchedFixSessionId = configuredSessions.keySet().stream().filter(id -> id.matches(fixVersion,
                    receivedFixSessionId.getFixApplVerId(),
                    receivedFixSessionId.getSenderCompID(),
                    receivedFixSessionId.getSenderSubID(),
                    receivedFixSessionId.getSenderLocationID(),
                    receivedFixSessionId.getTargetCompID(),
                    receivedFixSessionId.getTargetSubID(),
                    receivedFixSessionId.getTargetLocationID()
            )).findFirst().orElse(null);
            if (matchedFixSessionId != null || receivedFixSessionId.getFixtVersion() == null) {
                return matchedFixSessionId;
            }
            // FIXT logon whose DefaultApplVerID(1137) is unknown or not configured for this session: resolve the
            // session by comp ids only so the logon handler can reply with an INVALID_UNSUPPORTED_APPL_VER reject
            // instead of silently dropping the connection
            return configuredSessions.keySet().stream().filter(id -> id.matchesIgnoringApplVerId(
                    receivedFixSessionId.getFixtVersion(),
                    receivedFixSessionId.getSenderCompID(),
                    receivedFixSessionId.getSenderSubID(),
                    receivedFixSessionId.getSenderLocationID(),
                    receivedFixSessionId.getTargetCompID(),
                    receivedFixSessionId.getTargetSubID(),
                    receivedFixSessionId.getTargetLocationID()
            )).findFirst().orElse(null);
        }

        private FixSessionImpl findTargetSession(IOSession session, ByteBuffer message, int logonEnd, AtomicReference<FixSessionId> detectedFixSession,
                                                 AtomicReference<ReceivedFixSessionId> receivedFixSession) throws RejectedSessionException {
            ReceivedFixSessionId receivedFixSessionId = FixSessionIdFixMessageParser.receivedFixSessionId(message, logonEnd);
            // expose the parsed identity so a rejected connection can still be answered before being closed
            receivedFixSession.set(receivedFixSessionId);

            FixVersion fixVersion = receivedFixSessionId.getFixVersion() != null ? receivedFixSessionId.getFixVersion() : receivedFixSessionId.getFixtVersion();
            FixSessionId matchedFixSessionId = resolveMatchedSessionId(receivedFixSessionId, fixVersion);
            if (matchedFixSessionId == null) {
                throw new UnknownFixSessionException(receivedFixSessionId.toString());
            }

            detectedFixSession.set(matchedFixSessionId);
            FixSessionImpl match = configuredSessions.get(matchedFixSessionId);
            // some store may create sessions on the fly depending on given FixSessionId
            for (FixSessionsSettingsStore store : fixSessionsSettingsStores) {
                Optional<FixSessionSettings> settingsMatch = store.find(matchedFixSessionId, FixSession.FixSessionType.ACCEPTOR);
                if (settingsMatch.isPresent()) {
                    // store will call onSessionAdded on listeners if it did create one on the fly
                    match = configuredSessions.get(settingsMatch.get().getFixSessionId());
                    break;
                }
            }

            if (Arrays.stream(connectedSessionsArray).anyMatch(s -> s.getFixSessionId().equals(matchedFixSessionId))) {
                throw new MultipleLogonException();
            }
            match = withPendingSettingsApplied(match);
            checkIPAndCertificatesWhiteList(session, match.getFixSessionSettings());
            return match;
        }

        /**
         * Sends a best-effort session level reply (currently a Logout) before closing a rejected connection, then closes.
         * Some rejections deliberately stay silent: IP/certificate/auth rejections must never reveal a reason to an
         * unauthorized peer, and protocol-version mismatches cannot be framed in a reply both sides would agree on.
         */
        private void respondToRejectionAndClose(IOSession session, ReceivedFixSessionId received, RejectedSessionException ex) {
            if (received != null && ex.shouldSendLogout()) {
                try {
                    byte[] reply = encodeLogoutReply(received, ex);
                    if (reply != null) {
                        session.disableStats();
                        session.send(reply);
                        // give the IO layer a short window to flush the reply before tearing down the connection
                        session.stop(Deadline.of(REJECTION_REPLY_FLUSH_DELAY));
                        return;
                    }
                } catch (Exception encodeError) {
                    log.warn("Failed to encode rejection reply for {}, closing connection silently", received, encodeError);
                }
            }
            session.stop(Deadline.immediate());
        }

        private byte[] encodeLogoutReply(ReceivedFixSessionId received, RejectedSessionException ex) {
            FixVersion version = received.getFixVersion() != null ? received.getFixVersion() : received.getFixtVersion();
            if (version == null || received.getSenderCompID() == null || received.getTargetCompID() == null) {
                return null;
            }
            // borrow a configured session of the same FIX version to encode the reply (registries/dictionary must match)
            FixSessionImpl donor = configuredSessions.values().stream()
                    .filter(s -> s.getFixSessionId().getFixVersion().equals(version))
                    .findFirst().orElse(null);
            if (donor == null) {
                return null;
            }
            return donor.encodeStandaloneLogout(buildReplySessionId(received, donor), ex.getMessage());
        }

        private FixSessionId buildReplySessionId(ReceivedFixSessionId received, FixSessionImpl donor) {
            // the parser already stored comp ids inverted (sender = us, target = peer), exactly what an outgoing header needs
            FixSessionId.FixSessionIdBuilder builder = FixSessionId.FixSessionIdBuilder.builder()
                    .name("rejection-reply")
                    .senderCompID(received.getSenderCompID())
                    .senderSubID(received.getSenderSubID())
                    .senderLocationID(received.getSenderLocationID())
                    .targetCompID(received.getTargetCompID())
                    .targetSubID(received.getTargetSubID())
                    .targetLocationID(received.getTargetLocationID())
                    .build();
            if (received.getFixtVersion() != null) {
                return FixSessionId.ofFIXT11((FixApplVerID) donor.getFixSessionId().getDefaultApplVerID(), builder);
            }
            return FixSessionId.of(received.getFixVersion(), builder);
        }

        private void checkIPAndCertificatesWhiteList(IOSession session, FixSessionSettings sessionSettings) throws RejectedSessionException {
            if (!sessionSettings.getAllowedAddresses().isEmpty()
                    && sessionSettings.getAllowedAddresses().stream().noneMatch(ipAddress -> ipAddress.equals(session.getSocketAddress().getAddress()))) {
                throw new RejectedIpException(session.getSocketAddress().getAddress(), sessionSettings.getAllowedAddresses());
            }
            if (!sessionSettings.getAllowedCertificates().isEmpty()) {
                if (remotePeerCertificates == null) {
                    throw new RejectedCertificateException(null, sessionSettings.getAllowedCertificates());
                }
                if (sessionSettings.getAllowedCertificates().stream().noneMatch(certificate -> remotePeerCertificates.contains(certificate))) {
                    throw new RejectedCertificateException(remotePeerCertificates, sessionSettings.getAllowedCertificates());
                }
            }
        }
    }
}