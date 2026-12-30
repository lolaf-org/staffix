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
package org.lolaf.staffix.pipeline.async;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixAcceptorBuilder;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.FixInitiatorBuilder;
import org.lolaf.staffix.api.FixInitiatorTarget;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.version.FixApiVersion;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.fix44.encoders.EmailEncoder;
import org.lolaf.staffix.fix44.fields.EmailType;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.file.FileMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestPorts;
import org.lolaf.staffix.tests.TestingFixMessagesLoggerSettings;
import org.lolaf.staffix.tests.TestingLogger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An initiator and an acceptor, each on an async pipeline over a file store: what they store and log, a resend read
 * back through the queue, and a restart going on from the stored sequence numbers.
 */
class TestAsyncMessagesPipelineInAnEngine {

    private static final String INITIATOR = "INITIATOR";
    private static final String ACCEPTOR = "ACCEPTOR";

    private String directory;
    private int port;
    private Side initiator;
    private Side acceptor;

    @BeforeEach
    void setup() {
        directory = "./target/engines/" + System.nanoTime();
        port = TestPorts.findFree();
    }

    @AfterEach
    void shutdown() {
        stop();
    }

    private void start() {
        acceptor = new Side(ACCEPTOR, INITIATOR, FixSession.FixSessionType.ACCEPTOR);
        initiator = new Side(INITIATOR, ACCEPTOR, FixSession.FixSessionType.INITIATOR);
        acceptor.engine.newAcceptor(FixAcceptorBuilder.builder().bindAddress(new InetSocketAddress("localhost", port)).build()).start();
        initiator.engine.newInitiator(FixInitiatorBuilder.builder()
                .mainTarget(FixInitiatorTarget.builder().fixSessionId(initiator.settings.getFixSessionId())
                        .connectAddress(new InetSocketAddress("localhost", port)).build())
                .connectionRetry(Duration.ofMillis(100))
                .build()).start();
        awaitLoggedIn();
    }

    private void awaitLoggedIn() {
        await().untilAsserted(() -> assertThat(initiator.session.isLoggedIn() && acceptor.session.isLoggedIn()).isTrue());
    }

    private void stop() {
        initiator.engine.stop(Deadline.of(Duration.ofSeconds(10)));
        acceptor.engine.stop(Deadline.of(Duration.ofSeconds(10)));
    }

    private static void awaitMessage(List<String> messages, String... contents) {
        await().untilAsserted(() -> assertThat(messages).anySatisfy(message -> assertThat(message).contains(contents)));
    }

    @Test
    void messagesAreLoggedByBothSidesAndResentFromTheStore() {
        start();

        initiator.send("first");
        awaitMessage(initiator.logger.getOutgoingMessages(), "147=first");
        awaitMessage(acceptor.logger.getIncomingMessages(), "147=first");

        initiator.session.logoutPermanently("going offline");
        await().untilAsserted(() -> assertThat(initiator.session.isConnected()).isFalse());
        assertThat(initiator.send("while offline")).succeedsWithin(Duration.ofSeconds(10))
                .as("numbered and stored before the session is back").isInstanceOf(IOException.class);
        initiator.session.logon();
        awaitLoggedIn();

        awaitMessage(acceptor.logger.getIncomingMessages(), "147=while offline", "43=Y");
        awaitMessage(initiator.logger.getOutgoingMessages(), "147=while offline", "43=Y");
        assertThat(initiator.logger.getConcurrentCalls()).isEmpty();
        assertThat(initiator.logger.getCallingThreads()).allMatch(thread -> thread.contains("logger"));
    }

    @Test
    void aRestartGoesOnFromTheStoredSequenceNumbers() {
        start();
        initiator.send("before");
        awaitMessage(acceptor.logger.getIncomingMessages(), "147=before", "34=2\u0001");

        stop();
        start();
        initiator.send("after");

        awaitMessage(acceptor.logger.getIncomingMessages(), "147=after");
        assertThat(acceptor.logger.getIncomingMessages()).noneMatch(message -> message.contains("34=1\u0001"));
        assertThat(acceptor.logger.getIncomingMessages()).noneMatch(message -> message.contains("35=2\u0001"));
        assertThat(initiator.logger.getIncomingMessages()).noneMatch(message -> message.contains("35=2\u0001"));
    }

    private final class Side {

        private final FixSessionSettings settings;
        private final TestingLogger logger;
        private final FixEngine engine;
        private volatile FixSession session;

        private Side(String compId, String peerCompId, FixSession.FixSessionType type) {
            this.settings = FixSessionSettings.builder()
                    .fixSessionId(FixSessionId.of("test", FixRegularVersion.VERSION_44, compId, peerCompId))
                    .fixSessionType(type)
                    .build();
            this.logger = new TestingLogger(compId);
            FixApplication application = mock(FixApplication.class);
            when(application.getFixApiVersion()).thenReturn(FixApiVersion.of(FixRegularVersion.VERSION_44));
            when(application.getDictionaryId()).thenReturn(FixDictionaryId.of(FixRegularVersion.VERSION_44));
            when(application.validateLogon(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
            when(application.setup(any(), any(), any())).thenReturn(List.of());
            when(application.onResendRequest(any(), any(), any())).thenReturn(true);
            doAnswer(created -> session = created.getArgument(0)).when(application).onSessionCreated(any(), any(), any(), any());
            this.engine = FixEngineBuilder.builder()
                    .instanceId(compId)
                    .componentsStore(MemoryComponentsStoreSettings.builder()
                            .fixMessagesStore(FileMessageStoreSettings.builder().storageDirectoryPath(directory + "/" + compId + "/store").build())
                            .fixMessagesLogger(TestingFixMessagesLoggerSettings.builder().testingLogger(logger).build())
                            .messagesPipeline(AsyncMessagesPipelineSettings.builder()
                                    .queue(AsyncQueueSettings.builder().directory(directory + "/" + compId + "/queue").build())
                                    .build())
                            .build())
                    .fixApplicationFactory(SimpleApplicationFactorySettings.builder()
                            .application(ComponentSettings.DEFAULT_INSTANCE_ID, application).build())
                    .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().fixSessionSetting(settings).build())
                    .build().instance();
            engine.start();
        }

        private CompletableFuture<Exception> send(String subject) {
            EmailEncoder email = session.newEncoder(EmailEncoder.class);
            email.begin().setEmailType(EmailType.EmailTypeValues.NEW).setEmailThreadID("thread").setSubject(subject);
            email.addNoLinesOfText(1).setText("text");
            CompletableFuture<Exception> outcome = new CompletableFuture<>();
            session.send(email, null, (error, sent, unused) -> sent.complete(error), outcome, null);
            return outcome;
        }
    }
}
