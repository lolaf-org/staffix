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

import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.session.FixSession.FixSessionType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.replicos.RegisteredStream;
import org.lolaf.replicos.StreamSettings;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * The engine's replicated FIX sessions, each registered once as a stream and kept for the life of the engine, across
 * the restarts that rebuild a session.
 */
public final class ReplicatedSessions {

    /**
     * By type first, as one id may be configured as an initiator and as an acceptor: two sessions.
     */
    private final Map<FixSessionType, Map<FixSessionId, ReplicatedSession>> byTypeAndId;
    private final List<ReplicatedSession> sessions;
    private final Function<StreamSettings, RegisteredStream> registrar;

    /**
     * @param registrar registers a session's stream, with the node in production
     */
    public ReplicatedSessions(Function<StreamSettings, RegisteredStream> registrar) {
        this.byTypeAndId = new EnumMap<>(FixSessionType.class);
        this.sessions = new CopyOnWriteArrayList<>();
        this.registrar = registrar;
        for (FixSessionType fixSessionType : FixSessionType.values()) {
            byTypeAndId.put(fixSessionType, new HashMap<>());
        }
    }

    /**
     * Registers a session as it is built, or takes the latest settings and store of one already known.
     */
    synchronized ReplicatedSession register(FixSessionSettings settings, FixSessionMessagesStore store) {
        ReplicatedSession.Config config = ReplicatedSession.Config.of(settings.getHighAvailability(), store);
        Map<FixSessionId, ReplicatedSession> byId = byTypeAndId.get(settings.getFixSessionType());
        ReplicatedSession known = byId.get(settings.getFixSessionId());
        if (known != null) {
            known.update(config);
            return known;
        }
        ReplicatedSession added = ReplicatedSession.register(registrar, settings.getFixSessionId(),
                settings.getFixSessionType(), config);
        byId.put(settings.getFixSessionId(), added);
        sessions.add(added);
        return added;
    }

    /**
     * Null for a session not built yet. Any thread.
     */
    synchronized @Nullable ReplicatedSession find(FixSessionId fixSessionId, FixSessionType fixSessionType) {
        return byTypeAndId.get(fixSessionType).get(fixSessionId);
    }

    /**
     * The FIX sessions, in registration order.
     */
    public List<ReplicatedSession> all() {
        return sessions;
    }
}
