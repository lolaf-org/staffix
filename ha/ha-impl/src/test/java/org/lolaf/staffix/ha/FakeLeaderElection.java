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
package org.lolaf.staffix.ha;

import lombok.Getter;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.ha.LeaderElection;
import org.lolaf.staffix.api.ha.LeaderElectionSettings;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * An election the test decides.
 */
public final class FakeLeaderElection implements LeaderElection {

    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    volatile String pairName;
    private volatile Role role = Role.UNKNOWN;
    private volatile long epoch;
    private volatile String leaderId;
    private volatile boolean leadershipValid = true;
    private volatile long leaseEndNanos = Long.MAX_VALUE;
    private volatile boolean started;
    private volatile boolean electableSupported;
    private volatile boolean electable = true;
    private volatile @Nullable Runnable transfer;
    private volatile @Nullable String transferredTo;
    private final Set<String> refusedSuccessors;

    public FakeLeaderElection() {
        this.refusedSuccessors = ConcurrentHashMap.newKeySet();
    }

    /**
     * As primos does for a node in maintenance.
     */
    public void refusesLeadershipTo(String nodeId) {
        refusedSuccessors.add(nodeId);
    }

    /**
     * Lets {@link #transferLeadership(String)} start a transfer, which runs {@code transfer}: electing another node, or
     * nothing for a transfer that never lands.
     */
    public void transfersWith(Runnable transfer) {
        this.transfer = transfer;
    }

    public void electableSupported(boolean electableSupported) {
        this.electableSupported = electableSupported;
    }

    public void elect(Role role, long epoch, String leaderId) {
        Role previous = this.role;
        this.role = role;
        this.epoch = epoch;
        this.leaderId = leaderId;
        listeners.forEach(listener -> listener.onRoleChanged(previous, role, epoch));
    }

    public void leadershipValid(boolean leadershipValid) {
        this.leadershipValid = leadershipValid;
    }

    /**
     * Leadership stays valid for {@code lease} from now, then lapses.
     */
    public long leaseFor(Duration lease) {
        leaseEndNanos = System.nanoTime() + lease.toNanos();
        return leaseEndNanos;
    }

    @Override
    public String getInstanceId() {
        return ComponentSettings.DEFAULT_INSTANCE_ID;
    }

    @Override
    public Role getRole() {
        return role;
    }

    @Override
    public long getEpoch() {
        return epoch;
    }

    @Override
    public Optional<String> getPairName() {
        return Optional.ofNullable(pairName);
    }

    @Override
    public Optional<String> getLeaderId() {
        return Optional.ofNullable(leaderId);
    }

    @Override
    public boolean isLeadershipValid() {
        return leadershipValid && System.nanoTime() - leaseEndNanos < 0;
    }

    @Override
    public OptionalLong getLeaseEndNanos() {
        return isLeadershipValid() && leaseEndNanos != Long.MAX_VALUE ? OptionalLong.of(leaseEndNanos) : OptionalLong.empty();
    }

    @Override
    public boolean isTransferLeadershipSupported() {
        return transfer != null;
    }

    @Override
    public boolean transferLeadership(String nodeId) {
        transferredTo = nodeId;
        if (refusedSuccessors.contains(nodeId)) {
            return false;
        }
        transfer.run();
        return true;
    }

    @Override
    public boolean canTransferLeadershipTo(String nodeId) {
        return isTransferLeadershipSupported() && !refusedSuccessors.contains(nodeId);
    }

    public @Nullable String getTransferredTo() {
        return transferredTo;
    }

    @Override
    public boolean isElectableSupported() {
        return electableSupported;
    }

    @Override
    public boolean isElectable() {
        return electable;
    }

    @Override
    public void setElectable(boolean electable) {
        this.electable = electable;
    }

    @Override
    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    @Override
    public LeaderElection start() {
        started = true;
        return this;
    }

    @Override
    public LeaderElection stop(Deadline stopDeadline) {
        started = false;
        return this;
    }

    @Override
    public boolean isStarted() {
        return started;
    }

    @Getter
    @SuperBuilder
    public static class Settings extends LeaderElectionSettings {

        private final FakeLeaderElection election;
    }

    public static class Factory implements ComponentFactory<LeaderElection, Settings> {

        @Override
        public Class<Settings> getSettingsClass() {
            return Settings.class;
        }

        @Override
        public LeaderElection newInstance(Settings settings, ObjectRegistry objects) {
            return settings.getElection();
        }
    }
}
