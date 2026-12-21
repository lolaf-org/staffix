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
package org.lolaf.staffix.plugins.throttling.spring;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.plugins.async.AsyncFixSessionsPluginSettings;
import org.lolaf.staffix.plugins.async.spring.AsyncPluginAutoConfiguration;
import org.lolaf.staffix.plugins.async.spring.AsyncPluginContributor;
import org.lolaf.staffix.plugins.throttling.ThrottlingFixSessionsPluginSettings;
import org.lolaf.staffix.spring.boot.spi.FixSessionsPluginSettingsContributor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class TestThrottlingPluginAutoConfiguration {

    private static final String SAMPLED = "staffix.throttling-plugin.instances.sampled.";
    private static final String WRAPPED_KEY = "metrics";

    private final ApplicationContextRunner runner;
    private final FixSessionsPluginSettings<?> wrapped;

    TestThrottlingPluginAutoConfiguration() {
        this.runner = new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ThrottlingPluginAutoConfiguration.class));
        this.wrapped = mock(FixSessionsPluginSettings.class);
    }

    @Test
    void bindsEverySettingAndReplacesTheWrappedPlugin() {
        runner.withPropertyValues(SAMPLED + "wraps=" + WRAPPED_KEY,
                        SAMPLED + "max-received-messages=10",
                        SAMPLED + "max-sent-messages=20",
                        SAMPLED + "window=2s")
                .run(context -> {
                    Map<String, FixSessionsPluginSettings<?>> registry = contribute(context.getBean(ThrottlingPluginContributor.class));

                    assertThat(registry).containsOnlyKeys(WRAPPED_KEY);
                    ThrottlingFixSessionsPluginSettings settings = (ThrottlingFixSessionsPluginSettings) registry.get(WRAPPED_KEY);
                    assertThat(settings.getDelegateSettings()).isSameAs(wrapped);
                    assertThat(settings.getMaxReceivedMessages()).isEqualTo(10);
                    assertThat(settings.getMaxSentMessages()).isEqualTo(20);
                    assertThat(settings.getWindow()).isEqualTo(Duration.ofSeconds(2));
                });
    }

    @Test
    void keepsTheDefaultsOfWhatIsNotSet() {
        runner.withPropertyValues(SAMPLED + "wraps=" + WRAPPED_KEY)
                .run(context -> {
                    Map<String, FixSessionsPluginSettings<?>> registry = contribute(context.getBean(ThrottlingPluginContributor.class));

                    assertThat(registry.get(WRAPPED_KEY)).usingRecursiveComparison()
                            .isEqualTo(ThrottlingFixSessionsPluginSettings.builder().delegateSettings(wrapped).build());
                });
    }

    @Test
    void refusesAnInstanceThatWrapsNothing() {
        runner.withPropertyValues(SAMPLED + "max-sent-messages=20")
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(ThrottlingPluginContributor.class)))
                        .hasMessage(SAMPLED + "wraps is required"));
    }

    @Test
    void refusesToWrapAPluginNoModuleContributed() {
        runner.withPropertyValues(SAMPLED + "wraps=tracing")
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(ThrottlingPluginContributor.class)))
                        .hasMessage(SAMPLED + "wraps='tracing' does not reference any sessions plugin contributed by another module"));
    }

    @Test
    void runsAfterThePluginsItWraps() {
        FixSessionsPluginSettingsContributor simplePlugin = registry -> {
        };

        runner.run(context -> assertThat(context.getBean(ThrottlingPluginContributor.class).order()).isGreaterThan(simplePlugin.order()));
    }

    @Test
    void goesOutsideTheAsyncWrapperWhenBothWrapTheSamePlugin() {
        runner.withConfiguration(AutoConfigurations.of(AsyncPluginAutoConfiguration.class))
                .withPropertyValues(SAMPLED + "wraps=" + WRAPPED_KEY, "staffix.async-plugin.instances.queued.wraps=" + WRAPPED_KEY)
                .run(context -> {
                    Map<String, FixSessionsPluginSettings<?>> registry = new LinkedHashMap<>();
                    registry.put(WRAPPED_KEY, wrapped);
                    Stream.of(context.getBean(ThrottlingPluginContributor.class), context.getBean(AsyncPluginContributor.class))
                            .sorted(Comparator.comparingInt(FixSessionsPluginSettingsContributor::order))
                            .forEach(contributor -> contributor.contribute(registry));

                    ThrottlingFixSessionsPluginSettings throttling = (ThrottlingFixSessionsPluginSettings) registry.get(WRAPPED_KEY);
                    AsyncFixSessionsPluginSettings async = (AsyncFixSessionsPluginSettings) throttling.getDelegateSettings();
                    assertThat(async.getDelegateSettings()).isSameAs(wrapped);
                });
    }

    @Test
    void contributesNothingWhenStaffixIsDisabled() {
        runner.withPropertyValues("staffix.enabled=false", SAMPLED + "wraps=" + WRAPPED_KEY)
                .run(context -> assertThat(context).doesNotHaveBean(ThrottlingPluginContributor.class));
    }

    private Map<String, FixSessionsPluginSettings<?>> contribute(ThrottlingPluginContributor contributor) {
        Map<String, FixSessionsPluginSettings<?>> registry = new LinkedHashMap<>();
        registry.put(WRAPPED_KEY, wrapped);
        contributor.contribute(registry);
        return registry;
    }
}
