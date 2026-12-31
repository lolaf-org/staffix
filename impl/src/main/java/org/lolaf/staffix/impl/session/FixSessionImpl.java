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
package org.lolaf.staffix.impl.session;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.betty.api.io.IOSession;
import org.lolaf.betty.api.io.ReadBufferFullException;
import org.lolaf.betty.api.settings.IOSettings;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.alerting.FixAlertsPublisher;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.codec.FixMessageDecoder;
import org.lolaf.staffix.api.codec.FixMessageEncoder;
import org.lolaf.staffix.api.codec.FixMessageEncodersPool;
import org.lolaf.staffix.api.executor.MessageExecutor;
import org.lolaf.staffix.api.fields.FieldsRegistry;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.pipeline.SessionPipeline;
import org.lolaf.staffix.api.session.*;
import org.lolaf.staffix.api.session.plugins.PluginContext;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.codec.decoders.FixMessageParser;
import org.lolaf.staffix.impl.ComponentUsageTracker;
import org.lolaf.staffix.impl.FixSessionRuntimeDependencies;
import org.lolaf.staffix.impl.alerting.ProbesImpl;
import org.lolaf.staffix.impl.executor.MessageExecutorsRuntime;
import org.lolaf.staffix.impl.executor.SessionMessageExecutors;
import org.lolaf.staffix.impl.threading.ExternalThread;

import javax.security.auth.Subject;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * A FIX session: the connection it runs over, the {@link FixSession} the application holds, and the points where
 * what happens to the session is announced.
 *
 * <p>The session layer protocol itself is not here. Each concern of it is a {@link FixSessionLayerComponent},
 * built and registered by {@link SessionWiring} and reached through {@link FixSessionLayerComponents}; the
 * conformance scenarios in {@code fix-conformance} are the tests for them. What is left in this class is the
 * connection, the facade, and the emitting of the events the components react to.
 */
@Slf4j
public class FixSessionImpl implements FixSession {

    static final IOException NO_CONNECTED_SESSION = new IOException("No connected session");
    private static final Duration OWNER_THREAD_TASK_TIMEOUT = Duration.ofSeconds(10);
    private static final BiConsumer<Runnable, Exception> IGNORE_TASK_RESULT = (task, error) -> {
        if (error == NO_CONNECTED_SESSION || error instanceof EOFException) {
            log.debug("Skipped FIX session task {}, the connection is gone: {}", task.getClass().getName(), error.getMessage());
        } else if (error != null) {
            log.error("Failed to execute FIX session task {}", task.getClass().getName(), error);
        }
    };

    @Getter
    private final FixSessionId fixSessionId;
    private final FixMessageParser fixMessageParser;
    private final FixApplication fixApplication;
    private final SessionWiring wiring;
    @Getter
    private final FixSessionSettings fixSessionSettings;
    private final SessionPipeline sessionPipeline;
    private final FixSessionStateComponent fixSessionState;
    private final FixSessionLayerComponents fixSessionLayerComponents;
    private final HeldOutgoingMessagesComponent heldOutgoingMessages;
    private final ResendRecovery resendRecovery;
    private final HeldIncomingMessagesComponent heldIncomingMessages;
    private final MessageRejectsComponent messageRejects;
    private final CodecsComponent codecs;
    private final OutgoingMessagesComponent outgoingMessages;
    private final AdminOperationsComponent adminOperations;
    private final Function<MessageType, FixMessageDecoder> fixMessageDecoderProvider;
    private final LongSupplier nextExpectedIncomingSeqNumSupplier;
    @Getter
    private final Clock clock;
    @Getter
    private final FieldsRegistry fieldsRegistry;
    @Getter
    private final FixSessionRegistry fixSessionRegistry;
    private final SessionMessageExecutors messageExecutors;
    private final ExecutorService disconnectedSessionsExecutor;
    private final PluginsComponent plugins;
    private final ReentrantLock ownershipHandover;
    private final ComponentUsageTracker.Hold componentsHold;
    @Getter
    private final ProbesImpl probes;
    @Getter
    private final FixAlertsPublisher alertsPublisher;
    @SuppressWarnings("java:S3077")
    private volatile Thread offlineOwnerThread;
    private volatile boolean pendingSettingsUpdate;
    @Getter
    private Collection<Certificate> remoteCertificates;
    private IOSession ioSession;
    private volatile CompletionStage<Void> disconnection;
    private boolean connectionHeldLogged;
    @Getter
    @Setter
    private Subject authenticatedSubject;

    /**
     * @param desiredState the state the session starts in, the settings' own unless it replaces a session an operator
     *                     logged on or out, see {@link #desiredStateAfterUpdateTo}
     */
    public FixSessionImpl(String fixInstanceId,
                          FixSessionSettings fixSessionSettings,
                          FixSessionDesiredState desiredState,
                          FixSessionRuntimeDependencies fixSessionRuntimeDependencies,
                          ScheduledExecutorService scheduledExecutorService,
                          IOSettings ioSettings,
                          MessageExecutorsRuntime messageExecutorsRuntime,
                          Clock providedClock) {
        this.fixSessionSettings = fixSessionSettings;
        this.fixSessionRegistry = fixSessionRuntimeDependencies.getFixSessionRegistry();
        this.probes = new ProbesImpl(FixSessionProbeScope.of(fixSessionSettings.getFixSessionId()));
        this.wiring = new SessionWiring(this, fixInstanceId, fixSessionSettings, desiredState, probes, fixSessionRuntimeDependencies,
                scheduledExecutorService, ioSettings, messageExecutorsRuntime, providedClock);
        SessionDownEvaluator.probe(this, fixSessionSettings.getSessionDownAlertDelay()).ifPresent(probes::add);
        this.alertsPublisher = fixSessionRuntimeDependencies.getFixAlertsPublisher();
        this.ownershipHandover = new ReentrantLock();
        this.disconnection = CompletableFuture.completedFuture(null);
        this.fixSessionId = wiring.fixSessionId;
        this.componentsHold = fixSessionRuntimeDependencies.newComponentsHold(fixSessionId.getQualifiedName());
        this.fixApplication = wiring.fixApplication;
        this.fieldsRegistry = wiring.fieldsRegistry;
        this.clock = wiring.clock;
        this.fixSessionLayerComponents = wiring.components;
        this.sessionPipeline = wiring.pipeline.getSession();
        this.fixMessageParser = wiring.messageParser;
        this.messageExecutors = wiring.messageExecutors;
        this.disconnectedSessionsExecutor = wiring.disconnectedSessionsExecutor;
        // the registry is where a component lives; the session keeps the ones it uses per message in a field
        this.fixSessionState = fixSessionLayerComponents.get(FixSessionStateComponent.class);
        this.outgoingMessages = fixSessionLayerComponents.get(OutgoingMessagesComponent.class);
        this.resendRecovery = fixSessionLayerComponents.get(RetransmissionComponent.class).getResendRecovery();
        this.heldIncomingMessages = fixSessionLayerComponents.get(HeldIncomingMessagesComponent.class);
        this.heldOutgoingMessages = fixSessionLayerComponents.get(HeldOutgoingMessagesComponent.class);
        this.messageRejects = fixSessionLayerComponents.get(MessageRejectsComponent.class);
        this.codecs = fixSessionLayerComponents.get(CodecsComponent.class);
        this.adminOperations = fixSessionLayerComponents.get(AdminOperationsComponent.class);
        this.plugins = fixSessionLayerComponents.get(PluginsComponent.class);
        this.fixMessageDecoderProvider = codecs::getTargetDecoder;
        this.nextExpectedIncomingSeqNumSupplier = sessionPipeline::getIncomingSeqNum;
    }

    public boolean hasConfiguredPluginsWithTimeMeasurementRequired() {
        return plugins.requiresTimeMeasurement();
    }

    @ExternalThread
    public void start(FixSessionRuntimeDependencies fixSessionRuntimeDependencies) {
        componentsHold.acquire();
        try {
            startComponents(fixSessionRuntimeDependencies);
        } catch (RuntimeException | Error failure) {
            componentsHold.release();
            throw failure;
        }
    }

    private void startComponents(FixSessionRuntimeDependencies fixSessionRuntimeDependencies) {
        FixSessionSettingsValidator.missingApplicationSettings(fixSessionSettings, fixApplication.getRequiredFixSessionSettings())
                .ifPresent(missing -> {
                    throw new IllegalStateException(missing);
                });
        sessionPipeline.start();
        // important setup encoders clock first, this.fixApplication.setup may create encoders that need the right clock
        codecs.setupEncodersClock();
        List<FixMessageDecoder> fixMessageDecoders = this.fixApplication.setup(fixSessionSettings, this, codecs.getOutgoingMessageTypes());
        wiring.setupApplicationComponents(this, fixSessionRuntimeDependencies, fixMessageDecoders);
        fixSessionLayerComponents.onSessionStarted();
        logEvent("Session %s created", fixSessionId);
    }

    @ExternalThread
    public void onSessionRemoved() {
        Deadline stopDeadline = Deadline.of(fixSessionSettings.getDisconnectMessagesFlushDeadline());
        stopProtocol("FIX session has been removed", stopDeadline);
        releaseResources(stopDeadline);
    }

    @Override
    public FixSessionDesiredState getDesiredState() {
        return fixSessionState.getDesiredState();
    }

    /**
     * The state a session rebuilt on {@code newSettings} starts in: an operator's logon or logout outlives the rebuild,
     * unless the update changes the desired state itself.
     */
    public FixSessionDesiredState desiredStateAfterUpdateTo(FixSessionSettings newSettings) {
        return desiredStateAfterUpdate(fixSessionSettings, getDesiredState(), newSettings);
    }

    /**
     * Same as {@link #desiredStateAfterUpdateTo} for a session that was not built.
     */
    public static FixSessionDesiredState desiredStateAfterUpdate(FixSessionSettings oldSettings, FixSessionDesiredState desiredState,
                                                                 FixSessionSettings newSettings) {
        FixSessionDesiredState updated = newSettings.getDesiredSessionState();
        return updated.equals(oldSettings.getDesiredSessionState()) ? desiredState : updated;
    }

    @Override
    public FixSessionStatus getStatus() {
        if (isLoggedIn()) {
            return FixSessionStatus.LOGGED_IN;
        }
        if (getDesiredState().equals(FixSessionDesiredState.LOGGED_OUT)) {
            return FixSessionStatus.LOGGED_OUT_BY_OPERATOR;
        }
        return isWithinSessionTime() ? FixSessionStatus.LOGGED_OUT_INSIDE_SESSION_TIME : FixSessionStatus.LOGGED_OUT_OUTSIDE_SESSION_TIME;
    }

    @Override
    public boolean isWithinSessionTime() {
        SessionTimeWindowComponent window = fixSessionLayerComponents.get(SessionTimeWindowComponent.class);
        return fixSessionState.isDisconnected() ? window.isWithinSessionTimeNow() : window.isInsideSessionTime();
    }

    public boolean isReadyToConnect() {
        if (fixSessionState.isStarted()) {
            FixSessionDesiredState desiredState = fixSessionState.getDesiredState();
            if (!desiredState.equals(FixSessionDesiredState.LOGGED_IN)) {
                // a session that is not to log on has no use for a connection: the peer would drop it for want of a
                // Logon, or hold it unbound
                logConnectionHeldOnce("FIX session desired state is " + desiredState + ", holding off connecting");
                return false;
            }
            if (!fixSessionLayerComponents.get(SessionTimeWindowComponent.class).isWithinSessionTimeNow()) {
                logConnectionHeldOnce("FIX session outside of timeframe, holding off connecting until it opens again");
                return false;
            }
            connectionHeldLogged = false;
            return true;
        }
        return false;
    }

    private void logConnectionHeldOnce(String event) {
        if (!connectionHeldLogged) {
            connectionHeldLogged = true;
            logEvent(event);
        }
    }

    @Override
    public <C extends PluginContext> Optional<C> getPluginContext(Class<C> pluginContextClass) {
        return plugins.getPluginContext(pluginContextClass);
    }

    public void onMessageSent(ByteBuffer sentMessage, Object messageSendingContext, long localSendingStartTimeInNanos) {
        if (plugins.isEmpty()) {
            return;
        }
        if (messageSendingContext instanceof FixSessionFixMessageSendingContext) {
            triggerPluginMessageSent(sentMessage, localSendingStartTimeInNanos, (FixSessionFixMessageSendingContext) messageSendingContext);
        } else if (messageSendingContext instanceof FixSessionBufferedFixMessageContext) {
            FixSessionBufferedFixMessageContext ctxBuffered = (FixSessionBufferedFixMessageContext) messageSendingContext;
            for (int i = 0; i < ctxBuffered.getSendingContextsCount(); i++) {
                triggerPluginMessageSent(sentMessage, localSendingStartTimeInNanos, ctxBuffered.getSendingContexts()[i]);
            }
        }
    }

    private void triggerPluginMessageSent(ByteBuffer sentMessage, long localSendingStartTimeInNanos, FixSessionFixMessageSendingContext ctx) {
        plugins.onMessageSent(ctx.getMessageType(), sentMessage.limit(), localSendingStartTimeInNanos, ctx.getSendingTime());
    }

    public void onIOThreadTask(Runnable task, BiConsumer<Runnable, Exception> taskCallback) {
        try {
            task.run();
            if (taskCallback != null) {
                taskCallback.accept(task, null);
            }
        } catch (Exception ex) {
            if (taskCallback != null) {
                taskCallback.accept(task, ex);
            } else {
                log.error("Failed to execute task", ex);
            }
        }
    }

    @Override
    public void logEvent(String event) {
        if (!sessionPipeline.isLoggingEvents()) {
            return;
        }
        IOSession connection = ioSession;
        if (connection != null && connection.isWithinIOThread()) {
            sessionPipeline.logEvent(clock.now(), event);
            return;
        }
        writeEventOnTheSessionOwner(clock.now().asImmutable(), event);
    }

    @Override
    public void logEvent(String event, Object... params) {
        if (!sessionPipeline.isLoggingEvents()) {
            return;
        }
        IOSession connection = ioSession;
        if (connection != null && connection.isWithinIOThread()) {
            sessionPipeline.logEvent(clock.now(), event, params);
            return;
        }
        writeEventOnTheSessionOwner(clock.now().asImmutable(), String.format(event, params));
    }

    private void writeEventOnTheSessionOwner(UTCTime eventTime, String event) {
        runOnSessionOwnerThread(() -> sessionPipeline.logEvent(eventTime, event));
    }

    @Override
    public <M, P1, P2, P3> MessageExecutor<M, P1, P2, P3> getMessageExecutor(Class<?> routingNamespace, IntSupplier indexedKey) {
        return messageExecutors.getMessageExecutor(routingNamespace, indexedKey.getAsInt());
    }

    @Override
    public <T extends FixMessageEncoder<?>> FixMessageEncodersPool<T> newEncodersPool(String id, boolean multiThreadedBorrows, Class<T> encoderClass) {
        return codecs.newEncodersPool(id, multiThreadedBorrows, encoderClass);
    }

    @Override
    public <T extends FixMessageEncoder<?>> FixMessageEncodersPool<T> newEncodersPool(String id, int size, boolean multiThreadedBorrows, Class<T> encoderClass) {
        return codecs.newEncodersPool(id, size, multiThreadedBorrows, encoderClass);
    }

    @Override
    public <T extends FixMessageEncoder<?>> T newEncoder(Class<T> encoderClass) {
        return codecs.newEncoder(encoderClass);
    }

    @Override
    public int getWriteTasksQueueCapacity() {
        return outgoingMessages.getWriteTasksQueueCapacity();
    }

    @Override
    @ExternalThread
    public void sendBusinessMessageReject(String rejectText, int businessRejectReason, String businessRejectRefId, MessageType refMsgType) {
        messageRejects.sendBusinessMessageReject(rejectText, businessRejectReason, businessRejectRefId, refMsgType);
    }

    @Override
    public <T extends FixApplication> T getApplication() {
        return (T) fixApplication;
    }

    @Override
    public boolean isConnected() {
        return ioSession != null;
    }

    @Override
    @ExternalThread
    public void processTask(Runnable task) {
        processTask(task, IGNORE_TASK_RESULT);
    }

    @Override
    @ExternalThread
    public void processTask(Runnable task, BiConsumer<Runnable, Exception> callback) {
        IOSession currentIOSession = ioSession;
        if (currentIOSession == null) {
            callback.accept(task, NO_CONNECTED_SESSION);
            return;
        }
        currentIOSession.processTask(task, callback);
    }

    public IOSession currentIOSession() {
        return ioSession;
    }

    /**
     * Runs a task on the given connection, and only while it is still this session's: for an answer worked out
     * asynchronously, which must not reach the connection that replaced it.
     *
     * @param dropped what the task does, for the session event logged when it is dropped
     */
    @ExternalThread
    public void processTaskOnConnection(IOSession connection, Runnable task, String dropped) {
        if (connection == null) {
            logEvent("Dropped %s, its connection has closed", dropped);
            return;
        }
        connection.processTask(() -> {
            if (isCurrentConnection(connection)) {
                task.run();
            } else {
                logEvent("Dropped %s, its connection has closed", dropped);
            }
        }, (refused, error) -> {
            if (error != null) {
                logEvent("Dropped %s, its connection has closed", dropped);
            }
        });
    }

    private boolean isCurrentConnection(IOSession connection) {
        ownershipHandover.lock();
        try {
            return ioSession == connection;
        } finally {
            ownershipHandover.unlock();
        }
    }

    private LogonLogoutComponent logonLogoutComponent() {
        return fixSessionLayerComponents.get(LogonLogoutComponent.class);
    }

    void runOnSessionOwnerThread(Runnable task) {
        runOnSessionOwnerThread(task, ioSession);
    }

    void runOnSessionOwnerThread(Runnable task, IOSession currentIOSession) {
        if (currentIOSession != null) {
            currentIOSession.processTask(task, (refused, error) -> forwardToTheOwnerIfRefused(refused, error, currentIOSession));
            return;
        }
        if (offlineOwnerThread == Thread.currentThread()) {
            task.run();
            return;
        }
        handToTheOfflineOwner(task, null);
    }

    /**
     * Runs a task on the session's own thread and waits for it, rethrowing what it threw; inline when already there,
     * which would otherwise wait on itself.
     *
     * @param what the task, for the failure saying it did not run in time
     */
    private void runOnSessionOwnerThreadAndWait(Runnable task, String what) {
        IOSession currentIOSession = ioSession;
        if (isWithinSessionOwnerThread(currentIOSession)) {
            task.run();
            return;
        }
        CompletableFuture<Void> done = new CompletableFuture<>();
        runOnSessionOwnerThread(() -> {
            try {
                task.run();
                done.complete(null);
            } catch (RuntimeException e) {
                done.completeExceptionally(e);
            }
        }, currentIOSession);
        try {
            done.get(OWNER_THREAD_TASK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            throw (RuntimeException) e.getCause();
        } catch (TimeoutException e) {
            throw new IllegalStateException("FIX session " + fixSessionId + " did not " + what + " within "
                    + OWNER_THREAD_TASK_TIMEOUT, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for FIX session " + fixSessionId + " to " + what, e);
        }
    }

    private void handToTheOfflineOwner(Runnable task, IOSession refusedBy) {
        try {
            disconnectedSessionsExecutor.execute(() -> runIfStillDisconnected(task, refusedBy));
        } catch (RejectedExecutionException engineStopped) {
            runAsOfflineOwner(task);
        }
    }

    boolean isWithinSessionOwnerThread(IOSession currentIOSession) {
        return currentIOSession != null ? currentIOSession.isWithinIOThread() : offlineOwnerThread == Thread.currentThread();
    }

    private void forwardToTheOwnerIfRefused(Runnable task, Exception error, IOSession refusedBy) {
        if (error == NO_CONNECTED_SESSION || error instanceof EOFException) {
            handToTheOfflineOwner(task, refusedBy);
        } else if (error != null) {
            log.error("Failed to execute FIX session task {}", task.getClass().getName(), error);
        }
    }

    private void runIfStillDisconnected(Runnable task, IOSession refusedBy) {
        IOSession currentIOSession;
        ownershipHandover.lock();
        try {
            currentIOSession = ioSession;
            if (currentIOSession == null || currentIOSession == refusedBy) {
                runAsOfflineOwner(task);
                return;
            }
        } finally {
            ownershipHandover.unlock();
        }
        currentIOSession.processTask(task, (refused, error) -> forwardToTheOwnerIfRefused(refused, error, currentIOSession));
    }

    private void runAsOfflineOwner(Runnable task) {
        ownershipHandover.lock();
        offlineOwnerThread = Thread.currentThread();
        try {
            task.run();
        } finally {
            offlineOwnerThread = null;
            ownershipHandover.unlock();
        }
    }

    private void awaitTheOfflineOwner(Deadline stopDeadline) {
        if (offlineOwnerThread == Thread.currentThread()) {
            return;
        }
        try {
            if (!isOfflineWorkDone(stopDeadline)) {
                log.warn("FIX session {} stopping before its offline work was done", fixSessionId);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean isOfflineWorkDone(Deadline stopDeadline) throws InterruptedException {
        long remainingMillis = Math.max(1L, stopDeadline.getRemainingTime().toMillis());
        try {
            disconnectedSessionsExecutor.submit(() -> {
            }).get(remainingMillis, TimeUnit.MILLISECONDS);
            return true;
        } catch (RejectedExecutionException shutDownOutOfOrder) {
            // shut down by the application that supplied it, or under a stop that overran its deadline: a shut down
            // executor still runs what it already holds
            return disconnectedSessionsExecutor.awaitTermination(remainingMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException ex) {
            return false;
        }
    }

    @Override
    @ExternalThread
    public void logoutPermanently(String message) {
        fixSessionState.setDesiredState(FixSessionDesiredState.LOGGED_OUT);
        runOnSessionOwnerThread(() -> logonLogoutComponent().sendLogoutRequest(message, false), ioSession);
    }

    @Override
    @ExternalThread
    public void logout(String message) {
        runOnSessionOwnerThread(() -> logonLogoutComponent().sendLogoutRequest(message, false), ioSession);
    }

    public void disconnect() {
        disconnect(Deadline.of(fixSessionSettings.getDisconnectMessagesFlushDeadline()));
    }

    private void disconnect(Deadline deadline) {
        IOSession connection = ioSession;
        if (connection != null) {
            if (connection.isWithinIOThread()) {
                stopProcessingTheReadInProgress();
                if (heldIncomingMessages.deferDisconnection()) {
                    return;
                }
            }
            connection.stop(deadline);
        }
    }

    private void stopProcessingTheReadInProgress() {
        // avoid reading eventually remaining messages in the network buffer
        fixMessageParser.endInputAfterCurrentMessage();
        resendRecovery.onDisconnectingWithinARead();
    }

    @Override
    @ExternalThread
    public void logon() {
        fixSessionState.setDesiredState(FixSessionDesiredState.LOGGED_IN);
        runOnSessionOwnerThread(() -> logonLogoutComponent().sendLogonRequestIfNeeded(), ioSession);
    }

    @Override
    public boolean isLoggedIn() {
        return fixSessionState.isLoggedIn();
    }

    @Override
    public boolean hasPendingSettingsUpdate() {
        return pendingSettingsUpdate;
    }

    /**
     * Its settings were updated while it was connected: they apply when a new session replaces it.
     */
    public void markPendingSettingsUpdate() {
        pendingSettingsUpdate = true;
        logEvent("Settings updated, applying them when it next connects");
    }

    public boolean isLogonReceived() {
        return fixSessionState.isLogonReceived();
    }

    @Override
    @ExternalThread
    public void bufferize(FixMessageEncoder<?> encoder, UTCTime sendingTime) {
        bufferize(encoder, sendingTime, null, null, null);
    }

    @Override
    @ExternalThread
    public <P1, P2> void bufferize(FixMessageEncoder<?> encoder, UTCTime sendingTime, MessageSendOperationCallback<P1, P2> messageSendOperationCallback, P1 param1, P2 param2) {
        if (heldOutgoingMessages.holdIfRecovering(encoder, sendingTime, messageSendOperationCallback, param1, param2)) {
            return;
        }
        outgoingMessages.bufferize(encoder, sendingTime, messageSendOperationCallback, param1, param2);
    }

    @Override
    @ExternalThread
    public void flush() {
        outgoingMessages.flush();
    }

    @Override
    @ExternalThread
    public void send(FixMessageEncoder<?> encoder, UTCTime sendingTime) {
        send(encoder, sendingTime, null, null, null);
    }

    public byte[] encodeStandaloneLogout(FixSessionId targetSessionId, String logoutText) {
        return codecs.encodeStandaloneLogout(targetSessionId, logoutText);
    }

    @Override
    @ExternalThread
    public <P1, P2> void send(FixMessageEncoder<?> encoder, UTCTime sendingTime, MessageSendOperationCallback<P1, P2> messageSendOperationCallback, P1 param1, P2 param2) {
        if (heldOutgoingMessages.holdIfRecovering(encoder, sendingTime, messageSendOperationCallback, param1, param2)) {
            return;
        }
        outgoingMessages.send(encoder, sendingTime, messageSendOperationCallback, param1, param2);
    }

    @Override
    @ExternalThread
    public void testRequest(String testRequest) {
        fixSessionLayerComponents.get(HeartbeatsComponent.class).sendTestRequest(testRequest);
    }

    @Override
    public Optional<RttMeasurement> getRttMeasurement() {
        return fixSessionLayerComponents.get(HeartbeatsComponent.class).getMeasurement();
    }

    public void onDisconnection() {
        boolean wasLoggedIn = fixSessionState.isLoggedIn();
        ownershipHandover.lock();
        try {
            fixSessionLayerComponents.onConnectionClosed();
            ioSession = null;
        } finally {
            ownershipHandover.unlock();
        }
        logEvent("FIX session disconnected");
        if (wasLoggedIn) {
            // the Logout this session sent was never acknowledged - the counterparty dropped the connection
            // instead of answering, or never answered at all and the wait ran out. The session still ended the
            // way this side asked for, so it is a logout rather than a line failure: reporting it as a remote
            // disconnection would cancel the orders of a client that asked to be logged out under
            // CANCEL_ON_DISCONNECT_ONLY, and leave them live under CANCEL_ON_LOGOUT_ONLY
            // nothing was ever sent, the connection simply went: a hard disconnection
            fixSessionLayerComponents.onLoggedOutConnectionClosed(fixSessionState.isLogoutSent());
        } else if (fixSessionState.isLoggedOutConnectionOpen()) {
            // a logout is finished with when the connection goes, and that is the whole rule: it holds for the side
            // that acknowledged one and waited for the peer to close, and for the side that asked for one and closed
            // itself once the acknowledgement came back
            fixSessionLayerComponents.onLoggedOutConnectionClosed(true);
        }
        fixSessionLayerComponents.onDisconnected();
        authenticatedSubject = null;
    }

    public boolean onConnection(IOSession ioSession, Collection<Certificate> remoteCertificates) {
        if (!fixSessionState.isStarted()) {
            logEvent("FIX session is stopping, disconnecting immediately");
            return false;
        }
        ioSession.setId(getFixSessionId().getQualifiedName());
        ownershipHandover.lock();
        try {
            this.disconnection = ioSession.whenDisconnected();
            this.ioSession = ioSession;
        } finally {
            ownershipHandover.unlock();
        }
        logEvent("FIX session connected");
        this.remoteCertificates = remoteCertificates;
        fixSessionLayerComponents.onConnected();
        // important clean potential still in flight parsed message chunk
        fixMessageParser.reset();
        fixSessionLayerComponents.get(SessionTimeWindowComponent.class).catchUpOnSessionTimeCrossedWhileDisconnected();
        logonLogoutComponent().sendLogonRequestIfNeeded();
        return true;
    }

    /**
     * Logs out and disconnects, keeping the store and the logger open: the connector's IO can still deliver traffic
     * for this session until it stops, and {@link #releaseResources(Deadline)} is called after that.
     */
    @ExternalThread
    public void stopProtocol(String message, Deadline stopDeadline) {
        stopProtocol(message, stopDeadline, true);
    }

    /**
     * Like {@link #stopProtocol(String, Deadline)}, without a Logout: for an engine that lost its leadership, which
     * must stop writing at once, and whose Logout would take a MsgSeqNum(34) the new leader never learns.
     */
    @ExternalThread
    public void dropProtocol(String message, Deadline stopDeadline) {
        stopProtocol(message, stopDeadline, false);
    }

    private void stopProtocol(String message, Deadline stopDeadline, boolean logout) {
        fixSessionLayerComponents.onSessionStopping(stopDeadline);
        // before anything else touches the connection: a retransmission still running would otherwise carry on
        // writing into a session being torn down, and the logout below is what the peer should see next
        fixApplication.onSessionPreDestroy(this);
        if (logout && isLoggedIn()) {
            logout(message);
            Deadline logoutAnswerDeadline = stopDeadline.fromRemainingTime(0.5);
            Duration logoutResponseTimeout = fixSessionSettings.getLogInOrOutResponseTimeout();
            if (logoutAnswerDeadline.getRemainingTime().compareTo(logoutResponseTimeout) > 0) {
                // no longer than any other Logout gets: the timeout of one already in flight was cancelled above, and
                // with an unlimited deadline a peer that never answers would otherwise be waited for forever
                logoutAnswerDeadline = Deadline.of(logoutResponseTimeout);
            }
            if (!logoutAnswerDeadline.waitAsLongAs(this::isLoggedIn)) {
                log.warn("Timed out to wait for complete logout on session {}", fixSessionId);
            }
        }
        messageExecutors.releaseAll(stopDeadline);
        fixSessionLayerComponents.onSessionStopped();
        logEvent("FIX Session destroyed");
        disconnect(stopDeadline);
        logEvent("FIX Session stopped");
        awaitTheOfflineOwner(stopDeadline);
    }

    /**
     * Stops the store and the logger and frees the encoders, first waiting within the deadline for the callbacks of the
     * last connection to be over: an IO thread shared with other connections can still be in one after the stop of
     * that connection returned. Past the deadline, releases anyway. A store or a logger that fails to stop is logged, not
     * thrown, for the session to be rebuilt on another.
     */
    @ExternalThread
    public void releaseResources(Deadline stopDeadline) {
        if (!isDisconnectedWithin(stopDeadline)) {
            log.warn("FIX session {} releases its store at the stop deadline while its last connection's IO thread is still"
                    + " in a callback", fixSessionId);
        }
        awaitTheOfflineOwner(stopDeadline);
        try {
            sessionPipeline.stop(stopDeadline);
        } catch (RuntimeException | Error failure) {
            log.error("FIX session {} failed to stop its store or its logger", fixSessionId, failure);
        }
        try {
            codecs.destroyEncodersPools();
        } finally {
            componentsHold.release();
        }
    }

    private boolean isDisconnectedWithin(Deadline stopDeadline) {
        try {
            disconnection.toCompletableFuture().get(Math.max(1L, stopDeadline.getRemainingTime().toMillis()), TimeUnit.MILLISECONDS);
            return true;
        } catch (ExecutionException lostItsIOThread) {
            // its callbacks are over all the same
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (TimeoutException ex) {
            return false;
        }
    }

    public void onWatermarkEvent(boolean highWatermarkReached, long bytesLeftToWrite) {
        fixApplication.onNetworkWatermarkEvent(this, highWatermarkReached, bytesLeftToWrite);
    }

    public void onMessageRead(ByteBuffer message, long localReceiveTimeInNanos) {
        try {
            fixMessageParser.parseMessages(message, fixMessageDecoderProvider, nextExpectedIncomingSeqNumSupplier, localReceiveTimeInNanos);
        } catch (Exception ex) {
            log.warn("Failed message processing for session {}, stopping it", fixSessionId, ex);
            logEvent("Failed message processing: %s", ex.getMessage());
            message.clear();
            disconnect();
        }
    }

    /**
     * A message larger than {@code IOSettings.maxReadBufferSize} arrived; betty disconnects the session after this.
     */
    public void onReadBufferFull(ReadBufferFullException ex) {
        log.warn("Session {} received a message larger than {} bytes, raise IOSettings.maxReadBufferSize to accept it",
                fixSessionId, ex.getMaxReadBufferSize());
        logEvent("Message larger than the read buffer maximum of %d bytes, disconnecting", ex.getMaxReadBufferSize());
    }

    public void onTestRequestResponseReceived(String testReqID, UTCTime sendingTime, long recvMonotonicNanos, long recvWallTimeNanos) {
        fixSessionLayerComponents.onTestRequestResponseReceived(testReqID, sendingTime, recvMonotonicNanos, recvWallTimeNanos);
    }

    void sendInSessionSequenceReset() {
        if (!fixSessionState.isLoggedIn()) {
            logEvent("Ignoring in-session sequence reset: the session is not logged in");
            return;
        }
        fixSessionLayerComponents.get(IncomingMessagesComponent.class).rememberNextSeqNumBeforeReset();
        resetSequence("In-session reset");
        fixSessionState.onInSessionResetSent();
        logonLogoutComponent().sendLoginMessage(fixSessionLayerComponents.get(HeartbeatsComponent.class).getHeartbeatInterval(), Boolean.TRUE);
    }

    void resetSequence(String message) {
        logEvent("Resetting sequence: %s", message);
        sessionPipeline.resetSequenceNumbers();
    }

    public void adminSendFixMessage(String fixMessage, char separator, boolean possDupFlag) {
        adminOperations.sendFixMessage(fixMessage, separator, possDupFlag);
    }

    /**
     * Written on the session's own thread, which the store is otherwise only written from, and returns once done.
     */
    @ExternalThread
    public void adminSetIncomingSeqNum(long seqNum) {
        runOnSessionOwnerThreadAndWait(() -> adminOperations.setIncomingSeqNum(seqNum), "set the incoming sequence number");
    }

    /**
     * Written on the session's own thread, which the store is otherwise only written from, and returns once done.
     */
    @ExternalThread
    public void adminSetOutgoingSeqNum(long seqNum) {
        runOnSessionOwnerThreadAndWait(() -> adminOperations.setOutgoingSeqNum(seqNum), "set the outgoing sequence number");
    }

    public void hardSequenceReset(long newSeqNum) {
        adminOperations.hardSequenceReset(newSeqNum);
    }

    public long adminGetIncomingSeqNum() {
        return adminOperations.getIncomingSeqNum();
    }

    public long adminGetOutgoingSeqNum() {
        return adminOperations.getOutgoingSeqNum();
    }

    /**
     * Run on the session's own thread, and returns once done, so that a refusal reaches the caller.
     */
    @ExternalThread
    public void adminResetSequence(AdminApi.ResetFixSessionMode resetFixSessionMode) {
        runOnSessionOwnerThreadAndWait(() -> adminOperations.resetSequence(resetFixSessionMode), "reset its sequence numbers");
    }

}