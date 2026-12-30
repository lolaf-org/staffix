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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.threading.FastThreadLocalThread;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.executor.IdleStrategyFactory;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.logging.VoidMessageLogger;
import org.lolaf.staffix.api.pipeline.MessagesPipeline;
import org.lolaf.staffix.api.pipeline.MessagesPipelineContext;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;
import org.lolaf.staffix.api.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.pipeline.async.pretoucher.PretouchThread;

import java.nio.ByteBuffer;
import java.util.concurrent.ThreadFactory;
import java.util.function.Supplier;

/**
 * The threads the sessions of one async pipeline share: those reading their queues for the stores, those reading them
 * for the loggers, and the one readying the queues' pages.
 */
final class AsyncMessagesPipelines extends Startable.SimpleStartable<MessagesPipelines> implements MessagesPipelines {

    private final AsyncMessagesPipelineSettings settings;
    private final ObjectRegistry objects;
    private final ThreadFactory threadFactory;
    private final QueueCustomizer queueCustomizer;
    private final QueueReaderThreads storeThreads;
    private final QueueReaderThreads loggerThreads;
    private final PretouchThread pretouchThread;

    AsyncMessagesPipelines(AsyncMessagesPipelineSettings settings, ObjectRegistry objects) {
        if (settings.getQueue() == null || settings.getQueue().getDirectory() == null) {
            throw new IllegalArgumentException("Async messages pipeline " + settings.getInstanceId() + ": queue with a "
                    + "directory is required, the directory of the sessions' queues");
        }
        this.settings = settings;
        this.objects = objects;
        this.threadFactory = objects.getOptional(settings.getThreadFactory()).orElse(FastThreadLocalThread::new);
        this.queueCustomizer = objects.getOptional(settings.getQueue().getQueueCustomizer()).orElse(QueueCustomizer.NONE);
        this.storeThreads = threads(SessionQueue.STORE_READER, settings.getStoreReader());
        this.loggerThreads = threads(SessionQueue.LOGGER_READER, settings.getLoggerReader());
        this.pretouchThread = new PretouchThread(settings.getInstanceId(), threadFactory, settings.getQueue().getPretouchInterval());
    }

    private static void addProbes(Probes probes, SessionQueue queue, QueueToStoreWriter storeWriter, QueueToLoggerWriter loggerWriter,
                                  @Nullable FixMessagesLoggerSettings loggerSettings) {
        probes.add(queue.getProbe());
        probes.add(storeWriter.getBacklogProbe());
        probes.add(storeWriter.getResourceProbe());
        if (loggerSettings != null) {
            probes.add(loggerWriter.getBacklogProbe());
            probes.add(loggerWriter.getResourceProbe());
        }
    }

    private QueueReaderThreads threads(String target, AsyncReaderSettings readerSettings) {
        int bufferSize = settings.getMessageByteBufferSize();
        Supplier<ByteBuffer> entryBuffers = settings.isUseDirectByteBuffer()
                ? () -> ByteBuffer.allocateDirect(bufferSize)
                : () -> ByteBuffer.allocate(bufferSize);
        IdleStrategyFactory idleStrategies = objects.getOptional(readerSettings.getReaderThreadsIdleStrategy())
                .orElse(QueueReaderThreads.DEFAULT_IDLE_STRATEGIES);
        return new QueueReaderThreads(readerSettings, threadFactory, idleStrategies, settings.getInstanceId() + "-" + target, entryBuffers);
    }

    @Override
    public String getInstanceId() {
        return settings.getInstanceId();
    }

    @Override
    public MessagesPipeline newPipeline(MessagesPipelineContext context) {
        FixMessagesLogger.Logger logger = context.getLogger();
        FixMessagesLoggerSettings loggerSettings = context.getLoggerSettings();
        QueueAndTargets queueAndTargets = newQueueAndTargets(context.getFixSessionId(), context.getStore(), context.getStoreSettings(), logger, loggerSettings,
                new QueueEntrySerde.ForLogger(context.getMessageTypeRegistry()), context.getProbes());
        SessionQueue queue = queueAndTargets.getQueue();
        AsyncSessionStore sessionStore = queueAndTargets.getStore();
        FixSessionMessagesStore guarded = context.guard(sessionStore);
        LoggedMessageFilter loggerFilter = loggerSettings == null ? (messageType, eventType) -> true
                : objects.getOptional(loggerSettings.getMessageFilter()).orElse(LoggedMessageFilter.NONE);
        ReplicationMode replicationMode = context.getReplicationMode();
        if (replicationMode == ReplicationMode.NONE) {
            return new AsyncMessagesPipeline(new AsyncOutgoingMessagesPipeline(sessionStore, queue, logger, loggerFilter, context.getClock()),
                    new AsyncIncomingMessagesPipeline(sessionStore, queue, logger, loggerFilter),
                    new AsyncSessionPipeline(queue, guarded, logger, queueAndTargets.getLoggerWriter()));
        }
        SessionReplication replication = context.newReplication(guarded);
        OutgoingMessagesPipeline outgoing = replicationMode.isSync()
                ? new SyncReplicatedAsyncOutgoingMessagesPipeline(sessionStore, queue, logger, loggerFilter, context.getClock(), replication)
                : new ReplicatedAsyncOutgoingMessagesPipeline(sessionStore, queue, logger, loggerFilter, context.getClock(), replication);
        return new AsyncMessagesPipeline(outgoing, new ReplicatedAsyncIncomingMessagesPipeline(sessionStore, queue, logger, loggerFilter, replication),
                new AsyncSessionPipeline(queue, replication.getStore(), logger, queueAndTargets.getLoggerWriter()));
    }

    @Override
    public FixSessionMessagesStore newStore(FixSessionId fixSessionId, FixSessionMessagesStore store,
                                            FixMessagesStoreSettings storeSettings, Probes probes) {
        QueueAndTargets queueAndTargets = newQueueAndTargets(fixSessionId, store, storeSettings, VoidMessageLogger.getInstance(), null,
                QueueEntrySerde.DROPPING_LOGS, probes);
        AsyncSessionPipeline logDroppingPipeline = new AsyncSessionPipeline(queueAndTargets.getQueue(), queueAndTargets.getStore(),
                VoidMessageLogger.getInstance(), queueAndTargets.getLoggerWriter());
        return new StandaloneAsyncSessionStore(queueAndTargets.getStore(), logDroppingPipeline, queueAndTargets.getQueue().getLoggerBacklog(),
                fixSessionId);
    }

    /**
     * @param loggerSettings null for a session without a logger, whose queue is still read for it
     */
    private QueueAndTargets newQueueAndTargets(FixSessionId fixSessionId, FixSessionMessagesStore store, FixMessagesStoreSettings storeSettings,
                                               FixMessagesLogger.Logger logger, @Nullable FixMessagesLoggerSettings loggerSettings,
                                               QueueEntrySerde loggerSerde, Probes probes) {
        SessionQueue queue = new SessionQueue(fixSessionId, settings.getQueue(), queueCustomizer, storeSettings.getAlertClearDelay(), pretouchThread);
        QueueToStoreWriter storeWriter = new QueueToStoreWriter(fixSessionId, queue, storeThreads, settings.getStoreReader(), store, storeSettings);
        QueueToLoggerWriter loggerWriter = new QueueToLoggerWriter(fixSessionId, queue, loggerThreads, settings.getLoggerReader(),
                logger, loggerSettings, loggerSerde);
        addProbes(probes, queue, storeWriter, loggerWriter, loggerSettings);
        return new QueueAndTargets(queue, new AsyncSessionStore(store, storeWriter, queue), loggerWriter);
    }

    @Override
    protected void startMe() throws StartStopException {
        storeThreads.start();
        loggerThreads.start();
        if (settings.getQueue().isPretouching()) {
            pretouchThread.start();
        }
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        pretouchThread.stop(stopDeadline);
        storeThreads.stop(stopDeadline);
        loggerThreads.stop(stopDeadline);
    }

    /**
     * A session's queue, the store writing through it and what reads it for the logger.
     */
    @Value
    private static class QueueAndTargets {
        SessionQueue queue;
        AsyncSessionStore store;
        QueueToLoggerWriter loggerWriter;
    }

    public static final class AsyncMessagesPipelinesFactoryImpl implements ComponentFactory<MessagesPipelines, AsyncMessagesPipelineSettings> {

        @Override
        public MessagesPipelines newInstance(AsyncMessagesPipelineSettings settings, ObjectRegistry objects) {
            return new AsyncMessagesPipelines(settings, objects);
        }

        @Override
        public Class<AsyncMessagesPipelineSettings> getSettingsClass() {
            return AsyncMessagesPipelineSettings.class;
        }
    }
}
