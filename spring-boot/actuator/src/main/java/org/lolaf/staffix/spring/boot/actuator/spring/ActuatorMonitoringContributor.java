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
package org.lolaf.staffix.spring.boot.actuator.spring;

import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.spring.boot.actuator.ActuatorMonitoringManagerSettings;
import org.lolaf.staffix.spring.boot.actuator.ActuatorSessionsRegistry;
import org.lolaf.staffix.spring.boot.spi.FixSessionsPluginSettingsContributor;

import java.util.Map;

/**
 * Contributes the Actuator monitoring plugin's settings to the engine being built.
 */
public class ActuatorMonitoringContributor implements FixSessionsPluginSettingsContributor {

    private final ActuatorMonitoringProps props;
    private final ObjectRef<ActuatorSessionsRegistry> registry;

    public ActuatorMonitoringContributor(ActuatorMonitoringProps props, ObjectRef<ActuatorSessionsRegistry> registry) {
        this.props = props;
        this.registry = registry;
    }

    @Override
    public void contribute(Map<String, FixSessionsPluginSettings<?>> registryMap) {
        if (!props.isEnabled()) {
            return;
        }
        ActuatorMonitoringManagerSettings settings = ActuatorMonitoringManagerSettings.builder()
                .instanceId(props.getInstanceId())
                .registry(registry)
                .build();
        if (registryMap.putIfAbsent(props.getInstanceId(), settings) != null) {
            throw new IllegalStateException("staffix.actuator.instance-id=" + props.getInstanceId()
                    + " collides with another sessions plugin contributor for the same key");
        }
    }
}
