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
package org.lolaf.staffix.benchmarks.stores;

import lombok.RequiredArgsConstructor;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.benchmarks.fix44.msg.MessageTypes;
import org.lolaf.staffix.benchmarks.impl.CallPacer;
import org.lolaf.staffix.benchmarks.impl.NoOpMessagesLogger;
import org.lolaf.staffix.benchmarks.stores.AbstractMessagesStoreBenchmark.FileSystem;
import org.lolaf.staffix.impl.pipeline.IncomingMessagesPipeline;
import org.lolaf.staffix.impl.pipeline.MessagesPipeline;
import org.lolaf.staffix.impl.pipeline.MessagesPipelineContext;
import org.lolaf.staffix.impl.pipeline.MessagesPipelines;
import org.lolaf.staffix.impl.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.impl.session.ClockImpl;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.stores.core.async.AsyncQueueSettings;
import org.lolaf.staffix.stores.core.async.AsyncStoreSettings;
import org.lolaf.staffix.stores.loggers.async.AsyncMessagesLoggerSettings;
import org.lolaf.staffix.stores.messages.async.AsyncMessagesStoreSettings;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * What a session's thread pays to store and log one request received and its answer, sent from the callback: the calls
 * a session makes to its messages pipeline, in its order. The store and the logger drop everything, so only what is in front of them is
 * measured. Paced as {@link AbstractMessagesStoreBenchmark} is.
 */
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 5, time = 5)
@Fork(value = 3, jvmArgsPrepend = {
        "--enable-native-access=ALL-UNNAMED",
        "-XX:-RestrictContended", "-XX:ContendedPaddingWidth=64", "-XX:AutoBoxCacheMax=65536",
        "--add-opens", "java.base/jdk.internal.ref=ALL-UNNAMED",
        "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
        "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-opens", "java.base/java.nio=ALL-UNNAMED",
        "--add-opens", "java.base/java.nio.channels.spi=ALL-UNNAMED",
        "-Xmx1g", "-Xms1g"})
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Benchmark)
public class RequestAndAnswerStorageBenchmark {

    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(30);

    @RequiredArgsConstructor
    public enum Storage {
        /**
         * The store and the logger called directly: what the benchmark itself costs, as they do nothing.
         */
        DIRECT(null, false),
        /**
         * The async store and the async logger, each with its queue.
         */
        ASYNC_WRAPPERS_SHM(FileSystem.SHM, false),
        ASYNC_WRAPPERS_DISK(FileSystem.DISK, false),
        /**
         * The async messages pipeline, one queue for both.
         */
        ASYNC_PIPELINE_SHM(FileSystem.SHM, true),
        ASYNC_PIPELINE_DISK(FileSystem.DISK, true);

        private final FileSystem queuesFileSystem;
        private final boolean asyncPipeline;

        private FixMessagesStoreSettings store() {
            return this == DIRECT || asyncPipeline ? NoOpMessagesStore.Settings.INSTANCE : AsyncMessagesStoreSettings.builder()
                    .asyncStoreSettings(queue())
                    .wrappedFixMessagesStoreSettings(NoOpMessagesStore.Settings.INSTANCE)
                    .build();
        }

        private FixMessagesLoggerSettings logger(NoOpMessagesLogger logger) {
            return this == DIRECT || asyncPipeline ? logger.settings() : AsyncMessagesLoggerSettings.builder()
                    .asyncStoreSettings(queue())
                    .wrappedLoggerSettings(logger.settings())
                    .build();
        }

        private AsyncMessagesPipelineSettings pipeline() {
            return AsyncMessagesPipelineSettings.builder()
                    .queue(AsyncQueueSettings.builder().asyncQueueDirectory(queuesDirectory().toString()).build())
                    .build();
        }

        private AsyncStoreSettings queue() {
            return AsyncStoreSettings.builder().asyncQueueDirectory(queuesDirectory().toString()).build();
        }

        private Path queuesDirectory() {
            return queuesFileSystem.directory("request-and-answer");
        }

        private void cleanUp() throws IOException {
            if (this != DIRECT) {
                AbstractMessagesStoreBenchmark.deleteDirectory(queuesDirectory());
            }
        }
    }

    @Param
    Storage storage;
    @Param({"20000"})
    int requestsPerSecond;
    @Param({"300"})
    int messageSize;

    private NoOpMessagesLogger droppingLogger;
    private FixMessagesStore store;
    private FixMessagesLogger logger;
    private MessagesPipelines pipelines;
    private MessagesPipeline pipeline;
    private OutgoingMessagesPipeline outgoing;
    private IncomingMessagesPipeline incoming;
    private Clock clock;
    private UTCTime receivedAt;
    private ByteBuffer request;
    private ByteBuffer answer;
    private long requestSeqNum;
    private long answerSeqNum;
    private CallPacer pacer;

    @Setup(Level.Trial)
    public void start() throws Exception {
        storage.cleanUp();
        clock = ClockImpl.get();
        requestSeqNum = 1;
        answerSeqNum = 1;
        request = message();
        answer = message();
        droppingLogger = new NoOpMessagesLogger();
        store = storage.store().instance();
        store.start();
        logger = storage.logger(droppingLogger).instance();
        logger.start();
        FixSessionId sessionId = FixSessionId.of("benchmark", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
        Probes noProbes = new NoProbes();
        MessageTypeRegistry messageTypes = MessageTypeRegistry.Registry.getInstance(FixDictionaryId.of("benchmarks", FixRegularVersion.VERSION_44));
        FixSessionMessagesStore sessionStore = store.getStore(sessionId, noProbes);
        FixMessagesLogger.Logger sessionLogger = logger.getLogger("engine", "instance", sessionId, messageTypes, noProbes);
        if (storage.asyncPipeline) {
            pipelines = MessagesPipelines.of(storage.pipeline());
            pipelines.start();
            pipeline = pipelines.newPipeline(new Context(sessionId, messageTypes, clock, noProbes, sessionStore,
                    sessionLogger, droppingLogger.settings()));
        } else {
            pipeline = MessagesPipeline.direct(sessionStore, sessionLogger, clock);
        }
        outgoing = pipeline.getOutgoing();
        incoming = pipeline.getIncoming();
        pipeline.getSession().start();
    }

    private ByteBuffer message() {
        byte[] bytes = new byte[messageSize];
        Arrays.fill(bytes, (byte) 'X');
        return ByteBuffer.wrap(bytes);
    }

    @Setup(Level.Iteration)
    public void startPacing() {
        pacer = new CallPacer(requestsPerSecond);
    }

    @Setup(Level.Invocation)
    public void awaitRequestDue() {
        pacer.awaitCallDue();
        receivedAt = clock.now().asImmutable();
    }

    @Benchmark
    public void requestAndAnswer() throws Exception {
        outgoing.afterWrite(MessageTypes.Quote, answerSeqNum++, answer.rewind());
        incoming.onHandled(MessageTypes.QuoteRequest, ++requestSeqNum, receivedAt, request.rewind());
    }

    @TearDown(Level.Trial)
    public void stop() throws Exception {
        pipeline.getSession().stop(Deadline.of(DRAIN_TIMEOUT));
        if (pipelines != null) {
            pipelines.stop(Deadline.of(DRAIN_TIMEOUT));
        }
        logger.stop(Deadline.of(DRAIN_TIMEOUT));
        store.stop(Deadline.of(DRAIN_TIMEOUT));
        storage.cleanUp();
        long expected = 2 * (answerSeqNum - 1);
        if (droppingLogger.getLoggedMessages() != expected) {
            throw new IllegalStateException(droppingLogger.getLoggedMessages() + " messages logged of " + expected);
        }
    }

    @RequiredArgsConstructor
    private static class Context implements MessagesPipelineContext {

        private final FixSessionId fixSessionId;
        private final MessageTypeRegistry messageTypeRegistry;
        private final Clock clock;
        private final Probes probes;
        private final FixSessionMessagesStore store;
        private final FixMessagesLogger.Logger logger;
        private final FixMessagesLoggerSettings loggerSettings;

        @Override
        public FixSessionId getFixSessionId() {
            return fixSessionId;
        }

        @Override
        public MessageTypeRegistry getMessageTypeRegistry() {
            return messageTypeRegistry;
        }

        @Override
        public Clock getClock() {
            return clock;
        }

        @Override
        public Probes getProbes() {
            return probes;
        }

        @Override
        public FixSessionMessagesStore getStore() {
            return store;
        }

        @Override
        public FixMessagesStoreSettings getStoreSettings() {
            return NoOpMessagesStore.Settings.INSTANCE;
        }

        @Override
        public FixMessagesLogger.Logger getLogger() {
            return logger;
        }

        @Override
        public FixMessagesLoggerSettings getLoggerSettings() {
            return loggerSettings;
        }

        @Override
        public FixSessionMessagesStore guard(FixSessionMessagesStore store) {
            return store;
        }

        @Override
        public FixMessagesLogger.Logger guard(FixMessagesLogger.Logger logger) {
            return logger;
        }

        @Override
        public ReplicationMode getReplicationMode() {
            return ReplicationMode.NONE;
        }

        @Override
        public SessionReplication replication(FixSessionMessagesStore store) {
            throw new UnsupportedOperationException("Not replicated");
        }
    }

    private static class NoProbes implements Probes {

        @Override
        public void add(Probe probe) {
            // nothing to do
        }

        @Override
        public boolean remove(String name) {
            return false;
        }

        @Override
        public List<Probe> list() {
            return List.of();
        }
    }
}
