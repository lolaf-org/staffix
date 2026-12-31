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
package org.lolaf.staffix.tracing.otlp;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporterBuilder;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporterBuilder;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.InternalTelemetryVersion;
import io.opentelemetry.sdk.common.export.MemoryMode;
import io.opentelemetry.sdk.common.export.RetryPolicy;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessorBuilder;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.semconv.NetworkAttributes;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.threading.NamedThreadFactory;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.codec.FixFieldsDecoderMapper;
import org.lolaf.staffix.api.codec.FixFieldsEncoder;
import org.lolaf.staffix.api.codec.FixMessageDecoder;
import org.lolaf.staffix.api.fields.FieldLocation;
import org.lolaf.staffix.api.fields.FieldType;
import org.lolaf.staffix.api.fields.FixField;
import org.lolaf.staffix.api.monitoring.FixMonitoringAttributes;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.serde.SerDe;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.plugins.FixSessionPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.PluginContext;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.codec.serde.StringThreadLocalSerde;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The session plugin that traces the message path and exports the spans over OTLP.
 */
@Slf4j
public class OtelTracing extends Startable.SimpleStartable<OtelTracing> implements FixSessionsPlugin<FixTracer> {

    private final OtelTracingSettings otelTracingSettings;
    private final Map<FixSessionId, FixSessionPluginImpl> sessionTracers;

    private final GrpcSpanExporterCustomizer grpcSpanExporterCustomizer;
    private final HttpSpanExporterCustomizer httpSpanExporterCustomizer;
    private final BatchSpanProcessorCustomizer batchSpanProcessorCustomizer;
    private final TracerProviderCustomizer tracerProviderCustomizer;
    private final Sampler sampler;
    private final Optional<ExecutorService> namedExecutorService;

    private ExecutorService executorService;
    private SpanExporter spanExporter;
    private BatchSpanProcessor spanProcessor;
    private SdkTracerProvider sdkTracerProvider;

    public OtelTracing(OtelTracingSettings otelTracingSettings, ObjectRegistry objects) {
        this.otelTracingSettings = otelTracingSettings;
        this.grpcSpanExporterCustomizer = objects.getOptional(otelTracingSettings.getGrpcSpanExporterCustomizer()).orElse(GrpcSpanExporterCustomizer.NONE);
        this.httpSpanExporterCustomizer = objects.getOptional(otelTracingSettings.getHttpSpanExporterCustomizer()).orElse(HttpSpanExporterCustomizer.NONE);
        this.batchSpanProcessorCustomizer = objects.getOptional(otelTracingSettings.getBatchSpanProcessorCustomizer()).orElse(BatchSpanProcessorCustomizer.NONE);
        this.tracerProviderCustomizer = objects.getOptional(otelTracingSettings.getSdkTracerProviderCustomizer()).orElse(TracerProviderCustomizer.NONE);
        this.sampler = objects.getOptional(otelTracingSettings.getSampler()).orElseGet(Sampler::alwaysOn);
        this.namedExecutorService = objects.getOptional(otelTracingSettings.getExecutorService());
        this.sessionTracers = new ConcurrentHashMap<>();
    }

    @Override
    public Optional<FixSessionPlugin<FixTracer, Span>> onSessionCreated(String fixEngineId, String fixInstanceId, FixSession fixSession,
                                                                        Collection<MessageType> incomingMessageTypes, Collection<MessageType> outgoingMessageTypes) {
        return Optional.of(sessionTracers.computeIfAbsent(fixSession.getFixSessionId(), sid ->
                new FixSessionPluginImpl(newTracerInstance(), sessionTracers::remove, fixEngineId, fixInstanceId, fixSession, otelTracingSettings)));
    }

    @Override
    public String getInstanceId() {
        return otelTracingSettings.getInstanceId();
    }

    @Override
    protected void startMe() throws StartStopException {
        executorService = namedExecutorService
                .orElseGet(() -> Executors.newSingleThreadExecutor(new NamedThreadFactory("otlp-spans-exporter-client")));
        try {
            openTracerProvider();
        } catch (RuntimeException | Error ex) {
            closeSpanExport();
            throw ex;
        }
    }

    @Override
    public Optional<String> test(Deadline deadline) throws IOException {
        ExecutorService executor = Executors.newSingleThreadExecutor(new NamedThreadFactory("otlp-spans-exporter-test"));
        try (SpanExporter exporter = newSpanExporter(executor, null)) {
            CompletableResultCode result = exporter.export(List.of()).join(deadline.getRemainingTime().toMillis(), TimeUnit.MILLISECONDS);
            if (!result.isSuccess()) {
                throw new IOException("The collector does not accept spans: " + failureOf(result), result.getFailureThrowable());
            }
        } finally {
            executor.shutdownNow();
        }
        return Optional.of("The collector accepts spans");
    }

    private static String failureOf(CompletableResultCode result) {
        if (!result.isDone()) {
            return "no answer in time";
        }
        Throwable failure = result.getFailureThrowable();
        return failure == null || failure.getCause() == null ? "it refused them, its answer is in the log" : failure.getCause().toString();
    }

    private String endpoint() {
        String endpoint = otelTracingSettings.getOtlpEndpointUrl();
        return endpoint.endsWith("/v1/traces") ? endpoint : endpoint + "/v1/traces";
    }

    private SpanExporter newSpanExporter(ExecutorService executor, @Nullable RetryPolicy retryPolicy) {
        if (otelTracingSettings.getOtlpEndpointType().equals(OtelTracingSettings.OtlpEndpointType.GRPC)) {
            OtlpGrpcSpanExporterBuilder builder = OtlpGrpcSpanExporter.builder()
                    .setInternalTelemetryVersion(InternalTelemetryVersion.LATEST)
                    .setTimeout(Duration.ofSeconds(1))
                    .setExecutorService(executor)
                    .setMemoryMode(MemoryMode.REUSABLE_DATA)
                    .setRetryPolicy(retryPolicy)
                    .setEndpoint(endpoint());
            otelTracingSettings.getHeaders().forEach(builder::addHeader);
            grpcSpanExporterCustomizer.customize(builder);
            return builder.build();
        } else if (otelTracingSettings.getOtlpEndpointType().equals(OtelTracingSettings.OtlpEndpointType.HTTP)) {
            OtlpHttpSpanExporterBuilder builder = OtlpHttpSpanExporter.builder()
                    .setInternalTelemetryVersion(InternalTelemetryVersion.LATEST)
                    .setTimeout(Duration.ofSeconds(1))
                    .setExecutorService(executor)
                    .setMemoryMode(MemoryMode.REUSABLE_DATA)
                    .setRetryPolicy(retryPolicy)
                    .setEndpoint(endpoint());
            otelTracingSettings.getHeaders().forEach(builder::addHeader);
            httpSpanExporterCustomizer.customize(builder);
            return builder.build();
        } else {
            throw new IllegalStateException();
        }
    }

    private void openTracerProvider() {
        spanExporter = newSpanExporter(executorService, RetryPolicy.builder().build());

        AttributesBuilder attributes = Attributes.builder();
        otelTracingSettings.getResourceAttributes().forEach(attributes::put);

        BatchSpanProcessorBuilder batchSpanProcessorBuilder = BatchSpanProcessor.builder(spanExporter)
                .setMaxQueueSize(2048)
                .setMaxExportBatchSize(512)
                .setScheduleDelay(Duration.ofMillis(5000))
                .setExporterTimeout(Duration.ofSeconds(10));
        batchSpanProcessorCustomizer.customize(batchSpanProcessorBuilder);
        spanProcessor = batchSpanProcessorBuilder.build();

        SdkTracerProviderBuilder skdBuilder = SdkTracerProvider.builder()
                .setSampler(sampler)
                .setResource(Resource.getDefault().merge(Resource.create(attributes.build())))
                .addSpanProcessor(spanProcessor);
        tracerProviderCustomizer.customize(skdBuilder);
        sdkTracerProvider = skdBuilder.build();
        log.info("OTLP tracer started with endpoint {}", endpoint());
    }

    Tracer newTracerInstance() {
        return sdkTracerProvider.get("staffix");
    }

    // for tests
    FixTracer getTracer(FixSession fixSession) {
        return onSessionCreated(null, null, fixSession, null, null).orElseThrow().getPluginContext().orElseThrow();
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        sessionTracers.clear();
        sdkTracerProvider.forceFlush();
        sdkTracerProvider.close();
        closeSpanExport();
    }

    private void closeSpanExport() {
        if (spanProcessor != null) {
            spanProcessor.close();
            spanProcessor = null;
        }
        if (spanExporter != null) {
            spanExporter.close();
            spanExporter = null;
        }
        if (namedExecutorService.isEmpty()) {
            executorService.shutdown();
        }
        executorService = null;
    }

    private static class FixSessionPluginImpl implements FixSessionPlugin<FixTracer, Span> {

        private final Optional<FixTracer> tracer;
        private final FixTracerImpl fixTracerImpl;
        private final Consumer<FixSessionId> sessionRemovedConsumer;
        private final String fixEngineId;
        private final String fixInstanceId;
        private final FixSessionId fixSessionId;
        private final FixField w3cTraceField;
        private final TraceContextPropagator traceContextPropagator;
        private Span messageDecodedSpan;
        private Scope spanScope;

        FixSessionPluginImpl(Tracer tracer, Consumer<FixSessionId> sessionRemovedConsumer, String fixEngineId, String fixInstanceId, FixSession fixSession,
                             OtelTracingSettings settings) {
            this.fixTracerImpl = new FixTracerImpl(tracer);
            this.tracer = Optional.of(fixTracerImpl);
            this.sessionRemovedConsumer = sessionRemovedConsumer;
            this.fixSessionId = fixSession.getFixSessionId();
            this.fixEngineId = fixEngineId;
            this.fixInstanceId = fixInstanceId;
            this.w3cTraceField = settings.isW3cTracePropagationEnabled()
                    ? fixSession.getFieldsRegistry().addUserDefinedField(settings.getW3cTraceFieldCode(), FieldType.STRING, FieldLocation.BODY) : null;
            this.traceContextPropagator = new TraceContextPropagator();
        }

        @Override
        public boolean isForPluginContext(Class<? extends PluginContext> pluginClass) {
            return pluginClass.equals(FixTracer.class);
        }

        @Override
        public void onDecoderSetup(FixMessageDecoder decoder, FixFieldsDecoderMapper fieldsDecoderMapper) {
            if (w3cTraceField != null) {
                fieldsDecoderMapper.mapSerdeCtxField(w3cTraceField, this::setW3cTraceFromSerdeCtx);
            }
        }

        private void setW3cTraceFromSerdeCtx(SerDe.DeserializationContext ctx) {
            // no span when a wrapper held back this message's decoding callbacks
            if (messageDecodedSpan == null) {
                return;
            }
            // runs inside the session's decoding, outside the plugin's fail-safe wrapper
            try {
                SpanContext sender = traceContextPropagator.toSpanContext(StringThreadLocalSerde.instance().deserialize(ctx));
                if (sender.isValid()) {
                    // a started span's parent cannot change: the OpenTelemetry trace API says to link instead
                    messageDecodedSpan.addLink(sender);
                }
            } catch (RuntimeException ex) {
                log.warn("Ignored the W3C trace context of a message received by session {}", fixSessionId, ex);
            }
        }

        @Override
        public void onSessionDestroyed(String fixInstanceId, FixSessionId fixSessionId) {
            sessionRemovedConsumer.accept(fixSessionId);
        }

        @Override
        public void onMessageDecodingStarted(MessageType messageType, long localReceiveTimeInNanos, UTCTime localReceiveTime) {
            messageDecodedSpan = fixTracerImpl.spanBuilder("fix-msg-decoding")
                    .setAttribute(NetworkAttributes.NETWORK_PROTOCOL_NAME, "fix")
                    .setAttribute(FixMonitoringAttributes.FIX_ENGINE_ID.getKey(), fixEngineId)
                    .setAttribute(FixMonitoringAttributes.FIX_INSTANCE_ID.getKey(), fixInstanceId)
                    .setAttribute(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                    .setAttribute(FixMonitoringAttributes.FIX_SESSION_GROUP.getKey(), fixSessionId.getGroup())
                    .setAttribute(FixMonitoringAttributes.FIX_MESSAGE_TYPE.getKey(), messageType.code()).startSpan();
            spanScope = messageDecodedSpan.makeCurrent();
        }

        @Override
        public Span getMessageEncodingToken(MessageType messageType, long encodingStartTimeInNanos) {
            // Runs on the producing thread. Capture the span in scope here and hand it to onMessageEncodedBody
            // as the encoding token, so the W3C trace injected into the outbound message reflects the span that
            // produced the message — not whatever the I/O thread (where onMessageEncodedBody runs) has current.
            // The token is a plain span reference, safe to leave unused if the message is never encoded.
            if (w3cTraceField == null || messageType.isAdmin()) {
                return null;
            }
            Span current = fixTracerImpl.currentSpan();
            return current.getSpanContext().isValid() ? current : null;
        }

        @Override
        public void onMessageEncodedBody(MessageType messageType, ByteBuffer encodedBody, FixFieldsEncoder<?> fixFieldsEncoder, long encodingStartTimeInNanos, Span encodingToken) {
            // The token is the producing span captured in onMessageEncodingStarted, or null when there was
            // nothing to propagate (no span in scope, admin message, or propagation disabled).
            if (encodingToken != null) {
                if (fixFieldsEncoder == null) {
                    throw new IllegalStateException("FixFieldEncoder is not provided, W3CTrace cannot be encoded into message," +
                            " either disable w3cTracePropagationEnabled or do not use an asynchronous plugin wrapper");
                }
                String w3cTrace = traceContextPropagator.toW3CTrace(encodingToken);
                fixFieldsEncoder.addString(w3cTraceField, w3cTrace);
            }
        }

        @Override
        public void onMessageDecodingFinished(MessageType messageType, long localReceiveTimeInNanos, UTCTime localReceiveTime,
                                              long endTimeInNanos) {
            messageDecodedSpan.addEvent("fix-msg-decoding-terminated");
        }

        @Override
        public void onMessageReceived(MessageType messageType, int payloadSize, long localReceiveTimeInNanos, UTCTime localReceiveTime,
                                      long endTimeInNanos) {
            messageDecodedSpan.end();
            spanScope.close();
            messageDecodedSpan = null;
            spanScope = null;
        }

        @Override
        public Optional<FixTracer> getPluginContext() {
            return tracer;
        }
    }
}