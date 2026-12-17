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

import lombok.Value;
import org.lolaf.staffix.api.alerting.FixAlertsPublisher;
import org.lolaf.staffix.api.application.FixApplicationFactory;
import org.lolaf.staffix.api.ha.FixEngineHa;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.session.FixSessionRegistry;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.impl.pipeline.MessagesPipelines;
import org.lolaf.staffix.impl.session.UnderlyingResourceChecker;

import java.util.Collection;
import java.util.concurrent.ExecutorService;

/**
 * The store, logger, pipeline, application factory and plugins one session resolved to, gathered once when the session is
 * built.
 *
 * <p>Resolved up front rather than looked up per message: each is chosen by an instance id from the session's
 * settings, and that choice cannot change while the session runs.
 */
@Value
public class FixSessionRuntimeDependencies {

    String engineId;
    FixMessagesStore fixMessagesStore;
    FixMessagesStoreSettings fixMessagesStoreSettings;
    FixMessagesLogger fixMessagesLogger;
    FixMessagesLoggerSettings fixMessagesLoggerSettings;
    /**
     * What makes the session's pipeline, storing and logging on its own thread unless it named another.
     */
    MessagesPipelines messagesPipelines;
    FixAlertsPublisher fixAlertsPublisher;
    FixApplicationFactory fixApplicationFactory;
    Collection<FixSessionsPlugin<?>> fixSessionsPlugins;
    /**
     * The engine's registry, handed to the session so that {@code FixSession.getFixSessionRegistry()} can answer.
     */
    FixSessionRegistry fixSessionRegistry;
    /**
     * Runs the work of this session while it has no connection, standing in for the IO thread that owns it while it
     * has one. Shared with every other session of the engine.
     */
    ExecutorService disconnectedSessionsExecutor;
    /**
     * The engine's thread checking whether a failing store or logger is back. Shared with every other session.
     */
    UnderlyingResourceChecker underlyingResourceChecker;
    /**
     * The engine's high availability, or {@link NoHighAvailability} when it has none.
     */
    FixEngineHa fixEngineHa;

}