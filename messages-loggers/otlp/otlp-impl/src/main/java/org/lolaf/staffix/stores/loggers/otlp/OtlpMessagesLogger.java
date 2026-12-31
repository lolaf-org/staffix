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

import com.google.protobuf.ByteString;
import com.google.protobuf.PooledBytesString;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.logs.v1.*;
import io.opentelemetry.proto.resource.v1.Resource;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.ringos.idling.IdleStrategy;
import org.lolaf.ringos.rb.RingBuffer;
import org.lolaf.ringos.rb.RingBufferFactory;
import org.lolaf.ringos.threading.NamedThreadFactory;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.executor.IdleStrategyFactory;
import org.lolaf.staffix.api.fields.CoreFields;
import org.lolaf.staffix.api.grpc.GrpcSenderFactory;
import org.lolaf.staffix.api.grpc.GrpcSenderSettings;
import org.lolaf.staffix.api.http.FastByteArrayOutputStream;
import org.lolaf.staffix.api.http.HttpSenderFactory;
import org.lolaf.staffix.api.http.HttpSenderSettings;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.monitoring.FixMessageDirection;
import org.lolaf.staffix.api.monitoring.FixMonitoringAttributes;
import org.lolaf.staffix.api.monitoring.FixMonitoringConstants;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.serde.SerDe;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.collections.IndexableMap;
import org.lolaf.staffix.http.jdk.JdkHttpSender;
import org.lolaf.staffix.stores.loggers.core.AbstractLogger;
import org.lolaf.staffix.stores.loggers.core.MessagesCoreBatchingLogger;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Ships every message to an OpenTelemetry collector as an OTLP log record, over HTTP or gRPC.
 */
@Slf4j
public class OtlpMessagesLogger extends MessagesCoreBatchingLogger {

    static final String OTLP_CONNECTOR_STATE_TEST_LOG = "OTLP messages logger connection state evaluation test log";

    /**
     * What this logger writes, whatever the sender was configured with.
     */
    private static final String PROTOBUF_CONTENT_TYPE = "application/x-protobuf";

    /**
     * The gRPC method an OTLP collector exposes for logs, as gRPC spells it on the wire.
     */
    private static final String LOGS_SERVICE_EXPORT_METHOD = "/opentelemetry.proto.collector.logs.v1.LogsService/Export";

    private final OtlpMessagesLoggerSettings settings;
    private final ObjectRegistry objects;
    private final Optional<ScheduledExecutorService> namedExecutorService;
    private final Optional<GrpcSenderFactory> grpcSenderFactory;
    private final HttpSenderFactory httpSenderFactory;
    private final IdleStrategyFactory batchedLogsFullIdleStrategy;
    private final String otlpEndpoint;
    private ScheduledExecutorService logsFlushingExecutorService;

    protected OtlpMessagesLogger(OtlpMessagesLoggerSettings settings, ObjectRegistry objects) {
        super(settings, objects);
        this.settings = settings;
        this.objects = objects;
        this.namedExecutorService = objects.getOptional(settings.getLogsFlushingExecutorService());
        this.grpcSenderFactory = objects.getOptional(settings.getGrpcSenderFactory());
        this.httpSenderFactory = objects.getOptional(settings.getHttpSenderFactory()).orElse(JdkHttpSender::new);
        this.batchedLogsFullIdleStrategy = objects.getOptional(settings.getLogsRecordsFullIdleStrategy()).orElse(BackoffIdleStrategy::new);
        this.otlpEndpoint = otlpEndpointOf(settings);
    }

    /**
     * gRPC addresses an authority and a method, so a trailing slash on the endpoint would put an empty segment in front
     * of the method path.
     */
    private static String otlpEndpointOf(OtlpMessagesLoggerSettings settings) {
        String endpoint = settings.getOtlpEndpointUrl();
        if (settings.getTransport() == OtlpMessagesLoggerSettings.OtlpTransport.GRPC) {
            return endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        }
        return endpoint.endsWith("/v1/logs") ? endpoint : endpoint + "/v1/logs";
    }

    @Override
    protected void startMe() throws StartStopException {
        logsFlushingExecutorService = namedExecutorService
                .orElseGet(() -> Executors.newSingleThreadScheduledExecutor(new NamedThreadFactory("otlp-logs-publisher")));
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        if (namedExecutorService.isEmpty()) {
            logsFlushingExecutorService.shutdown();
        }
    }

    @Override
    public Optional<String> test(Deadline deadline) throws IOException {
        try (OtlpLogsTransport transport = newTransport(settings.getGrpcSenderSettings().within(deadline),
                settings.getHttpSenderSettings().within(deadline))) {
            transport.send(new byte[0], 0);
        }
        return Optional.of("The collector accepts logs");
    }

    @Override
    public BatchingLogger instanciateLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry) {
        return new LoggerImpl(settings, fixSessionId, messageTypeRegistry,
                newTransport(settings.getGrpcSenderSettings(), settings.getHttpSenderSettings()), otlpEndpoint, () -> logsFlushingExecutorService,
                batchedLogsFullIdleStrategy.newIdleStrategy(), fixEngineId, fixInstanceId);
    }

    /**
     * The endpoint, the method and the content type belong to the logger, not to whoever configured the sender.
     */
    private OtlpLogsTransport newTransport(GrpcSenderSettings grpcSenderSettings, HttpSenderSettings httpSenderSettings) {
        return grpcSenderFactory.filter(factory -> settings.getTransport() == OtlpMessagesLoggerSettings.OtlpTransport.GRPC)
                .<OtlpLogsTransport>map(factory -> new GrpcLogsTransport(factory.newSender(grpcSenderSettings.toBuilder()
                        .endpointUrl(otlpEndpoint)
                        .fullMethodName(LOGS_SERVICE_EXPORT_METHOD)
                        .build(), objects), otlpEndpoint, LOGS_SERVICE_EXPORT_METHOD))
                .orElseGet(() -> new HttpLogsTransport(httpSenderFactory.newSender(httpSenderSettings.toBuilder()
                        .endpointUrl(otlpEndpoint)
                        .contentType(PROTOBUF_CONTENT_TYPE)
                        .build(), objects), otlpEndpoint));
    }

    private static class LoggerImpl extends AbstractLogger implements BatchingLogger {

        private static final KeyValue INCOMING = createKeyValue(FixMonitoringAttributes.FIX_MESSAGE_DIRECTION.getKey(), FixMessageDirection.IN.getValue());
        private static final KeyValue OUTGOING = createKeyValue(FixMonitoringAttributes.FIX_MESSAGE_DIRECTION.getKey(), FixMessageDirection.OUT.getValue());

        private final OtlpMessagesLoggerSettings settings;
        private final OtlpLogsTransport transport;
        private final FastByteArrayOutputStream outputBuffer;
        private final RingBuffer<PooledLogRecord> pooledLogRecords;
        private final RingBuffer<PooledLogRecord> batchedLogRecords;
        private final PooledLogRecord[] pooledLogRecordsToRelease;
        private final LogsData.Builder logsDataBuilder;
        private final ResourceLogs.Builder resourceLogsBuilder;
        private final ScopeLogs.Builder scopeLogsBuilder;
        private final Map<MessageType, KeyValue> messageTypeCache;
        private final Supplier<ScheduledExecutorService> logsFlushingExecutorServices;
        private final IdleStrategy batchedLogsFullIdleStrategy;
        private final String otlpEndpoint;
        private final byte fieldDelimiterReplacementChar;
        private final String fixEngineId;
        private final String fixInstanceId;
        private final AtomicReference<IOException> unreportedFlushFailure;
        private ScheduledExecutorService logsFlushingExecutorService;
        private ScheduledFuture<?> scheduledFlush;
        private long totalLogsSent = 0;
        private long cacheHitCount;
        private long logsDroppedSinceFailing;
        private boolean failing;

        LoggerImpl(OtlpMessagesLoggerSettings settings, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry,
                   OtlpLogsTransport transport, String otlpEndpoint, Supplier<ScheduledExecutorService> logsFlushingExecutorServices,
                   IdleStrategy batchedLogsFullIdleStrategy, String fixEngineId, String fixInstanceId) {
            super(settings, fixSessionId);
            this.fixEngineId = fixEngineId;
            this.fixInstanceId = fixInstanceId;
            this.settings = settings;
            this.unreportedFlushFailure = new AtomicReference<>();
            this.transport = transport;
            this.otlpEndpoint = otlpEndpoint;
            this.outputBuffer = new FastByteArrayOutputStream(2048);
            this.pooledLogRecords = RingBufferFactory.build(RingBufferFactory.AccessType.SINGLE_CONSUMER_MULTI_PRODUCER,
                    settings.getLogsBufferSize());
            for (int i = 0; i < settings.getLogsBufferSize(); i++) {
                pooledLogRecords.offer(new PooledLogRecord(settings.getPooledLogsByteBufferSize()));
            }
            this.pooledLogRecordsToRelease = new PooledLogRecord[settings.getLogsBufferSize()];
            this.batchedLogRecords = RingBufferFactory.build(RingBufferFactory.AccessType.SINGLE_CONSUMER_MULTI_PRODUCER,
                    settings.getLogsBufferSize());
            this.logsDataBuilder = LogsData.newBuilder();
            this.resourceLogsBuilder = ResourceLogs.newBuilder()
                    .setResource(Resource.newBuilder()
                            .addAllAttributes(getResourceAttributes())
                            .build());
            this.scopeLogsBuilder = ScopeLogs.newBuilder();
            this.messageTypeCache = new IndexableMap<>(MessageType.class);
            messageTypeRegistry.getMessageTypes().forEach(mt ->
                    messageTypeCache.put(mt, KeyValue.newBuilder()
                            .setKey(FixMonitoringAttributes.FIX_MESSAGE_TYPE.getKey())
                            .setValue(AnyValue.newBuilder().setStringValue(mt.code()).build())
                            .build()));
            this.logsFlushingExecutorServices = logsFlushingExecutorServices;
            this.batchedLogsFullIdleStrategy = batchedLogsFullIdleStrategy;
            this.fieldDelimiterReplacementChar = settings.getFixMessageFieldsDelimiter() == null ? CoreFields.FIELD_SEPARATOR_BYTE : (byte) settings.getFixMessageFieldsDelimiter().charValue();
        }

        private static KeyValue createKeyValue(String key, String value) {
            return KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setStringValue(value)).build();
        }

        /**
         * Sends a test log, under the lock of the flush, whose buffer it writes into. A success also clears a failure
         * not yet reported, so a session whose log calls are skipped while the endpoint is down does not report it
         * once the endpoint is back.
         */
        @Override
        public synchronized boolean isUnderlyingStorageResourceAvailable() {
            ScopeLogs.Builder scopeLogs = ScopeLogs.newBuilder()
                    .addLogRecords(LogRecord.newBuilder()
                            .setSeverityNumber(SeverityNumber.SEVERITY_NUMBER_INFO)
                            .setTimeUnixNano(System.currentTimeMillis() * 1000000)
                            .setBody(AnyValue.newBuilder().setStringValue(OTLP_CONNECTOR_STATE_TEST_LOG).build())
                            .build());
            ResourceLogs.Builder logsBuilder = ResourceLogs.newBuilder()
                    .setResource(Resource.newBuilder()
                            .addAllAttributes(getResourceAttributes())
                            .build())
                    .addScopeLogs(scopeLogs.build());
            try {
                LogsData.newBuilder().addResourceLogs(logsBuilder.build()).build()
                        .writeTo(outputBuffer.reset());
                transport.send(outputBuffer.getBuffer(), outputBuffer.getWriteOffset());
                unreportedFlushFailure.set(null);
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        public String getShortName() {
            return "OTLP";
        }

        @Override
        public String getUnderlyingStorageResourceDescription() {
            return transport.description();
        }

        @Override
        public void logEvents(LogEvent[] logEvents, int eventsCount) throws LoggingException {
            reportFlushFailureIfNeeded();
            for (int i = 0; i < eventsCount; i++) {
                LogEvent le = logEvents[i];
                switch (le.getLogEventType()) {
                    case OUTGOING_MSG:
                        addToLoggingBatch(le.getLogTime(), OUTGOING, le.getMessageType(), le.getMessage());
                        break;
                    case INCOMING_MSG:
                        addToLoggingBatch(le.getLogTime(), INCOMING, le.getMessageType(), le.getMessage());
                        break;
                    case EVENT:
                    case EVENT_WITH_PARAMS:
                        addToLoggingBatch(le.getLogTime(), null, null, le.getMessage());
                        break;
                }
            }
        }

        @Override
        public void logIncoming(UTCTime logTime, MessageType messageType, ByteBuffer message) throws LoggingException {
            reportFlushFailureIfNeeded();
            addToLoggingBatch(logTime, INCOMING, messageType, message);
        }

        @Override
        public void logOutgoing(UTCTime logTime, MessageType messageType, ByteBuffer message) throws LoggingException {
            reportFlushFailureIfNeeded();
            addToLoggingBatch(logTime, OUTGOING, messageType, message);
        }

        @Override
        public void logEvent(UTCTime eventTime, String event) throws LoggingException {
            reportFlushFailureIfNeeded();
            addToLoggingBatch(eventTime, null, null, ByteBuffer.wrap(event.getBytes(SerDe.CHARSET)));
        }

        private void reportFlushFailureIfNeeded() throws LoggingException {
            IOException failure = unreportedFlushFailure.getAndSet(null);
            if (failure != null) {
                throw new LoggingException("Failed to send logs to OTLP endpoint " + otlpEndpoint, failure);
            }
        }

        private void addToLoggingBatch(UTCTime logTime, KeyValue direction, MessageType messageType, ByteBuffer message) {
            PooledLogRecord pooledLogRecord = getPooledLogRecord();
            LogRecord.Builder logRecordBuilder = pooledLogRecord.getLogRecord();
            logRecordBuilder.setSeverityNumber(SeverityNumber.SEVERITY_NUMBER_INFO)
                    .setTimeUnixNano(logTime.toEpochNanos());
            pooledLogRecord.setBody(message, fieldDelimiterReplacementChar);
            if (direction != null) {
                logRecordBuilder.addAttributes(direction);
            }
            if (messageType != null) {
                KeyValue messageTypeAttribute = messageTypeCache.get(messageType);
                // a type the dictionary lacks, such as a user defined one, is rare: its attribute is built each time
                logRecordBuilder.addAttributes(messageTypeAttribute != null ? messageTypeAttribute
                        : createKeyValue(FixMonitoringAttributes.FIX_MESSAGE_TYPE.getKey(), messageType.code()));
            }
            if (!batchedLogRecords.offer(pooledLogRecord)) {
                logsFlushingExecutorService.submit(this::flushLogs);
                batchedLogsFullIdleStrategy.reset();
                while (!batchedLogRecords.offer(pooledLogRecord)) {
                    batchedLogsFullIdleStrategy.idle();
                }
            }
        }

        private PooledLogRecord getPooledLogRecord() {
            PooledLogRecord logRecord = pooledLogRecords.poll();
            if (logRecord == null) {
                logRecord = new PooledLogRecord();
            }
            return logRecord;
        }

        private synchronized void flushLogs() {
            int batchedLogRecordsCapacity = batchedLogRecords.getCapacity();
            int processedLogRecords = 0;
            PooledLogRecord pooledLogRecord;
            while (processedLogRecords < batchedLogRecordsCapacity
                    && (pooledLogRecord = batchedLogRecords.poll()) != null) {
                scopeLogsBuilder.addLogRecords(pooledLogRecord.getLogRecord());
                pooledLogRecordsToRelease[processedLogRecords++] = pooledLogRecord;
            }
            if (scopeLogsBuilder.getLogRecordsList().isEmpty()) {
                return;
            }
            resourceLogsBuilder.addScopeLogs(scopeLogsBuilder);
            logsDataBuilder.addResourceLogs(resourceLogsBuilder);
            try {
                logsDataBuilder.build().writeTo(outputBuffer.reset());
                // important release all PooledLogRecord only when the message is fully serialized in outputBuffer
                for (int i = 0; i < processedLogRecords; i++) {
                    if (pooledLogRecordsToRelease[i].returnToPoolIfNeeded(pooledLogRecords)) {
                        cacheHitCount++;
                    }
                }
                transport.send(outputBuffer.getBuffer(), outputBuffer.getWriteOffset());
                totalLogsSent += processedLogRecords;
                if (failing) {
                    failing = false;
                    log.info("OTLP endpoint {} of session {} is back, {} log records were dropped while it was not",
                            otlpEndpoint, getFixSessionId(), logsDroppedSinceFailing);
                    logsDroppedSinceFailing = 0;
                }
                if (log.isDebugEnabled()) {
                    log.debug("Flushing to OTLP endpoint {} log records, total {}", processedLogRecords, totalLogsSent);
                }
            } catch (IOException e) {
                flushFailed(e, processedLogRecords);
            } finally {
                scopeLogsBuilder.clearLogRecords();
                resourceLogsBuilder.clearScopeLogs();
                logsDataBuilder.clearResourceLogs();
            }
        }

        private void flushFailed(IOException failure, int droppedLogRecords) {
            unreportedFlushFailure.set(failure);
            logsDroppedSinceFailing += droppedLogRecords;
            if (!failing) {
                failing = true;
                log.warn("Failed to send logs to OTLP endpoint {} of session {}, log records are dropped until it is back: {}",
                        otlpEndpoint, getFixSessionId(), failure.toString());
            }
        }

        @Override
        protected void stopMe(Deadline stopDeadline) throws StartStopException {
            scheduledFlush.cancel(false);
            flushLogs();
            transport.close();
            double hitRatio = totalLogsSent > 0 ? (double) (cacheHitCount * 100) / totalLogsSent : 100;
            log.info("OTLP logger for session {} stopped with a total of {} logs sent and a log buffer cache hit ratio of {}%", getFixSessionId(), totalLogsSent, hitRatio);
            totalLogsSent = cacheHitCount = 0;
            pooledLogRecords.clear();
            batchedLogRecords.clear();
        }

        @Override
        protected void startMe() throws StartStopException {
            logsFlushingExecutorService = logsFlushingExecutorServices.get();
            scheduledFlush = logsFlushingExecutorService.scheduleAtFixedRate(this::flushLogs, calculateInitialDelay(), flushDelayMillis(), TimeUnit.MILLISECONDS);
            log.info("OTLP logger for session {} started with endpoint {}", getFixSessionId(), otlpEndpoint);
        }

        private long calculateInitialDelay() {
            long stepMillis = flushDelayMillis();
            return stepMillis - (System.currentTimeMillis() % stepMillis);
        }

        private long flushDelayMillis() {
            return Math.max(1L, settings.getLogsFlushDelay().toMillis());
        }

        private Iterable<KeyValue> getResourceAttributes() {
            boolean serviceNameProvided = false;
            List<KeyValue> attributes = new ArrayList<>();
            attributes.add(createKeyValue(FixMonitoringConstants.OTLP_TELEMETRY_SDK_NAME, "staffix"));
            attributes.add(createKeyValue(FixMonitoringConstants.OTLP_TELEMETRY_SDK_LANGUAGE, "java"));
            attributes.add(createKeyValue(FixMonitoringConstants.OTLP_TELEMETRY_SDK_VERSION, "1.0.0"));
            for (Map.Entry<String, String> keyValue : this.settings.getResourceAttributes().entrySet()) {
                if (FixMonitoringConstants.OTLP_SERVICE_NAME.equals(keyValue.getKey())) {
                    serviceNameProvided = true;
                }
                attributes.add(createKeyValue(keyValue.getKey(), keyValue.getValue()));
            }
            if (!serviceNameProvided) {
                attributes.add(createKeyValue(FixMonitoringConstants.OTLP_SERVICE_NAME, fixInstanceId));
            }
            attributes.add(createKeyValue(FixMonitoringAttributes.FIX_ENGINE_ID.getKey(), fixEngineId));
            attributes.add(KeyValue.newBuilder()
                    .setKey(FixMonitoringAttributes.FIX_INSTANCE_ID.getKey())
                    .setValue(AnyValue.newBuilder().setStringValue(fixInstanceId)
                            .build()).build());
            attributes.add(KeyValue.newBuilder()
                    .setKey(FixMonitoringAttributes.FIX_SESSION_NAME.getKey())
                    .setValue(AnyValue.newBuilder().setStringValue(getFixSessionId().getName())
                            .build()).build());
            attributes.add(KeyValue.newBuilder()
                    .setKey(FixMonitoringAttributes.FIX_SESSION_GROUP.getKey())
                    .setValue(AnyValue.newBuilder().setStringValue(getFixSessionId().getGroup())
                            .build()).build());
            return attributes;
        }
    }

    @Slf4j
    @Getter
    private static class PooledLogRecord {

        private static final AnyValue VOID_BODY = AnyValue.newBuilder().build();

        private final LogRecord.Builder logRecord;
        private final PooledBytesString pooledBytesString;
        private final AnyValue.Builder anyValueBuilder;
        private boolean bytesBufferCacheHit;

        PooledLogRecord() {
            this.logRecord = LogRecord.newBuilder();
            this.anyValueBuilder = AnyValue.newBuilder();
            this.pooledBytesString = null;
        }

        PooledLogRecord(int pooledByteBufferSize) {
            this.logRecord = LogRecord.newBuilder();
            this.anyValueBuilder = AnyValue.newBuilder();
            this.pooledBytesString = new PooledBytesString(pooledByteBufferSize);
        }

        void setBody(ByteBuffer message, byte fieldDelimiterReplacementChar) {
            if (pooledBytesString != null) {
                bytesBufferCacheHit = pooledBytesString.setBytes(message, CoreFields.FIELD_SEPARATOR_BYTE, fieldDelimiterReplacementChar);
                //this is allocating one object each time build is called, no other choice unfortunatley
                logRecord.setBody(anyValueBuilder.clear().setStringValueBytes(pooledBytesString).build());
                return;
            }
            bytesBufferCacheHit = false;
            logRecord.setBody(anyValueBuilder.clear().setStringValueBytes(ByteString.copyFrom(message)).build());
        }

        boolean returnToPoolIfNeeded(RingBuffer<PooledLogRecord> logRecordPool) {
            if (pooledBytesString != null) {
                // calling logRecord.clear() is very bad for memory allocation especially when removing attributes
                for (int i = logRecord.getAttributesCount() - 1; i >= 0; i--) {
                    logRecord.removeAttributes(i);
                }
                logRecord.setBody(VOID_BODY); // logRecord.clearBody() is also allocating memory
                logRecord.clearSeverityNumber();
                logRecord.clearTimeUnixNano();
                if (!logRecordPool.offer(this)) {
                    log.info("Abnormal situation, unable to return PooledLogRecord to the pool");
                }
            }
            return bytesBufferCacheHit;
        }
    }

    public static class OtlpMessagesLoggerFactoryImpl implements ComponentFactory<FixMessagesLogger, OtlpMessagesLoggerSettings> {

        @Override
        public FixMessagesLogger newInstance(OtlpMessagesLoggerSettings settings, ObjectRegistry objects) {
            return new OtlpMessagesLogger(settings, objects);
        }

        @Override
        public Class<OtlpMessagesLoggerSettings> getSettingsClass() {
            return OtlpMessagesLoggerSettings.class;
        }
    }
}