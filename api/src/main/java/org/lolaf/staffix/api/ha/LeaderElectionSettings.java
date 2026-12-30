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
package org.lolaf.staffix.api.ha;

import lombok.Builder;
import lombok.Getter;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentSettings;

/**
 * Settings for a {@link LeaderElection}, resolved through the {@link org.lolaf.staffix.api.Factory} SPI, so the
 * election technology is chosen on the runtime classpath.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public abstract class LeaderElectionSettings implements ComponentSettings<LeaderElection> {

    /**
     * Names this instance in logs and metrics.
     */
    @Builder.Default
    private final String instanceId = DEFAULT_INSTANCE_ID;

    @SuppressWarnings("unchecked")
    @Override
    public LeaderElection instance(ObjectRegistry objects) {
        return (LeaderElection) ComponentSettings.getSpiInstance(this, LeaderElection.LeaderElectionFactory.class, objects);
    }
}
