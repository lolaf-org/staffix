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

/**
 * Two components of the same simple class name, the first holding settings that share one too.
 */
public class TwinComponents {

    public static class First {

        @Value
        @Builder
        public static class TwinAlertsPublisherSettings implements FixAlertsPublisherSettings {

            @Builder.Default
            String instanceId = DEFAULT_INSTANCE_ID;
            Kafka.Settings kafka;
            Tls.Settings tls;
        }
    }

    public static class Second {

        @Value
        @Builder
        public static class TwinAlertsPublisherSettings implements FixAlertsPublisherSettings {

            @Builder.Default
            String instanceId = DEFAULT_INSTANCE_ID;
        }
    }

    public static class Kafka {

        @Value
        @Builder
        public static class Settings {
            String topic;
        }
    }

    public static class Tls {

        @Value
        @Builder
        public static class Settings {
            String certificate;
        }
    }

    public static class FirstFactory implements ComponentFactory<FixAlertsPublisher, First.TwinAlertsPublisherSettings> {

        @Override
        public Class<First.TwinAlertsPublisherSettings> getSettingsClass() {
            return First.TwinAlertsPublisherSettings.class;
        }

        @Override
        public FixAlertsPublisher newInstance(First.TwinAlertsPublisherSettings settings, ObjectRegistry objects) {
            throw new UnsupportedOperationException();
        }
    }

    public static class SecondFactory implements ComponentFactory<FixAlertsPublisher, Second.TwinAlertsPublisherSettings> {

        @Override
        public Class<Second.TwinAlertsPublisherSettings> getSettingsClass() {
            return Second.TwinAlertsPublisherSettings.class;
        }

        @Override
        public FixAlertsPublisher newInstance(Second.TwinAlertsPublisherSettings settings, ObjectRegistry objects) {
            throw new UnsupportedOperationException();
        }
    }
}
