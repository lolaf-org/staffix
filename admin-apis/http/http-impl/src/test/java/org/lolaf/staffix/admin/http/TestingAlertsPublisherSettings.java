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
package org.lolaf.staffix.admin.http;

import lombok.Builder;
import lombok.Singular;
import lombok.SneakyThrows;
import lombok.Value;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.FixAlertsPublisher;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.Secret;

import java.net.ConnectException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A component of an application, with secrets it declares and others only their name tells.
 */
@Value
@Builder
public class TestingAlertsPublisherSettings implements FixAlertsPublisherSettings {

    static final String UNREACHABLE_URL = "http://unreachable";

    @Builder.Default
    String instanceId = DEFAULT_INSTANCE_ID;
    String url;
    @Secret
    String signature;
    String proxyPassword;
    @Singular
    Map<String, String> headers;
    @Singular
    Map<String, String> options;
    @Builder.Default
    @Positive
    Duration timeout = Duration.ofSeconds(5);

    public static class Factory implements ComponentFactory<FixAlertsPublisher, TestingAlertsPublisherSettings> {

        @Override
        public Class<TestingAlertsPublisherSettings> getSettingsClass() {
            return TestingAlertsPublisherSettings.class;
        }

        @Override
        public FixAlertsPublisher newInstance(TestingAlertsPublisherSettings settings, ObjectRegistry objects) {
            FixAlertsPublisher publisher = mock(FixAlertsPublisher.class);
            when(publisher.getInstanceId()).thenReturn(settings.getInstanceId());
            answerTest(publisher, settings);
            return publisher;
        }

        @SneakyThrows
        private static void answerTest(FixAlertsPublisher publisher, TestingAlertsPublisherSettings settings) {
            if (UNREACHABLE_URL.equals(settings.getUrl())) {
                when(publisher.test(any())).thenThrow(new ConnectException("refused"));
            } else {
                when(publisher.test(any())).thenReturn(Optional.ofNullable(settings.getUrl()).map(url -> url + " answers"));
            }
        }
    }
}
