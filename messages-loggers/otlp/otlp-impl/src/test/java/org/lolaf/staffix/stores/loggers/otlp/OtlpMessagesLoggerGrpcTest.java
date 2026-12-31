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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.grpc.GrpcFraming;
import org.lolaf.staffix.api.grpc.GrpcSenderFactory;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.BatchingLogger;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.grpc.testkit.StubGrpcServer;
import org.lolaf.staffix.http.okhttp.OkHttpGrpcSender;
import org.lolaf.staffix.settings.constraints.SettingsChecker;
import org.lolaf.staffix.stores.loggers.otlp.OtlpMessagesLoggerSettings.OtlpTransport;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * The logger over OTLP/gRPC, against a stub collector.
 *
 * <p>The existing {@link TestOtlpMessagesLogger} covers the HTTP path against a real OpenTelemetry
 * collector in a container; this covers the envelope that differs, which is all gRPC changes - the
 * protobuf inside it is byte-for-byte the same, {@code LogsData} and {@code ExportLogsServiceRequest}
 * being wire-identical.
 */
class OtlpMessagesLoggerGrpcTest {

    private static final GrpcSenderFactory OKHTTP = OkHttpGrpcSender::new;
    private static final FixSessionId SESSION = FixSessionId.of("grpcSid", FixRegularVersion.VERSION_44, "SENDER", "TARGET");

    private StubGrpcServer server;

    private OtlpMessagesLogger factory;

    /**
     * Starts a logger for one session, which is where the transport is actually built.
     */
    private BatchingLogger startLogger(OtlpMessagesLoggerSettings settings) {
        factory = new OtlpMessagesLogger(settings, ObjectRegistry.of(Map.of("okhttp", OKHTTP)));
        factory.start();
        return factory.instanciateLogger("engine", "test",
                SESSION,
                mock(MessageTypeRegistry.class));
    }

    @BeforeEach
    void setUp() throws IOException {
        server = new StubGrpcServer();
    }

    @AfterEach
    void tearDown() {
        if (factory != null) {
            factory.stop(Deadline.immediate());
        }
        server.close();
    }

    private OtlpMessagesLoggerSettings.OtlpMessagesLoggerSettingsBuilder<?, ?> grpcSettings() {
        return OtlpMessagesLoggerSettings.builder()
                .otlpEndpointUrl(server.url())
                .transport(OtlpTransport.GRPC)
                .grpcSenderFactory(ObjectRef.of("okhttp", GrpcSenderFactory.class));
    }

    /**
     * There is no client this logger could default to for gRPC, so a misconfiguration has to be loud.
     * The message is asserted rather than the exception type: it is the whole user experience of it.
     */
    @Test
    void refusesToBuildAGrpcLoggerWithNoClientToCallThrough() {
        OtlpMessagesLoggerSettings loggerSettings = OtlpMessagesLoggerSettings.builder()
                .otlpEndpointUrl(server.url())
                .transport(OtlpTransport.GRPC)
                .build();
        assertThat(SettingsChecker.violations(loggerSettings)).singleElement().asString()
                .startsWith("grpcSenderFactory must be set when transport is GRPC")
                .contains("staffix-http-client-okhttp", "staffix-http-client-jetty");
    }

    @Test
    void refusesASenderFactoryThatIsNotRegistered() {
        OtlpMessagesLoggerSettings loggerSettings = grpcSettings().build();
        ObjectRegistry objects = ObjectRegistry.empty();
        assertThatThrownBy(() -> new OtlpMessagesLogger(loggerSettings, objects)).hasMessageContaining("okhttp");
    }

    @Test
    void logsAgainOnceStoppedAndStarted() throws FixMessagesLogger.LoggingException {
        startLogger(grpcSettings().build());
        factory.stop(Deadline.immediate());

        factory.start();
        BatchingLogger logger = factory.instanciateLogger("engine", "test", SESSION, mock(MessageTypeRegistry.class));
        logger.start();
        logger.logEvent(UTCTime.of(Instant.now()), "connected");
        logger.stop(Deadline.immediate());

        assertThat(server.received()).isNotEmpty();
    }

    @Test
    void checksTheCollectorIsReachableByCallingTheLogsExportMethod() {
        BatchingLogger logger = startLogger(grpcSettings().build());

        assertThat(logger.isUnderlyingStorageResourceAvailable()).isTrue();

        assertThat(server.received()).isNotEmpty();
        assertThat(server.lastReceived().getTarget())
                .isEqualTo("/opentelemetry.proto.collector.logs.v1.LogsService/Export");
        assertThat(server.lastReceived().getHeaders().get("content-type")).startsWith("application/grpc");

        byte[] framed = Objects.requireNonNull(server.lastReceived().getBody()).toByteArray();
        assertThat(GrpcFraming.messageLength(framed, 0))
                .as("a marshalled LogsData, framed as gRPC requires")
                .isEqualTo(framed.length - GrpcFraming.HEADER_LENGTH);
    }

    @Test
    void reportsTheCollectorUnavailableWhenItRefusesTheCall() {
        server.respondWith(org.lolaf.staffix.api.grpc.GrpcStatus.UNAVAILABLE, "restarting");

        BatchingLogger logger = startLogger(grpcSettings().build());

        assertThat(logger.isUnderlyingStorageResourceAvailable())
                .as("a refused call is not a reachable collector")
                .isFalse();
    }

    @Test
    void describesItselfByTheMethodItCalls() {
        BatchingLogger logger = startLogger(grpcSettings().build());

        assertThat(logger.getShortName()).isEqualTo("OTLP");
        assertThat(logger.getUnderlyingStorageResourceDescription())
                .contains("grpc")
                .contains("/opentelemetry.proto.collector.logs.v1.LogsService/Export");
    }

    @Test
    void anEndpointThatIsNotAUrlIsRefused() {
        assertThat(SettingsChecker.violations(OtlpMessagesLoggerSettings.builder().otlpEndpointUrl("collector:4318").build()))
                .containsExactly("otlpEndpointUrl must be an http or https URL, got 'collector:4318'");
    }

    @Test
    void theTestSaysWhetherTheCollectorAcceptsLogs() throws IOException {
        OtlpMessagesLogger tested = new OtlpMessagesLogger(grpcSettings().build(), ObjectRegistry.of(Map.of("okhttp", OKHTTP)));
        Deadline deadline = Deadline.of(Duration.ofSeconds(30));

        assertThat(tested.test(deadline)).contains("The collector accepts logs");
        byte[] framed = Objects.requireNonNull(server.lastReceived().getBody()).toByteArray();
        assertThat(GrpcFraming.messageLength(framed, 0)).as("no log is sent").isZero();

        server.respondWith(org.lolaf.staffix.api.grpc.GrpcStatus.UNAUTHENTICATED, "who are you");
        assertThatThrownBy(() -> tested.test(deadline)).isInstanceOf(IOException.class).hasMessageContaining("who are you");
    }
}
