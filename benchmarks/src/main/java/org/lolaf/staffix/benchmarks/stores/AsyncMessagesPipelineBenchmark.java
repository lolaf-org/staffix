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

import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.pipeline.MessagesPipeline;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;
import org.lolaf.staffix.api.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.benchmarks.fix44.msg.MessageTypes;
import org.lolaf.staffix.benchmarks.impl.CallPacer;
import org.lolaf.staffix.benchmarks.impl.NoOpMessagesLogger;
import org.lolaf.staffix.benchmarks.stores.AbstractMessagesStoreBenchmark.FileSystem;
import org.lolaf.staffix.impl.session.ClockImpl;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.pipeline.async.AsyncQueueSettings;
import org.lolaf.staffix.pipeline.async.LoggerReaderSettings;
import org.lolaf.staffix.pipeline.async.StoreReaderSettings;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * What a session's thread pays to hand one sent message to the async messages pipeline, which stores and logs it. The
 * store and the logger drop everything, so only the queue is measured. Paced, and run, as
 * {@link AbstractMessagesStoreBenchmark} is, to be compared with the stores.
 */
@Warmup(iterations = 2, time = 3)
@Measurement(iterations = 3, time = 5)
@Fork(value = 1, jvmArgsPrepend = {
        "--add-opens", "java.base/jdk.internal.ref=ALL-UNNAMED",
        "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
        "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-opens", "java.base/java.nio=ALL-UNNAMED",
        "--add-opens", "java.base/java.nio.channels.spi=ALL-UNNAMED",
        "-Xmx2g", "-Xms2g"})
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Benchmark)
public class AsyncMessagesPipelineBenchmark {

    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(30);

    @Param({"SHM", "HUGE_SHM", "DISK"})
    FileSystem queueFileSystem;
    /**
     * 0 hands the store and the logger one message at a time.
     */
    @Param({"0", "100"})
    int eventsBatching;
    /**
     * False turns off the pretouch thread, which the default settings run.
     */
    @Param({"true", "false"})
    boolean pretouch;
    @Param({"20000"})
    int messagesPerSecond;
    @Param({"300"})
    int messageSize;

    private NoOpMessagesLogger logger;
    private FixMessagesStore store;
    private MessagesPipelines pipelines;
    private MessagesPipeline pipeline;
    private OutgoingMessagesPipeline outgoing;
    private ByteBuffer message;
    private long seqNum;
    private CallPacer pacer;

    @Setup(Level.Trial)
    public void start() throws IOException {
        deleteQueue();
        seqNum = 1;
        byte[] bytes = new byte[messageSize];
        Arrays.fill(bytes, (byte) 'X');
        message = ByteBuffer.wrap(bytes);
        store = new NoOpMessagesStore();
        store.start();
        logger = new NoOpMessagesLogger();
        logger.start();
        pipelines = pipelineSettings().instance();
        pipelines.start();
        pipeline = pipelines.newPipeline(context());
        outgoing = pipeline.getOutgoing();
        pipeline.getSession().start();
    }

    private AsyncMessagesPipelineSettings pipelineSettings() {
        AsyncQueueSettings.AsyncQueueSettingsBuilder<?, ?> queue = AsyncQueueSettings.builder()
                .directory(queueDirectory().toString());
        if (!pretouch) {
            queue.pretouchInterval(Duration.ZERO);
        }
        return AsyncMessagesPipelineSettings.builder()
                .queue(queue.build())
                .storeReader(StoreReaderSettings.builder().eventsBatching(eventsBatching).build())
                .loggerReader(LoggerReaderSettings.builder().eventsBatching(eventsBatching).build())
                .build();
    }

    private NotReplicatedContext context() {
        FixSessionId sessionId = FixSessionId.of("benchmark", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
        MessageTypeRegistry messageTypes = MessageTypeRegistry.Registry.getInstance(
                FixDictionaryId.of("benchmarks", FixRegularVersion.VERSION_44));
        FixMessagesLogger.Logger sessionLogger = logger.getLogger("engine", "instance", sessionId, messageTypes,
                NotReplicatedContext.NO_PROBES);
        return new NotReplicatedContext(sessionId, messageTypes, ClockImpl.get(),
                store.getStore(sessionId, NotReplicatedContext.NO_PROBES), sessionLogger, logger.settings());
    }

    @Setup(Level.Iteration)
    public void startPacing() {
        pacer = new CallPacer(messagesPerSecond);
    }

    @Setup(Level.Invocation)
    public void awaitCallDue() {
        pacer.awaitCallDue();
    }

    @Benchmark
    public void storeAndLogMessageSent() {
        outgoing.afterWrite(MessageTypes.Quote, seqNum++, message.rewind());
    }

    @TearDown(Level.Trial)
    public void stop() throws IOException {
        pipeline.getSession().stop(Deadline.of(DRAIN_TIMEOUT));
        pipelines.stop(Deadline.of(DRAIN_TIMEOUT));
        logger.stop(Deadline.of(DRAIN_TIMEOUT));
        store.stop(Deadline.of(DRAIN_TIMEOUT));
        deleteQueue();
        if (logger.getLoggedMessages() != seqNum - 1) {
            throw new IllegalStateException(logger.getLoggedMessages() + " messages logged of " + (seqNum - 1));
        }
    }

    private void deleteQueue() throws IOException {
        AbstractMessagesStoreBenchmark.deleteDirectory(queueDirectory());
    }

    private Path queueDirectory() {
        return queueFileSystem.directory("async-pipeline");
    }
}
