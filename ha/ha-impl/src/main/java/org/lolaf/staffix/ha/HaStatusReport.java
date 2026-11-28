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

import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.ha.FixEngineHa.EngineAccess;
import org.lolaf.staffix.api.ha.HaSessionStatus;
import org.lolaf.staffix.api.ha.HaStatus;
import org.lolaf.staffix.api.ha.LeaderElection;
import org.lolaf.staffix.api.ha.LeaderElection.Role;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.replicos.DroppedFollower;
import org.lolaf.replicos.FollowerLaneStatus;
import org.lolaf.replicos.FollowersView;
import org.lolaf.replicos.LanePosition;
import org.lolaf.replicos.LeaderStatus;
import org.lolaf.replicos.ReplicationNode;
import org.lolaf.replicos.spi.StreamAnswer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The engine's high availability status and its sessions', built from its live state on the caller's thread.
 */
@RequiredArgsConstructor
final class HaStatusReport {

    private final ReplicationFixEngineHa ha;

    HaStatus status() {
        ReplicationHaSettings settings = ha.getSettings();
        LeaderElection election = ha.getElection();
        Role role = ha.getRole();
        HaStatus.HaStatusBuilder status = HaStatus.builder()
                .nodeId(settings.getNodeId())
                .pairName(pairName(settings, election))
                .role(role)
                .epoch(ha.getRoleEpoch())
                .leaderId(election == null ? null : election.getLeaderId().orElse(null))
                .leadershipValid(ha.isLeadershipValid())
                .leaderElectionType(election == null ? "" : election.getClass().getSimpleName())
                .roleSince(ha.getRoleSince())
                .transferLeadershipSupported(election != null && election.isTransferLeadershipSupported())
                .electableSupported(election != null && election.isElectableSupported())
                .electable(election == null || election.isElectable())
                .switchoverMaxDuration(settings.switchoverMaxDuration())
                .monitoringInstanceId(settings.getMonitoringInstanceId());
        for (String peer : settings.getPeers().keySet()) {
            if (!peer.equals(settings.getNodeId())) {
                status.peer(peer);
            }
        }
        for (String syncFollower : settings.getSyncFollowers()) {
            if (!syncFollower.equals(settings.getNodeId())) {
                status.syncFollower(syncFollower);
            }
        }
        ReplicationNode node = ha.getNode();
        if (node != null && role != Role.LEADER) {
            node.leader().getLanePositions().forEach(position -> status.lanePosition(lanePosition(position)));
        }
        if (role == Role.LEADER) {
            FollowersView followers = node.followers();
            followers.getLaneStatuses().forEach(lane -> status.followerConnection(followerConnection(lane)));
            followers.getDroppedFollowers().forEach(dropped -> status.droppedFollower(droppedFollower(dropped)));
        }
        LeaderStatus leader = role == Role.FOLLOWER ? node.leader().getStatus() : null;
        if (leader != null) {
            status.leader(leader(leader));
        }
        if (role == Role.FOLLOWER) {
            status.sessionSettingsDifferences(ha.getReplicaSessions().getSettingsComparison().getDifferences());
        }
        return status.build();
    }

    List<HaSessionStatus> sessionStatuses() {
        EngineAccess engine = ha.getEngine();
        if (engine == null) {
            return List.of();
        }
        Role role = ha.getRole();
        List<HaSessionStatus> statuses = new ArrayList<>();
        engine.forEachFixSessionSettings(sessionSettings -> {
            if (!ReplicationMode.NONE.equals(sessionSettings.getHighAvailability().getReplicationMode())) {
                statuses.add(sessionStatus(sessionSettings, role));
            }
        });
        return statuses;
    }

    private static @Nullable String pairName(ReplicationHaSettings settings, @Nullable LeaderElection election) {
        if (settings.getPairName() != null || election == null) {
            return settings.getPairName();
        }
        return election.getPairName().orElse(null);
    }

    private HaSessionStatus sessionStatus(FixSessionSettings sessionSettings, Role role) {
        HaSessionSettings haSettings = sessionSettings.getHighAvailability();
        HaSessionStatus.HaSessionStatusBuilder status = HaSessionStatus.builder()
                .fixSessionId(sessionSettings.getFixSessionId())
                .fixSessionType(sessionSettings.getFixSessionType())
                .replicationMode(haSettings.getReplicationMode())
                .replicationAckTimeout(haSettings.getReplicationAckTimeout())
                .replicationQuorum(haSettings.getReplicationQuorum())
                .unencryptedMessageTypes(haSettings.getUnencryptedMessageTypes())
                .nextIncomingSeqNum(-1)
                .nextOutgoingSeqNum(-1);
        if (Role.LEADER.equals(role)) {
            describeLed(sessionSettings, status);
        } else if (Role.FOLLOWER.equals(role)) {
            ha.getReplicaSessions().describe(sessionSettings.getFixSessionType(), sessionSettings.getFixSessionId().toString(),
                    status);
        }
        return status.build();
    }

    private void describeLed(FixSessionSettings sessionSettings, HaSessionStatus.HaSessionStatusBuilder status) {
        ReplicatedSession session = ha.getSessions().find(sessionSettings.getFixSessionId(), sessionSettings.getFixSessionType());
        if (session == null) {
            return;
        }
        boolean inSync = session.getRegistered().isInSync();
        Collection<StreamAnswer> refusals = session.getRegistered().getRefusals().values();
        String refusal = refusals.isEmpty() ? null : NotReplicatedReason.of(refusals.iterator().next());
        status.inSync(inSync)
                .notReplicatedReason(inSync ? null : refusal)
                .lastSendUnacknowledged(session.isLastSendUnacknowledged())
                .unacknowledgedSends(session.getUnacknowledgedSends())
                .lostWrites(session.getConfig().getStore().getLostWrites());
    }

    private static HaStatus.FollowerConnection followerConnection(FollowerLaneStatus lane) {
        return HaStatus.FollowerConnection.builder()
                .nodeId(lane.getNodeId())
                .lane(lane.getLane())
                .address(lane.getAddress())
                .connected(lane.isConnected())
                .inSync(lane.isInSync())
                .syncFollower(lane.isSyncFollower())
                .snapshotInProgress(lane.isSnapshotInProgress())
                .unsentBytes(lane.getUnsentBytes())
                .appliedOffset(lane.getAppliedOffset())
                .lagMillis(TimeUnit.NANOSECONDS.toMillis(lane.getLagNanos()))
                .catchUpMillis(lane.getCatchUpNanos() < 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(lane.getCatchUpNanos()))
                .cipher(lane.getCipher())
                .build();
    }

    private static HaStatus.LanePosition lanePosition(LanePosition position) {
        return HaStatus.LanePosition.builder()
                .lane(position.getLane())
                .epoch(position.getEpoch())
                .leadership(position.getLeadership())
                .offset(position.getOffset())
                .build();
    }

    private static HaStatus.DroppedFollower droppedFollower(DroppedFollower dropped) {
        return HaStatus.DroppedFollower.builder()
                .nodeId(dropped.getNodeId())
                .lane(dropped.getLane())
                .droppedAt(dropped.getDroppedAt())
                .heldOffUntil(dropped.getHeldOffUntil())
                .build();
    }

    private static HaStatus.Leader leader(LeaderStatus leader) {
        return HaStatus.Leader.builder()
                .leaderId(leader.getLeaderId())
                .address(leader.getAddress())
                .connected(leader.isConnected())
                .inSync(leader.isInSync())
                .cipher(leader.getCipher())
                .build();
    }
}
