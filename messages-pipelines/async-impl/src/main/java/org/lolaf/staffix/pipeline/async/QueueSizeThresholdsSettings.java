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
package org.lolaf.staffix.pipeline.async;

import lombok.Builder;
import lombok.Getter;
import org.jspecify.annotations.NullMarked;
import org.lolaf.staffix.api.alerting.AlertLevel;
import org.lolaf.staffix.api.metadata.NotEmpty;
import org.lolaf.staffix.api.metadata.Positive;

import java.time.Duration;
import java.util.Map;

/**
 * The depths at which a queue's probe raises and clears its alert.
 */
@NullMarked
@Getter
@Builder(toBuilder = true)
public class QueueSizeThresholdsSettings {

    /**
     * The depth from which each level is raised; the highest level reached wins, and the alert clears below the lowest
     * threshold.
     */
    @NotEmpty
    @Builder.Default
    private Map<AlertLevel, Integer> thresholds = Map.of(AlertLevel.WARNING, 250, AlertLevel.MAJOR, 1000, AlertLevel.CRITICAL, 5000);

    /**
     * How often the depth is measured.
     */
    @Positive
    @Builder.Default
    private Duration evaluationInterval = Duration.ofSeconds(10);
}
