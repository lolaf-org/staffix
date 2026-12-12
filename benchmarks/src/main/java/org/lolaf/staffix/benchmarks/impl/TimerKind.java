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
package org.lolaf.staffix.benchmarks.impl;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManagerSettings.TimerSettings;

/**
 * What the engine's timers keep of each recording, which is most of what a recording costs.
 */
@Getter
@RequiredArgsConstructor
public enum TimerKind {

    /**
     * The default timer settings. Over OTLP they publish buckets only: Micrometer ignores the local percentiles of a
     * timer that publishes buckets.
     */
    BUCKETS(TimerSettings.builder().build()),
    /**
     * Percentiles computed in the engine's JVM, and no bucket published.
     */
    PERCENTILES(TimerSettings.builder().publishPercentileHistogram(false).build());

    private final TimerSettings settings;
}
