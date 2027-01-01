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
import org.jspecify.annotations.Nullable;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.*;
import org.lolaf.staffix.api.admin.*;
import org.lolaf.staffix.api.alerting.*;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.application.FixApplicationFactory;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.components.Component;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.StoredComponentDefinition;
import org.lolaf.staffix.api.ha.FixEngineHa;
import org.lolaf.staffix.api.ha.HaAdmin;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.monitoring.FixEngineMonitoringContext;
import org.lolaf.staffix.api.monitoring.FixEngineMonitoringManager;
import org.lolaf.staffix.api.monitoring.FixMeterDescriptor;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;
import org.lolaf.staffix.api.session.*;
import org.lolaf.staffix.api.session.ConfigValueResolverChain;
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
import java.time.Duration;
import java.util.*;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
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
    private final ReentrantLock settingsChangesLock;
    private final ObjectRegistry objects;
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
        this.settingsChangesLock = new ReentrantLock();
        ensureUniqueInstanceIdsAreProvided(fixEngineBuilder.getComponentsStores(), "ComponentsStores");
        List<ComponentDefinition<?>> definitionsOfStores = definitionsOf(fixEngineBuilder.getComponentsStores());
        ComponentSettingsValidator.requireValid(definitionsOfStores, objects);
        List<ComponentsStore> componentsStores = fixEngineBuilder.getComponentsStores().stream()
                .map(settings -> settings.instance(objects)).collect(Collectors.toList());
        componentsStores.forEach(store -> store.bind(fixEngineBuilder.getInstanceId()));
        List<StoredComponentDefinitionImpl<?>> declared = componentsStores.stream()
                .flatMap(store -> store.load().stream().map(definition -> new StoredComponentDefinitionImpl<>(definition, store.getInstanceId())))
                .collect(Collectors.toList());
        requireChangeableKinds(declared);
        List<ComponentDefinition<?>> definitions = definitionsOf(settingsFixedByTheBuilder());
        definitions.addAll(declared);
        ComponentSettingsValidator.requireValid(definitions, objects);
        definitions.addAll(definitionsOfStores);
        ComponentSettingsValidator.requireNeededKinds(definitions);
        requireUniqueComponents(declared);
        ensureUniqueInstanceIdsAreProvided(fixEngineBuilder.getFixApplicationFactories(), "FixApplicationFactories");
        this.fixApplicationFactories = fixEngineBuilder.getFixApplicationFactories().stream().map(settings -> settings.instance(objects)).collect(Collectors.toList());
        this.fixMessagesStores = new ComponentRegistry<>(FixMessagesStoreSettings.class, declared, objects,
                session -> List.of(ComponentRegistry.named(session.getFixMessageStoreInstanceId())));
        ensureUniqueInstanceIdsAreProvided(fixEngineBuilder.getFixSessionsSettingsStores(), "FixSessionsSettingsStores");
        this.fixSessionsSettingsStores = fixEngineBuilder.getFixSessionsSettingsStores().stream().map(settings -> settings.instance(objects)).collect(Collectors.toList());
        fixSessionsSettingsStores.forEach(store -> store.bind(fixEngineBuilder.getInstanceId()));
        this.fixSessionsPlugins = new ComponentRegistry<>(FixSessionsPluginSettings.class, declared, objects, FixEngineImpl::pluginsChosenBy);
        this.fixMessagesLoggers = new ComponentRegistry<>(FixMessagesLoggerSettings.class, declared, objects,
                session -> List.of(ComponentRegistry.named(session.getFixMessageLoggerInstanceId())));
        this.messagesPipelines = new ComponentRegistry<>(MessagesPipelineSettings.class, declared, objects,
                session -> List.of(ComponentRegistry.named(session.getFixMessagesPipelineInstanceId())));
        messagesPipelines.setBuiltIn(new DirectMessagesPipelines());
        this.fixAlertsPublishers = new ComponentRegistry<>(FixAlertsPublisherSettings.class, declared, objects,
                session -> List.of(ComponentRegistry.named(session.getFixAlertsPublisherInstanceId())));
        this.componentUsageTracker = new ComponentUsageTracker();
        this.probesListeners = new ProbesListeners();
        this.probesManager = new ProbesManager(fixEngineBuilder.getInstanceId(), Clock.systemUTC(), probesListeners);
        this.componentChanges = new ComponentChanges(componentsStores, List.of(fixMessagesStores, fixMessagesLoggers,
                messagesPipelines, fixAlertsPublishers, fixSessionsPlugins), componentUsageTracker, objects, probesManager,
                this::requireStartedToChangeComponents);
        this.adminApiExporter = fixEngineBuilder.getAdminApiExporter() != null ? fixEngineBuilder.getAdminApiExporter().instance(objects) : null;
        this.fixEngineHa = fixEngineBuilder.getHighAvailability() != null ? fixEngineBuilder.getHighAvailability().instance(objects) : NoHighAvailability.INSTANCE;
        this.active = fixEngineBuilder.getHighAvailability() == null;
        this.initiators = new ConcurrentHashMap<>();
        this.acceptors = new ConcurrentHashMap<>();
    }

    private static List<ComponentDefinition<?>> definitionsOf(List<? extends ComponentSettings<?>> settings) {
        return settings.stream().map(each -> ComponentDefinition.of(each)).collect(Collectors.toList());
    }

    private static void requireChangeableKinds(List<StoredComponentDefinitionImpl<?>> declared) {
        declared.stream().map(StoredComponentDefinitionImpl::getSettings)
                .filter(settings -> ComponentSettings.kindOf(settings.getClass()).filter(ComponentKind::changeableAtRuntime).isEmpty())
                .findFirst()
                .ifPresent(settings -> {
                    throw new IllegalArgumentException("A components store cannot hold " + settings.getClass().getName());
                });
    }

    private static void requireUniqueComponents(List<StoredComponentDefinitionImpl<?>> declared) {
        for (int i = 0; i < declared.size(); i++) {
            StoredComponentDefinitionImpl<?> component = declared.get(i);
            declared.subList(0, i).stream().filter(other -> ComponentChanges.isNamedAlike(component.getSettings(), other.getSettings())).findFirst().ifPresent(same -> {
                throw new IllegalStateException("Two components are " + component.getSettings().describe() + ", held by the components stores "
                        + new TreeSet<>(List.of(same.getComponentsStoreInstanceId(), component.getComponentsStoreInstanceId())));
            });
        }
    }

    private static List<Predicate<FixSessionsPlugin<?>>> pluginsChosenBy(FixSessionSettings session) {
        return session.getFixSessionPluginsInstanceIds().entrySet().stream().map(FixEngineImpl::pluginNamedBy).collect(Collectors.toList());
    }

    private static Predicate<FixSessionsPlugin<?>> pluginNamedBy(Map.Entry<Class<? extends FixSessionsPlugin<?>>, String> choice) {
        return plugin -> plugin.matchesPluginClass(choice.getKey()) && plugin.getInstanceId().equals(choice.getValue());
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
        awaitChangeUnderWay(stopDeadline);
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
            s.getSettings().forEach(this::requireValid);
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
    }

    /**
     * So that the engine stops every component it has. One that starts later is stopped by the change itself, as it finds
     * the engine stopping.
     */
    private void awaitChangeUnderWay(Deadline stopDeadline) {
        try {
            if (settingsChangesLock.tryLock(Math.max(1L, stopDeadline.getRemainingTime().toMillis()), TimeUnit.MILLISECONDS)) {
                settingsChangesLock.unlock();
            } else {
                log.warn("A change to the components or sessions of engine {} is still under way at the stop deadline", getInstanceId());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void requireValid(FixSessionSettings settings) {
        FixSessionSettingsValidator.requireValid(settings);
        ReplicationMode replicationMode = settings.getHighAvailability().getReplicationMode();
        if (fixEngineBuilder.getHighAvailability() == null && replicationMode != ReplicationMode.NONE) {
            throw new IllegalArgumentException("FIX session " + settings.getFixSessionId() + " asks for replication mode "
                    + replicationMode + ", but engine " + getInstanceId() + " has no high availability configured");
        }
        if (!settings.getHighAvailability().getUnencryptedMessageTypes().isEmpty()) {
            messageTypes(settings).ifPresent(messageTypes ->
                    FixSessionSettingsValidator.requireValidUnencryptedMessageTypes(settings, messageTypes));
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
        FixMessagesStore fixMessagesStore = messagesStoreOf(fixSessionSettings);
        FixMessagesLogger fixMessagesLogger = messagesLoggerOf(fixSessionSettings);
        return new FixSessionRuntimeDependencies(getInstanceId(), fixMessagesStore,
                fixMessagesStores.settingsOf(fixMessagesStore),
                fixMessagesLogger,
                fixMessagesLogger == null ? null : fixMessagesLoggers.settingsOf(fixMessagesLogger),
                messagesPipelinesOf(fixSessionSettings),
                alertsPublisherOf(fixSessionSettings),
                applicationFactoryOf(fixSessionSettings),
                sessionsPluginsOf(fixSessionSettings),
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
        fixEngineHa.requireSettingsStoreWritable(sessionsSettingsStore(instanceId));
        reloadStore(instanceId, this::requireStartable, restartLiveSessions);
    }

    private void reloadStore(String instanceId, Consumer<FixSessionSettings> changedSettingsCheck, boolean restartLiveSessions) {
        FixSessionsSettingsStore store = sessionsSettingsStore(instanceId);
        Set<String> failed = new TreeSet<>();
        List<FixSessionSettings> updated;
        settingsChangesLock.lock();
        try {
            updated = reconcile(store, store.load(), changedSettingsCheck, failed);
        } finally {
            settingsChangesLock.unlock();
        }
        if (restartLiveSessions) {
            failed.addAll(sessionsFailing(updated, this::restartOnPendingSettings));
        }
        requireNoneFailed("The settings are reloaded", failed);
    }

    /**
     * Makes the store's managed settings those wanted, through add, forget and update so that the listeners the
     * sessions react with are notified, and returns the settings it updated. The sessions gone are stopped first, as a new
     * one may have the name of one of them. Those that fail to start are added to the failed ones.
     */
    private List<FixSessionSettings> reconcile(FixSessionsSettingsStore store, Set<FixSessionSettings> wanted,
                                               Consumer<FixSessionSettings> changedSettingsCheck, Set<String> failed) {
        wanted.forEach(this::requireValid);
        requireUniqueNames(Stream.concat(fixSessionsSettingsStores.stream()
                .filter(other -> other != store)
                .flatMap(other -> other.getSettings().stream()), wanted.stream()));
        wanted.forEach(settings -> requireNotABackupTarget(settings.getFixSessionId().getQualifiedName()));
        Map<FixSessionId, FixSessionSettings> currentBySessionId = store.getSettings().stream()
                .collect(Collectors.toMap(FixSessionSettings::getFixSessionId, s -> s));
        wanted.stream().filter(settings -> !currentBySessionId.containsValue(settings)).forEach(changedSettingsCheck);
        Set<FixSessionId> wantedSessionIds = wanted.stream().map(FixSessionSettings::getFixSessionId).collect(Collectors.toSet());
        currentBySessionId.values().stream()
                .filter(current -> !wantedSessionIds.contains(current.getFixSessionId()))
                .forEach(store::forget);
        List<FixSessionSettings> added = new ArrayList<>();
        List<FixSessionSettings> updated = new ArrayList<>();
        for (FixSessionSettings wantedSettings : wanted) {
            FixSessionSettings current = currentBySessionId.get(wantedSettings.getFixSessionId());
            if (current == null) {
                added.add(wantedSettings);
            } else if (!current.equals(wantedSettings)) {
                updated.add(wantedSettings);
            }
        }
        failed.addAll(sessionsFailing(added, store::add));
        failed.addAll(sessionsFailing(updated, store::update));
        return updated;
    }

    @Override
    public boolean isFixSessionsSettingsStorePersistent(String instanceId) {
        return sessionsSettingsStore(instanceId).isPersistent();
    }

    @Override
    public List<ConfigValueResolver> getFixSessionsSettingsStoreConfigValueResolvers(String instanceId) {
        return sessionsSettingsStore(instanceId).getConfigValueResolvers();
    }

    @Override
    public Optional<String> findFixSessionsSettingsStore(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType) {
        return storeHolding(fixSessionId, fixSessionType).map(FixSessionsSettingsStore::getInstanceId);
    }

    @Override
    public void addFixSessionSettings(String storeInstanceId, FixSessionSettings settings) {
        FixSessionsSettingsStore store = sessionsSettingsStore(storeInstanceId);
        fixEngineHa.requireSettingsStoreWritable(store);
        requireValid(settings);
        settingsChangesLock.lock();
        try {
            requireStartable(settings);
            requireUnusedName(settings.getFixSessionId(), null);
            try {
                store.add(settings);
            } catch (RuntimeException | Error failure) {
                takeBack(failure, () -> removeHeld(store, settings));
                throw failure;
            }
        } finally {
            settingsChangesLock.unlock();
        }
    }

    private static void takeBack(Throwable failure, Runnable undo) {
        try {
            undo.run();
        } catch (RuntimeException | Error undoFailure) {
            failure.addSuppressed(undoFailure);
        }
    }

    private static void removeHeld(FixSessionsSettingsStore store, FixSessionSettings settings) {
        store.find(settings.getFixSessionId(), settings.getFixSessionType()).ifPresent(store::remove);
    }

    private static void replaceHeld(FixSessionsSettingsStore store, FixSessionSettings current, FixSessionSettings settings) {
        if (settings.getPlaceholders().keySet().containsAll(current.getPlaceholders().keySet())) {
            store.update(settings);
        } else {
            // an update keeps the expression of a placeholder it does not mention, here one the settings dropped
            store.remove(current);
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
        requireValid(settings);
        settingsChangesLock.lock();
        try {
            requireStartable(settings);
            FixSessionSettings current = store.find(fixSessionId, type).orElseThrow(() -> noStoreHolds(fixSessionId, type));
            if (idChanges) {
                requireUnusedName(settings.getFixSessionId(), fixSessionId);
            }
            try {
                if (!idChanges) {
                    store.update(settings);
                } else {
                    // a store updates by id, so a session whose id changes is replaced
                    store.remove(current);
                    store.add(settings);
                }
                if (restartLiveSession) {
                    restartOnPendingSettings(settings);
                }
            } catch (RuntimeException | Error failure) {
                takeBack(failure, () -> restore(store, current, settings));
                throw failure;
            }
        } finally {
            settingsChangesLock.unlock();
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
        settingsChangesLock.lock();
        try {
            store.find(fixSessionId, fixSessionType).ifPresent(store::remove);
        } finally {
            settingsChangesLock.unlock();
        }
    }

    private static void restore(FixSessionsSettingsStore store, FixSessionSettings previous, FixSessionSettings failed) {
        if (!failed.getFixSessionId().equals(previous.getFixSessionId())) {
            removeHeld(store, failed);
        }
        Optional<FixSessionSettings> held = store.find(previous.getFixSessionId(), previous.getFixSessionType());
        if (held.isEmpty()) {
            store.add(previous);
        } else if (held.get() != previous) {
            replaceHeld(store, held.get(), previous);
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

    private FixSessionsSettingsStore sessionsSettingsStore(String instanceId) {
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
    public List<ComponentSettings<?>> getComponentsSettings() {
        List<ComponentSettings<?>> settings = settingsFixedByTheBuilder();
        settings.addAll(fixEngineBuilder.getComponentsStores());
        getChangeableComponents().forEach(component -> settings.add(component.getSettings()));
        return settings;
    }

    private List<ComponentSettings<?>> settingsFixedByTheBuilder() {
        List<ComponentSettings<?>> settings = new ArrayList<>(fixEngineBuilder.getFixApplicationFactories());
        settings.addAll(fixEngineBuilder.getFixSessionsSettingsStores());
        if (fixEngineBuilder.getAdminApiExporter() != null) {
            settings.add(fixEngineBuilder.getAdminApiExporter());
        }
        if (fixEngineBuilder.getHighAvailability() != null) {
            settings.add(fixEngineBuilder.getHighAvailability());
        }
        return settings;
    }

    @Override
    public List<StoredComponentDefinition<?>> getChangeableComponents() {
        return componentChanges.getChangeableComponents();
    }

    @Override
    public List<FixSessionId> getSessionsUsing(ComponentDefinition<?> definition) {
        return componentChanges.sessionsUsing(definition, allFixSessionsSettings());
    }

    @Override
    public boolean isUsedByHighAvailability(ComponentDefinition<?> definition) {
        return componentChanges.isUsedByHighAvailability(definition);
    }

    @Override
    public List<String> getComponentsStoresInstanceIds() {
        return fixEngineBuilder.getComponentsStores().stream().map(InstanceIdSupplier::getInstanceId).collect(Collectors.toList());
    }

    @Override
    public boolean isComponentsStorePersistent(String instanceId) {
        return componentChanges.componentsStore(instanceId).isPersistent();
    }

    @Override
    public List<ConfigValueResolver> getComponentsStoreConfigValueResolvers(String instanceId) {
        return componentChanges.componentsStore(instanceId).getConfigValueResolvers();
    }

    @Override
    public Optional<String> testComponent(ComponentDefinition<?> definition, Duration timeout) {
        return componentChanges.test(definition, timeout);
    }

    @Override
    public void addComponent(String componentsStoreInstanceId, ComponentDefinition<?> definition) {
        List<FixSessionSettings> toMove;
        settingsChangesLock.lock();
        try {
            requireStartedToChangeComponents();
            toMove = componentChanges.add(componentsStoreInstanceId, definition, allFixSessionsSettings());
            componentProbes.values().stream().filter(probes -> probes.isPublishedTo(definition)).forEach(this::republish);
        } finally {
            settingsChangesLock.unlock();
        }
        Set<String> failed = sessionsFailing(toMove, this::refreshSessionComponents);
        fixEngineHa.onComponentAdded();
        requireNoneFailed("The component has changed", failed);
    }

    @Override
    public void replaceComponent(ComponentDefinition<?> definition, boolean restartLiveSessions, boolean acceptMessagesLoss) {
        ComponentChanges.Replacement replacement;
        settingsChangesLock.lock();
        try {
            requireStartedToChangeComponents();
            replacement = componentChanges.replace(definition, acceptMessagesLoss, () -> active, allFixSessionsSettings());
        } finally {
            settingsChangesLock.unlock();
        }
        Set<String> failed = sessionsFailing(replacement.getSessions(), this::refreshSessionComponents);
        replacement.getStopOldOnceUnused().run();
        if (restartLiveSessions) {
            failed.addAll(sessionsFailing(replacement.getSessions(), this::restartOnPendingSettings));
        }
        requireNoneFailed("The component has changed", failed);
    }

    /**
     * Registered anew, so that an alert raised before the engine had the publisher is raised to it.
     */
    private void republish(ComponentProbes component) {
        probesManager.unregister(component.getProbes());
        register(component);
    }

    private void register(ComponentProbes component) {
        probesManager.register(component.getProbes(), alertsPublisher(component.getAlertsPublisherInstanceId()),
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
     * Goes on after a failure: the change is made, so each session must be told.
     */
    private static Set<String> sessionsFailing(List<FixSessionSettings> sessions, Consumer<FixSessionSettings> action) {
        Set<String> failed = new TreeSet<>();
        for (FixSessionSettings session : sessions) {
            try {
                action.accept(session);
            } catch (RuntimeException | Error e) {
                log.error("FIX session {} failed to start on the change", session.getFixSessionId(), e);
                failed.add(session.getFixSessionId().getQualifiedName());
            }
        }
        return failed;
    }

    private static void requireNoneFailed(String change, Set<String> failedSessions) {
        if (!failedSessions.isEmpty()) {
            throw new IllegalStateException(change + ", but these sessions failed to start: " + failedSessions);
        }
    }

    @Override
    public void removeComponent(ComponentDefinition<?> definition) {
        settingsChangesLock.lock();
        try {
            requireStartedToChangeComponents();
            componentChanges.remove(definition, allFixSessionsSettings());
        } finally {
            settingsChangesLock.unlock();
        }
    }

    private void requireStartedToChangeComponents() {
        if (!isStarted()) {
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

    private List<FixSessionsPlugin<?>> sessionsPluginsOf(FixSessionSettings settings) {
        if (fixSessionsPlugins.isEmpty()) {
            return List.of();
        }
        List<FixSessionsPlugin<?>> plugins = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        settings.getFixSessionPluginsInstanceIds().entrySet().forEach(choice ->
                fixSessionsPlugins.stream().filter(pluginNamedBy(choice)).findFirst()
                        .ifPresentOrElse(plugins::add, () -> missing.add(choice.getKey().getName() + " " + describeChoice(settings, "/fixSessionPluginsInstanceIds/" + choice.getKey().getName(),
                                "'" + choice.getValue() + "'"))));
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("The engine has no session plugins " + missing + " within: "
                    + fixSessionsPlugins.stream().map(plugin -> describePlugin(plugin.getClass(), plugin.getInstanceId()))
                    .collect(Collectors.toList()));
        }
        return plugins;
    }

    private static String describePlugin(Class<?> type, String instanceId) {
        return type.getName() + " '" + instanceId + "'";
    }

    private void requireResolvableComponents(FixSessionSettings settings) {
        messagesStoreOf(settings);
        messagesLoggerOf(settings);
        messagesPipelinesOf(settings);
        alertsPublisherOf(settings);
        sessionsPluginsOf(settings);
        requireDictionaryId(settings);
    }

    private void requireStartable(FixSessionSettings settings) {
        requireResolvableComponents(settings);
        requireApplicationSettings(settings);
    }

    private void requireApplicationSettings(FixSessionSettings settings) {
        FixSessionSettingsValidator.missingApplicationSettings(settings,
                        applicationFactoryOf(settings).getRequiredFixSessionSettings(settings.getFixApplicationInstanceId()))
                .ifPresent(missing -> {
                    throw new IllegalArgumentException(missing);
                });
    }

    private FixDictionaryId requireDictionaryId(FixSessionSettings settings) {
        String applicationId = settings.getFixApplicationInstanceId();
        FixApplicationFactory factory = applicationFactoryOf(settings);
        if (!factory.getApplicationIds().contains(applicationId)) {
            throw new IllegalArgumentException(String.format("Unable to find any FIX application for id %s in application factory '%s' within: '%s'",
                    describeChoice(settings, "/fixApplicationInstanceId", "'" + applicationId + "'"), factory.getInstanceId(), String.join(",", factory.getApplicationIds())));
        }
        return ApplicationDictionary.require(factory.getDictionaryId(applicationId), applicationId, settings.getFixSessionId());
    }

    private FixApplicationFactory applicationFactoryOf(FixSessionSettings fixSessionSettings) {
        for (FixApplicationFactory faf : fixApplicationFactories) {
            if (faf.getInstanceId().equals(fixSessionSettings.getFixApplicationFactoryInstanceId())) {
                return faf;
            }
        }
        throw new IllegalArgumentException(String.format("Unable to find any FIX application factory for id %s within: %s",
                describeChoice(fixSessionSettings, "/fixApplicationFactoryInstanceId", fixSessionSettings.getFixApplicationFactoryInstanceId()),
                fixApplicationFactories.stream().map(FixApplicationFactory::getInstanceId).collect(Collectors.joining(","))));
    }

    private @Nullable FixMessagesLogger messagesLoggerOf(FixSessionSettings settings) {
        return fixMessagesLoggers.isEmpty() ? null
                : chosen(fixMessagesLoggers, settings, "/fixMessageLoggerInstanceId", settings.getFixMessageLoggerInstanceId());
    }

    private FixMessagesStore messagesStoreOf(FixSessionSettings settings) {
        return chosen(fixMessagesStores, settings, "/fixMessageStoreInstanceId", settings.getFixMessageStoreInstanceId());
    }

    private MessagesPipelines messagesPipelinesOf(FixSessionSettings settings) {
        return chosen(messagesPipelines, settings, "/fixMessagesPipelineInstanceId", settings.getFixMessagesPipelineInstanceId());
    }

    private FixAlertsPublisher alertsPublisherOf(FixSessionSettings settings) {
        return fixAlertsPublishers.isEmpty() ? VoidAlertsPublisher.getInstance()
                : chosen(fixAlertsPublishers, settings, "/fixAlertsPublisherInstanceId", settings.getFixAlertsPublisherInstanceId());
    }

    private static <T extends Component> T chosen(ComponentRegistry<T, ?> registry, FixSessionSettings settings, String place, String instanceId) {
        return registry.require(instanceId, describeChoice(settings, place, "'" + instanceId + "'"));
    }

    /**
     * What a placeholder resolved to may be a secret, and these errors reach admin clients.
     */
    private static String describeChoice(FixSessionSettings settings, String place, String plain) {
        String expression = settings.getPlaceholders().get(place);
        return expression == null ? plain : "named by the value of " + ConfigValueResolverChain.describe(expression);
    }

    private FixAlertsPublisher alertsPublisher(String instanceId) {
        return fixAlertsPublishers.isEmpty() ? VoidAlertsPublisher.getInstance() : fixAlertsPublishers.require(instanceId);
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

        private boolean isPublishedTo(ComponentDefinition<?> definition) {
            return definition.getSettings() instanceof FixAlertsPublisherSettings
                    && definition.getSettings().getInstanceId().equals(alertsPublisherInstanceId);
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
            FixSessionsSettingsStore store = sessionsSettingsStore(storeInstanceId);
            requireValid(settings);
            settingsChangesLock.lock();
            try {
                requireResolvableComponents(settings);
                Optional<FixSessionSettings> current = store.find(settings.getFixSessionId(), settings.getFixSessionType());
                if (current.isEmpty()) {
                    requireUnusedName(settings.getFixSessionId(), null);
                    store.add(settings);
                } else {
                    replaceHeld(store, current.get(), settings);
                }
            } finally {
                settingsChangesLock.unlock();
            }
        }

        @Override
        public void removeSessionSettings(String storeInstanceId, FixSessionSettings settings) {
            removeFrom(sessionsSettingsStore(storeInstanceId), settings.getFixSessionId(), settings.getFixSessionType());
        }

        @Override
        public void reloadSessionSettings(String storeInstanceId) {
            // a follower takes the other sessions' changes even if it could not start one of them
            reloadStore(storeInstanceId, unchecked -> {
            }, false);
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
            FixAlertsPublisher alertsPublisher = alertsPublisherOf(settings);
            FixMessagesStore stores = messagesStoreOf(settings);
            MessagesPipelines pipelines = messagesPipelinesOf(settings);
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