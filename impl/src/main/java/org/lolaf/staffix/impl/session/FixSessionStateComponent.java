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
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.msg.DecodedFixMessage;
import org.lolaf.staffix.api.session.FixSessionDesiredState;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A session's state, and the transitions the specification allows between them.
 *
 * <p>Logon and logout are tracked as sent-flags separately from the state itself because both are exchanges
 * rather than moments: a session that has sent a Logout but not had one back is in neither condition.
 *
 * <p>It is the first component of {@link FixSessionLayerComponents}, so every other one reads a state that has
 * already moved. It reacts and answers; what a transition sets off belongs to the components that follow it. The
 * exception is the one-shot of {@link #runOnceLoggedOutConnectionClosed(Runnable)}, which an administrative operation
 * leaves for the next logout and which runs here, last of this state's own doing.
 */
public class FixSessionStateComponent implements FixSessionLayerComponent {

    private final boolean acceptorSession;
    private final AtomicBoolean logonSent;
    private final AtomicBoolean logoutSent;
    private final AtomicReference<FixSessionState> actualState;
    private final FixSessionScheduleManager fixSessionScheduleManager;
    private final AtomicBoolean inSessionResetPending;
    private final AtomicBoolean sequenceResetOnNextLogon;
    private final AtomicBoolean loggedOutConnectionOpen;
    private Runnable onLoggedOutConnectionClosedTask;
    @Setter
    @Getter
    private volatile FixSessionDesiredState desiredState;
    @Getter
    private String sentLogoutMessage;
    @Getter
    private boolean adminOnlyMessagesAllowed;
    @Getter
    private volatile boolean started;
    @Getter
    private boolean logonReceived;

    public FixSessionStateComponent(boolean acceptorSession, FixSessionDesiredState desiredState,
                                    FixSessionScheduleManager fixSessionScheduleManager) {
        this.acceptorSession = acceptorSession;
        this.desiredState = desiredState;
        this.actualState = new AtomicReference<>(FixSessionState.DISCONNECTED);
        this.logonSent = new AtomicBoolean();
        this.logoutSent = new AtomicBoolean();
        this.fixSessionScheduleManager = fixSessionScheduleManager;
        this.adminOnlyMessagesAllowed = true;
        this.inSessionResetPending = new AtomicBoolean();
        this.sequenceResetOnNextLogon = new AtomicBoolean();
        this.loggedOutConnectionOpen = new AtomicBoolean(false);
        this.started = true;
    }

    @Override
    public void onSessionStopping(Deadline deadline) {
        started = false;
    }

    public FixSessionState getActualState() {
        return actualState.get();
    }

    private boolean isState(FixSessionState state) {
        return actualState.get().equals(state);
    }

    /**
     * Between a connection and the Logon(35=A) exchange completing, and again once a logout has been processed: the
     * transport is up but the session is not, which is where an initiator may log on from.
     */
    private boolean isConnectedOrLoggedOut() {
        return isState(FixSessionState.CONNECTED) || isState(FixSessionState.LOGGED_OUT);
    }

    private boolean wantsToBeLoggedIn() {
        return desiredState.equals(FixSessionDesiredState.LOGGED_IN);
    }

    public boolean isLoggedIn() {
        return isState(FixSessionState.LOGGED_IN);
    }

    public boolean isDisconnected() {
        return isState(FixSessionState.DISCONNECTED);
    }

    public boolean canSendLogoutRequest() {
        return isLoggedIn() && !logoutSent.get();
    }

    public boolean isAwaitingLogonAnswer() {
        return isState(FixSessionState.CONNECTED) && logonSent.get();
    }

    public boolean isLoggedOutConnectionOpen() {
        return loggedOutConnectionOpen.get();
    }

    /**
     * Whether this side asked for the logout that is under way. Set by {@link #onLocalLogoutInitiated(String)} and
     * cleared by {@link #onLoggedOutConnectionClosed(boolean)}, so it still answers while a connection is ending and
     * tells a session that logged itself out from one that lost its line.
     */
    public boolean isLogoutSent() {
        return logoutSent.get();
    }

    /**
     * Whether a window reopening is this session's to act on: an initiator that wants to be logged in and has not
     * asked yet.
     */
    public boolean canLogonForReopenedWindow() {
        return !acceptorSession
                && !isLoggedIn()
                && wantsToBeLoggedIn()
                && !logonSent.get();
    }

    public boolean canSendLoginRequest() {
        return !acceptorSession
                && fixSessionScheduleManager.isWithinSessionTime()
                && isConnectedOrLoggedOut()
                && wantsToBeLoggedIn()
                && !logonSent.getAndSet(true);
    }


    public boolean isLogoutInitiatedRemotely() {
        return (isState(FixSessionState.CONNECTED) || isLoggedIn()) && !logoutSent.get();
    }

    public void onLogonReceived() {
        logonReceived = true;
    }

    public void onInSessionResetSent() {
        inSessionResetPending.set(true);
    }

    public boolean consumeInSessionResetPending() {
        return inSessionResetPending.getAndSet(false);
    }

    public void armSequenceResetOnNextLogon() {
        sequenceResetOnNextLogon.set(true);
    }

    public boolean consumeSequenceResetOnNextLogon() {
        return sequenceResetOnNextLogon.getAndSet(false);
    }

    public void runOnceLoggedOutConnectionClosed(Runnable task) {
        onLoggedOutConnectionClosedTask = task;
    }

    public boolean canSendLoginResponse() {
        return acceptorSession
                && isConnectedOrLoggedOut()
                && wantsToBeLoggedIn()
                && !logonSent.get();
    }

    @Override
    public void onLogonCompleted(LogonCompleted logon) {
        adminOnlyMessagesAllowed = false;
        actualState.set(FixSessionState.LOGGED_IN);
        logonSent.set(false);
        logoutSent.set(false);
    }

    @Override
    public void onLocalLogoutInitiated(String message) {
        sentLogoutMessage = message;
        logoutSent.set(true);
    }

    @Override
    public void onLoggedOutConnectionOpen(String message, DecodedFixMessage logoutMessage) {
        loggedOutConnectionOpen.set(true);
        actualState.set(FixSessionState.LOGGED_OUT);
    }

    @Override
    public void onLoggedOutConnectionClosed(boolean cleanLogout) {
        loggedOutConnectionOpen.set(false);
        adminOnlyMessagesAllowed = true;
        logoutSent.set(false);
        logonSent.set(false);
        sentLogoutMessage = null;
        runPendingLoggedOutConnectionClosedTask();
    }

    private void runPendingLoggedOutConnectionClosedTask() {
        Runnable task = onLoggedOutConnectionClosedTask;
        if (task != null) {
            onLoggedOutConnectionClosedTask = null;
            task.run();
        }
    }

    @Override
    public void onConnectionClosed() {
        actualState.set(FixSessionState.DISCONNECTED);
    }

    @Override
    public void onConnected() {
        actualState.set(FixSessionState.CONNECTED);
        logoutSent.set(false);
        logonSent.set(false);
        logonReceived = false;
        // same for a task waiting on a logout that never came: it belongs to the session that just ended
        onLoggedOutConnectionClosedTask = null;
    }

}