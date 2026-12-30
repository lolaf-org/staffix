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
package org.lolaf.staffix.components.document;

import lombok.Builder;
import lombok.Value;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.FixAlertsPublisher;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.components.ComponentFactory;

import java.net.InetAddress;
import java.util.TimeZone;

/**
 * A component of an application built without the metadata plugin.
 */
@Value
@Builder
public class UndescribedAlertsPublisherSettings implements FixAlertsPublisherSettings {

    @Builder.Default
    String instanceId = DEFAULT_INSTANCE_ID;
    TimeZone reportsTimeZone;
    InetAddress relay;

    public static class Factory implements ComponentFactory<FixAlertsPublisher, UndescribedAlertsPublisherSettings> {

        @Override
        public Class<UndescribedAlertsPublisherSettings> getSettingsClass() {
            return UndescribedAlertsPublisherSettings.class;
        }

        @Override
        public FixAlertsPublisher newInstance(UndescribedAlertsPublisherSettings settings, ObjectRegistry objects) {
            throw new UnsupportedOperationException();
        }
    }
}
