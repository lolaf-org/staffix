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
package org.lolaf.staffix.stores.loggers.otlp;

import lombok.Builder;
import lombok.Getter;
import lombok.Singular;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.executor.IdleStrategyFactory;
import org.lolaf.staffix.api.grpc.GrpcSenderFactory;
import org.lolaf.staffix.api.grpc.GrpcSenderSettings;
import org.lolaf.staffix.api.http.HttpSenderFactory;
import org.lolaf.staffix.api.http.HttpSenderSettings;
import org.lolaf.staffix.api.logging.AbstractFixMessageLoggerSettings;
import org.lolaf.staffix.api.metadata.Min;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.Pattern;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PowerOfTwo;
import org.lolaf.staffix.http.jdk.JdkHttpSender;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * The collector endpoint, the transport, and the batching in front of it.
 *
 * <p>gRPC needs the OkHttp or Jetty client: HTTP/2 trailers are not exposed by the JDK's.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public class OtlpMessagesLoggerSettings extends AbstractFixMessageLoggerSettings {

    /**
     * The collector's URL; over HTTP, {@code /v1/logs} is appended when missing.
     */
    @NotBlank
    @Pattern(regexp = "https?://[^\\s/]\\S*")
    private final String otlpEndpointUrl;

    /**
     * Builds the HTTP sender the logs are published through. Null, the default, uses {@link JdkHttpSender}, the only one
     * that needs no other module, but the one that allocates the most over TLS. <strong>For an HTTPS collector, which is
     * what a production one is, name an {@code OkHttpSender::new}</strong>, of the {@code staffix-http-client-okhttp}
     * module. See {@code http-clients/README.md} for the comparison.
     */
    private final @Nullable ObjectRef<HttpSenderFactory> httpSenderFactory;
    /**
     * Everything else the HTTP sender binds: timeouts, static request headers, TLS context, proxy and
     * authenticator.
     *
     * <p>The endpoint and the content type in here are ignored: the logger sets them itself from
     * {@link #otlpEndpointUrl}, with {@code /v1/logs} appended when it is missing, and to
     * {@code application/x-protobuf}, which is what it writes.
     */
    @Builder.Default
    private final HttpSenderSettings httpSenderSettings = HttpSenderSettings.builder().build();

    /**
     * Whether to publish over OTLP/HTTP or OTLP/gRPC. HTTP unless you have a reason: it is served by
     * every client module, gRPC only by two.
     */
    @Builder.Default
    private final OtlpTransport transport = OtlpTransport.HTTP;

    /**
     * Builds the gRPC sender, required when {@link #transport} is {@link OtlpTransport#GRPC}. There is no default: the JDK
     * client cannot read the HTTP/2 trailers gRPC needs, so only {@code staffix-http-client-okhttp} and
     * {@code staffix-http-client-jetty} have one.
     */
    private final @Nullable ObjectRef<GrpcSenderFactory> grpcSenderFactory;
    /**
     * What the gRPC sender binds beyond its endpoint and method, which the logger sets itself.
     */
    @Builder.Default
    private final GrpcSenderSettings grpcSenderSettings = GrpcSenderSettings.builder().build();

    /**
     * Otlp resource attributes to send over the wire such as "service.name"
     */
    @Singular
    private final Map<String, String> resourceAttributes;

    /**
     * Interval to flush the logs in the logs records buffer {@link #logsBufferSize} to the OTLP endpoint.
     * You can tune this flush delay to increase the theoretical non blocking logs sending throughput/s
     * ({@link #logsBufferSize} * 1000 / {@link #logsFlushDelay})
     */
    @Positive
    @Builder.Default
    private final Duration logsFlushDelay = Duration.ofSeconds(1);

    /**
     * Defines how many logs can be buffered before being sent to the OTLP endpoint.
     * This should match your FIX session maximum messages throughput.
     * When the buffer is full, a task to flush the log to the OTLP endpoint will be launched
     * and the current thread will enter a busy loop wait state that will use the {@link #logsRecordsFullIdleStrategy} parameter
     * Must be a power of 2 value
     */
    @Min(2)
    @PowerOfTwo
    @Builder.Default
    private final int logsBufferSize = 512;

    /**
     * Each buffered log need to keep a copy of the message to be logged, this defines the cached ByteBuffer size to copy
     * the messages to log, if not big enough compared ot the message to log, a new ByteBuffer instance will be created and increase memory allocation
     * So fine tune this value with your typical incoming/outgoing FIX messages payload size to minimize memory allocation.
     */
    @Positive
    @Builder.Default
    private final int pooledLogsByteBufferSize = 2 * 1024;
    /**
     * Idle strategy when retrying to write a log into a full logs records buffer. Null, the default, is a
     * {@link BackoffIdleStrategy}.
     */
    private final @Nullable ObjectRef<IdleStrategyFactory> logsRecordsFullIdleStrategy;
    /**
     * Runs the flush to the collector, so it does not happen on the message path. The logger never shuts it down. Null,
     * the default, gives the logger a thread of its own.
     */
    private final @Nullable ObjectRef<ScheduledExecutorService> logsFlushingExecutorService;

    /**
     * Replaces the SOH between the fields of the messages sent to the OTLP endpoint. It copies each message byte by byte,
     * on the session's thread unless the session goes through the async messages pipeline. Null, the default, leaves the
     * messages as they are.
     */
    @Builder.Default
    @Nullable
    private final Character fixMessageFieldsDelimiter = null;

    @Override
    public List<String> validate() {
        if (transport == OtlpTransport.GRPC && grpcSenderFactory == null) {
            return List.of("grpcSenderFactory must be set when transport is GRPC: name one backed by staffix-http-client-okhttp or"
                    + " staffix-http-client-jetty, as the JDK client cannot read the HTTP/2 trailers gRPC needs");
        }
        return List.of();
    }

    /**
     * Which OTLP transport a logger publishes over.
     */
    public enum OtlpTransport {

        /**
         * Protobuf over HTTP, POSTed to the collector's {@code /v1/logs}. Served by every client module.
         */
        HTTP,

        /**
         * Protobuf over gRPC, called against the collector's {@code LogsService/Export}. Needs a client
         * that can read HTTP/2 trailers, so {@code okhttp} or {@code jetty} and not {@code jdk}.
         */
        GRPC
    }
}