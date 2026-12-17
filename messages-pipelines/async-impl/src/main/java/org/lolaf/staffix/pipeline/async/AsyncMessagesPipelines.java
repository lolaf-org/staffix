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
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.ha.FixEngineHa.SessionReplication;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.VoidMessageLogger;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.impl.pipeline.MessagesPipeline;
import org.lolaf.staffix.impl.pipeline.MessagesPipelineContext;
import org.lolaf.staffix.impl.pipeline.MessagesPipelines;
import org.lolaf.staffix.impl.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.impl.pipeline.ReplicatedStore;
import org.lolaf.staffix.pipeline.async.pretoucher.PretouchThread;

import java.nio.ByteBuffer;
import java.util.function.BiPredicate;

/**
 * The threads the sessions of one async pipeline share: those reading their queues for the stores, those reading them
 * for the loggers, and the one readying the queues' pages.
 */
final class AsyncMessagesPipelines extends Startable.SimpleStartable<MessagesPipelines> implements MessagesPipelines {

    private final AsyncMessagesPipelineSettings settings;
    private final QueueReaderThreads<PipelineRecord> storeThreads;
    private final QueueReaderThreads<PipelineRecord> loggerThreads;
    private final PretouchThread pretouchThread;

    AsyncMessagesPipelines(AsyncMessagesPipelineSettings settings) {
        if (settings.getQueue() == null || settings.getQueue().getAsyncQueueDirectory() == null) {
            throw new IllegalArgumentException("Async messages pipeline " + settings.getInstanceId() + ": queue with an "
                    + "asyncQueueDirectory is required, the directory of the sessions' queues");
        }
        this.settings = settings;
        this.storeThreads = threads("store", settings.getStoreReader());
        this.loggerThreads = threads("logger", settings.getLoggerReader());
        this.pretouchThread = new PretouchThread(settings.getInstanceId(), settings.getThreadFactory(), settings.getQueue().getPretouchInterval());
    }

    private QueueReaderThreads<PipelineRecord> threads(String target, AsyncReaderSettings readerSettings) {
        int bufferSize = settings.getMessageByteBufferSize();
        AsyncEventInstanceProvider<PipelineRecord> records = settings.isUseDirectByteBuffer()
                ? released -> new PipelineRecord(ByteBuffer.allocateDirect(bufferSize), released)
                : released -> new PipelineRecord(ByteBuffer.allocate(bufferSize), released);
        return new QueueReaderThreads<>(readerSettings, settings.getThreadFactory(), settings.getInstanceId() + "-" + target, records);
    }

    @Override
    public String getInstanceId() {
        return settings.getInstanceId();
    }

    @Override
    public MessagesPipeline newPipeline(MessagesPipelineContext context) {
        FixMessagesLogger.Logger logger = context.getLogger();
        FixMessagesLoggerSettings loggerSettings = context.getLoggerSettings();
        Queueing queueing = queueing(context.getFixSessionId(), context.getStore(), context.getStoreSettings(), logger, loggerSettings,
                context.getMessageTypeRegistry(), context.getProbes());
        SessionQueue queue = queueing.getQueue();
        QueuedStore queuedStore = queueing.getStore();
        FixSessionMessagesStore guarded = context.guard(queuedStore);
        BiPredicate<MessageType, LogEventType> loggerFilter = loggerSettings == null ? (messageType, eventType) -> true
                : loggerSettings.getMessageFilter();
        ReplicationMode replicationMode = context.getReplicationMode();
        if (replicationMode == ReplicationMode.NONE) {
            return new MessagesPipeline(new AsyncOutgoingMessagesPipeline(queuedStore, queue, logger, loggerFilter, context.getClock()),
                    new AsyncIncomingMessagesPipeline(queuedStore, queue, logger, loggerFilter),
                    new AsyncSessionPipeline(queue, guarded, logger, queueing.getLoggerTarget()));
        }
        SessionReplication replication = context.replication(guarded);
        OutgoingMessagesPipeline outgoing = replicationMode.isSync()
                ? new SyncReplicatedOutgoingMessagesPipeline(queuedStore, queue, logger, loggerFilter, context.getClock(), replication)
                : new ReplicatedOutgoingMessagesPipeline(queuedStore, queue, logger, loggerFilter, context.getClock(), replication);
        return new MessagesPipeline(outgoing, new ReplicatedIncomingMessagesPipeline(queuedStore, queue, logger, loggerFilter, replication),
                new AsyncSessionPipeline(queue, new ReplicatedStore(guarded, replication), logger, queueing.getLoggerTarget()));
    }

    @Override
    public FixSessionMessagesStore replicaStore(FixSessionId fixSessionId, FixSessionMessagesStore store,
                                                FixMessagesStoreSettings storeSettings, Probes probes) {
        Queueing queueing = queueing(fixSessionId, store, storeSettings, VoidMessageLogger.getInstance(), null, NoMessageTypes.INSTANCE,
                probes);
        AsyncSessionPipeline dropsTheLogs = new AsyncSessionPipeline(queueing.getQueue(), queueing.getStore(),
                VoidMessageLogger.getInstance(), queueing.getLoggerTarget());
        return new QueuedReplicaStore(queueing.getStore(), dropsTheLogs, queueing.getQueue().getLoggerBacklog(), fixSessionId);
    }

    /**
     * @param loggerSettings null for a session without a logger, whose queue is still read for it
     */
    private Queueing queueing(FixSessionId fixSessionId, FixSessionMessagesStore store, FixMessagesStoreSettings storeSettings,
                              FixMessagesLogger.Logger logger, @Nullable FixMessagesLoggerSettings loggerSettings,
                              MessageTypeRegistry messageTypeRegistry, Probes probes) {
        SessionQueue queue = new SessionQueue(fixSessionId, settings.getQueue(), storeSettings.getAlertClearDelay(), pretouchThread);
        StoreTarget storeTarget = new StoreTarget(fixSessionId, queue, storeThreads, settings.getStoreReader(), store, storeSettings);
        LoggerTarget loggerTarget = new LoggerTarget(fixSessionId, queue, loggerThreads, settings.getLoggerReader(), logger, loggerSettings,
                messageTypeRegistry);
        addProbes(probes, queue, storeTarget, loggerTarget, loggerSettings);
        return new Queueing(queue, new QueuedStore(store, storeTarget, queue), loggerTarget);
    }

    private static void addProbes(Probes probes, SessionQueue queue, StoreTarget storeTarget, LoggerTarget loggerTarget,
                                  @Nullable FixMessagesLoggerSettings loggerSettings) {
        probes.add(queue.getProbe());
        probes.add(storeTarget.getBacklogProbe());
        probes.add(storeTarget.getResourceProbe());
        if (loggerSettings != null) {
            probes.add(loggerTarget.getBacklogProbe());
            probes.add(loggerTarget.getResourceProbe());
        }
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
    private static class Queueing {
        SessionQueue queue;
        QueuedStore store;
        LoggerTarget loggerTarget;
    }

    public static final class AsyncMessagesPipelinesFactoryImpl implements MessagesPipelinesFactory<AsyncMessagesPipelineSettings> {

        @Override
        public MessagesPipelines newInstance(AsyncMessagesPipelineSettings settings) {
            return new AsyncMessagesPipelines(settings);
        }

        @Override
        public Class<AsyncMessagesPipelineSettings> getSettingsClass() {
            return AsyncMessagesPipelineSettings.class;
        }
    }
}
