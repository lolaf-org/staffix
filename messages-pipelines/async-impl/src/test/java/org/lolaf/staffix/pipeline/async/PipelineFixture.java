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

import lombok.Getter;
import lombok.Setter;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.pipeline.MessagesPipeline;
import org.lolaf.staffix.api.pipeline.MessagesPipelineContext;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * One session's async pipeline over a recording store and logger, its queue in a directory of its own under target.
 */
class PipelineFixture implements AutoCloseable {

    private static final AtomicInteger DIRECTORIES = new AtomicInteger();

    final String queueDirectory;
    final List<String> lifecycle;
    final RecordingStore store;
    final RecordingLogger logger;
    final Map<String, Probe> probes;
    final Context context;
    private final List<AsyncMessagesPipelines> providers;
    ObjectRegistry objects;
    AsyncMessagesPipelines pipelines;
    MessagesPipeline pipeline;

    PipelineFixture() {
        this.queueDirectory = "./target/queues/" + System.currentTimeMillis() + "-" + DIRECTORIES.incrementAndGet();
        this.lifecycle = new CopyOnWriteArrayList<>();
        this.store = new RecordingStore(lifecycle);
        this.logger = new RecordingLogger(lifecycle);
        this.probes = new ConcurrentHashMap<>();
        this.context = new Context(store, logger, probes);
        this.providers = new CopyOnWriteArrayList<>();
        this.objects = ObjectRegistry.empty();
    }

    static final MessageType ORDER = MessageType.of("D", false);
    static final MessageType HEARTBEAT = MessageType.of("0", true);
    static final UTCTime RECEIVED_AT = new UTCTime.TimeImpl().from(1_700_000_000L, 123_456_789).asImmutable();

    static ByteBuffer message(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * An entry for the store only, holding {@code text} as its message.
     */
    static QueueEntry entry(String text) {
        QueueEntry queueEntry = new QueueEntry();
        queueEntry.setHeader(QueueEntryType.SENT_MESSAGE, QueueEntryTarget.STORE);
        queueEntry.setMessage(null, message(text));
        return queueEntry;
    }

    static QueueEntry entryToReadInto() {
        return new QueueEntry(ByteBuffer.allocate(64));
    }

    static String text(QueueEntry queueEntry) {
        return StandardCharsets.US_ASCII.decode(queueEntry.getMessage().duplicate()).toString();
    }

    void assertStored(String... writes) {
        await().untilAsserted(() -> assertThat(store.resource.writes).containsExactly(writes));
    }

    void assertLogged(String... writes) {
        await().untilAsserted(() -> assertThat(logger.resource.writes).containsExactly(writes));
    }

    AsyncMessagesPipelineSettings.AsyncMessagesPipelineSettingsBuilder<?, ?> settings() {
        return AsyncMessagesPipelineSettings.builder().queue(AsyncQueueSettings.builder().directory(queueDirectory).build());
    }

    static AsyncMessagesPipelineSettings.AsyncMessagesPipelineSettingsBuilder<?, ?> batching(
            AsyncMessagesPipelineSettings.AsyncMessagesPipelineSettingsBuilder<?, ?> settings, int batch) {
        return settings.storeReader(StoreReaderSettings.builder().eventsBatching(batch).batchingFlushInterval(Duration.ofMillis(20)).build())
                .loggerReader(LoggerReaderSettings.builder().eventsBatching(batch).batchingFlushInterval(Duration.ofMillis(20)).build());
    }

    PipelineFixture start() {
        return start(settings().build());
    }

    PipelineFixture start(AsyncMessagesPipelineSettings settings) {
        create(settings);
        pipeline.getSession().start();
        return this;
    }

    void create(AsyncMessagesPipelineSettings settings) {
        pipelines = new AsyncMessagesPipelines(settings, objects);
        providers.add(pipelines);
        pipelines.start();
        pipeline = pipelines.newPipeline(context);
    }

    /**
     * Another session, with its own store and logger, on the threads of this one; not started.
     */
    PipelineFixture otherSession() {
        PipelineFixture other = new PipelineFixture();
        other.context.setFixSessionId(FixSessionId.of("other", FixRegularVersion.VERSION_44, "SENDER", "TARGET"));
        other.pipeline = pipelines.newPipeline(other.context);
        return other;
    }

    static List<String> threadsNamed(String prefix) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .map(Thread::getName)
                .filter(name -> name.startsWith(prefix))
                .collect(Collectors.toList());
    }

    void stop(Deadline deadline) {
        pipeline.getSession().stop(deadline);
    }

    long pendingStoreWrites() {
        return context.guarded.getPendingWrites();
    }

    long lostStoreWrites() {
        return context.guarded.getLostWrites();
    }

    Optional<Alert> alert(String probeName) {
        return probes.get(probeName).getEvaluator().evaluate();
    }

    @Override
    public void close() {
        if (pipeline != null) {
            stop(Deadline.immediate());
        }
        providers.forEach(provider -> provider.stop(Deadline.of(Duration.ofSeconds(5))));
    }

    @Getter
    @Setter
    static class Context implements MessagesPipelineContext {

        private FixSessionId fixSessionId;
        private MessageTypeRegistry messageTypeRegistry;
        private Clock clock;
        private Probes probes;
        private FixSessionMessagesStore store;
        private FixMessagesStoreSettings storeSettings;
        private FixMessagesLogger.Logger logger;
        @Nullable
        private FixMessagesLoggerSettings loggerSettings;
        private ReplicationMode replicationMode;
        private FixSessionMessagesStore guarded;
        private SessionReplication sessionReplication;
        private FixSessionMessagesStore readByReplication;

        Context(FixSessionMessagesStore store, FixMessagesLogger.Logger logger, Map<String, Probe> probesByName) {
            this.fixSessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "TARGET");
            this.messageTypeRegistry = mock(MessageTypeRegistry.class);
            when(messageTypeRegistry.find(ORDER.codeHash())).thenReturn(ORDER);
            when(messageTypeRegistry.find(HEARTBEAT.codeHash())).thenReturn(HEARTBEAT);
            this.clock = Clock.VoidClock.getInstance();
            this.probes = mock(Probes.class);
            doAnswer(added -> probesByName.put(added.<Probe>getArgument(0).getName(), added.getArgument(0))).when(probes).add(any());
            this.store = store;
            this.storeSettings = mock(FixMessagesStoreSettings.class);
            when(storeSettings.getResourceCheckInterval()).thenReturn(Duration.ofMillis(20));
            when(storeSettings.getAlertClearDelay()).thenReturn(Duration.ZERO);
            this.logger = logger;
            this.loggerSettings = mock(FixMessagesLoggerSettings.class);
            when(loggerSettings.getResourceCheckInterval()).thenReturn(Duration.ofMillis(20));
            when(loggerSettings.getAlertClearDelay()).thenReturn(Duration.ZERO);
            this.replicationMode = ReplicationMode.NONE;
        }

        @Override
        public FixSessionMessagesStore guard(FixSessionMessagesStore store) {
            guarded = store;
            return store;
        }

        @Override
        public FixMessagesLogger.Logger guard(FixMessagesLogger.Logger logger) {
            return logger;
        }

        @Override
        public SessionReplication newReplication(FixSessionMessagesStore store) {
            readByReplication = store;
            return sessionReplication;
        }
    }
}
