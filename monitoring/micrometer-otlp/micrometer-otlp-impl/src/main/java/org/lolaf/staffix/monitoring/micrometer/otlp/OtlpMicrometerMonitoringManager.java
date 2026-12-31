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
package org.lolaf.staffix.monitoring.micrometer.otlp;

import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.util.NamedThreadFactory;
import io.micrometer.registry.otlp.*;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.http.HttpSender;
import org.lolaf.staffix.api.http.HttpSenderFactory;
import org.lolaf.staffix.api.http.HttpSenderSettings;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.http.jdk.JdkHttpSender;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManager;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Publishes Micrometer metrics to an OpenTelemetry collector over OTLP, through this library's own HTTP clients
 * rather than a second HTTP stack.
 */
@Slf4j
public class OtlpMicrometerMonitoringManager extends MicrometerMonitoringManager {

    /**
     * What micrometer's OTLP sender writes, whatever the sender was configured with.
     */
    private static final String PROTOBUF_CONTENT_TYPE = "application/x-protobuf";

    private final OtlpMicrometerMonitoringManagerSettings settings;
    private final ObjectRegistry objects;
    private final HttpSenderFactory httpSenderFactory;
    private final OtlpConfig config;

    /**
     * The sender behind the registry, held so that it can be released when the registry stops.
     * Micrometer's own sender interface has no lifecycle, so nothing else would close it.
     */
    private MicrometerHttpSenderAdapter httpSender;

    public OtlpMicrometerMonitoringManager(OtlpMicrometerMonitoringManagerSettings settings, ObjectRegistry objects) {
        super(settings, objects);
        this.settings = settings;
        this.objects = objects;
        this.httpSenderFactory = objects.getOptional(settings.getHttpSenderFactory()).orElse(JdkHttpSender::new);
        this.config = objects.getOptional(settings.getOtlpConfig()).orElseGet(() -> configOf(settings));
    }

    private static OtlpConfig configOf(OtlpMicrometerMonitoringManagerSettings settings) {
        return new OtlpConfig() {
            @Override
            public String get(String key) {
                return null;
            }

            @Override
            public AggregationTemporality aggregationTemporality() {
                return settings.getAggregationTemporality();
            }

            @Override
            public HistogramFlavor histogramFlavor() {
                return settings.getHistogramFlavor();
            }

            @Override
            public Map<String, String> resourceAttributes() {
                if (settings.getResourceAttributes().isEmpty()) {
                    return OtlpConfig.DEFAULT.resourceAttributes();
                }
                return settings.getResourceAttributes();
            }

            @Override
            public Map<String, String> headers() {
                if (settings.getHeaders().isEmpty()) {
                    return OtlpConfig.DEFAULT.headers();
                }
                return settings.getHeaders();
            }

            @Override
            public String url() {
                String endpoint = settings.getOtlpEndpointUrl();
                if (!endpoint.endsWith("/v1/metrics")) {
                    endpoint += "/v1/metrics";
                }
                return endpoint;
            }

            @Override
            public TimeUnit baseTimeUnit() {
                return settings.getBaseTimeUnit();
            }

            @Override
            public Duration step() {
                return settings.getStep();
            }

        };
    }

    @Override
    protected MeterRegistry openMeterRegistry() {
        httpSender = newHttpSender();
        return OtlpMeterRegistry.builder(config)
                .clock(Clock.SYSTEM)
                .threadFactory(new NamedThreadFactory("otlp-metrics-publisher"))
                .metricsSender(new OtlpHttpMetricsSender(httpSender))
                .build();
    }

    /**
     * Closes the registry first, which pushes the last metrics, and only then the client behind it.
     */
    @Override
    protected void closeMeterRegistry(MeterRegistry registry) {
        try {
            registry.close();
        } finally {
            httpSender.close();
        }
    }

    @Override
    public Optional<String> test(Deadline deadline) throws IOException {
        // the registry adds these headers to each of its requests, and there is no registry here
        HttpSenderSettings testSettings = httpSenderSettings().within(deadline).toBuilder().headers(config.headers()).build();
        try (HttpSender tested = httpSenderFactory.newSender(testSettings, objects)) {
            tested.send(new byte[0], 0);
        }
        return Optional.of("The collector accepts metrics");
    }

    private HttpSenderSettings httpSenderSettings() {
        // The endpoint and the content type belong to the registry, not to whoever configured the
        // sender: it publishes protobuf, to the address the OTLP config names, and nowhere else.
        return settings.getHttpSenderSettings().toBuilder()
                .endpointUrl(config.url())
                .contentType(PROTOBUF_CONTENT_TYPE)
                .build();
    }

    private MicrometerHttpSenderAdapter newHttpSender() {
        HttpSenderSettings httpSenderSettings = httpSenderSettings();
        return new MicrometerHttpSenderAdapter(httpSenderFactory.newSender(httpSenderSettings, objects), httpSenderSettings);
    }

    public static class OtlpMicrometerMonitoringManagerFactoryImpl implements ComponentFactory<FixSessionsMonitoringManager, OtlpMicrometerMonitoringManagerSettings> {

        @Override
        public Class<OtlpMicrometerMonitoringManagerSettings> getSettingsClass() {
            return OtlpMicrometerMonitoringManagerSettings.class;
        }

        @Override
        public FixSessionsMonitoringManager newInstance(OtlpMicrometerMonitoringManagerSettings settings, ObjectRegistry objects) {
            return new OtlpMicrometerMonitoringManager(settings, objects);
        }
    }
}