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
package org.lolaf.staffix.stores.sessions.memory.spring;

import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings;
import org.lolaf.staffix.settings.constraints.ObjectMerger;
import org.lolaf.staffix.spring.boot.spi.Contributions;
import org.lolaf.staffix.spring.boot.spi.FixSessionsSettingsStoreSettingsContributor;
import org.lolaf.staffix.stores.sessions.memory.FixSessionSettingsDefaults;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Contributes the in-memory session settings store's settings to the engine being built, so a session can name it in
 * configuration rather than the application wiring it.
 */
public class MemorySessionsSettingsStoreContributor implements FixSessionsSettingsStoreSettingsContributor {

    private static final String PREFIX = "staffix.sessions-settings-stores-memory.instances.";

    private final MemorySessionsSettingsStoreProps props;
    private final ConfigurableListableBeanFactory beans;

    public MemorySessionsSettingsStoreContributor(MemorySessionsSettingsStoreProps props, ConfigurableListableBeanFactory beans) {
        this.props = props;
        this.beans = beans;
    }

    @Override
    public void contribute(Map<String, FixSessionsSettingsStoreSettings> registry) {
        props.getInstances().forEach((mapKey, ip) -> {
            MemorySessionsSettingsStoreSettings.MemorySessionsSettingsStoreSettingsBuilder builder =
                    MemorySessionsSettingsStoreSettings.builder().instanceId(mapKey);
            List<FixSessionSettings> sessions = ip.getSessions().stream().map(session -> toSettings(session, ip.getDefaults())).collect(Collectors.toList());
            builder.fixSessionSettings(sessions);
            if (ip.getDefaults() != null) {
                String beanName = PREFIX + mapKey + ".defaults";
                beans.registerSingleton(beanName, new DeclaredSessionDefaults(ip.getDefaults(), sessions));
                builder.defaultFixSessionSettings(ObjectRef.of(beanName, FixSessionSettingsDefaults.class));
            }
            Contributions.add(registry, mapKey, builder.build(), PREFIX + mapKey);
        });
    }

    private static FixSessionSettings toSettings(FixSessionSettingsProps session, FixSessionSettingsProps defaults) {
        return FixSessionSettingsMapper.toSettings(defaults == null ? session : ObjectMerger.merge(defaults, session));
    }
}
