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
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.impl.pipeline.MessagesPipeline;
import org.lolaf.staffix.impl.pipeline.MessagesPipelineContext;
import org.lolaf.staffix.impl.pipeline.MessagesPipelines;
import org.lolaf.staffix.impl.pipeline.OutgoingMessagesPipeline;
import org.lolaf.staffix.impl.pipeline.ReplicatedStore;
import org.lolaf.staffix.stores.core.async.AsyncEventInstanceProvider;
import org.lolaf.staffix.stores.core.async.AsyncReaderSettings;
import org.lolaf.staffix.stores.core.async.AsyncStoreThreads;
import org.lolaf.staffix.stores.core.async.pretoucher.PretouchThread;

import java.nio.ByteBuffer;
import java.util.function.BiPredicate;

/**
 * The threads the sessions of one async pipeline share: those reading their queues for the stores, those reading them
 * for the loggers, and the one readying the queues' pages.
 */
final class AsyncMessagesPipelines extends Startable.SimpleStartable<MessagesPipelines> implements MessagesPipelines {

    private final AsyncMessagesPipelineSettings settings;
    private final AsyncStoreThreads<PipelineRecord> storeThreads;
    private final AsyncStoreThreads<PipelineRecord> loggerThreads;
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

    private AsyncStoreThreads<PipelineRecord> threads(String target, AsyncReaderSettings readerSettings) {
        int bufferSize = settings.getMessageByteBufferSize();
        AsyncEventInstanceProvider<PipelineRecord> records = settings.isUseDirectByteBuffer()
                ? released -> new PipelineRecord(ByteBuffer.allocateDirect(bufferSize), released)
                : released -> new PipelineRecord(ByteBuffer.allocate(bufferSize), released);
        return new AsyncStoreThreads<>(readerSettings, settings.getThreadFactory(), settings.getInstanceId() + "-" + target, records);
    }

    @Override
    public String getInstanceId() {
        return settings.getInstanceId();
    }

    @Override
    public MessagesPipeline newPipeline(MessagesPipelineContext context) {
        FixSessionId fixSessionId = context.getFixSessionId();
        FixSessionMessagesStore store = context.getStore();
        FixMessagesLogger.Logger logger = context.getLogger();
        FixMessagesLoggerSettings loggerSettings = context.getLoggerSettings();
        SessionQueue queue = new SessionQueue(fixSessionId, settings.getQueue(), context.getStoreSettings().getAlertClearDelay(), pretouchThread);
        StoreTarget storeTarget = new StoreTarget(fixSessionId, queue, storeThreads, settings.getStoreReader(), store, context.getStoreSettings());
        LoggerTarget loggerTarget = new LoggerTarget(fixSessionId, queue, loggerThreads, settings.getLoggerReader(), logger, loggerSettings,
                context.getMessageTypeRegistry());
        addProbes(context.getProbes(), queue, storeTarget, loggerTarget, loggerSettings);

        QueuedStore queuedStore = new QueuedStore(store, storeTarget, queue);
        FixSessionMessagesStore guarded = context.guard(queuedStore);
        BiPredicate<MessageType, LogEventType> loggerFilter = loggerSettings == null ? (messageType, eventType) -> true
                : loggerSettings.getMessageFilter();
        ReplicationMode replicationMode = context.getReplicationMode();
        if (replicationMode == ReplicationMode.NONE) {
            return new MessagesPipeline(new AsyncOutgoingMessagesPipeline(queuedStore, queue, logger, loggerFilter, context.getClock()),
                    new AsyncIncomingMessagesPipeline(queuedStore, queue, logger, loggerFilter),
                    new AsyncSessionPipeline(queue, guarded, logger, loggerTarget));
        }
        SessionReplication replication = context.replication(guarded);
        OutgoingMessagesPipeline outgoing = replicationMode.isSync()
                ? new SyncReplicatedOutgoingMessagesPipeline(queuedStore, queue, logger, loggerFilter, context.getClock(), replication)
                : new AsyncReplicatedOutgoingMessagesPipeline(queuedStore, queue, logger, loggerFilter, context.getClock(), replication);
        return new MessagesPipeline(outgoing, new AsyncReplicatedIncomingMessagesPipeline(queuedStore, queue, logger, loggerFilter, replication),
                new AsyncSessionPipeline(queue, new ReplicatedStore(guarded, replication), logger, loggerTarget));
    }

    @Override
    public FixSessionMessagesStore replicaStore(FixSessionId fixSessionId, FixSessionMessagesStore store,
                                                FixMessagesStoreSettings storeSettings, Probes probes) {
        SessionQueue queue = new SessionQueue(fixSessionId, settings.getQueue(), storeSettings.getAlertClearDelay(), pretouchThread);
        StoreTarget storeTarget = new StoreTarget(fixSessionId, queue, storeThreads, settings.getStoreReader(), store, storeSettings);
        LoggerTarget dropping = new LoggerTarget(fixSessionId, queue, loggerThreads, settings.getLoggerReader(), VoidMessageLogger.getInstance(),
                null, NoMessageTypes.INSTANCE);
        addProbes(probes, queue, storeTarget, dropping, null);
        QueuedStore queuedStore = new QueuedStore(store, storeTarget, queue);
        return new QueuedReplicaStore(queuedStore, new AsyncSessionPipeline(queue, queuedStore, VoidMessageLogger.getInstance(), dropping),
                queue.getLoggerBacklog(), fixSessionId);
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
