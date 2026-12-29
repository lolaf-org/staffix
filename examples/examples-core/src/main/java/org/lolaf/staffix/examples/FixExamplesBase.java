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
package org.lolaf.staffix.examples;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import lombok.extern.slf4j.Slf4j;
import net.openhft.affinity.Affinity;
import org.apache.logging.log4j.LogManager;
import org.lolaf.betty.api.settings.IOWorkersGroupSettings;
import org.lolaf.betty.api.ss.IdleStrategySelectStrategy;
import org.lolaf.betty.api.ss.WakeupSelectStrategy;
import org.lolaf.ringos.Deadline;
import org.lolaf.ringos.idling.BackoffIdleStrategy;
import org.lolaf.ringos.idling.BusySpinIdleStrategy;
import org.lolaf.ringos.idling.IdleStrategy;
import org.lolaf.ringos.idling.WaitNotifyIdleStrategy;
import org.lolaf.ringos.threading.FastThreadLocalThread;
import org.lolaf.ringos.timer.WheelTimer;
import org.lolaf.staffix.admin.jmx.JmxAdminApiSettings;
import org.lolaf.staffix.alerting.slf4j.Slf4jAlertsPublisherSettings;
import org.lolaf.staffix.api.*;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.alerting.AlertLevel;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.executor.MessageExecutorSettings;
import org.lolaf.staffix.api.grpc.GrpcSenderFactory;
import org.lolaf.staffix.api.http.HttpSenderFactory;
import org.lolaf.staffix.api.http.HttpSenderSettings;
import org.lolaf.staffix.api.http.HttpVersion;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.monitoring.FixMonitoringConstants;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.http.jetty.JettyGrpcSender;
import org.lolaf.staffix.http.jetty.JettyHttpSender;
import org.lolaf.staffix.impl.FixEngineVersion;
import org.lolaf.staffix.monitoring.micrometer.MeterRegistryConsumer;
import org.lolaf.staffix.monitoring.micrometer.otlp.OtlpMicrometerMonitoringManagerSettings;
import org.lolaf.staffix.pipeline.async.*;
import org.lolaf.staffix.plugins.async.AsyncFixSessionsPluginSettings;
import org.lolaf.staffix.plugins.throttling.ThrottlingFixSessionsPluginSettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.loggers.file.FileMessagesLoggerSettings;
import org.lolaf.staffix.stores.loggers.otlp.OtlpMessagesLoggerSettings;
import org.lolaf.staffix.stores.loggers.slf4j.Slf4jMessagesLoggerSettings;
import org.lolaf.staffix.stores.messages.file.FileMessageStoreSettings;
import org.lolaf.staffix.stores.messages.jdbc.JdbcMessageStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tracing.otlp.OtelTracing;
import org.lolaf.staffix.tracing.otlp.OtelTracingSettings;
import org.lolaf.staffix.tracing.otlp.sender.StaffixHttpSenderProvider;
import org.lolaf.staffix.tracing.otlp.sender.grpc.StaffixGrpcSenderProvider;
import org.slf4j.Logger;
import picocli.CommandLine;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.sql.DataSource;

@Slf4j
class FixExamplesBase {

    static final Duration ENGINE_STOP_TIMEOUT = Duration.ofSeconds(10);
    static final String ACCEPTOR = "ACCEPTOR";
    static final String INITIATOR = "INITIATOR";
    static final String ALERTS_PUBLISHER = "alerts";

    private static final Pattern SECRET_OPTION = Pattern.compile("(?i)auth|password|secret|token|credential");
    private static final int ASYNC_EVENTS_BATCHING = 1024;
    private static final Duration ASYNC_BATCHING_FLUSH_INTERVAL = Duration.ofMillis(250);

    private static final ObjectRef<DataSource> MESSAGES_DB = ObjectRef.of("messages-db", DataSource.class);
    private static final ObjectRef<HttpSenderFactory> OTLP_HTTP_CLIENT = ObjectRef.of("otlp-http-client", HttpSenderFactory.class);
    private static final ObjectRef<GrpcSenderFactory> OTLP_GRPC_CLIENT = ObjectRef.of("otlp-grpc-client", GrpcSenderFactory.class);
    private static final ObjectRef<MeterRegistryConsumer> JVM_METERS = ObjectRef.of("jvm-meters", MeterRegistryConsumer.class);

    static String getInitiatorSenderCompId(int i) {
        return INITIATOR + "_" + i;
    }

    static String getInitiatorSessionId(int i) {
        return "initiator-session-" + i;
    }

    static FixSessionId makeFixSessionId(String id, String senderCompId, String targetCompId, String group) {
        return FixSessionId.of(FixRegularVersion.VERSION_44, FixSessionId.FixSessionIdBuilder.builder()
                .name(id)
                .senderCompID(senderCompId)
                .targetCompID(targetCompId)
                .group(group).build());
    }

    private static HttpSenderSettings otlpHttpSenderSettings(ExampleOptions options) {
        HttpSenderSettings.HttpSenderSettingsBuilder settings = HttpSenderSettings.builder();
        if (options.getMonitoringAuthHeader() != null) {
            settings.header("Authorization", "Basic " + options.getMonitoringAuthHeader());
        }
        return settings.build();
    }

    private static HttpSenderFactory otlpHttpSenderFactory(ExampleOptions options) {
        HttpVersion version = options.getOtlpHttpVersion();
        return (settings, objects) -> new JettyHttpSender(settings, objects, null, version);
    }

    private static void bindJvmMeters(MeterRegistry registry) {
        new JvmMemoryMetrics().bindTo(registry);
        new ProcessorMetrics().bindTo(registry);
        new JvmThreadMetrics().bindTo(registry);
    }

    public static void logConfiguration(Logger log, Object example) {
        log.info("Example running with Java {}", Runtime.version());
        try {
            if (log.isInfoEnabled()) {
                log.info("{}", describeConfiguration(example));
            }
        } catch (RuntimeException e) {
            log.warn("Could not log the {} configuration", example.getClass().getSimpleName(), e);
        }
    }

    private static String describeConfiguration(Object example) {
        Map<Class<?>, List<CommandLine.Model.OptionSpec>> optionsByOwner = new LinkedHashMap<>();
        for (CommandLine.Model.OptionSpec option : new CommandLine(example).getCommandSpec().options()) {
            if (option.usageHelp() || option.versionHelp()) {
                // picocli's own --help/--version mixin: nothing the example was configured with
                continue;
            }
            Object userObject = option.userObject();
            Class<?> owner = userObject instanceof Field ? ((Field) userObject).getDeclaringClass() : example.getClass();
            optionsByOwner.computeIfAbsent(owner, key -> new ArrayList<>()).add(option);
        }

        StringBuilder report = new StringBuilder("Starting ").append(example.getClass().getSimpleName())
                .append(" with ('*' set on the command line, '-' left at its default):");
        optionsByOwner.forEach((owner, options) -> {
            report.append("\n  ").append(owner.getSimpleName());
            int switchWidth = options.stream().mapToInt(option -> option.longestName().length()).max().orElse(0);
            int nameWidth = options.stream().mapToInt(option -> optionName(option).length()).max().orElse(0);
            for (CommandLine.Model.OptionSpec option : options) {
                String value = renderValue(option);
                report.append("\n    ").append(isDefault(option, value) ? '-' : '*').append(' ')
                        .append(pad(option.longestName(), switchWidth)).append("  ")
                        .append(pad(optionName(option), nameWidth)).append(" = ").append(value);
            }
        });
        return report.toString();
    }

    private static String optionName(CommandLine.Model.OptionSpec option) {
        Object userObject = option.userObject();
        return userObject instanceof Field ? ((Field) userObject).getName() : option.longestName();
    }

    private static String renderValue(CommandLine.Model.OptionSpec option) {
        Object value = option.getValue();
        if (value == null) {
            return "<none>";
        }
        String rendered = value.getClass().isArray() ? Arrays.deepToString(new Object[]{value}) : String.valueOf(value);
        if (SECRET_OPTION.matcher(optionName(option)).find() && !rendered.isEmpty()) {
            return "<set, masked>";
        }
        return rendered.isEmpty() ? "<empty>" : rendered;
    }

    private static boolean isDefault(CommandLine.Model.OptionSpec option, String rendered) {
        String defaultValue = option.defaultValue();
        return defaultValue == null ? "<none>".equals(rendered) : defaultValue.equals(rendered)
                || (defaultValue.isEmpty() && "<empty>".equals(rendered));
    }

    private static String pad(String value, int width) {
        StringBuilder padded = new StringBuilder(value);
        while (padded.length() < width) {
            padded.append(' ');
        }
        return padded.toString();
    }

    public static void waitForUserInput(Logger log) {
        log.info("Press any key to start the example");
        try {
            while (System.in.available() == 0) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static WheelTimer createThrottlingTimer(Duration throttling, int clientsCount, ExampleOptions options) {
        if (throttling.isZero()) {
            return null;
        }
        long delayNanos = throttling.toNanos();
        long tickNanos = Math.max(1_000L, delayNanos / 16);
        int wheelSize = nextPowerOfTwo(Math.max(64, (int) ((delayNanos / tickNanos) * 4)));
        int submissionQueueSize = nextPowerOfTwo(Math.max(64, clientsCount * 4));
        WheelTimer timer = new WheelTimer(tickNanos, wheelSize, submissionQueueSize, true);
        IdleStrategy idle = options.isLowLatency() ? BusySpinIdleStrategy.getInstance() : new BackoffIdleStrategy();
        ThreadFactory tf = r -> {
            Thread t = options.isCpuAffinity() ? new FastThreadLocalThreadWithAffinity(r) : new Thread(r);
            t.setName("throttling-timer");
            return t;
        };
        log.info("Starting throttling WheelTimer: tickNanos={}, wheelSize={}, submissionQueueSize={}, idle={}",
                tickNanos, wheelSize, submissionQueueSize, idle.getClass().getSimpleName());
        timer.startOwnThread(idle, tf);
        return timer;
    }

    public static void stopThrottlingTimer(WheelTimer timer) {
        if (timer != null) {
            timer.stop(Duration.ofSeconds(5));
        }
    }

    private static int nextPowerOfTwo(int v) {
        if (v <= 1) {
            return 1;
        }
        return Integer.highestOneBit(v - 1) << 1;
    }

    public static void shutdownInitiators(Collection<FixInitiator> initiators) {
        shutdownInitiators(initiators.toArray(initiators.toArray(new FixInitiator[0])));
    }

    public static void shutdownInitiators(FixInitiator... initiators) {
        List<Thread> threads = new ArrayList<>();
        for (FixInitiator client : initiators) {
            Thread t = new Thread(client::stop);
            threads.add(t);
            t.start();

        }
        threads.forEach(t -> {
            try {
                t.join();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
    }

    protected static void registerShutdownHook(List<FixInitiator> initiators, WheelTimer throttlingTimer, FixAcceptor fixAcceptor, FixEngine fixEngine) {
        Thread shutdown = new Thread(() -> {
            try {
                shutdown(initiators, throttlingTimer, fixAcceptor, fixEngine);
            } finally {
                LogManager.shutdown();
            }
        });
        shutdown.setUncaughtExceptionHandler((thread, t) -> t.printStackTrace());
        shutdown.setDaemon(true);
        Runtime.getRuntime().addShutdownHook(shutdown);
    }

    protected static void shutdown(List<FixInitiator> initiators, WheelTimer throttlingTimer, FixAcceptor fixAcceptor, FixEngine fixEngine) {
        if (fixAcceptor.isStarted()) {
            log.info("Shutting down {} initiators and 1 acceptor", initiators.size());
            shutdownInitiators(initiators);
            log.info("{} initiators stopped", initiators.size());
            fixAcceptor.stop();
            log.info("Acceptor stopped");
            stopThrottlingTimer(throttlingTimer);
            fixEngine.stop(Deadline.of(ENGINE_STOP_TIMEOUT));
            log.info("Engine fully stopped");
        }
    }

    public FixEngineBuilder.FixEngineBuilderBuilder fixEngineBuilder(ExampleOptions options, boolean resetSequenceOnLogon,
                                                                     Function<FixSessionId, FixApplication> acceptorFixApplicationSupplier,
                                                                     Function<FixSessionId, FixApplication> initiatorFixApplicationSupplier,
                                                                     Function<FixSessionId, Map<FixApplicationSessionSettingDescriptor, String>> acceptorFixApplicationSessionSettings,
                                                                     Function<FixSessionId, Map<FixApplicationSessionSettingDescriptor, String>> initiatorFixApplicationSessionSettings) {

        FastThreadLocalThreadWithAffinity.nextPinnedCore.set(options.getCpuAffinityStartCpu());
        SimpleApplicationFactorySettings.SimpleApplicationFactorySettingsBuilder acceptorAppFactoryBuilder =
                SimpleApplicationFactorySettings.builder().instanceId(ACCEPTOR);
        MemorySessionsSettingsStoreSettings.MemorySessionsSettingsStoreSettingsBuilder acceptorSessionsSettingsBuilder =
                MemorySessionsSettingsStoreSettings.builder().instanceId(ACCEPTOR);
        for (int i = 1; i <= options.getClientsCount(); i++) {
            FixSessionId sid = makeFixSessionId("acceptor-session-" + i, ACCEPTOR, getInitiatorSenderCompId(i), "acceptor");
            acceptorAppFactoryBuilder.application(sid.getQualifiedName(), acceptorFixApplicationSupplier.apply(sid));
            acceptorSessionsSettingsBuilder.fixSessionSetting(getFixSessionSetting(sid, FixSession.FixSessionType.ACCEPTOR, ACCEPTOR,
                    resetSequenceOnLogon, acceptorFixApplicationSessionSettings, options));
        }

        SimpleApplicationFactorySettings.SimpleApplicationFactorySettingsBuilder initiatorAppFactoryBuilder =
                SimpleApplicationFactorySettings.builder().instanceId(INITIATOR);
        MemorySessionsSettingsStoreSettings.MemorySessionsSettingsStoreSettingsBuilder initiatorSessionsSettingsBuilder =
                MemorySessionsSettingsStoreSettings.builder().instanceId(INITIATOR);
        for (int i = 1; i <= options.getClientsCount(); i++) {
            FixSessionId sid = makeFixSessionId(getInitiatorSessionId(i), getInitiatorSenderCompId(i), ACCEPTOR, "initiators");
            initiatorAppFactoryBuilder.application(sid.getQualifiedName(), initiatorFixApplicationSupplier.apply(sid));
            initiatorSessionsSettingsBuilder.fixSessionSetting(getFixSessionSetting(sid, FixSession.FixSessionType.INITIATOR, INITIATOR,
                    resetSequenceOnLogon, initiatorFixApplicationSessionSettings, options));
        }

        MemoryComponentsStoreSettings.MemoryComponentsStoreSettingsBuilder components = MemoryComponentsStoreSettings.builder()
                .fixMessagesStore(getFixMessagesStoreSettings(options, ACCEPTOR))
                .fixMessagesStore(getFixMessagesStoreSettings(options, INITIATOR))
                .fixMessagesLogger(getLoggerSettings(options, ACCEPTOR))
                .fixMessagesLogger(getLoggerSettings(options, INITIATOR))
                .fixAlertsPublisher(Slf4jAlertsPublisherSettings.builder().instanceId(ALERTS_PUBLISHER).build());
        if (options.isAsyncMessagesPipeline()) {
            components.messagesPipeline(getAsyncMessagesPipelineSettings(options));
        }
        if (options.isEnableMonitoring()) {
            components.fixSessionsPlugin(getMonitoringSettings(ACCEPTOR, options));
            components.fixSessionsPlugin(getMonitoringSettings(INITIATOR, options));
        }
        if (options.isEnableTracing()) {
            components.fixSessionsPlugin(getTracingSettings(ACCEPTOR, options));
            components.fixSessionsPlugin(getTracingSettings(INITIATOR, options));
        }

        FixEngineBuilder.FixEngineBuilderBuilder<?, ?> fixEngineBuilder = FixEngineBuilder.builder()
                .registerObject(OTLP_HTTP_CLIENT, otlpHttpSenderFactory(options))
                .registerObject(OTLP_GRPC_CLIENT, JettyGrpcSender::new)
                .registerObject(JVM_METERS, FixExamplesBase::bindJvmMeters)
                .adminApiExporter(JmxAdminApiSettings.builder().instanceId("demo-fix-jmx-admin").build())
                .componentsStore(components.build())
                .fixApplicationFactory(acceptorAppFactoryBuilder.build())
                .fixApplicationFactory(initiatorAppFactoryBuilder.build())
                .fixSessionsSettingsStore(acceptorSessionsSettingsBuilder.build())
                .fixSessionsSettingsStore(initiatorSessionsSettingsBuilder.build());

        if (options.getFixMessageStoreType() == ExampleOptions.FixMessageStoreType.JDBC) {
            fixEngineBuilder.registerObject(MESSAGES_DB, EmbeddedDbSetup.setupDatabase());
        }
        return fixEngineBuilder.instanceId("demo-fix-engine");
    }

    public FixAcceptorBuilder.FixAcceptorBuilderBuilder<?, ?> getFixAcceptorBuilder(ExampleOptions options) {
        return FixAcceptorBuilder.builder()
                .instanceId(ACCEPTOR)
                .bindAddress(new InetSocketAddress("localhost", 7001))
                .fixSessionEventsListener(new FixAcceptor.FixSessionEventsListener() {
                    @Override
                    public void onFixSessionAccepted(FixSessionId fixSession) {
                        log.info("Fix session {} accepted", fixSession);
                    }

                    @Override
                    public void onFixSessionRejected(FixSessionId fixSession, Exception rejectionException) {
                        log.info("Fix session {} rejected", fixSession, rejectionException);
                    }
                })
                .messageExecutorSettings(MessageExecutorSettings.builder().idleStrategy(options.isLowLatency() ? BusySpinIdleStrategy::getInstance : WaitNotifyIdleStrategy::new).build())
                .targetFixSessionsSettingsStoreInstancesId(ACCEPTOR)
                .ioWorkersGroup(IOWorkersGroupSettings.builder()
                        .ioThreadGroup(IOWorkersGroupSettings.IOThreadGroup.builder()
                                .ioThreadCount(options.getClientsCount())
                                .selectStrategy(options.isLowLatency() ? new IdleStrategySelectStrategy(BusySpinIdleStrategy::getInstance) : new WakeupSelectStrategy(10))
                                .threadFactory(options.isCpuAffinity() ? FastThreadLocalThreadWithAffinity::new : FastThreadLocalThread::new)
                                .build())
                        .build().newInstance());
    }

    public FixInitiatorBuilder.FixInitiatorBuilderBuilder<?, ?> getFixInitiatorBuilder(String sessionId, String senderCompId, ExampleOptions options) {
        return FixInitiatorBuilder.builder()
                .instanceId(senderCompId)
                .connectionRetry(Duration.ofSeconds(1))
                .mainTarget(FixInitiatorTarget.builder()
                        .fixSessionId(FixSessionId.of(FixRegularVersion.VERSION_44, FixSessionId.FixSessionIdBuilder.builder()
                                .name(sessionId)
                                .group("initiators")
                                .senderCompID(senderCompId)
                                .targetCompID(ACCEPTOR).build()))
                        .connectAddress(new InetSocketAddress("localhost", 7001))
                        .build())
                .messageExecutorSettings(MessageExecutorSettings.builder().idleStrategy(options.isLowLatency() ? BusySpinIdleStrategy::getInstance : WaitNotifyIdleStrategy::new).build())
                .ioWorkersGroup(IOWorkersGroupSettings.builder()
                        .ioThreadGroup(IOWorkersGroupSettings.IOThreadGroup.builder()
                                .selectStrategy(options.isLowLatency() ? new IdleStrategySelectStrategy(BusySpinIdleStrategy::getInstance) : new WakeupSelectStrategy(10))
                                .threadFactory(options.isCpuAffinity() ? FastThreadLocalThreadWithAffinity::new : FastThreadLocalThread::new)
                                .build())
                        .build().newInstance());
    }

    public FixSessionSettings getFixSessionSetting(FixSessionId sid, FixSession.FixSessionType sessionType, String targetInstancesId, boolean resetSequenceOnLogon,
                                                   Function<FixSessionId, Map<FixApplicationSessionSettingDescriptor, String>> fixApplicationSessionSettings, ExampleOptions options) {
        FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder = FixSessionSettings.builder()
                .fixSessionId(sid)
                .fixSessionType(sessionType)
                .validationSettings(FixSessionSettings.ValidationSettings.builder()
                        .validateRequiredFields(true)
                        .allowUserDefinedFields(options.isEnableTracing()) // w3c trace are propagated using a field over range 5000 (user define field)
                        .build())
                .fixApplicationSessionSettings(fixApplicationSessionSettings.apply(sid))
                .fixMessageStoreInstanceId(targetInstancesId)
                .fixMessageLoggerInstanceId(targetInstancesId)
                .fixAlertsPublisherInstanceId(ALERTS_PUBLISHER)
                .fixApplicationFactoryInstanceId(targetInstancesId)
                .fixApplicationInstanceId(sid.getQualifiedName())
                .resetSeqNumOnLogon(resetSequenceOnLogon);
        if (options.isEnableMonitoring()) {
            builder.fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "monitoring-" + targetInstancesId);
        }
        if (options.isEnableTracing()) {
            builder.fixSessionPluginsInstanceId(OtelTracing.class, "tracing-" + targetInstancesId);
        }
        return builder.build();
    }

    public FixMessagesLoggerSettings getLoggerSettings(ExampleOptions options, String instanceId) {
        switch (options.getFixMessageLoggerType()) {
            case VOID:
                return Slf4jMessagesLoggerSettings.builder()
                        .instanceId(instanceId)
                        .logOutgoing(false)
                        .logIncoming(false)
                        .build();
            case FILE:
                return FileMessagesLoggerSettings.builder()
                        .instanceId(instanceId)
                        .logDirectory("./target/logs/")
                        .compressFileTimeUnit(TimeUnit.MINUTES)
                        .compressFileValue(1)
                        .maxCompressedFiles(3)
                        .lineFormat(options.getFileLogLineFormat())
                        .build();
            case OTLP:
                OtlpMessagesLoggerSettings.OtlpMessagesLoggerSettingsBuilder<?, ?> otlpLogger =
                        OtlpMessagesLoggerSettings.builder()
                                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_NAME, getClass().getSimpleName())
                                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_INSTANCE_ID, instanceId)
                                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_VERSION, FixEngineVersion.getInstance().getVersion().toString())
                                .instanceId(instanceId)
                                .otlpEndpointUrl(options.getOtlpEndpointUrl())
                                .httpSenderFactory(OTLP_HTTP_CLIENT)
                                .httpSenderSettings(otlpHttpSenderSettings(options))
                                .fixMessageFieldsDelimiter('|');
                if (options.getOtlpTransport() == ExampleOptions.OtlpTransport.GRPC) {
                    // The logs path names its gRPC client, unlike tracing below, because these
                    // settings are ours rather than OpenTelemetry's.
                    otlpLogger.transport(OtlpMessagesLoggerSettings.OtlpTransport.GRPC)
                            .grpcSenderFactory(OTLP_GRPC_CLIENT);
                }
                return otlpLogger.build();
            case SLF4J:
                return Slf4jMessagesLoggerSettings.builder()
                        .instanceId(instanceId)
                        .messageFieldsDelimiter('|')
                        .build();
            default:
                throw new IllegalArgumentException("Unsupported logger type: " + options.getFixMessageLoggerType());
        }
    }

    public FixMessagesStoreSettings getFixMessagesStoreSettings(ExampleOptions options, String instanceId) {
        switch (options.getFixMessageStoreType()) {
            case VOID:
                return MemoryMessageStoreSettings.builder()
                        .instanceId(instanceId)
                        .maxEntriesInMemory(0).build();
            case MEMORY:
                return MemoryMessageStoreSettings.builder()
                        .instanceId(instanceId)
                        .maxEntriesInMemory(8 * 1024).build();
            case FILE:
                return FileMessageStoreSettings.builder()
                        .instanceId(instanceId)
                        .storageDirectoryPath("./target/messages-store")
                        .blocksCount(FileMessageStoreSettings.calculateBlocksCount(FileMessageStoreSettings.DEFAULT_BLOCKS_SIZE, 128 * 1024, 256))
                        .build();
            case JDBC:
                return JdbcMessageStoreSettings.builder()
                        .instanceId(instanceId)
                        .dataSource(MESSAGES_DB)
                        .build();
            default:
                throw new IllegalArgumentException("Unknown fix message store type: " + options.getFixMessageStoreType());
        }
    }

    private AsyncMessagesPipelineSettings getAsyncMessagesPipelineSettings(ExampleOptions options) {
        QueueSizeThresholdsSettings thresholds = QueueSizeThresholdsSettings.builder()
                .thresholds(Map.of(AlertLevel.WARNING, 2000, AlertLevel.CRITICAL, 4000))
                .build();
        return AsyncMessagesPipelineSettings.builder()
                .queue(AsyncQueueSettings.builder().directory("./target/async-queue/").build())
                .storeReader(StoreReaderSettings.builder()
                        .readerThreadsCount(options.getClientsCount())
                        .eventsBatching(isBatchingStore(options) ? ASYNC_EVENTS_BATCHING : 0)
                        .batchingFlushInterval(ASYNC_BATCHING_FLUSH_INTERVAL)
                        .queueSizeThresholds(thresholds)
                        .build())
                .loggerReader(LoggerReaderSettings.builder()
                        .readerThreadsCount(options.getClientsCount())
                        .eventsBatching(isBatchingLogger(options) ? ASYNC_EVENTS_BATCHING : 0)
                        .batchingFlushInterval(ASYNC_BATCHING_FLUSH_INTERVAL)
                        .queueSizeThresholds(thresholds)
                        .build())
                .build();
    }

    private static boolean isBatchingStore(ExampleOptions options) {
        ExampleOptions.FixMessageStoreType type = options.getFixMessageStoreType();
        return type == ExampleOptions.FixMessageStoreType.FILE || type == ExampleOptions.FixMessageStoreType.JDBC;
    }

    private static boolean isBatchingLogger(ExampleOptions options) {
        ExampleOptions.FixMessageLoggerType type = options.getFixMessageLoggerType();
        return type == ExampleOptions.FixMessageLoggerType.FILE || type == ExampleOptions.FixMessageLoggerType.OTLP;
    }

    private FixSessionsPluginSettings<OtelTracing> getTracingSettings(String serviceName, ExampleOptions options) {
        // Tracing picks its HTTP client by system property, because OpenTelemetry builds its sender
        // through a ServiceLoader and leaves nowhere to pass a factory in - unlike the logs and metrics
        // settings, which name one registered on the engine. Set here rather than in the launch scripts so that
        // running an example from an IDE behaves the same as running it from its script; a -D on the
        // command line still wins, because an already-set property is left alone.
        boolean grpc = options.getOtlpTransport() == ExampleOptions.OtlpTransport.GRPC;
        if (grpc) {
            if (System.getProperty(StaffixGrpcSenderProvider.FACTORY_PROPERTY) == null) {
                System.setProperty(StaffixGrpcSenderProvider.FACTORY_PROPERTY,
                        JettyOtlpGrpcSenderFactory.class.getName());
            }
        } else if (System.getProperty(StaffixHttpSenderProvider.FACTORY_PROPERTY) == null) {
            System.setProperty(StaffixHttpSenderProvider.FACTORY_PROPERTY,
                    JettyOtlpHttpSenderFactory.class.getName());
        }
        return OtelTracingSettings.builder()
                .otlpEndpointType(grpc
                        ? OtelTracingSettings.OtlpEndpointType.GRPC
                        : OtelTracingSettings.OtlpEndpointType.HTTP)
                .instanceId("tracing-" + serviceName)
                .w3cTracePropagationEnabled(true)
                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_NAME, getClass().getSimpleName())
                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_INSTANCE_ID, serviceName)
                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_VERSION, FixEngineVersion.getInstance().getVersion().toString())
                .otlpEndpointUrl(options.getOtlpEndpointUrl())
                .headers(options.getMonitoringAuthHeader() != null ? Map.of("Authorization", "Basic " + options.getMonitoringAuthHeader()) : null)
                .build();
    }

    private FixSessionsPluginSettings<?> getMonitoringSettings(String serviceName, ExampleOptions options) {
        OtlpMicrometerMonitoringManagerSettings.OtlpMicrometerMonitoringManagerSettingsBuilder<?, ?> builder = OtlpMicrometerMonitoringManagerSettings.builder()
                .instanceId("monitoring-" + serviceName)
                // Metrics stay on OTLP/HTTP whatever -otr says: micrometer's OTLP registry has no gRPC
                // sender to plug into.
                .httpSenderFactory(OTLP_HTTP_CLIENT)
                .httpSenderSettings(otlpHttpSenderSettings(options))
                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_NAME, getClass().getSimpleName())
                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_INSTANCE_ID, serviceName)
                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_VERSION, FixEngineVersion.getInstance().getVersion().toString())
                .step(Duration.ofSeconds(1))
                .baseTimeUnit(TimeUnit.MICROSECONDS)
                .otlpEndpointUrl(options.getOtlpEndpointUrl())
                .clockOffsetEnabled(true)
                .rttLatencyEnabled(true)
                .startedMeterRegistryConsumer(JVM_METERS);

        if (options.getMonitoringAuthHeader() != null && !options.getMonitoringAuthHeader().trim().isEmpty()) {
            builder.header("Authorization", "Basic " + options.getMonitoringAuthHeader());
        }
        FixSessionsPluginSettings<FixSessionsMonitoringManager> monitoringSettings = builder.build();
        FixSessionsPluginSettings<?> pluginSettings = monitoringSettings;
        if (options.isAsyncMonitoring()) {
            // Defer the monitoring plugin's fire-and-forget callbacks onto the shared async consumer pool,
            // off the latency-critical message path, via the dedicated async-plugin module.
            pluginSettings = AsyncFixSessionsPluginSettings.builder()
                    .delegateSettings(monitoringSettings)
                    .build();
        }
        if (options.getThrottleCap() > 0) {
            // Cap the number of monitoring callbacks (both incoming and outgoing) that reach the delegate per
            // window, dropping the overflow on the hot path. Throttling is the outermost wrapper so overflow is
            // shed before any async-enqueue cost. Transparent: it reports the monitoring plugin's instanceId and
            // matches its plugin class, so the session's fixSessionPluginsInstanceId reference keeps resolving.
            log.info("Throttling {} monitoring callbacks to {} incoming and {} outgoing per {}ms", serviceName,
                    options.getThrottleCap(), options.getThrottleCap(), options.getThrottleWindowMillis());
            pluginSettings = ThrottlingFixSessionsPluginSettings.builder()
                    .delegateSettings(pluginSettings)
                    .maxReceivedMessages(options.getThrottleCap())
                    .maxSentMessages(options.getThrottleCap())
                    .window(Duration.ofMillis(options.getThrottleWindowMillis()))
                    .build();
        }
        return pluginSettings;
    }

    private static final class FastThreadLocalThreadWithAffinity extends FastThreadLocalThread {

        static AtomicInteger nextPinnedCore = new AtomicInteger(0);

        public FastThreadLocalThreadWithAffinity(Runnable target) {
            super(target);
        }

        @Override
        public void run() {
            int cpuCore = nextPinnedCore.getAndIncrement();
            log.info("Setting IO thread {} affinity to core {}", getName(), cpuCore);
            Affinity.setAffinity(cpuCore);
            super.run();
        }
    }
}