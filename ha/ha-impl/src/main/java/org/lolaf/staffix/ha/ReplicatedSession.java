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

import lombok.AccessLevel;
import lombok.Getter;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.replicos.AckWait;
import org.lolaf.replicos.RegisteredStream;
import org.lolaf.replicos.StreamSettings;
import org.lolaf.replicos.StreamWriter;
import org.lolaf.replicos.spi.SnapshotSource;
import org.lolaf.replicos.spi.StreamReplicationMode;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * A replicated session as the leader knows it, and the stream replicating it.
 */
@Slf4j
@Getter
public final class ReplicatedSession {

    private final FixSessionId fixSessionId;
    private final FixSessionType fixSessionType;
    private final String streamName;
    /**
     * Replaced whole each time the session is built, so a reader on another thread never sees half of an update.
     * Shared with the stream's snapshots, which read the store it names.
     */
    @Getter(AccessLevel.NONE)
    private final AtomicReference<Config> config;
    private final RegisteredStream registered;
    /**
     * {@code SYNC} sends that went out without the followers' acks because they did not come in time.
     */
    private volatile long timedOutSends;
    /**
     * {@code SYNC} sends that went out without the followers' acks because no sync follower was in sync.
     */
    private volatile long noFollowerSends;
    /**
     * {@code SYNC} sends that went out without the followers' acks because fewer sync followers than the session's
     * quorum were in sync.
     */
    private volatile long notEnoughFollowersSends;
    private volatile long lastTimedOutNanos;
    private volatile long lastNotEnoughFollowersNanos;
    /**
     * Store events left out of the replication log, too long for it.
     */
    private volatile long unreplicatedEvents;
    private volatile long lastUnreplicatedNanos;
    /**
     * The last {@code SYNC} send went out without the followers' acks: a failover now may lose it.
     */
    private volatile boolean lastSendUnacknowledged;

    private ReplicatedSession(FixSessionId fixSessionId, FixSessionType fixSessionType, String streamName,
                              AtomicReference<Config> config, RegisteredStream registered) {
        this.fixSessionId = fixSessionId;
        this.fixSessionType = fixSessionType;
        this.streamName = streamName;
        this.config = config;
        this.registered = registered;
    }

    /**
     * @param registrar registers the session's stream, with the node in production
     */
    static ReplicatedSession register(Function<StreamSettings, RegisteredStream> registrar, FixSessionId fixSessionId,
                                      FixSessionType fixSessionType, Config config) {
        String streamName = new TypedSessionId(fixSessionType, fixSessionId.toString()).toStreamName();
        AtomicReference<Config> current = new AtomicReference<>(config);
        RegisteredStream registered = registrar.apply(StreamSettings.builder()
                .name(streamName)
                .replicationMode(config.getStreamReplicationMode())
                .storageIdentity(config.getStorageIdentity())
                .snapshotSource(() -> current.get().newSnapshotSource())
                .build());
        return new ReplicatedSession(fixSessionId, fixSessionType, streamName, current, registered);
    }

    /**
     * Takes the latest settings and store, and tells the followers when its mode or storage changed.
     */
    void update(Config updated) {
        config.set(updated);
        registered.reconfigure(updated.getStreamReplicationMode(), updated.getStorageIdentity());
    }

    public Config getConfig() {
        return config.get();
    }

    /**
     * False once built with replication mode {@code NONE}, until built with another.
     */
    public boolean isReplicated() {
        return getConfig().getReplicationMode() != ReplicationMode.NONE;
    }

    /**
     * From the session's thread only, after each {@code SYNC} send. Logs the change from acknowledged to not and back,
     * never each send.
     */
    void recordAck(StreamWriter.Ack ack) {
        boolean wasUnacknowledged = lastSendUnacknowledged;
        if (ack == StreamWriter.Ack.ACKED) {
            if (wasUnacknowledged) {
                lastSendUnacknowledged = false;
                log.info("FIX session {} {} sends are acknowledged by the followers again", fixSessionType, fixSessionId);
            }
            return;
        }
        if (ack == StreamWriter.Ack.TIMED_OUT) {
            lastTimedOutNanos = System.nanoTime();
            timedOutSends++;
        } else if (ack == StreamWriter.Ack.NOT_ENOUGH_FOLLOWERS) {
            lastNotEnoughFollowersNanos = System.nanoTime();
            notEnoughFollowersSends++;
        } else {
            noFollowerSends++;
        }
        if (!wasUnacknowledged) {
            lastSendUnacknowledged = true;
            log.warn("FIX session {} {} sends without the followers' acks: {}", fixSessionType, fixSessionId, ack);
        }
    }

    /**
     * From the session's thread only.
     */
    void recordUnreplicatedEvent() {
        lastUnreplicatedNanos = System.nanoTime();
        unreplicatedEvents++;
    }

    /**
     * {@code SYNC} sends that went out without the followers' acks, whatever the reason.
     */
    public long getUnacknowledgedSends() {
        return timedOutSends + noFollowerSends + notEnoughFollowersSends;
    }

    /**
     * What the session was last built with.
     */
    @Value
    public static class Config {

        ReplicationMode replicationMode;
        /**
         * What a {@code SYNC} send waits for, built once with the session; null when it waits for nothing.
         */
        @Nullable AckWait ackWait;
        boolean syncAckLatencyEnabled;
        UnencryptedMessageTypes unencryptedMessageTypes;
        @Nullable String storageIdentity;
        /**
         * The session's own store, which a snapshot reads off the session's thread.
         */
        SnapshotStore snapshotStore;

        StreamReplicationMode getStreamReplicationMode() {
            return StreamReplicationMode.from(replicationMode.getCode());
        }

        SnapshotSource newSnapshotSource() {
            return new FixSessionSnapshotSource(snapshotStore, unencryptedMessageTypes);
        }

        Config notReplicated() {
            return new Config(ReplicationMode.NONE, null, syncAckLatencyEnabled, unencryptedMessageTypes, storageIdentity,
                    snapshotStore);
        }

        static Config of(HaSessionSettings settings, FixSessionMessagesStore store) {
            return new Config(settings.getReplicationMode(), ackWaitOf(settings), settings.isSyncAckLatencyEnabled(),
                    UnencryptedMessageTypes.of(settings.getUnencryptedMessageTypes()), store.getStorageIdentity().orElse(null),
                    new SnapshotStore(store));
        }

        private static @Nullable AckWait ackWaitOf(HaSessionSettings settings) {
            if (!settings.getReplicationMode().isSync()) {
                return null;
            }
            return AckWait.of(StreamReplicationMode.from(settings.getReplicationMode().getCode()),
                    settings.getReplicationQuorum(), settings.getReplicationAckTimeout());
        }
    }
}
