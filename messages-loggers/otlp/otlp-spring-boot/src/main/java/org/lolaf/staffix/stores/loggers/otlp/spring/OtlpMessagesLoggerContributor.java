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
package org.lolaf.staffix.stores.loggers.otlp.spring;

import org.lolaf.staffix.api.executor.IdleStrategyFactory;
import org.lolaf.staffix.api.grpc.GrpcSenderFactory;
import org.lolaf.staffix.api.grpc.GrpcSenderSettings;
import org.lolaf.staffix.api.http.HttpSenderFactory;
import org.lolaf.staffix.api.http.HttpSenderSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.spring.boot.spi.BeanRef;
import org.lolaf.staffix.spring.boot.spi.FixMessagesLoggerSettingsContributor;
import org.lolaf.staffix.stores.loggers.otlp.OtlpMessagesLoggerSettings;

import java.net.Authenticator;
import java.net.ProxySelector;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Contributes the OTLP message logger's settings to the engine being built, so a session can name it in
 * configuration rather than the application wiring it.
 */
public class OtlpMessagesLoggerContributor implements FixMessagesLoggerSettingsContributor {

    private final OtlpMessagesLoggerProps props;

    public OtlpMessagesLoggerContributor(OtlpMessagesLoggerProps props) {
        this.props = props;
    }

    @Override
    public void contribute(Map<String, FixMessagesLoggerSettings> registry) {
        props.getInstances().forEach((key, p) -> {
            if (registry.putIfAbsent(key, build(key, p)) != null) {
                throw new IllegalStateException("staffix.messages-loggers-otlp.instances." + key
                        + " collides with another logger contributor for the same key");
            }
        });
    }

    private FixMessagesLoggerSettings build(String mapKey, OtlpLoggerEntryProps p) {
        if (p.getOtlpEndpointUrl() == null) {
            throw new IllegalArgumentException("staffix.messages-loggers-otlp.instances." + mapKey + ".otlp-endpoint-url is required");
        }
        OtlpMessagesLoggerSettings.OtlpMessagesLoggerSettingsBuilder<?, ?> b = OtlpMessagesLoggerSettings.builder()
                .instanceId(mapKey)
                .otlpEndpointUrl(p.getOtlpEndpointUrl());
        if (p.getLogIncoming() != null) b.logIncoming(p.getLogIncoming());
        if (p.getLogOutgoing() != null) b.logOutgoing(p.getLogOutgoing());
        if (p.getLogEvents() != null) b.logEvents(p.getLogEvents());
        if (p.getResourceAttributes() != null) p.getResourceAttributes().forEach(b::resourceAttribute);
        if (p.getLogsFlushDelay() != null) b.logsFlushDelay(p.getLogsFlushDelay());
        if (p.getLogsBufferSize() != null) b.logsBufferSize(p.getLogsBufferSize());
        if (p.getPooledLogsByteBufferSize() != null) b.pooledLogsByteBufferSize(p.getPooledLogsByteBufferSize());
        if (p.getFixMessageFieldsDelimiter() != null) b.fixMessageFieldsDelimiter(p.getFixMessageFieldsDelimiter());
        if (p.getResourceCheckInterval() != null) b.resourceCheckInterval(p.getResourceCheckInterval());
        if (p.getAlertClearDelay() != null) b.alertClearDelay(p.getAlertClearDelay());

        if (p.getTransport() != null) b.transport(p.getTransport());
        b.httpSenderSettings(httpSenderSettings(p));
        b.grpcSenderSettings(grpcSenderSettings(p));
        BeanRef.optional(p.getHttpSenderFactoryBean(), HttpSenderFactory.class).ifPresent(b::httpSenderFactory);
        BeanRef.optional(p.getGrpcSenderFactoryBean(), GrpcSenderFactory.class).ifPresent(b::grpcSenderFactory);
        BeanRef.optional(p.getLogsRecordsFullIdleStrategyBean(), IdleStrategyFactory.class).ifPresent(b::logsRecordsFullIdleStrategy);
        BeanRef.optional(p.getLogsFlushingExecutorServiceBean(), ScheduledExecutorService.class).ifPresent(b::logsFlushingExecutorService);
        return b.build();
    }

    /**
     * Everything the gRPC sender binds bar the endpoint and the method, which the logger sets itself.
     *
     * <p>Populated whatever the transport is - it costs nothing when unused, and building it only for
     * {@code GRPC} would mean a property silently doing nothing when the transport is set afterwards.
     */
    private static GrpcSenderSettings grpcSenderSettings(OtlpLoggerEntryProps p) {
        GrpcSenderSettings.GrpcSenderSettingsBuilder grpc = GrpcSenderSettings.builder();
        if (p.getConnectTimeout() != null) grpc.connectTimeout(p.getConnectTimeout());
        if (p.getRequestTimeout() != null) grpc.requestTimeout(p.getRequestTimeout());
        if (p.getRequestHeaders() != null) p.getRequestHeaders().forEach(grpc::header);
        BeanRef.optional(p.getProxySelectorBean(), ProxySelector.class).ifPresent(grpc::proxySelector);
        BeanRef.optional(p.getAuthenticatorBean(), Authenticator.class).ifPresent(grpc::authenticator);
        return grpc.build();
    }

    /**
     * Everything the HTTP sender binds bar the endpoint and the content type, which the logger sets
     * itself.
     */
    private static HttpSenderSettings httpSenderSettings(OtlpLoggerEntryProps p) {
        HttpSenderSettings.HttpSenderSettingsBuilder http = HttpSenderSettings.builder();
        if (p.getConnectTimeout() != null) http.connectTimeout(p.getConnectTimeout());
        if (p.getRequestTimeout() != null) http.requestTimeout(p.getRequestTimeout());
        if (p.getRequestHeaders() != null) p.getRequestHeaders().forEach(http::header);
        BeanRef.optional(p.getProxySelectorBean(), ProxySelector.class).ifPresent(http::proxySelector);
        BeanRef.optional(p.getAuthenticatorBean(), Authenticator.class).ifPresent(http::authenticator);
        return http.build();
    }
}
