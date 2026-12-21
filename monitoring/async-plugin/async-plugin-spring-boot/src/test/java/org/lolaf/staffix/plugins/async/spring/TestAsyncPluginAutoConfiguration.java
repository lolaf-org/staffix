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
package org.lolaf.staffix.plugins.async.spring;

import org.junit.jupiter.api.Test;
import org.lolaf.ringos.idling.BusySpinIdleStrategy;
import org.lolaf.ringos.idling.IdleStrategy;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.plugins.async.AsyncFixSessionsPluginSettings;
import org.lolaf.staffix.plugins.async.BackpressurePolicy;
import org.lolaf.staffix.spring.boot.spi.FixSessionsPluginSettingsContributor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class TestAsyncPluginAutoConfiguration {

    private static final String QUEUED = "staffix.async-plugin.instances.queued.";
    private static final String WRAPPED_KEY = "metrics";

    private final ApplicationContextRunner runner;
    private final FixSessionsPluginSettings<?> wrapped;
    private final Supplier<IdleStrategy> consumerIdleStrategy;
    private final Supplier<IdleStrategy> producerIdleStrategy;

    TestAsyncPluginAutoConfiguration() {
        this.runner = new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(AsyncPluginAutoConfiguration.class));
        this.wrapped = mock(FixSessionsPluginSettings.class);
        this.consumerIdleStrategy = BusySpinIdleStrategy::getInstance;
        this.producerIdleStrategy = BusySpinIdleStrategy::getInstance;
    }

    @Test
    void bindsEverySettingAndReplacesTheWrappedPlugin() {
        runner.withBean("consumerIdle", Supplier.class, () -> consumerIdleStrategy)
                .withBean("producerIdle", Supplier.class, () -> producerIdleStrategy)
                .withPropertyValues(QUEUED + "wraps=" + WRAPPED_KEY,
                        QUEUED + "consumer-thread-pool-size=3",
                        QUEUED + "queue-size=4096",
                        QUEUED + "backpressure-policy=BLOCK",
                        QUEUED + "consumer-idle-strategy-supplier-bean=consumerIdle",
                        QUEUED + "producer-idle-strategy-supplier-bean=producerIdle")
                .run(context -> {
                    Map<String, FixSessionsPluginSettings<?>> registry = contribute(context.getBean(AsyncPluginContributor.class));

                    assertThat(registry).containsOnlyKeys(WRAPPED_KEY);
                    AsyncFixSessionsPluginSettings settings = (AsyncFixSessionsPluginSettings) registry.get(WRAPPED_KEY);
                    assertThat(settings.getDelegateSettings()).isSameAs(wrapped);
                    assertThat(settings.getConsumerThreadPoolSize()).isEqualTo(3);
                    assertThat(settings.getQueueSize()).isEqualTo(4096);
                    assertThat(settings.getBackpressurePolicy()).isEqualTo(BackpressurePolicy.BLOCK);
                    assertThat(settings.getConsumerIdleStrategySupplier()).isSameAs(consumerIdleStrategy);
                    assertThat(settings.getProducerIdleStrategySupplier()).isSameAs(producerIdleStrategy);
                });
    }

    @Test
    void keepsTheDefaultsOfWhatIsNotSet() {
        runner.withPropertyValues(QUEUED + "wraps=" + WRAPPED_KEY)
                .run(context -> {
                    Map<String, FixSessionsPluginSettings<?>> registry = contribute(context.getBean(AsyncPluginContributor.class));

                    assertThat(registry.get(WRAPPED_KEY)).usingRecursiveComparison()
                            .ignoringFieldsOfTypes(Supplier.class)
                            .isEqualTo(AsyncFixSessionsPluginSettings.builder().delegateSettings(wrapped).build());
                });
    }

    @Test
    void refusesAnInstanceThatWrapsNothing() {
        runner.withPropertyValues(QUEUED + "queue-size=4096")
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(AsyncPluginContributor.class)))
                        .hasMessage(QUEUED + "wraps is required"));
    }

    @Test
    void refusesToWrapAPluginNoModuleContributed() {
        runner.withPropertyValues(QUEUED + "wraps=tracing")
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(AsyncPluginContributor.class)))
                        .hasMessage(QUEUED + "wraps='tracing' does not reference any sessions plugin contributed by another module"));
    }

    @Test
    void refusesAnIdleStrategyBeanThatDoesNotExist() {
        runner.withPropertyValues(QUEUED + "wraps=" + WRAPPED_KEY, QUEUED + "consumer-idle-strategy-supplier-bean=missing")
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(AsyncPluginContributor.class)))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageStartingWith(QUEUED + "consumer-idle-strategy-supplier-bean='missing' does not resolve to a bean"));
    }

    @Test
    void runsAfterThePluginsItWraps() {
        FixSessionsPluginSettingsContributor simplePlugin = registry -> {
        };

        runner.run(context -> assertThat(context.getBean(AsyncPluginContributor.class).order()).isGreaterThan(simplePlugin.order()));
    }

    @Test
    void contributesNothingWhenStaffixIsDisabled() {
        runner.withPropertyValues("staffix.enabled=false", QUEUED + "wraps=" + WRAPPED_KEY)
                .run(context -> assertThat(context).doesNotHaveBean(AsyncPluginContributor.class));
    }

    private Map<String, FixSessionsPluginSettings<?>> contribute(AsyncPluginContributor contributor) {
        Map<String, FixSessionsPluginSettings<?>> registry = new LinkedHashMap<>();
        registry.put(WRAPPED_KEY, wrapped);
        contributor.contribute(registry);
        return registry;
    }
}
