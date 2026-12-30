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

import lombok.NoArgsConstructor;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.ha.FixEngineHa;
import org.lolaf.staffix.api.ha.HaSessionStatus;
import org.lolaf.staffix.api.ha.HaStatus;
import org.lolaf.staffix.api.ha.LeaderElection;
import org.lolaf.staffix.api.ha.SwitchoverOutcome;
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;

import java.util.List;

import static lombok.AccessLevel.PRIVATE;

/**
 * The high availability of an engine configured without any: stateless, so one instance serves every engine.
 */
@NoArgsConstructor(access = PRIVATE)
final class NoHighAvailability implements FixEngineHa {

    static final NoHighAvailability INSTANCE = new NoHighAvailability();

    @Override
    public String getInstanceId() {
        return ComponentSettings.DEFAULT_INSTANCE_ID;
    }

    @Override
    public SessionReplication newReplication(FixSessionSettings settings, FixSessionMessagesStore store, Probes probes) {
        throw new IllegalStateException("FIX session " + settings.getFixSessionId() + " asks for replication mode "
                + settings.getHighAvailability().getReplicationMode()
                + ", but its engine has no high availability configured");
    }

    @Override
    public void onSessionNotReplicated(FixSessionSettings settings) {
        // nothing to do
    }

    @Override
    public void requireSettingsStoreWritable(FixSessionsSettingsStore store) {
        // always writable
    }

    @Override
    public void onComponentAdded() {
        // nothing to do
    }

    @Override
    public void bind(EngineAccess engine) {
        // nothing to do
    }

    /**
     * Never shown: the engine's admin API has no high availability to show.
     */
    @Override
    public HaStatus getStatus() {
        return HaStatus.builder().nodeId("").role(LeaderElection.Role.UNKNOWN).epoch(-1).leaderElectionType("").build();
    }

    @Override
    public List<HaSessionStatus> getSessionStatuses() {
        return List.of();
    }

    @Override
    public void setElectable(boolean electable) {
        throw noHighAvailability();
    }

    @Override
    public void resync() {
        throw noHighAvailability();
    }

    @Override
    public void resync(FixSessionId fixSessionId, FixSessionType fixSessionType) {
        throw noHighAvailability();
    }

    @Override
    public SwitchoverOutcome switchover() {
        throw noHighAvailability();
    }

    @Override
    public SwitchoverOutcome switchover(String nodeId) {
        throw noHighAvailability();
    }

    private static IllegalStateException noHighAvailability() {
        return new IllegalStateException("The engine has no high availability configured");
    }

    @Override
    public FixEngineHa start() {
        return this;
    }

    @Override
    public FixEngineHa stop(Deadline stopDeadline) {
        return this;
    }

    @Override
    public boolean isStarted() {
        return true;
    }
}
