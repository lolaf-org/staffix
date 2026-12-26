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
package org.lolaf.staffix.impl;

import lombok.Getter;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.*;
import org.lolaf.staffix.api.admin.*;
import org.lolaf.staffix.api.alerting.*;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.application.FixApplicationFactory;
import org.lolaf.staffix.api.application.FixApplicationFactorySettings;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.components.EngineComponent;
import org.lolaf.staffix.api.ha.FixEngineHa;
import org.lolaf.staffix.api.ha.HaAdmin;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.monitoring.FixEngineMonitoringContext;
import org.lolaf.staffix.api.monitoring.FixEngineMonitoringManager;
import org.lolaf.staffix.api.monitoring.FixMeterDescriptor;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;
import org.lolaf.staffix.api.session.*;
import org.lolaf.staffix.api.session.FixSessionSettings.HaSessionSettings.ReplicationMode;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.codec.decoders.FixTMessageTypeRegistry;
import org.lolaf.staffix.impl.alerting.ProbesImpl;
import org.lolaf.staffix.impl.alerting.ProbesListeners;
import org.lolaf.staffix.impl.alerting.ProbesManager;
import org.lolaf.staffix.impl.pipeline.DirectMessagesPipelines;
import org.lolaf.staffix.impl.session.*;

import java.time.Clock;
import java.util.*;
import java.util.Set;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The engine: owns the stores, loggers, plugins and application factories a session may name, and the
 * initiators and acceptors built from it.
 *
 * <p>Shutdown order is the contract worth honouring - sessions first, then the resources they were using, so
 * nothing is torn down while a session is still draining into it.
 */
@Slf4j
@SuppressWarnings("java:S3077")
public class FixEngineImpl extends Startable.SimpleStartable<FixEngine> implements FixEngine, AdminApi, FixSessionsObserver {

    private static final String PROVIDE_AT_LEAST_ONE = "Provide at least one ";
    private static final List<Class<?>> CHANGEABLE_KINDS = List.of(FixMessagesStoreSettings.class, FixMessagesLoggerSettings.class,
            MessagesPipelineSettings.class, FixAlertsPublisherSettings.class, FixSessionsPluginSettings.class);

    private final ComponentRegistry<FixMessagesStore, FixMessagesStoreSettings> fixMessagesStores;
    @Getter
    private final List<FixSessionsSettingsStore> fixSessionsSettingsStores;
    private final ComponentRegistry<FixMessagesLogger, FixMessagesLoggerSettings> fixMessagesLoggers;
    private final ComponentRegistry<MessagesPipelines, MessagesPipelineSettings> messagesPipelines;
    private final ComponentRegistry<FixAlertsPublisher, FixAlertsPublisherSettings> fixAlertsPublishers;
    private final ComponentUsageTracker componentUsageTracker;
    private final ComponentChanges componentChanges;
    private final ProbesManager probesManager;
    private final ProbesListeners probesListeners;
    private final ComponentRegistry<FixSessionsPlugin<?>, FixSessionsPluginSettings<?>> fixSessionsPlugins;
    /**
     * The engine contexts handed to the engine's components, whose meters {@link #getEngineMeters()} lists.
     */
    private final CopyOnWriteArrayList<FixEngineMonitoringContext> engineMonitoringContexts;
    private final Map<String, ComponentProbes> componentProbes;
    private final List<FixApplicationFactory> fixApplicationFactories;
    @Getter
    private final FixEngineBuilder fixEngineBuilder;
    private final AdminApiExporter adminApiExporter;
    private final FixEngineHa fixEngineHa;
    private final Map<String, FixInitiatorImpl> initiators;
    private final Map<String, FixAcceptorImpl> acceptors;
    private final Set<SessionLifecycleListener> sessionLifecycleListeners;
    @Getter
    private final FixSessionRegistryImpl fixSessionRegistry;
    private final Object settingsChangesLock;
    private final ObjectRegistry objects;
    private boolean componentChangesAllowed;
    private volatile boolean active;
    private volatile FixSessionAdminControl[] sessionAdminControls;
    private volatile List<FixInitiatorTargets> initiatorsTargets;
    private volatile List<FixAcceptorSessions> acceptorsSessions;
    private ExecutorService selfManagedDisconnectedSessionsExecutor;
    private UnderlyingResourceChecker underlyingResourceChecker;

    FixEngineImpl(FixEngineBuilder fixEngineBuilder, ObjectRegistry objects) {
        this.objects = objects;
        this.engineMonitoringContexts = new CopyOnWriteArrayList<>();
        this.componentProbes = new ConcurrentHashMap<>();
        this.sessionAdminControls = new FixSessionAdminControl[0];
        this.initiatorsTargets = List.of();
        this.acceptorsSessions = List.of();
        this.fixEngineBuilder = fixEngineBuilder;
        this.sessionLifecycleListeners = new CopyOnWriteArraySet<>();
        this.fixSessionRegistry = new FixSessionRegistryImpl();
        this.settingsChangesLock = new Object();
        ensureUniqueInstanceIdsAreProvided(fixEngineBuilder.getComponentsStores(), "ComponentsStores");
        if (fixEngineBuilder.getComponentsStores().isEmpty()) {
            throw new IllegalStateException(PROVIDE_AT_LEAST_ONE + ComponentsStoreSettings.class.getSimpleName());
        }
        List<ComponentsStore> componentsStores = fixEngineBuilder.getComponentsStores().stream()
                .map(settings -> settings.instance(objects)).collect(Collectors.toList());
        List<StoredComponent> declared = componentsStores.stream()
                .flatMap(store -> store.load().stream().map(definition -> new StoredComponent(definition, store.getInstanceId())))
                .collect(Collectors.toList());
        requireChangeableKinds(declared);
        ComponentsSettingsValidator.validate(componentsSettings(List.of()), declared, objects);
        ComponentsSettingsValidator.validateObjects(settingsOfFixedComponents(fixEngineBuilder), objects);
        ensureUniqueInstanceIdsAreProvided(fixEngineBuilder.getFixApplicationFactories(), "FixApplicationFactories");
        this.fixApplicationFactories = fixEngineBuilder.getFixApplicationFactories().stream().map(settings -> settings.instance(objects)).collect(Collectors.toList());
        if (fixApplicationFactories.isEmpty()) {
            throw new IllegalStateException(PROVIDE_AT_LEAST_ONE + FixApplicationFactorySettings.class.getSimpleName());
        }
        ensureUniqueInstanceIdsAreProvided(settingsOfKind(FixMessagesStoreSettings.class, declared), "FixMessagesStores");
        this.fixMessagesStores = new ComponentRegistry<>(FixMessagesStoreSettings.class, declared, objects,
                session -> List.of(ComponentRegistry.named(session.getFixMessageStoreInstanceId())));
        if (fixMessagesStores.isEmpty()) {
            throw new IllegalStateException(PROVIDE_AT_LEAST_ONE + FixMessagesStoreSettings.class.getSimpleName());
        }
        ensureUniqueInstanceIdsAreProvided(fixEngineBuilder.getFixSessionsSettingsStores(), "FixSessionsSettingsStores");
        this.fixSessionsSettingsStores = fixEngineBuilder.getFixSessionsSettingsStores().stream().map(settings -> settings.instance(objects)).collect(Collectors.toList());
        fixSessionsSettingsStores.forEach(store -> store.bind(fixEngineBuilder.getInstanceId()));
        if (fixSessionsSettingsStores.isEmpty()) {
            throw new IllegalStateException(PROVIDE_AT_LEAST_ONE + FixSessionsSettingsStoreSettings.class.getSimpleName());
        }
        ensurePluginsUniqueInstanceIdsAreProvided(settingsOfKind(FixSessionsPluginSettings.class, declared));
        this.fixSessionsPlugins = new ComponentRegistry<>(FixSessionsPluginSettings.class, declared, objects, FixEngineImpl::pluginsChosenBy);
        ensureUniqueInstanceIdsAreProvided(settingsOfKind(FixMessagesLoggerSettings.class, declared), "FixMessagesLoggers");
        this.fixMessagesLoggers = new ComponentRegistry<>(FixMessagesLoggerSettings.class, declared, objects,
                session -> List.of(ComponentRegistry.named(session.getFixMessageLoggerInstanceId())));
        ensureUniqueInstanceIdsAreProvided(settingsOfKind(MessagesPipelineSettings.class, declared), "MessagesPipelines");
        this.messagesPipelines = new ComponentRegistry<>(MessagesPipelineSettings.class, declared, objects,
                session -> List.of(ComponentRegistry.named(session.getFixMessagesPipelineInstanceId())));
        messagesPipelines.setBuiltIn(new DirectMessagesPipelines());
        ensureUniqueInstanceIdsAreProvided(settingsOfKind(FixAlertsPublisherSettings.class, declared), "FixAlertsPublishers");
        this.fixAlertsPublishers = new ComponentRegistry<>(FixAlertsPublisherSettings.class, declared, objects,
                session -> List.of(ComponentRegistry.named(session.getFixAlertsPublisherInstanceId())));
        this.componentUsageTracker = new ComponentUsageTracker();
        this.probesListeners = new ProbesListeners();
        this.probesManager = new ProbesManager(fixEngineBuilder.getInstanceId(), Clock.systemUTC(), probesListeners);
        this.componentChanges = new ComponentChanges(componentsStores, List.of(fixMessagesStores, fixMessagesLoggers,
                messagesPipelines, fixAlertsPublishers, fixSessionsPlugins), componentUsageTracker, objects, probesManager);
        this.adminApiExporter = fixEngineBuilder.getAdminApiExporter() != null ? fixEngineBuilder.getAdminApiExporter().instance(objects) : null;
        this.fixEngineHa = fixEngineBuilder.getHighAvailability() != null ? fixEngineBuilder.getHighAvailability().instance(objects) : NoHighAvailability.INSTANCE;
        this.active = fixEngineBuilder.getHighAvailability() == null;
        this.initiators = new ConcurrentHashMap<>();
        this.acceptors = new ConcurrentHashMap<>();
    }

    private static List<InstanceProvider<?>> settingsOfFixedComponents(FixEngineBuilder builder) {
        List<InstanceProvider<?>> settings = new ArrayList<>(builder.getComponentsStores());
        settings.addAll(builder.getFixApplicationFactories());
        settings.addAll(builder.getFixSessionsSettingsStores());
        Stream.of(builder.getAdminApiExporter(), builder.getHighAvailability()).filter(Objects::nonNull).forEach(settings::add);
        return settings;
    }

    private static void requireChangeableKinds(List<StoredComponent> declared) {
        declared.stream().map(StoredComponent::getSettings)
                .filter(settings -> CHANGEABLE_KINDS.stream().noneMatch(kind -> kind.isInstance(settings)))
                .findFirst()
                .ifPresent(settings -> {
                    throw new IllegalArgumentException("A components store cannot hold " + settings.getClass().getName());
                });
    }

    private static <S extends InstanceProvider<?>> List<S> settingsOfKind(Class<S> kind, List<StoredComponent> declared) {
        return declared.stream().map(StoredComponent::getSettings).filter(kind::isInstance).map(kind::cast).collect(Collectors.toList());
    }

    private static List<Predicate<FixSessionsPlugin<?>>> pluginsChosenBy(FixSessionSettings session) {
        return session.getFixSessionPluginsInstanceIds().entrySet().stream()
                .<Predicate<FixSessionsPlugin<?>>>map(choice -> plugin -> plugin.matchesPluginClass(choice.getKey())
                        && plugin.getInstanceId().equals(choice.getValue()))
                .collect(Collectors.toList());
    }

    private static IllegalArgumentException noStoreHolds(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType) {
        return new IllegalArgumentException("No store holds the " + fixSessionType + " session " + fixSessionId);
    }

    private static void requireUniqueNames(Stream<FixSessionSettings> settings) {
        Map<String, FixSessionId> byName = new HashMap<>();
        settings.map(FixSessionSettings::getFixSessionId).forEach(id -> {
            FixSessionId other = byName.putIfAbsent(id.getQualifiedName(), id);
            if (other != null) {
                throw new IllegalStateException("The engine has two sessions named " + id.getQualifiedName() + ": "
                        + other + " and " + id);
            }
        });
    }

    private <T extends InstanceIdSupplier> void ensurePluginsUniqueInstanceIdsAreProvided(List<T> pluginsSettings) {
        Map<Class<?>, List<T>> instanceIdSuppliersPerPluginsClass = new HashMap<>();
        for (T instanceIdSupplier : pluginsSettings) {
            instanceIdSuppliersPerPluginsClass.computeIfAbsent(instanceIdSupplier.getClass(), k -> new ArrayList<>()).add(instanceIdSupplier);
        }
        instanceIdSuppliersPerPluginsClass.forEach((k, settings) -> {
            if (!listDuplicateIds(settings).isEmpty()) {
                throw new IllegalStateException("Provided plugin " + k.getName() + " have multiple instance with the same id:" + listDuplicateIds(settings));
            }
        });
    }

    private <T extends InstanceIdSupplier> void ensureUniqueInstanceIdsAreProvided(List<T> settings, String settingId) {
        if (!listDuplicateIds(settings).isEmpty()) {
            throw new IllegalStateException("Provided " + settingId + " have multiple instance with the same id:" + listDuplicateIds(settings));
        }
    }

    private <T extends InstanceIdSupplier> List<String> listDuplicateIds(List<T> list) {
        Set<String> elements = new HashSet<>();
        return list.stream()
                .map(InstanceIdSupplier::getInstanceId)
                .filter(id -> !elements.add(id))
                .collect(Collectors.toList());
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        probesManager.stop(stopDeadline);
        if (adminApiExporter != null) {
            adminApiExporter.shutdown(stopDeadline);
        }
        initiators.values().forEach(initiator -> initiator.stop(stopDeadline));
        initiators.clear();
        onInitiatorTargetsChanged();
        acceptors.values().forEach(acceptor -> acceptor.stop(stopDeadline));
        acceptors.clear();
        onAcceptorSessionsChanged();
        refreshSessionAdminControls();
        fixEngineHa.stop(stopDeadline);
        stopSelfManagedDisconnectedSessionsExecutor(stopDeadline);
        underlyingResourceChecker.stop();
        allowComponentChanges(false);
        messagesPipelines.stop(stopDeadline);
        fixSessionsSettingsStores.forEach(s -> s.stop(stopDeadline));
        fixApplicationFactories.forEach(s -> s.stop(stopDeadline));
        fixMessagesStores.stop(stopDeadline);
        fixSessionsPlugins.stop(stopDeadline);
        fixMessagesLoggers.stop(stopDeadline);
        fixAlertsPublishers.stop(stopDeadline);
    }

    /**
     * Before the stores and loggers, which its last tasks still write to. Only what this engine created: a supplied
     * one belongs to the application.
     */
    private void stopSelfManagedDisconnectedSessionsExecutor(Deadline stopDeadline) {
        if (selfManagedDisconnectedSessionsExecutor == null) {
            return;
        }
        selfManagedDisconnectedSessionsExecutor.shutdown();
        try {
            if (!selfManagedDisconnectedSessionsExecutor.awaitTermination(
                    Math.max(1L, stopDeadline.getRemainingTime().toMillis()), TimeUnit.MILLISECONDS)) {
                log.warn("Disconnected sessions executor of engine {} still busy at the stop deadline", getInstanceId());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        selfManagedDisconnectedSessionsExecutor = null;
    }

    private ExecutorService disconnectedSessionsExecutor() {
        return fixEngineBuilder.getDisconnectedSessionsExecutor() != null
                ? fixEngineBuilder.getDisconnectedSessionsExecutor() : selfManagedDisconnectedSessionsExecutor;
    }

    @Override
    protected void startMe() throws StartStopException {
        underlyingResourceChecker = new UnderlyingResourceChecker(getInstanceId());
        if (fixEngineBuilder.getDisconnectedSessionsExecutor() == null) {
            selfManagedDisconnectedSessionsExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "staffix-offline-sessions-" + getInstanceId());
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler((t, ex) -> log.error("Uncaught exception occurred in thread {}", t, ex));
                return thread;
            });
        }
        fixSessionsSettingsStores.forEach(s -> {
            s.start();
            s.getSettings().forEach(this::validate);
        });
        requireUniqueNames(fixSessionsSettingsStores.stream().flatMap(store -> store.getSettings().stream()));
        fixApplicationFactories.forEach(Startable::start);
        fixMessagesStores.start();
        fixSessionsPlugins.start();
        fixMessagesLoggers.start();
        messagesPipelines.start();
        fixAlertsPublishers.start();
        fixEngineHa.bind(new HaEngineAccess());
        fixEngineHa.start();
        probesManager.start();
        if (adminApiExporter != null) {
            adminApiExporter.export(this);
        }
        allowComponentChanges(true);
    }

    /**
     * Waits for a change under way, so that the engine stops every component it started.
     */
    private void allowComponentChanges(boolean allowed) {
        synchronized (settingsChangesLock) {
            componentChangesAllowed = allowed;
        }
    }

    private void validate(FixSessionSettings settings) {
        FixSessionSettingsValidator.validate(settings);
        ReplicationMode replicationMode = settings.getHighAvailability().getReplicationMode();
        if (fixEngineBuilder.getHighAvailability() == null && replicationMode != ReplicationMode.NONE) {
            throw new IllegalArgumentException("FIX session " + settings.getFixSessionId() + " asks for replication mode "
                    + replicationMode + ", but engine " + getInstanceId() + " has no high availability configured");
        }
        if (!settings.getHighAvailability().getUnencryptedMessageTypes().isEmpty()) {
            messageTypes(settings).ifPresent(messageTypes ->
                    FixSessionSettingsValidator.validateUnencryptedMessageTypes(settings, messageTypes));
        }
    }

    private Optional<MessageTypeRegistry> messageTypes(FixSessionSettings settings) {
        try {
            FixDictionaryId dictionaryId = requireDictionaryId(settings);
            return Optional.of(FixTMessageTypeRegistry.get(dictionaryId, settings.getFixSessionId().getFixVersion()));
        } catch (IllegalArgumentException unresolvable) {
            // reported by building the session, or by requireResolvableComponents on an admin change
            return Optional.empty();
        }
    }

    private FixSessionRuntimeDependencies getDependencies(FixSessionSettings fixSessionSettings) {
        FixMessagesStore fixMessagesStore = findMatchAmongstMessagesStores(fixSessionSettings);
        FixMessagesLogger fixMessagesLogger = findMatchAmongstMessagesLoggers(fixSessionSettings);
        return new FixSessionRuntimeDependencies(getInstanceId(), fixMessagesStore,
                fixMessagesStores.settingsOf(fixMessagesStore),
                fixMessagesLogger,
                fixMessagesLogger == null ? null : fixMessagesLoggers.settingsOf(fixMessagesLogger),
                findMatchAmongstMessagesPipelines(fixSessionSettings),
                findMatchAmongstAlertsPublishers(fixSessionSettings.getFixAlertsPublisherInstanceId()),
                findMatchAmongstFixApplicationFactories(fixSessionSettings),
                findMatchAmongstPluginsComponent(fixSessionSettings),
                fixSessionRegistry, disconnectedSessionsExecutor(), underlyingResourceChecker, fixEngineHa, componentUsageTracker);
    }

    @Override
    public FixInitiator newInitiator(FixInitiatorBuilder fixInitiatorBuilder) {
        if (!isStarted()) {
            throw new IllegalStateException("Start the FIX engine first");
        }
        FixInitiator initiator = initiators.computeIfAbsent(fixInitiatorBuilder.getInstanceId(), instanceId -> {
            FixInitiatorImpl newInitiator = new FixInitiatorImpl(fixInitiatorBuilder, this::getDependencies, fixSessionsSettingsStores, this,
                    () -> active);
            checkNoBackupManagedElsewhere(fixInitiatorBuilder);
            return newInitiator;
        });
        refreshSessionAdminControls();
        onInitiatorTargetsChanged();
        return initiator;
    }

    // AdminApi implementation - routes each operation to the initiator/acceptor managing the session

    // initiators sharing a main target predate backup targets and stay allowed; a backup target must be unambiguous
    private void checkNoBackupManagedElsewhere(FixInitiatorBuilder fixInitiatorBuilder) {
        for (FixInitiatorTarget backup : fixInitiatorBuilder.getBackupTargets()) {
            initiators.entrySet().stream()
                    .filter(initiator -> initiator.getValue().getFixSessionIds().contains(backup.getFixSessionId()))
                    .findFirst()
                    .ifPresent(initiator -> {
                        throw new IllegalStateException("Backup FIX session " + backup.getFixSessionId()
                                + " is already a target of initiator '" + initiator.getKey() + "'");
                    });
            if (acceptors.values().stream().anyMatch(acceptor -> acceptor.managesFixSession(backup.getFixSessionId()))) {
                throw new IllegalStateException("Backup FIX session " + backup.getFixSessionId() + " is already managed by an acceptor");
            }
        }
        initiators.entrySet().stream()
                .filter(initiator -> initiator.getValue().getFixSessionIds().stream().skip(1)
                        .anyMatch(fixInitiatorBuilder.getMainTarget().getFixSessionId()::equals))
                .findFirst()
                .ifPresent(initiator -> {
                    throw new IllegalStateException("FIX session " + fixInitiatorBuilder.getMainTarget().getFixSessionId()
                            + " is already a backup of initiator '" + initiator.getKey() + "'");
                });
    }

    @Override
    public FixAcceptor newAcceptor(FixAcceptorBuilder fixAcceptorBuilder) {
        if (!isStarted()) {
            throw new IllegalStateException("Start the FIX engine first");
        }
        FixAcceptor acceptor = acceptors.computeIfAbsent(fixAcceptorBuilder.getInstanceId(),
                instanceId -> new FixAcceptorImpl(fixAcceptorBuilder, this::getDependencies, fixSessionsSettingsStores, this,
                        () -> active));
        refreshSessionAdminControls();
        onAcceptorSessionsChanged();
        return acceptor;
    }

    @Override
    public String getInstanceId() {
        return fixEngineBuilder.getInstanceId();
    }

    @Override
    public void logonSession(FixSessionId fixSessionId) {
        runningControl(fixSessionId, "log on").logonSession(fixSessionId);
    }

    @Override
    public void logoutSession(FixSessionId fixSessionId) {
        runningControl(fixSessionId, "log out").logoutSession(fixSessionId);
    }

    @Override
    public void resetSession(FixSessionId fixSessionId, AdminApi.ResetFixSessionMode resetFixSessionMode) {
        runningControl(fixSessionId, "reset").resetSession(fixSessionId, resetFixSessionMode);
    }

    @Override
    public void setIncomingSeqNum(FixSessionId fixSessionId, long incomingSeqNum) {
        runningControl(fixSessionId, "set the incoming sequence number of").setIncomingSeqNum(fixSessionId, incomingSeqNum);
    }

    @Override
    public void setOutgoingSeqNum(FixSessionId fixSessionId, long outgoingSeqNum) {
        runningControl(fixSessionId, "set the outgoing sequence number of").setOutgoingSeqNum(fixSessionId, outgoingSeqNum);
    }

    @Override
    public void sendFixMessage(FixSessionId fixSessionId, String fixMessage, char separator, boolean possDupFlag) {
        runningControl(fixSessionId, "send a message on").sendFixMessage(fixSessionId, fixMessage, separator, possDupFlag);
    }

    @Override
    public long getIncomingSeqNum(FixSessionId fixSessionId) {
        return runningControl(fixSessionId, "read the incoming sequence number of").getIncomingSeqNum(fixSessionId);
    }

    @Override
    public long getOutgoingSeqNum(FixSessionId fixSessionId) {
        return runningControl(fixSessionId, "read the outgoing sequence number of").getOutgoingSeqNum(fixSessionId);
    }

    @Override
    public List<FixSessionSettings> getManagedFixSessionsSettings() {
        List<FixSessionSettings> allSettings = new ArrayList<>();
        for (FixSessionAdminControl control : sessionAdminControls) {
            allSettings.addAll(control.getManagedFixSessionsSettings());
        }
        return allSettings;
    }

    @Override
    public List<String> getFixSessionsSettingsStoresInstanceIds() {
        return fixSessionsSettingsStores.stream()
                .map(FixSessionsSettingsStore::getInstanceId)
                .collect(Collectors.toList());
    }

    @Override
    public void reloadFixSessionsSettingsStore(String instanceId, boolean restartLiveSessions) {
        fixEngineHa.requireSettingsStoreWritable(store(instanceId));
        List<FixSessionSettings> updated = reloadStore(instanceId);
        if (restartLiveSessions) {
            updated.forEach(this::restartOnPendingSettings);
        }
    }

    private List<FixSessionSettings> reloadStore(String instanceId) {
        FixSessionsSettingsStore store = store(instanceId);
        synchronized (settingsChangesLock) {
            return reconcile(store, store.load());
        }
    }

    /**
     * Makes the store's managed settings those wanted, through add, remove and update so that the listeners the
     * sessions react with are notified, and returns the settings it updated.
     */
    private List<FixSessionSettings> reconcile(FixSessionsSettingsStore store, Set<FixSessionSettings> wanted) {
        wanted.forEach(this::validate);
        requireUniqueNames(Stream.concat(fixSessionsSettingsStores.stream()
                .filter(other -> other != store)
                .flatMap(other -> other.getSettings().stream()), wanted.stream()));
        wanted.forEach(settings -> requireNotABackupTarget(settings.getFixSessionId().getQualifiedName()));
        Map<FixSessionId, FixSessionSettings> currentBySessionId = store.getSettings().stream()
                .collect(Collectors.toMap(FixSessionSettings::getFixSessionId, s -> s));
        Set<FixSessionId> wantedSessionIds = new HashSet<>();
        List<FixSessionSettings> updated = new ArrayList<>();
        for (FixSessionSettings wantedSettings : wanted) {
            wantedSessionIds.add(wantedSettings.getFixSessionId());
            FixSessionSettings current = currentBySessionId.get(wantedSettings.getFixSessionId());
            if (current == null) {
                store.add(wantedSettings);
            } else if (!current.equals(wantedSettings)) {
                store.update(wantedSettings);
                updated.add(wantedSettings);
            }
        }
        currentBySessionId.values().stream()
                .filter(current -> !wantedSessionIds.contains(current.getFixSessionId()))
                .forEach(store::remove);
        return updated;
    }

    @Override
    public boolean isFixSessionsSettingsStorePersistent(String instanceId) {
        return store(instanceId).isPersistent();
    }

    @Override
    public List<ConfigValueResolver> getFixSessionsSettingsStoreConfigValueResolvers(String instanceId) {
        return store(instanceId).getConfigValueResolvers();
    }

    @Override
    public Optional<String> findFixSessionsSettingsStore(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType) {
        return storeHolding(fixSessionId, fixSessionType).map(FixSessionsSettingsStore::getInstanceId);
    }

    @Override
    public void addFixSessionSettings(String storeInstanceId, FixSessionSettings settings) {
        FixSessionsSettingsStore store = store(storeInstanceId);
        fixEngineHa.requireSettingsStoreWritable(store);
        validate(settings);
        synchronized (settingsChangesLock) {
            requireResolvableComponents(settings);
            requireUnusedName(settings.getFixSessionId(), null);
            store.add(settings);
        }
    }

    @Override
    public void updateFixSessionSettings(FixSessionId fixSessionId, FixSessionSettings settings, boolean restartLiveSession) {
        FixSession.FixSessionType type = settings.getFixSessionType();
        boolean idChanges = !settings.getFixSessionId().equals(fixSessionId);
        if (type == FixSession.FixSessionType.INITIATOR && idChanges) {
            throw new IllegalArgumentException("An initiator session's id is set by the initiator's targets: "
                    + fixSessionId + " cannot become " + settings.getFixSessionId());
        }
        if (idChanges && !restartLiveSession) {
            throw new IllegalArgumentException("Changing session " + fixSessionId + " to " + settings.getFixSessionId()
                    + " replaces it, which restarts it: ask for the restart");
        }
        FixSessionsSettingsStore store = storeHolding(fixSessionId, type).orElseThrow(() -> noStoreHolds(fixSessionId, type));
        fixEngineHa.requireSettingsStoreWritable(store);
        validate(settings);
        synchronized (settingsChangesLock) {
            requireResolvableComponents(settings);
            FixSessionSettings current = store.find(fixSessionId, type).orElseThrow(() -> noStoreHolds(fixSessionId, type));
            if (!idChanges) {
                store.update(settings);
            } else {
                // a store updates by id, so a session whose id changes is replaced
                requireUnusedName(settings.getFixSessionId(), fixSessionId);
                store.remove(current);
                store.add(settings);
            }
        }
        if (restartLiveSession) {
            restartOnPendingSettings(settings);
        }
    }

    @Override
    public void removeFixSessionSettings(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType) {
        FixSessionsSettingsStore store = storeHolding(fixSessionId, fixSessionType)
                .orElseThrow(() -> noStoreHolds(fixSessionId, fixSessionType));
        fixEngineHa.requireSettingsStoreWritable(store);
        removeFrom(store, fixSessionId, fixSessionType);
    }

    private void removeFrom(FixSessionsSettingsStore store, FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType) {
        synchronized (settingsChangesLock) {
            store.find(fixSessionId, fixSessionType).ifPresent(store::remove);
        }
    }

    private void restartOnPendingSettings(FixSessionSettings settings) {
        if (active) {
            for (FixSessionAdminControl control : sessionAdminControls) {
                control.applyPendingSettings(settings);
            }
        }
    }

    @Override
    public Collection<FixApplicationSessionSettingDescriptor> getFixApplicationSessionSettingDescriptors(FixSessionId fixSessionId) {
        return getManagedFixSessions().stream()
                .filter(session -> session.getFixSessionId().equals(fixSessionId))
                .findFirst()
                .map(session -> session.<FixApplication>getApplication().getRequiredFixSessionSettings())
                .orElseThrow(() -> new IllegalArgumentException("No initiator or acceptor manages session " + fixSessionId));
    }

    private FixSessionsSettingsStore store(String instanceId) {
        return fixSessionsSettingsStores.stream()
                .filter(s -> s.getInstanceId().equals(instanceId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(String.format(
                        "No FixSessionsSettingsStore found for instance id '%s' within: '%s'", instanceId,
                        fixSessionsSettingsStores.stream().map(FixSessionsSettingsStore::getInstanceId).collect(Collectors.joining(",")))));
    }

    private Optional<FixSessionsSettingsStore> storeHolding(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType) {
        return fixSessionsSettingsStores.stream()
                .filter(store -> store.find(fixSessionId, fixSessionType).isPresent())
                .findFirst();
    }

    /**
     * The qualified name names the session's stored state and files, so it must stay unique in the engine, backup
     * targets included.
     */
    private void requireUnusedName(FixSessionId fixSessionId, FixSessionId replacedOrNull) {
        String name = fixSessionId.getQualifiedName();
        fixSessionsSettingsStores.stream()
                .flatMap(store -> store.getSettings().stream())
                .map(FixSessionSettings::getFixSessionId)
                .filter(id -> !id.equals(replacedOrNull) && id.getQualifiedName().equals(name))
                .findFirst()
                .ifPresent(id -> {
                    throw new IllegalStateException("The engine already has a session " + name + ": " + id);
                });
        requireNotABackupTarget(name);
    }

    private void requireNotABackupTarget(String name) {
        initiatorsTargets.stream()
                .flatMap(initiator -> initiator.getBackupTargets().stream())
                .filter(backup -> backup.getFixSessionId().getQualifiedName().equals(name))
                .findFirst()
                .ifPresent(backup -> {
                    throw new IllegalStateException("Session " + name + " is an initiator's backup target, which runs on"
                            + " its main target's settings");
                });
    }

    @Override
    public void switchInitiatorSession(FixSessionId fixSessionId) {
        List<FixInitiatorImpl> targeting = initiators.values().stream()
                .filter(initiator -> initiator.getFixSessionIds().contains(fixSessionId))
                .collect(Collectors.toList());
        if (targeting.isEmpty()) {
            throw new IllegalArgumentException("No initiator has FIX session " + fixSessionId + " as a target");
        }
        requireActive(fixSessionId, "switch to");
        targeting.forEach(initiator -> initiator.switchTo(fixSessionId));
    }

    @Override
    public List<FixInitiatorTargets> getInitiatorsTargets() {
        return initiatorsTargets;
    }

    @Override
    public List<FixAcceptorSessions> getAcceptorsSessions() {
        return acceptorsSessions;
    }

    @Override
    public List<FixSession> getManagedFixSessions() {
        if (!active) {
            return List.of();
        }
        FixSessionAdminControl[] controls = sessionAdminControls;
        int size = 0;
        for (FixSessionAdminControl control : controls) {
            size += control.getManagedFixSessionsSize();
        }
        List<FixSession> sessions = new ArrayList<>(size);
        for (FixSessionAdminControl control : controls) {
            control.addManagedFixSessions(sessions);
        }
        return sessions;
    }

    @Override
    public List<InstanceProvider<?>> getComponentsSettings() {
        return componentsSettings(getComponents().stream().map(EngineComponent::getSettings).collect(Collectors.toList()));
    }

    private List<InstanceProvider<?>> componentsSettings(List<InstanceProvider<?>> changeableComponents) {
        List<InstanceProvider<?>> settings = new ArrayList<>(fixEngineBuilder.getFixApplicationFactories());
        settings.addAll(fixEngineBuilder.getFixSessionsSettingsStores());
        settings.addAll(changeableComponents);
        if (fixEngineBuilder.getAdminApiExporter() != null) {
            settings.add(fixEngineBuilder.getAdminApiExporter());
        }
        if (fixEngineBuilder.getHighAvailability() != null) {
            settings.add(fixEngineBuilder.getHighAvailability());
        }
        return settings;
    }

    @Override
    public List<EngineComponent> getComponents() {
        return componentChanges.getComponents();
    }

    @Override
    public List<FixSessionId> getSessionsUsing(ComponentDefinition component) {
        return componentChanges.sessionsUsing(component, allFixSessionsSettings());
    }

    @Override
    public boolean isUsedByHighAvailability(ComponentDefinition component) {
        return componentChanges.isUsedByEngine(component);
    }

    @Override
    public List<String> getComponentsStoresInstanceIds() {
        return fixEngineBuilder.getComponentsStores().stream().map(InstanceIdSupplier::getInstanceId).collect(Collectors.toList());
    }

    @Override
    public boolean isComponentsStorePersistent(String instanceId) {
        return componentChanges.store(instanceId).isPersistent();
    }

    @Override
    public List<ConfigValueResolver> getComponentsStoreConfigValueResolvers(String instanceId) {
        return componentChanges.store(instanceId).getConfigValueResolvers();
    }

    @Override
    public void addComponent(String componentsStoreInstanceId, ComponentDefinition component) {
        List<FixSessionSettings> toMove;
        synchronized (settingsChangesLock) {
            requireStartedToChangeComponents();
            toMove = componentChanges.add(componentsStoreInstanceId, component, allFixSessionsSettings());
            componentProbes.values().stream().filter(probes -> probes.isPublishedTo(component)).forEach(this::republish);
        }
        Set<String> failed = sessionsFailing(toMove, this::refreshSessionComponents);
        fixEngineHa.onComponentAdded();
        requireNoneFailed(failed);
    }

    @Override
    public void replaceComponent(ComponentDefinition component, boolean restartLiveSessions, boolean acceptMessagesLoss) {
        ComponentChanges.Replacement replacement;
        synchronized (settingsChangesLock) {
            requireStartedToChangeComponents();
            replacement = componentChanges.replace(component, acceptMessagesLoss, active, allFixSessionsSettings());
        }
        Set<String> failed = sessionsFailing(replacement.getSessions(), this::refreshSessionComponents);
        replacement.getStopOldOnceUnused().run();
        if (restartLiveSessions) {
            failed.addAll(sessionsFailing(replacement.getSessions(), this::restartOnPendingSettings));
        }
        requireNoneFailed(failed);
    }

    /**
     * Registered anew, so that an alert raised before the engine had the publisher is raised to it.
     */
    private void republish(ComponentProbes component) {
        probesManager.unregister(component.getProbes());
        register(component);
    }

    private void register(ComponentProbes component) {
        probesManager.register(component.getProbes(), findMatchAmongstAlertsPublishers(component.getAlertsPublisherInstanceId()),
                component.getActive());
    }

    private void refreshSessionComponents(FixSessionSettings settings) {
        for (FixSessionAdminControl control : sessionAdminControls) {
            if (control.isInitiator() == (settings.getFixSessionType() == FixSession.FixSessionType.INITIATOR)) {
                control.refreshSessionComponents(settings.getFixSessionId());
            }
        }
    }

    /**
     * Goes on after a failure: the component has changed, so each session must be told.
     */
    private static Set<String> sessionsFailing(List<FixSessionSettings> sessions, Consumer<FixSessionSettings> action) {
        Set<String> failed = new TreeSet<>();
        for (FixSessionSettings session : sessions) {
            try {
                action.accept(session);
            } catch (RuntimeException e) {
                log.error("FIX session {} failed to restart on a changed component", session.getFixSessionId(), e);
                failed.add(session.getFixSessionId().getQualifiedName());
            }
        }
        return failed;
    }

    private static void requireNoneFailed(Set<String> failedSessions) {
        if (!failedSessions.isEmpty()) {
            throw new IllegalStateException("The component has changed, but these sessions failed to restart on it: " + failedSessions);
        }
    }

    @Override
    public void removeComponent(ComponentDefinition component) {
        synchronized (settingsChangesLock) {
            requireStartedToChangeComponents();
            componentChanges.remove(component, allFixSessionsSettings());
        }
    }

    private void requireStartedToChangeComponents() {
        if (!componentChangesAllowed) {
            throw new IllegalStateException("Engine " + getInstanceId() + " is not started: its components cannot change");
        }
    }

    /**
     * Those no initiator or acceptor runs included, as one may later.
     */
    private List<FixSessionSettings> allFixSessionsSettings() {
        return fixSessionsSettingsStores.stream().flatMap(store -> store.getSettings().stream()).collect(Collectors.toList());
    }

    @Override
    public List<ObjectRef<?>> getObjectRefs(Class<?> type, Class<?> settingsClass) {
        return objects.getRefs(type, settingsClass);
    }

    @Override
    public FixSessionComponents getFixSessionComponents() {
        FixSessionComponents.FixSessionComponentsBuilder components = FixSessionComponents.builder();
        fixApplicationFactories.forEach(factory -> components.applicationFactory(FixSessionComponents.ApplicationFactory.builder()
                .instanceId(factory.getInstanceId())
                .applicationIds(factory.getApplicationIds().stream().sorted().collect(Collectors.toList()))
                .build()));
        fixMessagesStores.forEach(store -> components.messagesStore(store.getInstanceId()));
        fixMessagesLoggers.forEach(logger -> components.messagesLogger(logger.getInstanceId()));
        messagesPipelines.forEach(pipelines -> components.messagesPipeline(pipelines.getInstanceId()));
        fixAlertsPublishers.forEach(publisher -> components.alertsPublisher(publisher.getInstanceId()));
        fixSessionsPlugins.getSettings().forEach(plugin -> components.sessionsPlugin(FixSessionComponents.SessionsPlugin.builder()
                .instanceId(plugin.getInstanceId())
                .pluginTypes(plugin.getPluginTypes())
                .build()));
        return components.build();
    }

    @Override
    public List<FixMeterDescriptor> getEngineMeters() {
        return engineMonitoringContexts.stream()
                .flatMap(context -> context.getMeterDescriptors().stream())
                .collect(Collectors.toUnmodifiableList());
    }

    @Override
    public List<FixMeterDescriptor> getFixSessionMeters(FixSessionId fixSessionId) {
        return findManagedSession(fixSessionId)
                .flatMap(session -> session.getPluginContext(FixSessionsMonitoringContext.class))
                .map(FixSessionsMonitoringContext::getMeterDescriptors)
                .orElse(List.of());
    }

    @Override
    public List<ProbeDefinition> getProbeDefinitions(ProbeScope scope) {
        return probesOf(scope).list().stream()
                .map(ProbeDefinition::of)
                .collect(Collectors.toUnmodifiableList());
    }

    @Override
    public List<ProbeState> getProbeStates(ProbeScope scope) {
        probesOf(scope);
        return probesManager.getProbeStates(scope);
    }

    @Override
    public Optional<HaAdmin> getHa() {
        return fixEngineHa == NoHighAvailability.INSTANCE ? Optional.empty() : Optional.of(fixEngineHa);
    }

    @Override
    public List<ScopedProbeState> getActiveAlerts() {
        return probesManager.getActiveAlerts();
    }

    @Override
    public boolean clearAlert(ProbeId probeId) {
        if (probesOf(probeId.getScope()).list().stream().noneMatch(probe -> probe.getName().equals(probeId.getName()))) {
            throw new IllegalArgumentException(probeId.getScope() + " has no probe named " + probeId.getName());
        }
        return probesManager.clearAlert(probeId);
    }

    @Override
    public List<ProbeScope> getComponentProbeScopes() {
        return componentProbes.values().stream()
                .map(component -> component.getProbes().getScope())
                .sorted(Comparator.comparing(ProbeScope::getName))
                .collect(Collectors.toUnmodifiableList());
    }

    /**
     * A session's probes through the sessions it manages rather than the probes manager, which only knows the
     * registered ones: a session stays managed, with its probes, while not registered.
     */
    private Probes probesOf(ProbeScope scope) {
        if (ComponentProbeScope.isComponent(scope)) {
            ComponentProbes component = componentProbes.get(scope.getName());
            if (component != null) {
                return component.getProbes();
            }
        } else if (FixSessionProbeScope.isSession(scope)) {
            for (FixSession session : getManagedFixSessions()) {
                if (session.getFixSessionId().getQualifiedName().equals(scope.getName())) {
                    return session.getProbes();
                }
            }
        }
        throw new IllegalArgumentException("Engine " + getInstanceId() + " evaluates no probe scope " + scope);
    }

    @Override
    public void addProbesListener(ProbesListener listener) {
        probesListeners.add(listener);
    }

    @Override
    public void removeProbesListener(ProbesListener listener) {
        probesListeners.remove(listener);
    }

    private Optional<FixSession> findManagedSession(FixSessionId fixSessionId) {
        return findControl(fixSessionId).getManagedFixSessions().stream()
                .filter(session -> session.getFixSessionId().equals(fixSessionId))
                .findFirst();
    }

    @Override
    public void registerSessionLifecycleListener(SessionLifecycleListener listener) {
        sessionLifecycleListeners.add(listener);
    }

    @Override
    public void unregisterSessionLifecycleListener(SessionLifecycleListener listener) {
        sessionLifecycleListeners.remove(listener);
    }

    @Override
    public void onSessionRegistered(FixSession fixSession) {
        fixSessionRegistry.register(fixSession);
        FixSessionImpl fixSessionImpl = (FixSessionImpl) fixSession;
        probesManager.register(fixSessionImpl.getProbes(), fixSessionImpl.getAlertsPublisher(), fixSessionImpl::isLoggedIn);
        sessionLifecycleListeners.forEach(l -> l.onSessionRegistered(fixSession));
    }

    @Override
    public void onSessionUnregistered(FixSession fixSession) {
        fixSessionRegistry.unregister(fixSession);
        probesManager.unregister(((FixSessionImpl) fixSession).getProbes());
        sessionLifecycleListeners.forEach(l -> l.onSessionUnregistered(fixSession));
    }

    @Override
    public synchronized void onInitiatorTargetsChanged() {
        initiatorsTargets = initiators.values().stream()
                .map(FixInitiatorImpl::getFixInitiatorTargets)
                .collect(Collectors.toUnmodifiableList());

    }

    @Override
    public synchronized void onAcceptorSessionsChanged() {
        acceptorsSessions = acceptors.values().stream()
                .map(FixAcceptorImpl::getFixAcceptorSessions)
                .collect(Collectors.toUnmodifiableList());

    }

    private synchronized void refreshSessionAdminControls() {
        List<FixSessionAdminControl> controls = new ArrayList<>(initiators.values());
        controls.addAll(acceptors.values());
        sessionAdminControls = controls.toArray(FixSessionAdminControl[]::new);
    }

    /**
     * The control of a session this engine runs: an engine that does not lead runs none, and acting on a session there would act on the
     * leader's in the store the replica writes, or bring it up on two nodes at once.
     */
    private FixSessionAdminControl runningControl(FixSessionId fixSessionId, String action) {
        FixSessionAdminControl control = findControl(fixSessionId);
        requireActive(fixSessionId, action);
        return control;
    }

    private void requireActive(FixSessionId fixSessionId, String action) {
        if (!active) {
            throw new IllegalStateException("Engine " + getInstanceId() + " does not lead and does not run FIX session "
                    + fixSessionId + ": " + action + " it on the engine that leads");
        }
    }

    private FixSessionAdminControl findControl(FixSessionId fixSessionId) {
        for (FixSessionAdminControl control : sessionAdminControls) {
            if (control.managesFixSession(fixSessionId)) {
                return control;
            }
        }
        throw new IllegalArgumentException("No initiator or acceptor manages session " + fixSessionId);
    }

    private List<FixSessionsPlugin<?>> findMatchAmongstPluginsComponent(FixSessionSettings fixSessionSettings) {
        if (fixSessionsPlugins.isEmpty()) {
            // no plugins provided
            return Collections.emptyList();
        }
        List<FixSessionsPlugin<?>> pluginsMatches = new ArrayList<>();
        Map<Class<? extends FixSessionsPlugin<?>>, String> desiredPluginsInstanceIds = new HashMap<>(fixSessionSettings.getFixSessionPluginsInstanceIds());
        Iterator<Map.Entry<Class<? extends FixSessionsPlugin<?>>, String>> i = desiredPluginsInstanceIds.entrySet().iterator();
        while (i.hasNext()) {
            Map.Entry<Class<? extends FixSessionsPlugin<?>>, String> entry = i.next();
            fixSessionsPlugins.stream()
                    .filter(p -> p.matchesPluginClass(entry.getKey()) && p.getInstanceId().equals(entry.getValue()))
                    .findFirst().ifPresent(p -> {
                        pluginsMatches.add(p);
                        i.remove();
                    });
        }

        if (!desiredPluginsInstanceIds.isEmpty()) {
            Map<String, String> missMatches = desiredPluginsInstanceIds.entrySet().stream()
                    .collect(Collectors.toMap(Map.Entry::getValue, e -> e.getKey().getName()));
            Map<String, String> providedPlugins = fixSessionsPlugins.stream()
                    .collect(Collectors.toMap(InstanceIdSupplier::getInstanceId, e -> e.getClass().getName()));
            throw new IllegalArgumentException(String.format("Unable to match all FIX sessions plugins:%nunmatched plugins:%n%s%nprovided plugins:%n%s",
                    missMatches, providedPlugins));
        }
        return pluginsMatches;
    }

    private void requireResolvableComponents(FixSessionSettings settings) {
        findMatchAmongstMessagesStores(settings);
        findMatchAmongstMessagesLoggers(settings);
        findMatchAmongstMessagesPipelines(settings);
        findMatchAmongstAlertsPublishers(settings.getFixAlertsPublisherInstanceId());
        findMatchAmongstPluginsComponent(settings);
        requireDictionaryId(settings);
    }

    private FixDictionaryId requireDictionaryId(FixSessionSettings settings) {
        String applicationId = settings.getFixApplicationInstanceId();
        FixApplicationFactory factory = findMatchAmongstFixApplicationFactories(settings);
        if (!factory.getApplicationIds().contains(applicationId)) {
            throw new IllegalArgumentException(String.format("Unable to find any FIX application for id '%s' in application factory '%s' within: '%s'",
                    applicationId, factory.getInstanceId(), String.join(",", factory.getApplicationIds())));
        }
        return ApplicationDictionary.require(factory.getDictionaryId(applicationId), applicationId, settings.getFixSessionId());
    }

    private FixApplicationFactory findMatchAmongstFixApplicationFactories(FixSessionSettings fixSessionSettings) {
        for (FixApplicationFactory faf : fixApplicationFactories) {
            if (faf.getInstanceId().equals(fixSessionSettings.getFixApplicationFactoryInstanceId())) {
                return faf;
            }
        }
        throw new IllegalArgumentException(String.format("Unable to find any FIX application factory for id %s within: %s", fixSessionSettings.getFixApplicationFactoryInstanceId(),
                fixApplicationFactories.stream().map(FixApplicationFactory::getInstanceId).collect(Collectors.joining(","))));
    }

    private FixMessagesStore findMatchAmongstMessagesStores(FixSessionSettings fixSessionSettings) {
        String instanceId = fixSessionSettings.getFixMessageStoreInstanceId();
        return fixMessagesStores.find(instanceId).orElseThrow(() -> new IllegalArgumentException(String.format(
                "Unable to find any FIX message store for id %s within: %s", instanceId, fixMessagesStores.instanceIds())));
    }

    private FixMessagesLogger findMatchAmongstMessagesLoggers(FixSessionSettings fixSessionSettings) {
        if (fixMessagesLoggers.isEmpty()) {
            // no messages logging configured
            return null;
        }
        String instanceId = fixSessionSettings.getFixMessageLoggerInstanceId();
        return fixMessagesLoggers.find(instanceId).orElseThrow(() -> new IllegalArgumentException(String.format(
                "Unable to find any FIX message logger for id '%s' within: '%s'", instanceId, fixMessagesLoggers.instanceIds())));
    }

    private MessagesPipelines findMatchAmongstMessagesPipelines(FixSessionSettings fixSessionSettings) {
        String instanceId = fixSessionSettings.getFixMessagesPipelineInstanceId();
        return messagesPipelines.find(instanceId).orElseThrow(() -> new IllegalArgumentException(String.format(
                "Unable to find any messages pipeline for id '%s' within: '%s'", instanceId, messagesPipelines.instanceIds())));
    }

    private FixAlertsPublisher findMatchAmongstAlertsPublishers(String alertsPublisherInstanceId) {
        if (fixAlertsPublishers.isEmpty()) {
            return VoidAlertsPublisher.getInstance();
        }
        return fixAlertsPublishers.find(alertsPublisherInstanceId).orElseThrow(() -> new IllegalArgumentException(String.format(
                "Unable to find any FIX alerts publisher for id '%s' within: '%s'", alertsPublisherInstanceId, fixAlertsPublishers.instanceIds())));
    }

    public static class FixEngineFactoryImpl implements FixEngineFactory {

        @Override
        public FixEngine newInstance(FixEngineBuilder settings, ObjectRegistry objects) {
            return new FixEngineImpl(settings, objects);
        }

        @Override
        public Class<FixEngineBuilder> getSettingsClass() {
            return FixEngineBuilder.class;
        }
    }

    @Value
    private static class ComponentProbes {

        ProbesImpl probes;
        String alertsPublisherInstanceId;
        BooleanSupplier active;

        private boolean isPublishedTo(ComponentDefinition component) {
            return component.getSettings() instanceof FixAlertsPublisherSettings
                    && component.getSettings().getInstanceId().equals(alertsPublisherInstanceId);
        }
    }

    private final class HaEngineAccess implements FixEngineHa.EngineAccess {

        @Override
        public List<FixSessionSettings> getFixSessionsSettings() {
            return getManagedFixSessionsSettings();
        }

        @Override
        public List<FixSessionsSettingsStore> getFixSessionsSettingsStores() {
            return fixSessionsSettingsStores;
        }

        @Override
        public void applySessionSettings(String storeInstanceId, FixSessionSettings settings) {
            FixSessionsSettingsStore store = store(storeInstanceId);
            validate(settings);
            synchronized (settingsChangesLock) {
                requireResolvableComponents(settings);
                Optional<FixSessionSettings> current = store.find(settings.getFixSessionId(), settings.getFixSessionType());
                if (current.isEmpty()) {
                    requireUnusedName(settings.getFixSessionId(), null);
                    store.add(settings);
                } else if (settings.getPlaceholders().keySet().containsAll(current.get().getPlaceholders().keySet())) {
                    store.update(settings);
                } else {
                    // an update keeps the expression of a placeholder it does not mention, here one the leader dropped
                    store.remove(current.get());
                    store.add(settings);
                }
            }
        }

        @Override
        public void removeSessionSettings(String storeInstanceId, FixSessionSettings settings) {
            removeFrom(store(storeInstanceId), settings.getFixSessionId(), settings.getFixSessionType());
        }

        @Override
        public void reloadSessionSettings(String storeInstanceId) {
            reloadStore(storeInstanceId);
        }

        @Override
        public void forEachFixSessionSettings(Consumer<FixSessionSettings> action) {
            for (FixSessionAdminControl control : sessionAdminControls) {
                control.forEachManagedFixSessionSettings(action);
            }
        }

        @Override
        public org.lolaf.staffix.api.time.Clock getClock() {
            return ClockImpl.get();
        }

        @Override
        public FixMessagesStore.FixSessionMessagesStore openStore(FixSessionSettings settings) {
            ProbesImpl probes = new ProbesImpl(FixSessionProbeScope.of(settings.getFixSessionId()));
            FixAlertsPublisher alertsPublisher = findMatchAmongstAlertsPublishers(settings.getFixAlertsPublisherInstanceId());
            FixMessagesStore stores = findMatchAmongstMessagesStores(settings);
            MessagesPipelines pipelines = findMatchAmongstMessagesPipelines(settings);
            FixMessagesStore.FixSessionMessagesStore store = pipelines.newStore(settings.getFixSessionId(),
                    stores.getStore(settings.getFixSessionId(), probes), fixMessagesStores.settingsOf(stores), probes);
            return ReplicaStore.of(store,
                    componentUsageTracker.newHold(settings.getFixSessionId().getQualifiedName(), List.of(stores, pipelines, alertsPublisher)),
                    () -> probesManager.register(probes, alertsPublisher, () -> true), () -> probesManager.unregister(probes));
        }

        @Override
        public FixEngineMonitoringContext monitoring(String monitoringInstanceId) {
            FixEngineMonitoringContext context = fixSessionsPlugins.stream()
                    .filter(plugin -> plugin.getInstanceId().equals(monitoringInstanceId))
                    .flatMap(plugin -> plugin.unwrap(FixEngineMonitoringManager.class).stream())
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Engine " + getInstanceId()
                            + " has no engine monitoring manager " + monitoringInstanceId))
                    .engineContext(getInstanceId());
            fixSessionsPlugins.addEngineChoice("high availability", plugin -> plugin.getInstanceId().equals(monitoringInstanceId)
                    && plugin.unwrap(FixEngineMonitoringManager.class).isPresent());
            engineMonitoringContexts.addIfAbsent(context);
            return context;
        }

        @Override
        public Probes probes(String component, String alertsPublisherInstanceId, BooleanSupplier componentActive) {
            return componentProbes.computeIfAbsent(component, name -> {
                ComponentProbes probes = new ComponentProbes(new ProbesImpl(ComponentProbeScope.of(name)), alertsPublisherInstanceId, componentActive);
                register(probes);
                fixAlertsPublishers.addEngineChoice("component " + name, ComponentRegistry.named(alertsPublisherInstanceId));
                return probes;
            }).getProbes();
        }

        @Override
        public synchronized void activate() {
            active = true;
            forEachRunningWhileLeading(RunsWhileLeading::activate);
        }

        @Override
        public synchronized void deactivate() {
            active = false;
            forEachRunningWhileLeading(endpoint -> endpoint.deactivate(endpoint.dropDeadline(), false));
        }

        @Override
        public synchronized void deactivateWithLogout(Deadline deadline) {
            active = false;
            forEachRunningWhileLeading(endpoint -> endpoint.deactivate(deadline, true));
        }

        private void forEachRunningWhileLeading(Consumer<RunsWhileLeading> action) {
            initiators.values().forEach(action);
            acceptors.values().forEach(action);
        }
    }
}