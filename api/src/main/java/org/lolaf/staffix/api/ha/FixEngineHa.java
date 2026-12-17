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
package org.lolaf.staffix.api.ha;

import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.Factory;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.monitoring.FixEngineMonitoringContext;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.time.Clock;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * An engine's high availability: everything the engine calls to replicate its sessions and to follow the leader
 * election. Started and stopped with the engine.
 */
public interface FixEngineHa extends Startable<FixEngineHa>, HaAdmin {

    /**
     * The replication of a session, which its pipeline hands each write once stored. Called each time the session is
     * built, which a restart repeats, and only for a session whose
     * {@link FixSessionSettings.HaSessionSettings#getReplicationMode()} is not
     * {@link FixSessionSettings.HaSessionSettings.ReplicationMode#NONE NONE}: replication costs the others nothing.
     *
     * @param settings the session's settings
     * @param store    the session's store, which the replication only reads, for its followers' snapshots; it reports a
     *                 storage failure rather than throwing it, so the replication goes on while the storage is down
     * @param probes   the session's probes, which the replication adds its own to
     */
    SessionReplication replication(FixSessionSettings settings, FixSessionMessagesStore store, Probes probes);

    /**
     * Called in place of {@link #replication} each time a session whose replication mode is
     * {@link FixSessionSettings.HaSessionSettings.ReplicationMode#NONE NONE} is built, so one replicated until its
     * settings changed stops being. Once per build, never per message.
     */
    void onSessionNotReplicated(FixSessionSettings settings);

    /**
     * Called before an admin change to a session settings store: a replicated store is changed through the leader only,
     * or the leader's next list would overwrite the change.
     *
     * @throws IllegalStateException if this node may not change the store
     */
    default void requireSettingsStoreWritable(FixSessionsSettingsStore store) {
        // writable unless the implementation replicates it
    }

    /**
     * Called once by the engine, before {@link #start()}.
     */
    void bind(EngineAccess engine);

    /**
     * What the engine lends its high availability: a follower replays the leader's writes into its sessions' stores
     * while the sessions themselves are not running.
     */
    interface EngineAccess {

        /**
         * The settings of every session the engine manages now.
         */
        List<FixSessionSettings> getFixSessionsSettings();

        /**
         * Every session settings store of the engine, started.
         */
        List<FixSessionsSettingsStore> getFixSessionsSettingsStores();

        /**
         * Adds the session to the store, or makes it the given settings, placeholders included.
         *
         * @throws IllegalArgumentException if the engine refuses the settings, as it would an admin change
         */
        void applySessionSettings(String storeInstanceId, FixSessionSettings settings);

        /**
         * Removes the session from the store, if it holds it.
         *
         * @param storeInstanceId the store to remove it from
         * @param settings        the session to remove, found by its id and type
         */
        void removeSessionSettings(String storeInstanceId, FixSessionSettings settings);

        /**
         * Applies what the store's backing source now holds.
         */
        void reloadSessionSettings(String storeInstanceId);

        /**
         * Visits what {@link #getFixSessionsSettings()} lists without copying it. Sessions cannot be added or changed
         * while {@code action} runs, so it must be short.
         */
        default void forEachFixSessionSettings(Consumer<FixSessionSettings> action) {
            getFixSessionsSettings().forEach(action);
        }

        /**
         * The engine's time, which the high availability reads too, so a test that controls one controls both.
         */
        Clock getClock();

        /**
         * The store the session would use, behind its messages pipeline, opened outside any session and not started,
         * its probes evaluated while it runs. The caller starts it, and stops it before the session starts, so the
         * session never shares its store with a replica.
         */
        FixSessionMessagesStore openStore(FixSessionSettings settings);

        /**
         * The engine meters of the engine's session plugin with that instance id, which must be a
         * {@link org.lolaf.staffix.api.monitoring.FixEngineMonitoringManager}.
         *
         * @throws IllegalArgumentException when the engine has no such plugin
         */
        FixEngineMonitoringContext monitoring(String monitoringInstanceId);

        /**
         * The probes of the component, a {@link org.lolaf.staffix.api.ComponentProbeScope}, evaluated by the engine
         * and published to its alerts publisher of that instance id. Asked again for the same component, returns the
         * same probes, with the publisher and activity of the first call.
         *
         * @param active whether the component is active, for its probes run only while active
         * @throws IllegalArgumentException when the engine has no such alerts publisher
         */
        Probes probes(String component, String alertsPublisherInstanceId, BooleanSupplier active);

        /**
         * Runs the sessions: the initiators and acceptors the application started connect and bind. An engine with
         * high availability starts without them, so a follower never builds a session; call this once this node leads
         * and the replica's stores are closed.
         */
        void activate();

        /**
         * Drops every session at once, without a Logout, and closes their stores, for a node that no longer leads.
         * The initiators and acceptors stay started for the next {@link #activate()}.
         */
        void deactivate();

        /**
         * {@link #deactivate()} for a node handing leadership over while it still leads: logs every session out, as
         * a clean engine stop does, waiting for each until {@code deadline}, so its counterparty sees an orderly
         * Logout. The Logouts are written to the stores, so they are replicated like any write.
         */
        void deactivateWithLogout(Deadline deadline);
    }

    /**
     * One session's replication. Its writes come from the session's thread, one at a time, each once the session's
     * store has it, so that a snapshot reading the store covers what the replication has not sent yet.
     */
    interface SessionReplication {

        /**
         * The session's store started, before the session writes.
         *
         * @param store the store as the session writes to it, so that a sequence number moved here is replicated too
         */
        void onStarted(FixSessionMessagesStore store);

        /**
         * A message sent, once stored.
         *
         * @param messageType    its type, which tells the replication whether to encrypt it without reading it; null
         *                       for none, which is then encrypted
         * @param outgoingSeqNum its MsgSeqNum(34)
         * @param message        the message, left as given
         */
        void messageStored(@Nullable MessageType messageType, long outgoingSeqNum, ByteBuffer message);

        /**
         * The sequence number expected next from the peer, once stored.
         *
         * @param nextIncomingSeqNum that MsgSeqNum(34)
         */
        void nextIncomingSeqNumStored(long nextIncomingSeqNum);

        /**
         * The sequence number the next message goes out with, once stored without a message.
         *
         * @param nextOutgoingSeqNum that MsgSeqNum(34)
         */
        void nextOutgoingSeqNumStored(long nextOutgoingSeqNum);

        /**
         * Both sequence numbers set back to 1, once stored.
         */
        void resetStored();

        /**
         * Called by a {@link FixSessionSettings.HaSessionSettings.ReplicationMode#isSync() SYNC} session before a
         * message goes out. Returns when the follower has every write replicated so far, when
         * {@link FixSessionSettings.HaSessionSettings#getReplicationAckTimeout()} runs out, or at once while no follower
         * is in sync, so that a lost follower never stops the session sending.
         */
        void awaitReplicated();

        /**
         * Called each time the session starts, unless it has no monitoring.
         *
         * @param meters the session's meters, tagged with it
         */
        void onSessionMeters(FixSessionsMonitoringContext meters);

        /**
         * The session stops: nothing is replicated after, until it is built again.
         */
        void stop();
    }

    /**
     * The service provider that builds an engine's high availability from its settings class; see {@link Factory}.
     *
     * @param <S> the settings class it serves
     */
    interface FixEngineHaFactory<S> extends Factory<FixEngineHa, S> {
    }
}
