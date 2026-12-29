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
package org.lolaf.staffix.spring.boot;

import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.application.factories.spring.SpringApplicationFactorySettings;
import org.lolaf.staffix.spring.boot.props.StaffixProperties;
import org.lolaf.staffix.spring.boot.spi.*;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;
import java.util.stream.Stream;

/**
 * Assembles the engine itself, gathering the stores, loggers, messages pipelines, alerts publishers, plugins, admin
 * APIs and high availability each integration module contributed through the SPI.
 *
 * <p>Which contributors are present is decided by what is on the classpath, which is how adding a module is all
 * it takes to make its store, logger or publisher nameable from configuration.
 */
@Configuration(proxyBeanMethods = false)
public class StaffixEngineConfiguration {

    /**
     * Names the bean that stops the engine as the context closes.
     */
    static final String MANAGED_FIX_ENGINE_BEAN = "staffixManagedFixEngine";

    @Bean(MANAGED_FIX_ENGINE_BEAN)
    public ManagedFixEngine managedFixEngine(StaffixProperties props,
                                             ApplicationContext ctx,
                                             SpringApplicationFactorySettings springApplicationFactorySettings,
                                             ObjectProvider<FixSessionsSettingsStoreSettingsContributor> sessionsSettingsStoreContributors,
                                             ObjectProvider<ComponentsStoreSettingsContributor> componentsStoreContributors,
                                             ObjectProvider<FixMessagesLoggerSettingsContributor> loggerContributors,
                                             ObjectProvider<FixMessagesStoreSettingsContributor> storeContributors,
                                             ObjectProvider<MessagesPipelineSettingsContributor> pipelineContributors,
                                             ObjectProvider<FixAlertsPublisherSettingsContributor> alertsPublisherContributors,
                                             ObjectProvider<FixSessionsPluginSettingsContributor> pluginContributors,
                                             ObjectProvider<AdminApiExporterSettingsContributor> adminContributors,
                                             ObjectProvider<HaSettingsContributor> haContributors,
                                             ObjectProvider<FixSessionSettingsPostProcessor> sessionSettingsPostProcessors,
                                             ObjectProvider<SslBundles> sslBundles) {

        FixEngineBuilder.FixEngineBuilderBuilder<?, ?> b = FixEngineBuilder.builder()
                .instanceId(props.getEngine().getInstanceId())
                .objectRegistry(new SpringObjectRegistry(ctx, sslBundles.getIfAvailable()));

        BeanRef.<ExecutorService>resolveOptional(ctx, props.getEngine().getDisconnectedSessionsExecutorBean(),
                        ExecutorService.class, "staffix.engine.disconnected-sessions-executor-bean")
                .ifPresent(b::disconnectedSessionsExecutor);

        onlyOne(adminContributors, AdminApiExporterSettingsContributor::order, AdminApiExporterSettingsContributor::contribute, "admin API")
                .ifPresent(b::adminApiExporter);
        onlyOne(haContributors, contributor -> 0, HaSettingsContributor::contribute, "high availability").ifPresent(b::highAvailability);

        b.fixApplicationFactory(springApplicationFactorySettings);

        List<FixSessionSettingsPostProcessor> postProcessors = ordered(sessionSettingsPostProcessors, FixSessionSettingsPostProcessor::order).toList();
        all(sessionsSettingsStoreContributors, FixSessionsSettingsStoreSettingsContributor::order, FixSessionsSettingsStoreSettingsContributor::contribute)
                .forEach(store -> b.fixSessionsSettingsStore(
                        postProcessors.isEmpty() ? store : new PostProcessingSessionsSettingsStore.Settings(store, postProcessors)));

        MemoryComponentsStoreSettings.MemoryComponentsStoreSettingsBuilder components = MemoryComponentsStoreSettings.builder()
                .configValueResolvers(SpringConfigValueResolvers.of(ctx, ctx.getEnvironment(), List.of()));
        all(storeContributors, FixMessagesStoreSettingsContributor::order, FixMessagesStoreSettingsContributor::contribute)
                .forEach(components::fixMessagesStore);
        all(loggerContributors, FixMessagesLoggerSettingsContributor::order, FixMessagesLoggerSettingsContributor::contribute)
                .forEach(components::fixMessagesLogger);
        all(pipelineContributors, contributor -> 0, MessagesPipelineSettingsContributor::contribute)
                .forEach(components::messagesPipeline);
        all(alertsPublisherContributors, FixAlertsPublisherSettingsContributor::order, FixAlertsPublisherSettingsContributor::contribute)
                .forEach(components::fixAlertsPublisher);
        all(pluginContributors, FixSessionsPluginSettingsContributor::order, FixSessionsPluginSettingsContributor::contribute)
                .forEach(components::fixSessionsPlugin);
        b.componentsStore(components.build());
        all(componentsStoreContributors, ComponentsStoreSettingsContributor::order, ComponentsStoreSettingsContributor::contribute)
                .forEach(b::componentsStore);

        return new ManagedFixEngine(b.build().instance().start(), Duration.ofSeconds(20));
    }

    private static <C> Stream<C> ordered(ObjectProvider<C> contributors, ToIntFunction<C> order) {
        return contributors.orderedStream().sorted(Comparator.comparingInt(order));
    }

    private static <C, S> Collection<S> all(ObjectProvider<C> contributors, ToIntFunction<C> order, BiConsumer<C, Map<String, S>> contribution) {
        Map<String, S> contributed = new LinkedHashMap<>();
        ordered(contributors, order).forEach(contributor -> contribution.accept(contributor, contributed));
        return contributed.values();
    }

    private static <C, S> Optional<S> onlyOne(ObjectProvider<C> contributors, ToIntFunction<C> order, BiConsumer<C, Consumer<S>> contribution, String name) {
        List<S> contributed = new ArrayList<>();
        ordered(contributors, order).forEach(contributor -> contribution.accept(contributor, contributed::add));
        if (contributed.size() > 1) {
            throw new IllegalStateException("Multiple " + name + " contributors registered (" + contributed.size()
                    + "); FixEngine accepts at most one. Disable all but one.");
        }
        return contributed.stream().findFirst();
    }

    @Bean
    public FixEngine fixEngine(ManagedFixEngine managed) {
        return managed.getEngine();
    }
}
