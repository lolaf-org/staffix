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
import org.lolaf.staffix.api.pipeline.IncomingMessagesPipeline;
import org.lolaf.staffix.api.pipeline.MessagesPipeline;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;
import org.lolaf.staffix.api.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.benchmarks.fix44.msg.MessageTypes;
import org.lolaf.staffix.benchmarks.impl.CallPacer;
import org.lolaf.staffix.benchmarks.impl.Directories;
import org.lolaf.staffix.benchmarks.impl.NoOpMessagesLogger;
import org.lolaf.staffix.benchmarks.stores.AbstractMessagesStoreBenchmark.FileSystem;
import org.lolaf.staffix.impl.pipeline.DirectMessagesPipelines;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.pipeline.async.AsyncQueueSettings;
import org.openjdk.jmh.annotations.*;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * What a session's thread pays to store and log one request received and its answer, sent from the callback: the calls
 * a session makes to its messages pipeline, in its order. The store and the logger drop everything, so only what is in
 * front of them is measured. Paced as {@link AbstractMessagesStoreBenchmark} is.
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
        DIRECT(null),
        /**
         * The async messages pipeline, one queue for both.
         */
        ASYNC_PIPELINE_SHM(FileSystem.SHM),
        ASYNC_PIPELINE_DISK(FileSystem.DISK);

        private final FileSystem queuesFileSystem;

        private MessagesPipelines newPipelines() {
            if (this == DIRECT) {
                return new DirectMessagesPipelines();
            }
            return AsyncMessagesPipelineSettings.builder()
                    .queue(AsyncQueueSettings.builder().directory(queuesDirectory().toString()).build())
                    .build()
                    .instance();
        }

        private Path queuesDirectory() {
            return queuesFileSystem.directory("request-and-answer");
        }

        private void cleanUp() {
            if (this != DIRECT) {
                Directories.delete(queuesDirectory());
            }
        }
    }

    @Param
    Storage storage;
    @Param({"20000"})
    int requestsPerSecond;
    @Param({"300"})
    int messageSize;

    private NoOpMessagesLogger logger;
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
    public void start() {
        storage.cleanUp();
        requestSeqNum = 1;
        answerSeqNum = 1;
        request = message();
        answer = message();
        logger = new NoOpMessagesLogger();
        NotReplicatedContext context = new NotReplicatedContext(logger);
        clock = context.getClock();
        pipelines = storage.newPipelines();
        pipelines.start();
        pipeline = pipelines.newPipeline(context);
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
    public void requestAndAnswer() {
        outgoing.afterWrite(MessageTypes.Quote, answerSeqNum++, answer.rewind());
        incoming.onApplicationMessageHandled(MessageTypes.QuoteRequest, ++requestSeqNum, receivedAt, request.rewind());
    }

    @TearDown(Level.Trial)
    public void stop() {
        pipeline.getSession().stop(Deadline.of(DRAIN_TIMEOUT));
        pipelines.stop(Deadline.of(DRAIN_TIMEOUT));
        storage.cleanUp();
        long expected = 2 * (answerSeqNum - 1);
        if (logger.getLoggedMessages() != expected) {
            throw new IllegalStateException(logger.getLoggedMessages() + " messages logged of " + expected);
        }
    }
}
