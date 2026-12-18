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
package org.lolaf.staffix.impl.pipeline;

import org.lolaf.staffix.api.Factory;
import org.lolaf.staffix.api.InstanceIdSupplier;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;

/**
 * Makes the pipelines of the sessions that chose it, and holds what they share, such as threads. Started before any
 * session and stopped after them all, while the stores and the loggers still run.
 */
public interface MessagesPipelines extends Startable<MessagesPipelines>, InstanceIdSupplier {

    /**
     * Makes a session's pipeline, not started. Called each time the session is built.
     *
     * @param context what the session gives its pipeline to work with
     * @throws IllegalArgumentException if this pipeline cannot serve that session
     */
    MessagesPipeline newPipeline(MessagesPipelineContext context);

    /**
     * Makes a session's store on its own, not started, for writing to it while the session does not run. It goes through
     * the same queue as the session's writes, if any, so that those still pending reach the store first. Nothing is
     * logged.
     *
     * @param fixSessionId  the session
     * @param store         the session's store as its module made it
     * @param storeSettings the settings of that store
     * @param probes        the probes of that store, where this adds its own
     */
    default FixSessionMessagesStore newStore(FixSessionId fixSessionId, FixSessionMessagesStore store,
                                             FixMessagesStoreSettings storeSettings, Probes probes) {
        return store;
    }

    /**
     * Makes the pipelines these settings describe.
     *
     * @param settings the settings, whose module must be on the classpath
     * @throws IllegalStateException if no module on the classpath serves these settings
     */
    @SuppressWarnings("unchecked")
    static MessagesPipelines of(MessagesPipelineSettings settings) {
        return (MessagesPipelines) InstanceProvider.getSpiInstance(settings, MessagesPipelinesFactory.class);
    }

    /**
     * The service provider that makes the pipelines from their settings class; see {@link Factory}.
     *
     * @param <S> the settings class it serves
     */
    interface MessagesPipelinesFactory<S extends MessagesPipelineSettings> extends Factory<MessagesPipelines, S> {
    }
}
