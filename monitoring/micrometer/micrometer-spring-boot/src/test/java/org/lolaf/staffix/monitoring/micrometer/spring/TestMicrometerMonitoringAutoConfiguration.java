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
package org.lolaf.staffix.monitoring.micrometer.spring;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManagerSettings;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestMicrometerMonitoringAutoConfiguration {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MicrometerMonitoringAutoConfiguration.class))
            .withBean("meters", MeterRegistry.class, SimpleMeterRegistry::new);

    @Test
    void bindsTheRttAndClockOffsetMeters() {
        runner.withPropertyValues("staffix.monitoring.instances.METRICS.rtt-latency-enabled=true",
                        "staffix.monitoring.instances.METRICS.clock-offset-enabled=true")
                .run(context -> {
                    MicrometerMonitoringManagerSettings settings = contribute(context.getBean(MicrometerMonitoringContributor.class));

                    assertThat(settings.isRttLatencyEnabled()).isTrue();
                    assertThat(settings.isClockOffsetEnabled()).isTrue();
                });
    }

    @Test
    void leavesTheRttAndClockOffsetMetersOffByDefault() {
        runner.withPropertyValues("staffix.monitoring.instances.METRICS.read-latency-enabled=true")
                .run(context -> {
                    MicrometerMonitoringManagerSettings settings = contribute(context.getBean(MicrometerMonitoringContributor.class));

                    assertThat(settings.isRttLatencyEnabled()).isFalse();
                    assertThat(settings.isClockOffsetEnabled()).isFalse();
                });
    }

    @Test
    void keepsTheRttTimerDefaultsASettingLeavesUnset() {
        runner.withPropertyValues("staffix.monitoring.instances.METRICS.rtt-timer.publish-percentile-histogram=true")
                .run(context -> {
                    MicrometerMonitoringManagerSettings settings = contribute(context.getBean(MicrometerMonitoringContributor.class));

                    assertThat(settings.getRttTimerSettings().isPublishPercentileHistogram()).isTrue();
                    assertThat(settings.getRttTimerSettings().getMaxExpectedValue()).isEqualTo(Duration.ofSeconds(2));
                });
    }

    @Test
    void usesTheRttTimerDefaultsWithoutRttTimerSettings() {
        runner.withPropertyValues("staffix.monitoring.instances.METRICS.rtt-latency-enabled=true")
                .run(context -> {
                    MicrometerMonitoringManagerSettings settings = contribute(context.getBean(MicrometerMonitoringContributor.class));

                    assertThat(settings.getRttTimerSettings()).isSameAs(MicrometerMonitoringManagerSettings.DEFAULT_RTT_TIMER_SETTINGS);
                });
    }

    @Test
    void bindsATimerSettingKeyedByMsgType() {
        runner.withPropertyValues("staffix.monitoring.instances.METRICS.built-in-timer-settings.[D].max-expected-value=1s")
                .run(context -> {
                    MicrometerMonitoringManagerSettings settings = contribute(context.getBean(MicrometerMonitoringContributor.class));

                    assertThat(settings.getBuiltInTimerSettings().entrySet()).singleElement().satisfies(entry -> {
                        assertThat(entry.getKey()).isEqualTo("D");
                        assertThat(entry.getValue().getMaxExpectedValue()).isEqualTo(Duration.ofSeconds(1));
                    });
                });
    }

    @Test
    void namesTheOnlyMeterRegistryUnlessToldWhichOne() {
        runner.withPropertyValues("staffix.monitoring.instances.METRICS.read-latency-enabled=true")
                .run(context -> assertThat(contribute(context.getBean(MicrometerMonitoringContributor.class)).getMeterRegistry())
                        .isEqualTo(ObjectRef.of("meters", MeterRegistry.class)));
        runner.withPropertyValues("staffix.monitoring.instances.METRICS.read-latency-enabled=true", "staffix.monitoring.meter-registry-bean=other")
                .run(context -> assertThat(contribute(context.getBean(MicrometerMonitoringContributor.class)).getMeterRegistry())
                        .isEqualTo(ObjectRef.of("other", MeterRegistry.class)));
    }

    @Test
    void refusesToGuessBetweenSeveralMeterRegistriesOrToGoWithoutOne() {
        String enabled = "staffix.monitoring.instances.METRICS.read-latency-enabled=true";
        runner.withPropertyValues(enabled).withBean("others", MeterRegistry.class, SimpleMeterRegistry::new)
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(MicrometerMonitoringContributor.class)))
                        .isInstanceOf(NoUniqueBeanDefinitionException.class));
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(MicrometerMonitoringAutoConfiguration.class))
                .withPropertyValues(enabled)
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(MicrometerMonitoringContributor.class)))
                        .hasMessageContaining("no MeterRegistry bean was found"));
    }

    private static MicrometerMonitoringManagerSettings contribute(MicrometerMonitoringContributor contributor) {
        Map<String, FixSessionsPluginSettings<?>> registry = new HashMap<>();
        contributor.contribute(registry);
        return (MicrometerMonitoringManagerSettings) registry.get("METRICS");
    }
}
