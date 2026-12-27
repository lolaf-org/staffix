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

import lombok.extern.slf4j.Slf4j;
import org.lolaf.betty.api.Client;
import org.lolaf.betty.api.ClientBuilder;
import org.lolaf.betty.api.io.IOEventsListener;
import org.lolaf.betty.api.io.IOSession;
import org.lolaf.betty.api.io.IOWorkersGroup;
import org.lolaf.betty.api.io.ReadBufferFullException;
import org.lolaf.betty.api.settings.IOWorkersGroupSettings;
import org.lolaf.betty.api.stats.IOStats;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.*;
import org.lolaf.staffix.api.admin.AdminApi.ResetFixSessionMode;
import org.lolaf.staffix.api.admin.FixInitiatorTargets;
import org.lolaf.staffix.api.session.*;
import org.lolaf.staffix.impl.executor.MessageExecutorsRuntime;
import org.lolaf.staffix.impl.session.FixSessionImpl;

import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.security.cert.Certificate;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.lolaf.staffix.impl.FixAcceptorImpl.*;

/**
 * The initiator: dials out, and keeps dialling.
 *
 * <p>Reconnect is the normal case rather than an error path - a counterparty restarts, a network blips - so the
 * session outlives the connection and resumes on the sequence numbers the store kept.
 */
@Slf4j
public class FixInitiatorImpl extends Startable.SimpleStartable<FixInitiator> implements FixInitiator, FixSessionAdminControl, RunsWhileLeading,
        FixSessionsSettingsStore.Listener {

    private final FixInitiatorBuilder fixInitiatorBuilder;
    private final MessageExecutorsRuntime messageExecutorsRuntime;
    private final Function<FixSessionSettings, FixSessionRuntimeDependencies> fixSessionRuntimeDependencies;
    private final FixSessionsObserver fixSessionsObserver;
    private final List<FixSessionsSettingsStore> fixSessionsSettingsStores;
    private final Object lifecycleLock;
    private final BooleanSupplier engineActive;
    private volatile FixSessionSettings mainSettings;
    private FixInitiatorTarget activeFixInitiatorTarget;
    private FixInitiatorTargets fixInitiatorTargets;
    private volatile FixSessionSettings fixSessionSettings;
    private ScheduledExecutorService scheduledExecutorService;
    private FixSessionImpl fixSession;
    private Client ioClient;
    private volatile boolean targetRunning;
    /**
     * Between a successful {@code startMe} and {@code stopMe}, under the lifecycle lock: {@link #isStarted()} turns
     * true only after {@code startMe} returns, too late for what runs under the lock in between.
     */
    private boolean startedUnderLock;
    private volatile boolean sessionFailedToStart;

    /**
     * @param engineActive false while the engine does not lead: the session is not even built until it is true
     */
    FixInitiatorImpl(FixInitiatorBuilder fixInitiatorBuilder, Function<FixSessionSettings, FixSessionRuntimeDependencies> fixRuntimeDependenciesProvider,
                     List<FixSessionsSettingsStore> fixSessionsSettingsStores, FixSessionsObserver fixSessionsObserver,
                     BooleanSupplier engineActive) {
        this.engineActive = engineActive;
        validateTargets(fixInitiatorBuilder, fixSessionsSettingsStores);
        this.mainSettings = findSettings(fixInitiatorBuilder.getMainTarget().getFixSessionId(), fixSessionsSettingsStores).orElseThrow();
        requireApplicationSpeaksEveryTarget(fixInitiatorBuilder, mainSettings, fixRuntimeDependenciesProvider.apply(mainSettings));
        this.lifecycleLock = new Object();
        this.activeFixInitiatorTarget = fixInitiatorBuilder.getMainTarget();
        this.fixSessionSettings = mainSettings;
        this.fixSessionsSettingsStores = List.copyOf(fixSessionsSettingsStores);
        this.fixSessionRuntimeDependencies = fixRuntimeDependenciesProvider;
        this.fixSessionsObserver = fixSessionsObserver;
        this.fixInitiatorBuilder = fixInitiatorBuilder;
        this.fixInitiatorTargets = fixInitiatorTargets(activeFixInitiatorTarget);
        this.messageExecutorsRuntime = new MessageExecutorsRuntime(fixInitiatorBuilder.getMessageExecutorSettings().toBuilder()
                .instanceId(fixInitiatorBuilder.getInstanceId())
                .build());
    }

    private static void validateTargets(FixInitiatorBuilder fixInitiatorBuilder, List<FixSessionsSettingsStore> fixSessionsSettingsStores) {
        if (fixInitiatorBuilder.getMainTarget() == null) {
            throw new IllegalStateException("FixInitiatorBuilder requires a mainTarget");
        }
        String instanceId = fixInitiatorBuilder.getInstanceId();
        FixSessionId mainFixSessionId = fixInitiatorBuilder.getMainTarget().getFixSessionId();
        Set<FixSessionId> fixSessionIds = new HashSet<>();
        for (FixInitiatorTarget target : fixInitiatorBuilder.getTargets()) {
            FixSessionId fixSessionId = target.getFixSessionId();
            if (fixSessionId == null) {
                throw new IllegalStateException("Initiator '" + instanceId + "' has a target without a FixSessionId");
            }
            if (!fixSessionIds.add(fixSessionId)) {
                throw new IllegalStateException("Initiator '" + instanceId + "' configures FIX session " + fixSessionId
                        + " more than once, give its other addresses to the same target instead");
            }
            if (target.getConnectAddresses().isEmpty()) {
                throw new IllegalStateException("Initiator '" + instanceId + "' has no connect address for FIX session " + fixSessionId);
            }
            if (!fixSessionId.getGroup().equals(mainFixSessionId.getGroup())) {
                throw new IllegalStateException("Initiator '" + instanceId + "' backup FIX session " + fixSessionId + " is in group '"
                        + fixSessionId.getGroup() + "', its main target's is '" + mainFixSessionId.getGroup() + "'");
            }
        }
        if (findSettings(mainFixSessionId, fixSessionsSettingsStores).isEmpty()) {
            throw new IllegalStateException("Unable to find any FixSessionSettings in stores for fix session "
                    + mainFixSessionId + ", available fix session ids are: " +
                    fixSessionsSettingsStores.stream().flatMap(s -> s.getSettings().stream()).map(FixSessionSettings::getFixSessionId).collect(Collectors.toList()));
        }
        checkNoBackupHasStoredSettings(fixInitiatorBuilder, fixSessionsSettingsStores);
    }

    private static void requireApplicationSpeaksEveryTarget(FixInitiatorBuilder fixInitiatorBuilder, FixSessionSettings mainSettings,
                                                            FixSessionRuntimeDependencies runtimeDependencies) {
        String applicationId = mainSettings.getFixApplicationInstanceId();
        FixDictionaryId dictionaryId = runtimeDependencies.getFixApplicationFactory().getDictionaryId(applicationId);
        fixInitiatorBuilder.getTargets().forEach(target -> ApplicationDictionary.require(dictionaryId, applicationId, target.getFixSessionId()));
    }

    private static void checkNoBackupHasStoredSettings(FixInitiatorBuilder fixInitiatorBuilder, List<FixSessionsSettingsStore> fixSessionsSettingsStores) {
        List<FixSessionId> backupsWithSettings = fixInitiatorBuilder.getBackupTargets().stream()
                .map(FixInitiatorTarget::getFixSessionId)
                .filter(backup -> findSettings(backup, fixSessionsSettingsStores).isPresent())
                .collect(Collectors.toList());
        if (!backupsWithSettings.isEmpty()) {
            throw new IllegalStateException("Initiator '" + fixInitiatorBuilder.getInstanceId() + "' backup FIX sessions "
                    + backupsWithSettings + " have settings in a store, remove them: a backup runs on its main target's settings");
        }
    }

    private static Optional<FixSessionSettings> findSettings(FixSessionId fixSessionId, List<FixSessionsSettingsStore> fixSessionsSettingsStores) {
        return fixSessionsSettingsStores.stream()
                .flatMap(s -> s.find(fixSessionId, FixSession.FixSessionType.INITIATOR).stream())
                .findFirst();
    }

    private FixSessionSettings settingsOf(FixInitiatorTarget target) {
        return target.getFixSessionId().equals(fixInitiatorBuilder.getMainTarget().getFixSessionId())
                ? mainSettings : mainSettings.toBuilder().fixSessionId(target.getFixSessionId()).build();
    }

    @Override
    public boolean isConnected() {
        FixSessionImpl session = fixSession;
        return session != null && session.isConnected();
    }

    @Override
    public FixSession getSession() {
        return fixSession;
    }

    @Override
    public List<FixSessionId> getFixSessionIds() {
        return fixInitiatorBuilder.getTargets().stream()
                .map(FixInitiatorTarget::getFixSessionId)
                .collect(Collectors.toList());
    }

    @Override
    public void switchTo(FixSessionId fixSessionId) {
        FixInitiatorTarget target = fixInitiatorBuilder.getTargets().stream()
                .filter(t -> t.getFixSessionId().equals(fixSessionId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("FIX session " + fixSessionId + " is not a target of initiator '"
                        + fixInitiatorBuilder.getInstanceId() + "', its targets are: " + getFixSessionIds()));
        stopIfSessionFailsToStart(() -> {
            if (activeFixInitiatorTarget.getFixSessionId().equals(fixSessionId)) {
                return;
            }
            if (mainSettings == null) {
                throw new IllegalStateException("FIX session " + fixInitiatorBuilder.getMainTarget().getFixSessionId()
                        + " settings, which its backups run on, were removed from its store");
            }
            boolean running = startedUnderLock && targetRunning;
            log.info("Switching initiator '{}' from FIX session {} to {}", fixInitiatorBuilder.getInstanceId(),
                    activeFixInitiatorTarget.getFixSessionId(), fixSessionId);
            if (running) {
                stopTarget("Fix initiator switching to " + fixSessionId, Deadline.of(fixInitiatorBuilder.getShutdownMaxDelay()), true);
            }
            activeFixInitiatorTarget = target;
            fixInitiatorTargets = fixInitiatorTargets(target);
            fixSessionsObserver.onInitiatorTargetsChanged();
            fixSessionSettings = settingsOf(target);
            if (running) {
                restartTarget(fixSessionSettings.getDesiredSessionState(), "after a switch");
            }
        });
    }

    /**
     * Runs a change under the lifecycle lock, but stops out of it: a stop takes the lock of {@link Startable.SimpleStartable}
     * first, so stopping under this one could deadlock with another stop.
     */
    private void stopIfSessionFailsToStart(Runnable change) {
        try {
            synchronized (lifecycleLock) {
                change.run();
            }
        } catch (RuntimeException | Error failure) {
            if (sessionFailedToStart) {
                stop(Deadline.of(fixInitiatorBuilder.getShutdownMaxDelay()));
            }
            throw failure;
        }
    }

    private void restartTarget(FixSessionDesiredState desiredState, String cause) {
        try {
            startTarget(desiredState);
        } catch (RuntimeException | Error failure) {
            log.warn("Initiator '{}' failed to start FIX session {} {}, stopping it", fixInitiatorBuilder.getInstanceId(),
                    fixSessionSettings.getFixSessionId(), cause);
            sessionFailedToStart = true;
            startedUnderLock = false;
            throw failure;
        }
    }

    FixInitiatorTargets getFixInitiatorTargets() {
        return fixInitiatorTargets;
    }

    private FixInitiatorTargets fixInitiatorTargets(FixInitiatorTarget activeTarget) {
        return FixInitiatorTargets.builder()
                .instanceId(fixInitiatorBuilder.getInstanceId())
                .activeFixSessionId(activeTarget.getFixSessionId())
                .mainTarget(fixInitiatorBuilder.getMainTarget())
                .backupTargets(fixInitiatorBuilder.getBackupTargets())
                .build();
    }

    private ScheduledExecutorService getScheduler() {
        return fixInitiatorBuilder.getScheduledExecutorService() != null ? fixInitiatorBuilder.getScheduledExecutorService() : scheduledExecutorService;
    }

    @Override
    protected void startMe() throws StartStopException {
        synchronized (lifecycleLock) {
            log.info("Starting initiator for FIX session {}", fixSessionSettings.getFixSessionId());
            sessionFailedToStart = false;
            checkNoBackupHasStoredSettings(fixInitiatorBuilder, fixSessionsSettingsStores);
            startInitiatorResources();
            readMainSettings();
            if (mainSettings == null) {
                log.warn("Started initiator for FIX session {}, whose settings were removed from its store: it connects once they are added back",
                        fixSessionSettings.getFixSessionId());
                startedUnderLock = true;
                return;
            }
            if (!engineActive.getAsBoolean()) {
                log.info("Started initiator for FIX session {} on an engine that does not lead: it connects once the engine leads",
                        fixSessionSettings.getFixSessionId());
                startedUnderLock = true;
                return;
            }
            try {
                startTarget();
            } catch (RuntimeException | Error failure) {
                // a failed start() never reaches stopMe
                fixSessionsSettingsStores.forEach(s -> s.unregister(this));
                stopInitiatorResources(Deadline.of(fixInitiatorBuilder.getShutdownMaxDelay()));
                throw failure;
            }
            startedUnderLock = true;
            log.info("Started initiator for FIX session {}", fixSessionSettings.getFixSessionId());
        }
    }

    @Override
    public void activate() {
        synchronized (lifecycleLock) {
            if (startedUnderLock && !targetRunning && mainSettings != null) {
                log.info("Engine leads, starting initiator for FIX session {}", fixSessionSettings.getFixSessionId());
                startTarget();
            }
        }
    }

    @Override
    public void deactivate(Deadline deadline, boolean logout) {
        synchronized (lifecycleLock) {
            if (targetRunning) {
                log.info("Engine {} FIX session {}", logout ? "hands leadership over, logging out"
                        : "no longer leads, dropping", fixSessionSettings.getFixSessionId());
                stopTarget(logout ? "FIX engine hands leadership over" : "FIX engine no longer leads", deadline, logout);
            }
        }
    }

    @Override
    public Deadline dropDeadline() {
        return Deadline.of(fixInitiatorBuilder.getShutdownMaxDelay());
    }

    private void startInitiatorResources() {
        if (fixInitiatorBuilder.getScheduledExecutorService() == null) {
            scheduledExecutorService = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "Staffix-client-scheduler-" + fixInitiatorBuilder.getInstanceId());
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((t1, e) -> log.error("Uncaught exception occurred in thread {}", t1, e));
                return t;
            });
        }
        messageExecutorsRuntime.start();
        fixSessionsSettingsStores.forEach(store -> store.register(this));
    }

    private void readMainSettings() {
        mainSettings = findSettings(fixInitiatorBuilder.getMainTarget().getFixSessionId(), fixSessionsSettingsStores).orElse(null);
        if (mainSettings != null) {
            fixSessionSettings = settingsOf(activeFixInitiatorTarget);
        }
    }

    private void startTarget() {
        startTarget(fixSessionSettings.getDesiredSessionState());
    }

    private void startTarget(FixSessionDesiredState desiredState) {
        FixSessionRuntimeDependencies runtimeDependencies = fixSessionRuntimeDependencies.apply(fixSessionSettings);
        fixSession = new FixSessionImpl(fixInitiatorBuilder.getInstanceId(), fixSessionSettings, desiredState,
                runtimeDependencies, getScheduler(), fixInitiatorBuilder.getIoSettings(), messageExecutorsRuntime, fixInitiatorBuilder.getClock());
        boolean registered = false;
        try {
            fixSession.start(runtimeDependencies);
            ioClient = newIoClient();
            // Announce the session before the client starts dialling: this is what puts it in the engine's
            // FixSessionRegistry, and a session that is already connecting must not be missing from it.
            fixSessionsObserver.onSessionRegistered(fixSession);
            registered = true;
            ioClient.start();
        } catch (RuntimeException | Error failure) {
            releaseFailedTarget(registered, failure);
            throw failure;
        }
        targetRunning = true;
    }

    private void releaseFailedTarget(boolean registered, Throwable failure) {
        Deadline releaseDeadline = Deadline.of(fixInitiatorBuilder.getShutdownMaxDelay());
        try {
            if (registered) {
                fixSessionsObserver.onSessionUnregistered(fixSession);
            }
            if (ioClient != null) {
                ioClient.stop(releaseDeadline.fromRemainingTime(0.5));
            }
            fixSession.stopProtocol("Fix initiator failed to start", releaseDeadline.fromRemainingTime(0.7));
        } catch (RuntimeException | Error stopFailure) {
            failure.addSuppressed(stopFailure);
        } finally {
            ioClient = null;
        }
        try {
            fixSession.releaseResources(releaseDeadline);
        } catch (RuntimeException | Error releaseFailure) {
            failure.addSuppressed(releaseFailure);
        }
    }

    private Client newIoClient() {
        IOWorkersGroup ioWorkerGroup = fixInitiatorBuilder.getIoWorkersGroup();
        if (ioWorkerGroup == null) {
            ioWorkerGroup = IOWorkersGroupSettings.builder().id(fixInitiatorBuilder.getInstanceId()).build().newInstance();
        }
        boolean hasConfiguredPluginsWithTimeMeasurementRequired = fixSession.hasConfiguredPluginsWithTimeMeasurementRequired();
        return ClientBuilder.builder()
                .id(fixInitiatorBuilder.getInstanceId())
                .SSLSettings(fixInitiatorBuilder.getSslSettings())
                .connectAddresses(activeFixInitiatorTarget.getConnectAddresses())
                .scheduledExecutorService(getScheduler())
                .connectionRetry(fixInitiatorBuilder.getConnectionRetry())
                .ioSettings(fixInitiatorBuilder.getIoSettings().toBuilder()
                        .readDirectBuffer(false) // make sure we don't use direct buffer as we need access to underlying byte array when parsing message for perfs reason
                        .writeIoBufferPoolSettings(addBufferedWritesPoolZoneIfNeeded(fixInitiatorBuilder.getIoSettings()))
                        .socketOptions(addTcpOptionsIfNeeded(fixInitiatorBuilder.getIoSettings()))
                        .trackReceiveTime(hasConfiguredPluginsWithTimeMeasurementRequired)
                        .build())
                .ioWorkersGroup(ioWorkerGroup)
                .ioStatsProvider(getIoStatsProvider(hasConfiguredPluginsWithTimeMeasurementRequired))
                .ioEventsListener(new IOEventsListenerImpl(fixSession,
                        () -> getScheduler().execute(this::applyPendingSettingsBeforeDialling)))
                .build().newInstance();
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
                fixSession.onMessageSent(sentMessage, messageSendingContext, localSendingStartTimeInNanos);
            }
        };
    }

    @Override
    public FixInitiator stop() {
        return stop(Deadline.of(fixInitiatorBuilder.getShutdownMaxDelay()));
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        synchronized (lifecycleLock) {
            startedUnderLock = false;
            log.info("Stopping initiator for FIX session {}", fixSessionSettings.getFixSessionId());
            fixSessionsSettingsStores.forEach(s -> s.unregister(this));
            stopTarget("Fix initiator stop", stopDeadline, true);
            stopInitiatorResources(stopDeadline);
            log.info("Stopped initiator for FIX session {}", fixSessionSettings.getFixSessionId());
        }
    }

    private void stopInitiatorResources(Deadline stopDeadline) {
        stopOwnSchedulerIfNeeded(scheduledExecutorService, fixInitiatorBuilder.getInstanceId(), stopDeadline.fromRemainingTime(0.3));
        scheduledExecutorService = null;
        messageExecutorsRuntime.stop(stopDeadline);
    }

    private void stopTarget(String reason, Deadline stopDeadline, boolean logout) {
        if (!targetRunning) {
            return;
        }
        targetRunning = false;
        fixSessionsObserver.onSessionUnregistered(fixSession);
        if (logout) {
            fixSession.stopProtocol(reason, stopDeadline.fromRemainingTime(0.7));
        } else {
            fixSession.dropProtocol(reason, stopDeadline.fromRemainingTime(0.7));
        }
        ioClient.stop(stopDeadline.fromRemainingTime(0.8));
        fixSession.releaseResources(stopDeadline);
        ioClient = null;
    }

    private boolean hasManagedSettings() {
        return mainSettings != null || targetRunning;
    }

    private boolean isMain(FixSessionSettings settings) {
        return settings.getFixSessionType() == FixSession.FixSessionType.INITIATOR
                && fixInitiatorBuilder.getMainTarget().getFixSessionId().equals(settings.getFixSessionId());
    }

    @Override
    public void onAddedSession(FixSessionSettings settings) {
        stopIfSessionFailsToStart(() -> {
            // the main target's settings are required at build time, so an add is a re-add of a removed one
            if (isMain(settings)) {
                mainSettings = settings;
                fixSessionSettings = settingsOf(activeFixInitiatorTarget);
                if (targetRunning) {
                    fixSession.markPendingSettingsUpdate();
                } else if (startedUnderLock && engineActive.getAsBoolean()) {
                    restartTarget(fixSessionSettings.getDesiredSessionState(), "after its settings were added back");
                }
            }
        });
    }

    @Override
    public void onRemovedSession(FixSessionSettings settings) {
        synchronized (lifecycleLock) {
            if (!isMain(settings)) {
                return;
            }
            mainSettings = null;
            if (targetRunning) {
                log.info("FIX session {} settings removed from the store, stopping {}", settings.getFixSessionId(),
                        activeFixInitiatorTarget.getFixSessionId());
                stopTarget("FIX session settings removed", Deadline.of(fixInitiatorBuilder.getShutdownMaxDelay()), true);
            }
        }
    }

    /**
     * A live session keeps running on its settings until it next dials, or until {@link #applyPendingSettings}.
     */
    @Override
    public void onUpdatedSession(FixSessionSettings oldSettings, FixSessionSettings newSettings) {
        stopIfSessionFailsToStart(() -> {
            if (isMain(oldSettings)) {
                moveTo(newSettings);
            }
        });
    }

    private void moveTo(FixSessionSettings settings) {
        mainSettings = settings;
        fixSessionSettings = settingsOf(activeFixInitiatorTarget);
        if (!targetRunning) {
            return;
        }
        if (fixSession.isConnected()) {
            fixSession.markPendingSettingsUpdate();
        } else {
            rebuildTarget("Rebuilt on updated settings");
        }
    }

    @Override
    public void refreshSessionComponents(FixSessionId fixSessionId) {
        stopIfSessionFailsToStart(() -> {
            if (mainSettings == null || !mainSettings.getFixSessionId().equals(fixSessionId)) {
                return;
            }
            if (sessionFailedToStart) {
                throw new IllegalStateException("Initiator '" + fixInitiatorBuilder.getInstanceId() + "' stopped when FIX session "
                        + fixSessionSettings.getFixSessionId() + " failed to start: start it again to run the session");
            }
            if (targetRunning) {
                moveTo(mainSettings);
            }
        });
    }

    private void rebuildTarget(String event) {
        FixSessionDesiredState desiredState = fixSession.desiredStateAfterUpdateTo(fixSessionSettings);
        stopTarget("FIX session settings updated", Deadline.of(fixInitiatorBuilder.getShutdownMaxDelay()),
                fixSession.isConnected());
        restartTarget(desiredState, "after a settings update");
        fixSession.logEvent(event);
    }

    @Override
    public void applyPendingSettings(FixSessionSettings settings) {
        stopIfSessionFailsToStart(() -> {
            if (isMain(settings) && targetRunning && fixSession.hasPendingSettingsUpdate()) {
                rebuildTarget("Restarted by the admin API on its pending settings");
            }
        });
    }

    private void applyPendingSettingsBeforeDialling() {
        try {
            stopIfSessionFailsToStart(() -> {
                if (targetRunning && !fixSession.isConnected() && fixSession.hasPendingSettingsUpdate()) {
                    rebuildTarget("Rebuilt on its pending settings");
                }
            });
        } catch (RuntimeException | Error failure) {
            log.error("Initiator '{}' failed to apply the pending settings of FIX session {}",
                    fixInitiatorBuilder.getInstanceId(), fixSessionSettings.getFixSessionId(), failure);
        }
    }

    // AdminApi implementation

    private void validateSessionId(FixSessionId fixSessionId) {
        if (!managesFixSession(fixSessionId)) {
            throw new IllegalArgumentException("Unknown session ID: " + fixSessionId
                    + ", managed session is: " + fixSessionSettings.getFixSessionId());
        }
    }

    @Override
    public void logonSession(FixSessionId fixSessionId) {
        validateSessionId(fixSessionId);
        fixSession.logon();
    }

    @Override
    public void logoutSession(FixSessionId fixSessionId) {
        validateSessionId(fixSessionId);
        fixSession.logoutPermanently("Admin API logout");
    }

    @Override
    public void resetSession(FixSessionId fixSessionId, ResetFixSessionMode resetFixSessionMode) {
        validateSessionId(fixSessionId);
        fixSession.adminResetSequence(resetFixSessionMode);
    }

    @Override
    public void setIncomingSeqNum(FixSessionId fixSessionId, long incomingSeqNum) {
        validateSessionId(fixSessionId);
        fixSession.adminSetIncomingSeqNum(incomingSeqNum);
    }

    @Override
    public void setOutgoingSeqNum(FixSessionId fixSessionId, long outgoingSeqNum) {
        validateSessionId(fixSessionId);
        fixSession.adminSetOutgoingSeqNum(outgoingSeqNum);
    }

    @Override
    public void sendFixMessage(FixSessionId fixSessionId, String fixMessage, char separator, boolean possDupFlag) {
        validateSessionId(fixSessionId);
        fixSession.adminSendFixMessage(fixMessage, separator, possDupFlag);
    }

    @Override
    public long getIncomingSeqNum(FixSessionId fixSessionId) {
        validateSessionId(fixSessionId);
        return fixSession.adminGetIncomingSeqNum();
    }

    @Override
    public long getOutgoingSeqNum(FixSessionId fixSessionId) {
        validateSessionId(fixSessionId);
        return fixSession.adminGetOutgoingSeqNum();
    }

    @Override
    public List<FixSessionSettings> getManagedFixSessionsSettings() {
        return hasManagedSettings() ? List.of(fixSessionSettings) : List.of();
    }

    @Override
    public void forEachManagedFixSessionSettings(Consumer<FixSessionSettings> action) {
        if (hasManagedSettings()) {
            action.accept(fixSessionSettings);
        }
    }

    @Override
    public boolean managesFixSession(FixSessionId fixSessionId) {
        return fixSessionSettings.getFixSessionId().equals(fixSessionId);
    }

    @Override
    public List<FixSession> getManagedFixSessions() {
        return fixSession == null ? List.of() : List.of(fixSession);
    }

    @Override
    public int getManagedFixSessionsSize() {
        return fixSession == null ? 0 : 1;
    }

    @Override
    public void addManagedFixSessions(List<FixSession> sessions) {
        FixSessionImpl session = fixSession;
        if (session != null) {
            sessions.add(session);
        }
    }

    @Override
    public boolean isInitiator() {
        return true;
    }

    private static class IOEventsListenerImpl implements IOEventsListener {

        private final FixSessionImpl fixSession;
        private final Runnable applyPendingSettings;
        private List<Certificate> remotePeerCertificates;

        public IOEventsListenerImpl(FixSessionImpl fixSession, Runnable applyPendingSettings) {
            this.fixSession = fixSession;
            this.applyPendingSettings = applyPendingSettings;
        }

        @Override
        public void onSSLHandshake(IOSession session, Certificate[] remotePeerCertificates) {
            if (remotePeerCertificates != null) {
                this.remotePeerCertificates = Arrays.asList(remotePeerCertificates);
            }
        }

        @Override
        public void onTask(IOSession session, Runnable task, BiConsumer<Runnable, Exception> taskCallback) {
            fixSession.onIOThreadTask(task, taskCallback);
        }

        @Override
        public boolean isReadyToConnect(InetSocketAddress remoteAddress) {
            if (fixSession.hasPendingSettingsUpdate()) {
                applyPendingSettings.run();
                return false;
            }
            return fixSession.isReadyToConnect();
        }

        @Override
        public void onConnected(IOSession session) {
            if (!fixSession.onConnection(session, remotePeerCertificates)) {
                fixSession.disconnect();
            }
            remotePeerCertificates = null;
        }

        @Override
        public void onDisconnected(IOSession session) {
            fixSession.onDisconnection();
        }

        @Override
        public void onRead(IOSession session, ByteBuffer message, long localReceiveTimeInNanos) {
            fixSession.onMessageRead(message, localReceiveTimeInNanos);
        }

        @Override
        public void onError(IOSession session, Exception error) {
            if (error instanceof ReadBufferFullException) {
                fixSession.onReadBufferFull((ReadBufferFullException) error);
                return;
            }
            IOEventsListener.super.onError(session, error);
        }

        @Override
        public void onWatermarkEvent(IOSession session, boolean highWatermarkReached, long bytesLeftToWrite) {
            fixSession.onWatermarkEvent(highWatermarkReached, bytesLeftToWrite);
        }
    }
}