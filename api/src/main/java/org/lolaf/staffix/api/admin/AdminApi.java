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
package org.lolaf.staffix.api.admin;

import org.lolaf.staffix.api.InstanceIdSupplier;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.alerting.ProbeDefinition;
import org.lolaf.staffix.api.alerting.ProbeId;
import org.lolaf.staffix.api.alerting.ProbeScope;
import org.lolaf.staffix.api.alerting.ProbeState;
import org.lolaf.staffix.api.alerting.ProbesListener;
import org.lolaf.staffix.api.alerting.ScopedProbeState;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.components.Component;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.StoredComponentDefinition;
import org.lolaf.staffix.api.fields.CoreFields;
import org.lolaf.staffix.api.ha.HaAdmin;
import org.lolaf.staffix.api.monitoring.FixMeterDescriptor;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.FixSessionsSettingsStore;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Management control surface for a FIX engine's sessions. Implemented by the engine itself, which
 * routes each operation to the initiator/acceptor managing the target session.
 */
public interface AdminApi extends InstanceIdSupplier {

    /**
     * The engine's id, its {@link org.lolaf.staffix.api.FixEngineBuilder#getInstanceId() instance id}: what names
     * the engine in administration tools, and the {@code fix.eid} of its metrics, logs and traces.
     *
     * @return the engine's id
     */
    @Override
    String getInstanceId();

    /**
     * Initiates a logon for the given session, establishing the FIX connection if it is not already up.
     *
     * @param fixSessionId the session to log on
     * @throws IllegalArgumentException if no initiator or acceptor manages the given session
     */
    void logonSession(FixSessionId fixSessionId);

    /**
     * Initiates a logout for the given session, gracefully tearing down the FIX connection.
     *
     * @param fixSessionId the session to log out
     * @throws IllegalArgumentException if no initiator or acceptor manages the given session
     */
    void logoutSession(FixSessionId fixSessionId);

    /**
     * Resets the given session according to the supplied mode.
     *
     * @param fixSessionId        the session to reset
     * @param resetFixSessionMode how the session should be reset (see {@link ResetFixSessionMode})
     * @throws IllegalArgumentException if no initiator or acceptor manages the given session
     * @throws IllegalStateException    if the session cannot be reset this way: see each mode
     */
    void resetSession(FixSessionId fixSessionId, ResetFixSessionMode resetFixSessionMode);

    /**
     * Overrides the next expected incoming (received) sequence number for the given session.
     *
     * @param fixSessionId   the session to update
     * @param incomingSeqNum the next expected incoming sequence number
     * @throws IllegalArgumentException if no initiator or acceptor manages the given session
     */
    void setIncomingSeqNum(FixSessionId fixSessionId, long incomingSeqNum);

    /**
     * Overrides the next outgoing (sent) sequence number for the given session.
     *
     * @param fixSessionId   the session to update
     * @param outgoingSeqNum the next outgoing sequence number
     * @throws IllegalArgumentException if no initiator or acceptor manages the given session
     */
    void setOutgoingSeqNum(FixSessionId fixSessionId, long outgoingSeqNum);

    /**
     * Returns the next expected incoming (received) sequence number for the given session.
     *
     * @param fixSessionId the session to query
     * @return the next expected incoming sequence number
     * @throws IllegalArgumentException if no initiator or acceptor manages the given session
     */
    long getIncomingSeqNum(FixSessionId fixSessionId);

    /**
     * Returns the next outgoing (sent) sequence number for the given session.
     *
     * @param fixSessionId the session to query
     * @return the next outgoing sequence number
     * @throws IllegalArgumentException if no initiator or acceptor manages the given session
     */
    long getOutgoingSeqNum(FixSessionId fixSessionId);

    /**
     * Sends the message on the given FIX session with default FIX field separator and possible duplicate flag set to false
     * see {@link #sendFixMessage(FixSessionId, String, char, boolean)}
     */
    default void sendFixMessage(FixSessionId fixSessionId, String fixMessage) {
        sendFixMessage(fixSessionId, fixMessage, CoreFields.FIELD_SEPARATOR, false);
    }

    /**
     * As {@link #sendFixMessage(FixSessionId, String)}, for a message whose fields are separated by something else than
     * SOH - {@code |} is what a message written by hand or copied out of a report usually carries - and for sending the
     * same message a second time.
     * <p>
     * The separator is stated rather than guessed: a field value is free to contain whichever character is not the
     * separator, so a message holding both would otherwise be read either way.
     * <p>
     * With {@code possDupFlag} set, the message goes out as the duplicate it is: its SendingTime(52) becomes
     * OrigSendingTime(122) and PossDupFlag(43)=Y is added, exactly as a retransmission carries a stored message, while
     * the SendingTime(52) that goes on the wire is the one this session stamps now. Section 4.4 requires
     * OrigSendingTime wherever PossDupFlag is Y, so a message carrying no SendingTime is refused rather than marked.
     *
     * @param fixSessionId the session to send on
     * @param fixMessage   the message to send
     * @param separator    the character between the message's fields
     * @param possDupFlag  whether the message is the same one going out again
     * @throws IllegalArgumentException if no initiator or acceptor manages the given session, or the message is not one
     *                                  that session could send
     * @throws IllegalStateException    if the session is not logged in
     */
    void sendFixMessage(FixSessionId fixSessionId, String fixMessage, char separator, boolean possDupFlag);

    /**
     * Sends each message in turn, as {@link #sendFixMessage(FixSessionId, String, char, boolean)} does. Stops at the
     * first message refused, those before it having gone out; when there are several, the exception's message starts
     * with the refused one's position, e.g. "Message 2 of 3: ".
     *
     * @throws IllegalArgumentException as {@link #sendFixMessage(FixSessionId, String, char, boolean)}
     * @throws IllegalStateException    as {@link #sendFixMessage(FixSessionId, String, char, boolean)}
     */
    default void sendFixMessages(FixSessionId fixSessionId, List<String> fixMessages, char separator, boolean possDupFlag) {
        for (int i = 0; i < fixMessages.size(); i++) {
            try {
                sendFixMessage(fixSessionId, fixMessages.get(i), separator, possDupFlag);
            } catch (IllegalArgumentException e) {
                throw fixMessages.size() == 1 ? e : new IllegalArgumentException(position(i, fixMessages) + e.getMessage(), e);
            } catch (IllegalStateException e) {
                throw fixMessages.size() == 1 ? e : new IllegalStateException(position(i, fixMessages) + e.getMessage(), e);
            }
        }
    }

    private static String position(int index, List<String> fixMessages) {
        return "Message " + (index + 1) + " of " + fixMessages.size() + ": ";
    }

    /**
     * Returns the settings of every session currently managed by the engine's initiators and acceptors.
     *
     * @return the managed sessions' settings; empty if no session is managed
     */
    List<FixSessionSettings> getManagedFixSessionsSettings();

    /**
     * Returns the instance ids of the {@link org.lolaf.staffix.api.session.FixSessionsSettingsStore}s
     * configured in the engine.
     */
    List<String> getFixSessionsSettingsStoresInstanceIds();

    /**
     * Reloads the {@link org.lolaf.staffix.api.session.FixSessionsSettingsStore} with the given instance id by
     * calling {@link org.lolaf.staffix.api.session.FixSessionsSettingsStore#load()} and reconciling the result
     * against the currently managed settings, keyed by {@link org.lolaf.staffix.api.session.FixSessionId}: added,
     * updated and removed sessions are applied as {@link #addFixSessionSettings}, {@link #updateFixSessionSettings}
     * and {@link #removeFixSessionSettings} apply them, so a removed session stops.
     *
     * @param instanceId          the instance id of the store to reload
     * @param restartLiveSessions whether the live sessions it updates restart now, rather than at their next connection
     * @throws IllegalArgumentException if no store with the given instance id is configured, if settings are invalid, or if
     *                                  a new or changed session names a component the engine does not have or lacks a
     *                                  setting its application declares; nothing changes then
     * @throws IllegalStateException    naming the sessions that failed to start, once everything else is applied;
     *                                  {@link #updateFixSessionSettings} with the same settings tries one again
     */
    void reloadFixSessionsSettingsStore(String instanceId, boolean restartLiveSessions);

    /**
     * @throws IllegalArgumentException if no store with the given instance id is configured
     * @see FixSessionsSettingsStore#isPersistent()
     */
    boolean isFixSessionsSettingsStorePersistent(String instanceId);

    /**
     * Gives what resolves the {@code ${...}} placeholders of the settings meant for a session settings store.
     *
     * @param instanceId the store's instance id
     * @return the resolvers, asked in order, empty to use the default ones
     * @throws IllegalArgumentException if no store with the given instance id is configured
     * @see FixSessionsSettingsStore#getConfigValueResolvers()
     */
    List<ConfigValueResolver> getFixSessionsSettingsStoreConfigValueResolvers(String instanceId);

    /**
     * @return the instance id of the store holding the session's settings; empty when none does, as for an
     * initiator's backup target, which runs on its main target's settings
     */
    Optional<String> findFixSessionsSettingsStore(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType);

    /**
     * Adds a session to a store, which starts it: an acceptor serves it at once, an initiator connects.
     *
     * @throws IllegalArgumentException if no store has that instance id, or the settings are invalid
     * @throws IllegalStateException    if the engine already has a session of that group and name, or an initiator
     *                                  targets it as a backup
     */
    void addFixSessionSettings(String storeInstanceId, FixSessionSettings settings);

    /**
     * Replaces a session's settings in the store holding them. A disconnected session is rebuilt on them at once; a
     * live one keeps running on its old settings until it next connects, so a change does not interrupt it. With a new id,
     * the settings must carry the {@linkplain FixSessionSettings#getPlaceholders() placeholders} to keep, as nothing is
     * stored under that id to take them from.
     *
     * @param fixSessionId       the session's id now, which the new settings may change (CompIDs, FIX version, name)
     *                           for an acceptor's session; an initiator's is set by its targets
     * @param restartLiveSession restart a live session on the new settings now, which logs it out
     * @throws IllegalArgumentException if no store holds the session, the settings are invalid, change its type or an
     *                                  initiator session's id, or change an acceptor session's id without a restart,
     *                                  which a new id implies
     * @throws IllegalStateException    if the new group and name belong to another session, or a value a placeholder
     *                                  gives was changed
     * @throws RuntimeException         if the session fails to start on the new settings now, whatever the failure: it runs
     *                                  again on the old ones, which the store has back
     */
    void updateFixSessionSettings(FixSessionId fixSessionId, FixSessionSettings settings, boolean restartLiveSession);

    /**
     * Removes a session from the store holding it, which stops it: a live session is logged out and disconnected.
     *
     * @throws IllegalArgumentException if no store holds the session
     */
    void removeFixSessionSettings(FixSessionId fixSessionId, FixSession.FixSessionType fixSessionType);

    /**
     * The application settings the session's application declares, with their descriptions and secrecy.
     *
     * @throws IllegalArgumentException if no initiator or acceptor manages the session
     */
    Collection<FixApplicationSessionSettingDescriptor> getFixApplicationSessionSettingDescriptors(FixSessionId fixSessionId);

    /**
     * Returns a snapshot of every session currently managed by the engine's initiators and acceptors, each paired with
     * its initiator/acceptor role.
     *
     * <p>Sessions come and go at runtime (initiators/acceptors are created after the engine starts, and the
     * settings-store reload path adds/removes sessions), so callers that need to stay in sync should both take this
     * snapshot and register a {@link SessionLifecycleListener}.
     *
     * @return the managed sessions; empty if no session is managed, or on an engine that does not lead
     */
    List<FixSession> getManagedFixSessions();

    /**
     * The settings of every component the engine has now, whatever its kind, the admin API itself, the high availability
     * and the components stores included, so an admin tool can show how the engine is set up. What a components store was
     * built with is not what it holds after a change: take the components from this list, not from the store's settings.
     */
    List<ComponentSettings<?>> getComponentsSettings();

    /**
     * The message stores, message loggers, messages pipelines, alerts publishers and session plugins of the engine: the
     * components {@link #addComponent} and {@link #removeComponent} change.
     *
     * @return the components as the engine runs them, each with its components store
     */
    List<StoredComponentDefinition<?>> getChangeableComponents();

    /**
     * Lists the sessions whose settings choose a component, by naming it or by leaving it to the default. A connected
     * session whose changes are pending may still run on another one.
     *
     * @param definition the component, or one that {@linkplain ComponentSettings#isSameComponent is the same}
     * @return the sessions of the settings stores, those no initiator or acceptor runs included; empty if the engine does
     *         not have the component
     */
    List<FixSessionId> getSessionsUsing(ComponentDefinition<?> definition);

    /**
     * Whether the engine's high availability uses a component, which can then be neither replaced nor removed while the
     * engine runs.
     *
     * @param definition the component, or one that {@linkplain ComponentSettings#isSameComponent is the same}
     */
    boolean isUsedByHighAvailability(ComponentDefinition<?> definition);

    /**
     * Returns the instance ids of the {@link ComponentsStore}s configured in the engine.
     */
    List<String> getComponentsStoresInstanceIds();

    /**
     * @param instanceId the store's instance id
     * @return false when a change to its components is lost once the engine restarts
     * @throws IllegalArgumentException if no store with the given instance id is configured
     * @see ComponentsStore#isPersistent()
     */
    boolean isComponentsStorePersistent(String instanceId);

    /**
     * Gives what resolves the {@code ${...}} placeholders of the documents meant for a components store.
     *
     * @param instanceId the store's instance id
     * @return the resolvers, asked in order, empty to use the default ones
     * @throws IllegalArgumentException if no store with the given instance id is configured
     * @see ComponentsStore#getConfigValueResolvers()
     */
    List<ConfigValueResolver> getComponentsStoreConfigValueResolvers(String instanceId);

    /**
     * Tries a component before it is added, or before it replaces the one of the same type and instance id: creates it,
     * calls its {@link Component#test test} and drops it. The engine and its components stay as they are.
     *
     * @param definition the component, which the engine may have already
     * @param timeout    how long the test may last
     * @return what was tried and works; empty if the settings are valid and the component has nothing to try
     * @throws IllegalArgumentException if the settings are invalid or name an object that is not registered, or if it is not
     *                                  a component that can change
     * @throws IllegalStateException    if the component does not work, or did not answer in time
     */
    Optional<String> testComponent(ComponentDefinition<?> definition, Duration timeout);

    /**
     * Creates and starts a component, then saves it to a components store. Sessions can name it from then on. Those
     * that already do ran without one, or on the engine's own {@code default} messages pipeline: they move to it as
     * {@link #replaceComponent} describes, without a restart.
     *
     * @param componentsStoreInstanceId the store to save it to
     * @param definition                the component; its document, when it has one, is saved with its placeholders, and
     *                                  without one the settings are, with their secrets in clear
     * @throws IllegalArgumentException if no store has that instance id, or the settings are invalid or name an object that
     *                                  is not registered
     * @throws IllegalStateException    if the component fails to start or to be saved, which leaves the engine as it was,
     *                                  if the engine is not started, already has that component, or has none of its kind
     *                                  while sessions name another one, which adding this one would stop from being built.
     *                                  Also if a session failed to move to the component, which is then added all the same
     */
    void addComponent(String componentsStoreInstanceId, ComponentDefinition<?> definition);

    /**
     * Replaces a component by another of the same type and instance id, in the engine and in its components store. The new
     * one is started and saved first, so the old one stays if that fails. As with changed session settings, a connected
     * session moves to the new one when it next connects, the others at once. The old one stops once no session uses it.
     *
     * @param definition          what replaces the component that {@linkplain ComponentSettings#isSameComponent is the same};
     *                            saved as {@link #addComponent} does
     * @param restartLiveSessions true to restart the connected sessions on the new component now
     * @param acceptMessagesLoss  true to replace a message store by one that does not store in the same place, whose sessions
     *                            then start without their stored messages and sequence numbers
     * @throws IllegalArgumentException if the engine has no such component, or one of another type, or the settings are
     *                                  invalid or name an object that is not registered
     * @throws IllegalStateException    if the new component fails to start or to be saved, which leaves the old one in place,
     *                                  if the engine is not started, if its high availability uses the component, or if
     *                                  messages would be lost without {@code acceptMessagesLoss}, or with it on a follower
     *                                  replicating into the old store. Also if a session failed to restart on the new
     *                                  component, which is then in place all the same
     */
    void replaceComponent(ComponentDefinition<?> definition, boolean restartLiveSessions, boolean acceptMessagesLoss);

    /**
     * Removes a component from the engine and from its components store, and stops it.
     *
     * @param definition the component, or one that {@linkplain ComponentSettings#isSameComponent is the same}
     * @throws IllegalArgumentException if the engine has no such component
     * @throws IllegalStateException    if the engine is not started or cannot do without the component, or if a session
     *                                  names it or still uses it, as one whose changed settings are pending does. Also if
     *                                  its store cannot remove it, which leaves the engine as it was
     */
    void removeComponent(ComponentDefinition<?> definition);

    /**
     * Lists the application's objects that a component's setting can name with an {@code ObjectRef}, for a tool to offer
     * them.
     *
     * @param type          the type of object the setting needs
     * @param settingsClass the component's settings class, which leaves out the objects registered for other components
     * @return the references of these objects by name, with their descriptions, from the engine's {@code ObjectRegistry}
     */
    List<ObjectRef<?>> getObjectRefs(Class<?> type, Class<?> settingsClass);

    /**
     * The application factories (with the applications each serves), message stores, messages loggers, messages
     * pipelines and session plugins a session's settings can name.
     */
    FixSessionComponents getFixSessionComponents();

    /**
     * The meters the session's monitoring publishes, its application's custom timers included once it asked for them;
     * empty for a session without monitoring.
     *
     * @throws IllegalArgumentException if no initiator or acceptor manages the given session
     */
    List<FixMeterDescriptor> getFixSessionMeters(FixSessionId fixSessionId);

    /**
     * The meters of the engine's own components, such as its high availability, tagged with the engine alone; empty
     * when none publishes any.
     */
    List<FixMeterDescriptor> getEngineMeters();

    /**
     * Makes the given session the active one on every initiator that has it as a target, as
     * {@link org.lolaf.staffix.api.FixInitiator#switchTo} does. Every one, because two initiators may share a main target.
     *
     * @param fixSessionId the session to switch to
     * @throws IllegalArgumentException if no initiator has the session as a target
     * @throws IllegalStateException    if the session's settings were removed from its store
     */
    void switchInitiatorSession(FixSessionId fixSessionId);

    /**
     * Returns each initiator's targets and the one it runs.
     *
     * @return one entry per initiator; empty if the engine has none
     */
    List<FixInitiatorTargets> getInitiatorsTargets();

    /**
     * Returns each acceptor's sessions, the counterpart of {@link #getInitiatorsTargets()} for acceptors.
     *
     * @return one entry per acceptor; empty if the engine has none
     */
    List<FixAcceptorSessions> getAcceptorsSessions();

    /**
     * The scopes of the engine's own components that have probes, such as its high availability's; a session's scope
     * is not listed.
     */
    List<ProbeScope> getComponentProbeScopes();

    /**
     * The probes of the scope, in the order they were added; a session's scope is
     * {@link org.lolaf.staffix.api.session.FixSessionProbeScope#of}.
     *
     * @throws IllegalArgumentException if the engine evaluates no such scope
     */
    List<ProbeDefinition> getProbeDefinitions(ProbeScope scope);

    /**
     * Where each probe of the scope stood at its last evaluation; a probe not evaluated yet is absent.
     *
     * @throws IllegalArgumentException if the engine evaluates no such scope
     */
    List<ProbeState> getProbeStates(ProbeScope scope);

    /**
     * The probes in alert, across every scope of the engine.
     */
    List<ScopedProbeState> getActiveAlerts();

    /**
     * Asks the probe's evaluator to end its ongoing alert. Once accepted, the alert clears at the next evaluation tick,
     * published like any other clear but marked as manual.
     *
     * @return false when the probe is not in alert, or its evaluator refuses, as a polled condition does
     * @throws IllegalArgumentException if the engine evaluates no such scope, or it has no such probe
     */
    boolean clearAlert(ProbeId probeId);

    /**
     * The engine's high availability, empty when it has none.
     */
    Optional<HaAdmin> getHa();

    /**
     * Registers a listener told about every probe added or removed, and every alert transition, from now on.
     */
    void addProbesListener(ProbesListener listener);

    /**
     * Stops telling a listener registered with {@link #addProbesListener}; a call already under way still completes.
     */
    void removeProbesListener(ProbesListener listener);

    /**
     * Registers a listener notified whenever a session is added to or removed from the set of managed sessions, so that
     * {@link AdminApiExporter exporters} (JMX, HTTP, ...) can publish/unpublish a per-session management endpoint as
     * sessions appear and disappear.
     *
     * @param listener the listener to register
     */
    void registerSessionLifecycleListener(SessionLifecycleListener listener);

    /**
     * Unregisters a previously {@link #registerSessionLifecycleListener(SessionLifecycleListener) registered} listener.
     *
     * @param listener the listener to remove
     */
    void unregisterSessionLifecycleListener(SessionLifecycleListener listener);

    /**
     * Strategy used by {@link #resetSession(FixSessionId, ResetFixSessionMode)} to reset a session.
     * <p>
     * The ways a session's sequence numbers can be put back to 1, which differ in two respects that matter
     * operationally: whether the peer is told, and whether the connection survives.
     *
     * <table border="1">
     *     <caption>Choosing between them</caption>
     *     <tr><th>Mode</th><th>Peer told?</th><th>Connection kept?</th><th>Usable from</th></tr>
     *     <tr><td>{@link #LOGOUT_LOGON_RESET_NUM_FLAG}</td><td>yes</td><td>no</td><td>an initiator session</td></tr>
     *     <tr><td>{@link #RESET_SEQUENCE}</td><td>no</td><td>yes</td><td>either end</td></tr>
     *     <tr><td>{@link #RESET_SEQUENCE_IN_SESSION}</td><td>yes</td><td>yes</td><td>either end</td></tr>
     * </table>
     *
     * <p>Whichever is used, both ends must finish agreeing on the numbering or the session cannot carry on: one side
     * counting from 1 while the other counts from where it was is answered with a Logout for a MsgSeqNum that went
     * backwards. The modes that tell the peer arrange that agreement themselves; {@link #RESET_SEQUENCE} leaves it to
     * whoever is driving.
     */
    enum ResetFixSessionMode {
        /**
         * Logs the session out, resets both sequence numbers, and logs back on with ResetSeqNumFlag(141)=Y so that
         * the peer resets with it - section 4.4.3, a reset while the connection is being established.
         * <p>
         * The connection is dropped and rebuilt, so the session is unusable in between and any message handed over
         * meanwhile is refused. The reset itself rides on the Logon that re-establishes the session, which is to say
         * it takes effect once the transport has reconnected rather than when the call returns. A session already
         * logged out resets on its next Logon, which is the way out when the peer refuses its sequence numbers.
         * Refused on an acceptor session, which sends no Logon of its own;
         * {@link #RESET_SEQUENCE_IN_SESSION} is the equivalent that keeps the connection and works from either end.
         */
        LOGOUT_LOGON_RESET_NUM_FLAG,
        /**
         * Puts this session's incoming and outgoing sequence numbers back to 1 and tells nobody: nothing goes on the
         * wire, and the peer carries on counting from where it was.
         * <p>
         * <b>This breaks the session on its own.</b> It is half of an operation whose other half is the same call on
         * the other end, and it is the caller's business to make both happen - typically while the connection is
         * down, or on a peer being restored from a backup whose numbering is known to be stale. Left one-sided, the
         * next message either end sends is answered with a Logout for a MsgSeqNum that went backwards. Prefer
         * {@link #RESET_SEQUENCE_IN_SESSION}, which reaches the same place with the peer's agreement.
         */
        RESET_SEQUENCE,
        /**
         * Resets the session over the connection it is already running on, section 4.4.2 - "the FIX session may be
         * reset to NextNumIn=1 and NextNumOut=1 over an active FIX session", provided for continuously operating
         * markets that need to restart the numbering periodically without ever dropping the connection. Refused when
         * the session is not logged in.
         * <p>
         * The exchange, all of it while the session stays logged on:
         * <ol>
         *     <li>this side puts both its sequence numbers back to 1 and sends a Logon(35=A) carrying
         *     ResetSeqNumFlag(141)=Y and MsgSeqNum(34)=1;</li>
         *     <li>the peer sets NextNumIn to 2 and NextNumOut to 1, and answers with a Logon of its own, also
         *     141=Y and 34=1;</li>
         *     <li>both ends finish at NextNumIn = 2 and NextNumOut = 2.</li>
         * </ol>
         * <p>
         * When and by whom it is done is for the counterparties to agree between themselves: nothing about it is
         * negotiated on the wire, and either end may be the one to start it. A session configured
         * {@code resetSeqNumOnLogon(false)} - "I do not accept resets" - answers with a Logout(35=5) naming the
         * reason and drops the connection, which is what the specification asks of it.
         * <p>
         * The specification also allows the initiating side to send a TestRequest(35=1) first and wait for the
         * Heartbeat, making sure no gap is outstanding before the numbering restarts. That step is a "may" rather
         * than a must, so it is left to the caller and
         * {@link org.lolaf.staffix.api.session.FixSession#testRequest} is there for it.
         */
        RESET_SEQUENCE_IN_SESSION
    }

    /**
     * Callback contract notified as the engine's managed sessions appear and disappear. Implemented by
     * {@link AdminApiExporter}s that expose a per-session management endpoint.
     */
    interface SessionLifecycleListener {

        /**
         * Invoked when a session starts being managed by an initiator or acceptor.
         *
         * @param session the newly managed session
         */
        void onSessionRegistered(FixSession session);

        /**
         * Invoked when a session stops being managed by an initiator or acceptor.
         *
         * @param session the no-longer-managed session
         */
        void onSessionUnregistered(FixSession session);
    }

}