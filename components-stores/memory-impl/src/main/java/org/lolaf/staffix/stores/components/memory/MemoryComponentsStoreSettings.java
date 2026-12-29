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
package org.lolaf.staffix.stores.components.memory;

import lombok.Builder;
import lombok.Getter;
import lombok.Singular;
import org.jspecify.annotations.NullMarked;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;

import java.util.List;

/**
 * The components an application declares in code.
 */
@NullMarked
@Getter
@Builder(toBuilder = true)
public class MemoryComponentsStoreSettings implements ComponentsStoreSettings {

    /**
     * Names this store, when an engine has several.
     */
    @Builder.Default
    private final String instanceId = DEFAULT_INSTANCE_ID;
    /**
     * The message stores available to sessions. A list, because a session names the one it wants by instance id, which
     * lets one engine persist one counterparty to disk and another to memory. An engine needs at least one.
     */
    @Singular
    private final List<FixMessagesStoreSettings> fixMessagesStores;
    /**
     * The message loggers available to sessions, named the same way.
     */
    @Singular
    private final List<FixMessagesLoggerSettings> fixMessagesLoggers;
    /**
     * The messages pipelines available to sessions, named the same way. Without one named {@code default}, the sessions
     * naming none store and log on their own thread.
     */
    @Singular
    private final List<MessagesPipelineSettings> messagesPipelines;
    /**
     * The alerts publishers available to sessions, named the same way. Without any, alerts are evaluated but go nowhere.
     */
    @Singular
    private final List<FixAlertsPublisherSettings> fixAlertsPublishers;
    /**
     * The session plugins available to sessions, such as metrics, tracing and throttling, named the same way.
     */
    @Singular
    private final List<FixSessionsPluginSettings<?>> fixSessionsPlugins;
    /**
     * Resolve the placeholders of the component documents saved to this store while the engine runs. None uses the default
     * ones, which read system properties and environment variables.
     */
    @Singular
    private final List<ConfigValueResolver> configValueResolvers;
}
