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
package org.lolaf.staffix.monitoring.micrometer.otlp.spring;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManagerSettings;
import org.lolaf.staffix.monitoring.micrometer.otlp.OtlpMicrometerMonitoringManagerSettings;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TestOtlpMicrometerMonitoringAutoConfiguration {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OtlpMicrometerMonitoringAutoConfiguration.class));

    @Test
    void bindsTheRttAndClockOffsetMeters() {
        runner.withPropertyValues("staffix.monitoring.otlp.instances.METRICS.rtt-latency-enabled=true",
                        "staffix.monitoring.otlp.instances.METRICS.clock-offset-enabled=true")
                .run(context -> {
                    OtlpMicrometerMonitoringManagerSettings settings = contribute(context.getBean(OtlpMicrometerMonitoringContributor.class));

                    assertThat(settings.isRttLatencyEnabled()).isTrue();
                    assertThat(settings.isClockOffsetEnabled()).isTrue();
                });
    }

    @Test
    void leavesTheRttAndClockOffsetMetersOffByDefault() {
        runner.withPropertyValues("staffix.monitoring.otlp.instances.METRICS.read-latency-enabled=true")
                .run(context -> {
                    OtlpMicrometerMonitoringManagerSettings settings = contribute(context.getBean(OtlpMicrometerMonitoringContributor.class));

                    assertThat(settings.isRttLatencyEnabled()).isFalse();
                    assertThat(settings.isClockOffsetEnabled()).isFalse();
                });
    }

    @Test
    void keepsTheRttTimerDefaultsASettingLeavesUnset() {
        runner.withPropertyValues("staffix.monitoring.otlp.instances.METRICS.rtt-timer.publish-percentile-histogram=true")
                .run(context -> {
                    OtlpMicrometerMonitoringManagerSettings settings = contribute(context.getBean(OtlpMicrometerMonitoringContributor.class));

                    assertThat(settings.getRttTimerSettings().isPublishPercentileHistogram()).isTrue();
                    assertThat(settings.getRttTimerSettings().getMaxExpectedValue()).isEqualTo(Duration.ofSeconds(2));
                });
    }

    @Test
    void usesTheRttTimerDefaultsWithoutRttTimerSettings() {
        runner.withPropertyValues("staffix.monitoring.otlp.instances.METRICS.rtt-latency-enabled=true")
                .run(context -> {
                    OtlpMicrometerMonitoringManagerSettings settings = contribute(context.getBean(OtlpMicrometerMonitoringContributor.class));

                    assertThat(settings.getRttTimerSettings()).isSameAs(MicrometerMonitoringManagerSettings.DEFAULT_RTT_TIMER_SETTINGS);
                });
    }

    private static OtlpMicrometerMonitoringManagerSettings contribute(OtlpMicrometerMonitoringContributor contributor) {
        Map<String, FixSessionsPluginSettings<?>> registry = new HashMap<>();
        contributor.contribute(registry);
        return (OtlpMicrometerMonitoringManagerSettings) registry.get("METRICS");
    }
}
