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
package org.lolaf.staffix.tracing.otlp.spring;

import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.lolaf.staffix.tracing.otlp.BatchSpanProcessorCustomizer;
import org.lolaf.staffix.tracing.otlp.GrpcSpanExporterCustomizer;
import org.lolaf.staffix.tracing.otlp.HttpSpanExporterCustomizer;
import org.lolaf.staffix.tracing.otlp.OtelTracingSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.spring.boot.spi.BeanRef;
import org.lolaf.staffix.spring.boot.spi.FixSessionsPluginSettingsContributor;
import org.lolaf.staffix.tracing.otlp.TracerProviderCustomizer;

import java.util.Map;
import java.util.concurrent.ExecutorService;

/**
 * Contributes OpenTelemetry tracing's settings to the engine being built, so a session can name it in
 * configuration rather than the application wiring it.
 */
public class OtelTracingContributor implements FixSessionsPluginSettingsContributor {

    private final OtelTracingProps props;

    public OtelTracingContributor(OtelTracingProps props) {
        this.props = props;
    }

    @Override
    public void contribute(Map<String, FixSessionsPluginSettings<?>> registry) {
        if (props.getInstances().isEmpty()) {
            return;
        }
        props.getInstances().forEach((instanceId, ip) -> {
            OtelTracingSettings.OtelTracingSettingsBuilder b = OtelTracingSettings.builder()
                    .instanceId(instanceId);
            if (ip.getOtlpEndpointUrl() != null) b.otlpEndpointUrl(ip.getOtlpEndpointUrl());
            if (ip.getOtlpEndpointType() != null) b.otlpEndpointType(ip.getOtlpEndpointType());
            ip.getHeaders().forEach(b::header);
            ip.getResourceAttributes().forEach(b::resourceAttribute);
            if (ip.getW3cTracePropagationEnabled() != null)
                b.w3cTracePropagationEnabled(ip.getW3cTracePropagationEnabled());
            if (ip.getW3cTraceFieldCode() != null) b.w3cTraceFieldCode(ip.getW3cTraceFieldCode());

            BeanRef.optional(ip.getGrpcSpanExporterCustomizerBean(), GrpcSpanExporterCustomizer.class).ifPresent(b::grpcSpanExporterCustomizer);
            BeanRef.optional(ip.getHttpSpanExporterCustomizerBean(), HttpSpanExporterCustomizer.class).ifPresent(b::httpSpanExporterCustomizer);
            BeanRef.optional(ip.getBatchSpanProcessorCustomizerBean(), BatchSpanProcessorCustomizer.class).ifPresent(b::batchSpanProcessorCustomizer);
            BeanRef.optional(ip.getSdkTracerProviderCustomizerBean(), TracerProviderCustomizer.class).ifPresent(b::sdkTracerProviderCustomizer);
            BeanRef.optional(ip.getSamplerBean(), Sampler.class).ifPresent(b::sampler);
            BeanRef.optional(ip.getExecutorServiceBean(), ExecutorService.class).ifPresent(b::executorService);

            if (registry.putIfAbsent(instanceId, b.build()) != null) {
                throw new IllegalStateException("staffix.tracing.otel.instances." + instanceId
                        + " collides with another sessions plugin contributor for the same key");
            }
        });
    }
}
