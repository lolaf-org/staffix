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
package org.lolaf.staffix.api.session;

import lombok.*;
import lombok.experimental.SuperBuilder;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.application.FixApplicationFactory;
import org.lolaf.staffix.api.application.FixApplicationFactorySettings;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;

import java.net.InetAddress;
import java.security.cert.Certificate;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

/**
 * Everything about a session that is not its identity: heartbeat interval, which stores and loggers it uses,
 * what it validates, how it resets sequence numbers, what it does on a disconnect.
 *
 * <p>Most fields carry a default that is the specification's, or the safe reading of it where the specification
 * leaves a choice, so a minimal configuration is a valid one. The nested {@code ValidationSettings} is the
 * exception worth reading before changing: each flag there buys a check on the message path, and each is off by
 * default because that path is where the engine's latency is spent.
 */
@Getter
@SuperBuilder(toBuilder = true)
@EqualsAndHashCode
public class FixSessionSettings {

    /**
     * The session's identity on the wire: FIX version and CompIDs. Required, and what an inbound Logon is
     * matched against.
     */
    @NonNull
    private FixSessionId fixSessionId;
    /**
     * The {@code ${...}} expressions these resolved settings came from, by JSON pointer into the settings document, so
     * a store can persist the expression and never the value it resolved to. Not part of equality: two nodes
     * resolving differently compare by value, and settings built by hand have none.
     */
    @Builder.Default
    @EqualsAndHashCode.Exclude
    private Map<String, String> placeholders = Map.of();
    /**
     * Whether these settings describe an initiator or an acceptor session. Required: the same {@link FixSessionId} may
     * be configured for both roles, so this distinguishes them (e.g. in {@link FixSessionsSettingsStore#find}).
     */
    @NonNull
    private FixSession.FixSessionType fixSessionType;
    /**
     * HeartBtInt(108): how often a quiet session proves it is alive, and how long it waits before asking.
     * <p>
     * An initiator proposes it at Logon and an acceptor may accept or impose its own, which is why this is a
     * settings object rather than a single duration.
     */
    @Builder.Default
    private HeartbeatInterval heartBeatInterval = HeartbeatInterval.builder().build();
    /**
     * The precision SendingTime(52) is written to. Microseconds by default; a counterparty that cannot parse
     * sub-second digits needs {@link TimeUnit#SECONDS}.
     */
    @Builder.Default
    private TimeUnit sendingTimeAccuracy = TimeUnit.MICROSECONDS;

    /**
     * Settings the application declares it needs, passed to it untouched; see
     * {@link FixApplication#getRequiredFixSessionSettings()}.
     */
    @Singular
    private Map<FixApplicationSessionSettingDescriptor, String> fixApplicationSessionSettings;

    /**
     * Whether the Logon lists the message types this session sends and accepts, in MsgTypeGrp(384).
     * <p>
     * Off by default: it makes the Logon considerably larger and few counterparties read it.
     */
    @Builder.Default
    private boolean advertiseMsgTypeGrpOnLogon = false;
    /**
     * Whether the Logon names this engine and its version. Off by default: some venues record it, most ignore
     * it.
     */
    @Builder.Default
    private boolean advertiseEngineOnLogon = false;
    /**
     * Whether the Logon names the application and its version, as distinct from the engine's.
     */
    @Builder.Default
    private boolean advertiseApplicationOnLogon = false;
    /**
     * Whether the Logon carries NextExpectedMsgSeqNum(789), so a sequence gap is settled by the Logon exchange itself
     * rather than by a ResendRequest afterwards (section 4.4.1). On by default; turn it off for a counterparty that
     * rejects the field.
     */
    @Builder.Default
    private boolean enabledLogonNextExpectedMsgSeqNum = true;
    /**
     * Addresses an acceptor will accept this session from. Empty means anywhere.
     * <p>
     * Checked before the Logon is processed, so a connection from elsewhere is dropped without the session ever
     * starting.
     */
    @Singular
    private List<InetAddress> allowedAddresses;
    /**
     * Client certificates an acceptor will accept this session from, for mutual TLS. Empty means any certificate the
     * truststore already trusts.
     */
    @Singular
    private List<Certificate> allowedCertificates;
    /**
     * Whether sequence numbers restart at 1 on logon. True resets on every logon, false refuses a counterparty's reset
     * with a Logout (section 4.4.3), and null, the default, follows whatever the counterparty asks for.
     */
    @Builder.Default
    private Boolean resetSeqNumOnLogon = null;
    /**
     * {@link FixSessionDesiredState#LOGGED_IN} by default, so the session logs on and stays on;
     * {@link FixSessionDesiredState#LOGGED_OUT} takes it out of service without removing its configuration.
     */
    @Builder.Default
    private FixSessionDesiredState desiredSessionState = FixSessionDesiredState.LOGGED_IN;

    /**
     * How long a Logon or Logout may go unanswered before the connection is dropped.
     */
    @Builder.Default
    @NotNull
    @Positive
    private Duration logInOrOutResponseTimeout = Duration.ofSeconds(10);

    /**
     * How long a ResendRequest(35=2) this session sent may go without progress before it is repeated, then given up
     * on with a logout. Without it, an answer lost to a garbled message stalls the session forever while heartbeats
     * keep flowing. Measured from the last message that advanced the recovery, so a slow but progressing resend never
     * trips it. {@link Duration#ZERO} waits forever.
     */
    @Builder.Default
    @NotNull
    @PositiveOrZero
    private Duration resendRequestResponseTimeout = Duration.ofSeconds(30);

    /**
     * How many messages received ahead of a sequence gap are kept until the gap is filled, as section 4.5 requires.
     * Past it the session logs out, rather than grow the queue for a peer that never answers the ResendRequest. 0
     * removes the limit, not the queueing. It also limits what is kept while a logon is being validated, where messages
     * past it are asked for again once logged on.
     */
    @Builder.Default
    @PositiveOrZero
    private int maxOutOfSequenceMessagesQueued = 10_000;

    /**
     * How many application messages are held back while a resend this session asked for is under way, so both sides
     * are in sync before new traffic (section 4.3.11). Past it, a send fails through its
     * {@link FixSession.MessageSendOperationCallback} rather than being held. 0 holds nothing and sends straight
     * through.
     */
    @Builder.Default
    @PositiveOrZero
    private int maxOutgoingMessagesHeldDuringRecovery = 1_000;

    /**
     * How many messages at most are replayed for one ResendRequest(35=2) from the peer, which otherwise decides how
     * much work this engine does. The rest of the range is gap filled, which section 4.8.5 allows, so the peer still
     * ends up in sync. 0 removes the limit.
     */
    @Builder.Default
    @PositiveOrZero
    private int maxMessagesResentPerRequest = 10_000;

    /**
     * How EndSeqNo(16) is filled in on the ResendRequests this session sends: {@link ResendRequestRange#CLOSED}, the
     * default, asks for exactly the missing messages, {@link ResendRequestRange#OPEN_ENDED} for everything from
     * BeginSeqNo(7) on. Both are valid (section 4.8.2); some peers only answer one. QuickFIX/J's default,
     * ClosedResendInterval=N, is OPEN_ENDED.
     */
    @Builder.Default
    private ResendRequestRange resendRequestRange = ResendRequestRange.CLOSED;

    /**
     * Instance id of the application factory this session uses; see
     * {@link FixApplicationFactorySettings#getInstanceId()}.
     */
    @Builder.Default
    private String fixApplicationFactoryInstanceId = ComponentSettings.DEFAULT_INSTANCE_ID;
    /**
     * Instance id of the message store this session uses; see {@link FixMessagesStoreSettings#getInstanceId()}.
     */
    @Builder.Default
    private String fixMessageStoreInstanceId = ComponentSettings.DEFAULT_INSTANCE_ID;
    /**
     * Instance id of the message logger this session uses; see {@link FixMessagesLoggerSettings#getInstanceId()}.
     */
    @Builder.Default
    private String fixMessageLoggerInstanceId = ComponentSettings.DEFAULT_INSTANCE_ID;
    /**
     * Instance id of the messages pipeline this session uses; see {@link MessagesPipelineSettings#getInstanceId()}.
     * Until the engine has one named {@code default}, that name stores and logs on the session's own thread.
     */
    @Builder.Default
    private String fixMessagesPipelineInstanceId = ComponentSettings.DEFAULT_INSTANCE_ID;
    /**
     * Instance id of the alerts publisher this session's probes report to; see
     * {@link FixAlertsPublisherSettings#getInstanceId()}.
     */
    @Builder.Default
    private String fixAlertsPublisherInstanceId = ComponentSettings.DEFAULT_INSTANCE_ID;

    /**
     * Instance id of the application this session is bound to, within the selected factory, whose
     * {@link FixApplication#getDictionaryId() dictionary} the session speaks; see
     * {@link FixApplicationFactory#getInstance(String)}.
     */
    @Builder.Default
    private String fixApplicationInstanceId = ComponentSettings.DEFAULT_INSTANCE_ID;

    /**
     * The plugin instance each plugin type uses for this session, keyed by the plugin class. The
     * engine's components stores hold the plugins.
     */
    @Singular
    private Map<Class<? extends FixSessionsPlugin<?>>, String> fixSessionPluginsInstanceIds;

    /**
     * What this session checks on every inbound message. Each check costs something on the message path, which
     * is why most are off.
     */
    @Builder.Default
    private ValidationSettings validationSettings = ValidationSettings.builder().build();

    /**
     * Whether the Logon sets TestMessageIndicator(464), for FIX 4.3 and later.
     */
    @Builder.Default
    private boolean testingMode = false;

    /**
     * How long a disconnect waits for messages already queued to be sent before the socket is closed.
     */
    @Builder.Default
    @NotNull
    @Positive
    private Duration disconnectMessagesFlushDeadline = Duration.ofSeconds(2);

    /**
     * How long the session may stay logged out inside its session time before its built-in {@code session-down}
     * probe raises a critical alert; {@link Duration#ZERO} turns the probe off. Short enough to catch an outage, long
     * enough to ride out a reconnect.
     */
    @Builder.Default
    @NotNull
    @PositiveOrZero
    private Duration sessionDownAlertDelay = Duration.ofSeconds(10);

    /**
     * When the session is expected to be up, in the venue's own time zone.
     */
    @Builder.Default
    private SessionScheduleSettings sessionScheduleSettings = SessionScheduleSettings.builder().build();

    /**
     * Continuous network RTT and remote clock-offset measurement settings.
     * <p>
     * When enabled (non-null {@link RttMeasurementSettings#getProbeInterval()}), the session emits
     * TestRequest probes at that interval and uses the matching Heartbeat responses (with the remote
     * SendingTime in tag 52) to compute a smoothed RTT and remote-vs-local clock offset.
     * Heartbeat-driven TestRequests issued by the existing heartbeat machinery are also fed into the
     * estimator regardless of this setting.
     */
    @Builder.Default
    private RttMeasurementSettings rttMeasurementSettings = RttMeasurementSettings.builder().build();

    /**
     * What the counterparty should do with resting orders when this session goes away. An initiator sends it on its
     * Logon; an acceptor checks the Logon it receives against it.
     */
    @Builder.Default
    private CancelOnDisconnectSettings cancelOnDisconnectSettings = CancelOnDisconnectSettings.builder().build();

    /**
     * Whether and how this session's store is replicated to the follower engine.
     */
    @Builder.Default
    private HaSessionSettings highAvailability = HaSessionSettings.builder().build();

    /**
     * Whether the session's own encoders encode into direct byte buffers.
     */
    @Builder.Default
    private boolean messageEncodersDirectByteBuffers = true;

    /**
     * Whether encoders borrowed from a {@link org.lolaf.staffix.api.codec.FixMessageEncodersPool} encode into direct
     * byte buffers.
     */
    @Builder.Default
    private boolean pooledMessageEncodersDirectByteBuffers = true;

    /**
     * COD settings for initiator or acceptor session, see {@link FixApplication#onCancelOnDisconnectTriggered(FixSession, CancelOnDisconnectType)}
     */
    @Getter
    @SuperBuilder(toBuilder = true)
    @EqualsAndHashCode
    public static class CancelOnDisconnectSettings {

        /**
         * Toggles Cancel On Disconnect functionality.
         * For an initiator it will indicate to send the COD fields during logon sequence.
         * For an acceptor session it will enable COD fields handling during the logon sequence
         */
        @Builder.Default
        boolean enabled = false;

        /**
         * For an initiator session this is the COD setting to be sent during logon.
         * For acceptor and the initiator logon message does not contain any COD fields, it will use this value
         * to trigger a COD, a null value will disable COD, this allows to have COD functionality even if not specified by initiator in a logon message
         */
        @Builder.Default
        CancelOnDisconnectType cancelOnDisconnectType = CancelOnDisconnectType.CANCEL_ON_DISCONNECT_OR_LOGOUT;

        /**
         * COD enum FIX enum mapping
         */
        @Builder.Default
        Map<CancelOnDisconnectType, Character> cancelOnDisconnectTypeFieldCodes = Map.of(
                CancelOnDisconnectType.DO_NOT_CANCEL_ON_DISCONNECT_OR_LOGOUT, '0',
                CancelOnDisconnectType.CANCEL_ON_DISCONNECT_ONLY, '1',
                CancelOnDisconnectType.CANCEL_ON_LOGOUT_ONLY, '2',
                CancelOnDisconnectType.CANCEL_ON_DISCONNECT_OR_LOGOUT, '3');

        /**
         * COD FIX field mapping in logon message
         */
        @Builder.Default
        @Positive
        int cancelOnDisconnectTypeFieldCode = 35002;

        /**
         * COD timeout window FIX field mapping in a logon message
         */
        @Builder.Default
        @Positive
        int codTimeoutWindowFieldCode = 35003;

        /**
         * For an initiator session, this will be the COD timeout windows sent in the logon message
         * For an acceptor session, this is the received allowed minimum COD timeout window value.
         * <p>
         * window before triggering {@link FixApplication#onCancelOnDisconnectTriggered(FixSession, CancelOnDisconnectType)}
         */
        @Builder.Default
        @NotNull
        @Positive
        Duration codTimeoutWindow = Duration.ofSeconds(10);
        /**
         * Scale of the codTimeoutWindow to be sent in the logon message,
         * I.E with TimeUnit.MILLISECONDS and codTimeoutWindow set to 10s , 10,000 will be sent in the logon message
         */
        @Builder.Default
        @NotNull
        TimeUnit codTimeoutWindowScale = TimeUnit.MILLISECONDS;
    }

    /**
     * The high availability settings bound to one session; they take effect only on an engine with
     * {@link FixEngineBuilder#getHighAvailability() high availability}.
     */
    @Getter
    @SuperBuilder(toBuilder = true)
    @EqualsAndHashCode
    public static class HaSessionSettings {

        /**
         * The {@link #getUnencryptedMessageTypes() unencryptedMessageTypes} entry naming every message type.
         */
        public static final String ALL_MESSAGE_TYPES = "*";

        /**
         * Whether the session's store is replicated, and whether a send waits for the follower. A change applies when the
         * session is next built: turned on, the follower catches up by snapshot; turned off, it stops holding the
         * session.
         */
        @Builder.Default
        @NotNull
        ReplicationMode replicationMode = ReplicationMode.NONE;

        /**
         * How long a {@link ReplicationMode#isSync() SYNC} send waits for the follower's acknowledgement before going out
         * anyway; {@link Duration#ZERO} waits forever, which a hung follower turns into a frozen session. A follower
         * that missed it is not waited for again until it catches up.
         */
        @Builder.Default
        @NotNull
        @PositiveOrZero
        Duration replicationAckTimeout = Duration.ofSeconds(1);

        /**
         * How many of the engine's sync followers a {@link ReplicationMode#isSync() SYNC} send waits for, the first to
         * acknowledge; 0, the default, waits for every one in sync. With fewer than this in sync, a send does not wait.
         * Only for a {@code SYNC} mode.
         */
        @Builder.Default
        @PositiveOrZero
        int replicationQuorum = 0;

        /**
         * Whether the session's monitoring times each {@link ReplicationMode#isSync() SYNC} send's wait for the follower's
         * acknowledgement. Off by default: recording costs the session's thread on every send.
         */
        @Builder.Default
        boolean syncAckLatencyEnabled = false;

        /**
         * MsgType(35) values the replication sends unencrypted, though still authenticated: heavy traffic not worth
         * hiding, such as quotes. Only worth setting when the engine encrypts its replication; a clear one ignores it.
         * {@code *} alone names every type; empty, the default, encrypts every message. Logon ({@code A}) is refused,
         * since it carries the password. Read on the leader, and applied when the session is next built.
         */
        @Singular
        List<String> unencryptedMessageTypes;

        @Getter
        @RequiredArgsConstructor
        public enum ReplicationMode {
            /**
             * Not replicated: after a failover the session starts from the follower's own store.
             */
            NONE((byte) 0),
            /**
             * Replicated once a message is sent, so nothing waits unless the follower is a whole replication log
             * behind; a failover may lose the last messages, which the new leader covers by jumping its outgoing
             * sequence number.
             */
            ASYNC((byte) 1),
            /**
             * A message is replicated before it is sent, each send waiting for the follower to hold it in memory, not
             * for its store write: faster with a durable follower store. Lost only if the follower fails before writing
             * it and the leader is lost too.
             */
            SYNC_RECEIVED((byte) 3),
            /**
             * A message is replicated before it is sent, so the counterparty never receives one the follower lacks;
             * each send waits for the follower to have applied it to its store.
             */
            SYNC_APPLIED((byte) 2);

            /**
             * Fixed rather than the ordinal, so a binary format carrying it survives a reordering.
             */
            private final byte code;

            /**
             * Whether a send waits for the follower.
             */
            public boolean isSync() {
                return this == SYNC_RECEIVED || this == SYNC_APPLIED;
            }

            /**
             * @throws IllegalStateException for a code no mode has
             */
            public static ReplicationMode from(byte code) {
                if (code == NONE.code) {
                    return NONE;
                } else if (code == ASYNC.code) {
                    return ASYNC;
                } else if (code == SYNC_APPLIED.code) {
                    return SYNC_APPLIED;
                } else if (code == SYNC_RECEIVED.code) {
                    return SYNC_RECEIVED;
                }
                throw new IllegalStateException("Unknown replication mode code " + code);
            }
        }
    }

    /**
     * Heartbeat interval settings
     */
    @Getter
    @SuperBuilder(toBuilder = true)
    @EqualsAndHashCode
    public static class HeartbeatInterval {

        /**
         * The heartbeat interval used by the initiator on logon requests
         */
        @Builder.Default
        @NotNull
        @Positive
        Duration initiatorInterval = Duration.ofSeconds(10);
        /**
         * For acceptors, the lower bound interval that will be accepted by an initiator
         */
        @Builder.Default
        @NotNull
        @Positive
        Duration acceptorLowerBoundInterval = Duration.ofSeconds(1);
        /**
         * For acceptors, the upper bound interval that will be accepted by an initiator
         */
        @Builder.Default
        @NotNull
        @Positive
        Duration acceptorUpperBoundInterval = Duration.ofSeconds(20);
    }

    /**
     * Messages validation settings
     */
    @Getter
    @SuperBuilder(toBuilder = true)
    @EqualsAndHashCode
    public static class ValidationSettings {

        /**
         * Whether the CheckSum(10) of each received message is verified.
         */
        @Builder.Default
        private boolean validateChecksum = true;
        /**
         * Whether a received message with an empty field is rejected.
         */
        @Builder.Default
        private boolean validateFieldsHaveValues = true;
        /**
         * Accepts user defined tags, the ones the standard does not own, that the data dictionary does not define; see
         * {@link org.lolaf.staffix.api.fields.FixField#isUserDefined(int)}.
         */
        @Builder.Default
        private boolean allowUserDefinedFields = false;
        /**
         * Accepts standard tags the data dictionary does not define. That is how a session on an older dictionary takes
         * tags a later FIX version has allocated, from 40000 up, rather than through {@link #allowUserDefinedFields}.
         */
        @Builder.Default
        private boolean allowUnknownFields = false;
        /**
         * Whether a received message missing a field the data dictionary requires is rejected. Off by default, since it
         * costs a little on every message.
         */
        @Builder.Default
        private boolean validateRequiredFields = false;

        /**
         * Reject messages whose fields appear out of the order defined by the data dictionary. This covers both
         * fields breaching the header/body/trailer section ordering (rejected with
         * TAG_SPECIFIED_OUT_OF_REQUIRED_ORDER) and repeating-group fields appearing out of their declared order
         * (rejected with REPEATING_GROUP_FIELDS_OUT_OF_ORDER). Enabling it has a slight impact on performance.
         */
        @Builder.Default
        private boolean validateFieldsOutOfOrder = false;
        /**
         * Reject messages where the same tag appears more than once at the same level (message body, or within a
         * single repeating-group entry), rejected with TAG_APPEARS_MORE_THAN_ONCE. Enabling it has a slight impact
         * on performance.
         */
        @Builder.Default
        private boolean validateDuplicateTags = false;
        /**
         * Accepts tags the data dictionary defines but not for the received message type. Turning it off rejects them
         * with TAG_NOT_DEFINED_FOR_THIS_MESSAGE_TYPE, at a slight cost in performance.
         */
        @Builder.Default
        private boolean allowUndefinedTagsForMessage = true;
        /**
         * Whether SenderCompID(49) and TargetCompID(56) of each received message must match the session's. Off by
         * default, since it costs a little on every message.
         */
        @Builder.Default
        private boolean validateCompId = false;

        /**
         * CompIDs the peer may send on behalf of, in OnBehalfOfCompID(115), for third party routing (section 6.2). A
         * message with another value is rejected with SessionRejectReason(373) 9, and the session stays up. Null or
         * empty, the default, the field is not checked.
         */
        @Builder.Default
        private Set<String> expectedOnBehalfOfCompIds = null;

        /**
         * CompIDs the peer may deliver to, in DeliverToCompID(128). Works as {@link #expectedOnBehalfOfCompIds}.
         */
        @Builder.Default
        private Set<String> expectedDeliverToCompIds = null;

        /**
         * Whether a received message whose BeginString(8) does not match the session's FIX version ends the session
         * with a Logout. Off by default, since it costs a little on every message.
         */
        @Builder.Default
        private boolean validateBeginString = false;

        /**
         * Whether the garbled message checks of section 4.5.2 that cost extra are run: BeginString(8), BodyLength(9)
         * and MsgType(35) out of place, or an unknown BeginString(8). A wrong BodyLength(9) is always caught. A garbled
         * message is ignored, so the next one shows as a sequence gap and drives the usual recovery. Off by default.
         */
        @Builder.Default
        private boolean detectGarbledMessages = false;

        /**
         * How far a received SendingTime(52) may be from this session's clock, either way, before the message is
         * rejected and the session logged out (section 4.2.3). Null, the default, turns the check off and leaves
         * SendingTime unparsed.
         */
        @Positive
        private Duration maxSendingTime;

        /**
         * The largest message, in bytes, this session accepts. When set it is advertised in the Logon's
         * MaxMessageSize(383) and larger inbound messages are rejected. Null, the default, sets no limit.
         */
        @Builder.Default
        @Positive
        private Integer maxMessageSize = null;

        /**
         * The smallest MaxMessageSize(383) the peer must advertise on its Logon, i.e. the largest message this session
         * may need to send it. A peer advertising less is logged out. Null, the default, requires nothing.
         */
        @Builder.Default
        @Positive
        private Integer requiredPeerMaxMessageSize = null;
    }

    /**
     * Settings for continuous RTT and remote clock-offset measurement.
     * Disabled by default; set {@link #probeInterval} to a positive {@link Duration} to enable.
     */
    @Getter
    @SuperBuilder(toBuilder = true)
    @EqualsAndHashCode
    public static class RttMeasurementSettings {

        /**
         * Interval between TestRequest probes used to measure RTT.
         * Null disables continuous probing. Heartbeat-driven TestRequests issued by the
         * standard heartbeat machinery (when the peer goes silent) still feed the estimator.
         */
        @Builder.Default
        @Positive
        private Duration probeInterval = null;

        /**
         * EMA time window for smoothing RTT and clock-offset samples, and the oldest a sample may be to give the
         * offset. A longer window absorbs more jitter at the cost of slower convergence.
         */
        @Builder.Default
        @NotNull
        @Positive
        private Duration emaTimeWindow = Duration.ofSeconds(30);

        /**
         * Samples whose measured RTT exceeds this threshold are discarded as outliers
         * (e.g. GC pauses, scheduling spikes, network blips). Set to {@code null} to accept any RTT.
         */
        @Builder.Default
        @Positive
        private Duration maxAcceptedRtt = Duration.ofSeconds(2);

        /**
         * Prefix for the TestReqID of probe messages, used to distinguish them in logs from
         * heartbeat-driven TestRequests.
         */
        @Builder.Default
        private String probeTestReqIdPrefix = "RTT-measurement-";

        /**
         * Added to each clock-offset sample, to cancel what the measurement gets wrong against this peer. The peer's
         * clock looks ahead by half the time it takes to stamp SendingTime(52) on its answer after receiving the
         * probe, and behind by half the time its bytes take to leave after that stamp. Set it to minus the offset
         * measured with this setting at zero against the peer on a clock known to be the same: negative for a peer
         * that looks ahead, positive for one that looks behind. Zero by default.
         */
        @Builder.Default
        private Duration clockOffsetCorrection = Duration.ZERO;
    }

    /**
     * When a session is expected to be up: trading windows or non-stop days, in the venue's time zone.
     */
    @Getter
    @Builder(toBuilder = true)
    @EqualsAndHashCode
    public static class SessionScheduleSettings {

        /**
         * How long before the close {@link FixApplication#onPreOutsideSessionTime(FixSession, Duration)} is called, so
         * the application can wind down rather than be cut off.
         */
        @Builder.Default
        @NotNull
        @Positive
        private Duration outsideSessionTimePreTriggerDelay = Duration.ofSeconds(2);

        /**
         * The zone the schedule's times are read in: the venue's, not the engine's. The JVM default is rarely right
         * for a venue abroad, and never when the two observe daylight saving on different dates.
         */
        @Builder.Default
        private TimeZone timeZone = TimeZone.getDefault();

        /**
         * How often the schedule is re-evaluated, which bounds how late an open or close can be acted on.
         */
        @Builder.Default
        @NotNull
        @Positive
        private Duration withinSessionTimeCheckInterval = Duration.ofSeconds(1);

        /**
         * Trading windows: the session logs out at each close and stays down until the next open. A day must not
         * also be covered by a {@link NonStopScheduleEntry}.
         */
        @Singular
        private List<ScheduleEntry> sessionSchedules;

        /**
         * Days the session stays up around the clock, contiguous with neighbouring non-stop days and adjacent windows.
         * Not spelled as a {@link ScheduleEntry} with equal start and end, which staffix rejects as a zero-length
         * typo. A day in neither list is down; both lists empty means always up, with no timed reset.
         */
        @Singular
        private List<NonStopScheduleEntry> nonStopSchedules;

        /**
         * One trading window in the schedule's zone; it may span midnight or the weekend.
         */
        @Value
        @Builder
        public static class ScheduleEntry {

            /**
             * The day the window opens on.
             */
            @NonNull
            DayOfWeek startDay;
            /**
             * The day it closes on.
             */
            @NonNull
            DayOfWeek endDay;
            /**
             * The open.
             */
            @NonNull
            LocalTime startTime;
            /**
             * The close.
             */
            @NonNull
            LocalTime endTime;

        }

        /**
         * One non-stop day, optionally resetting sequence numbers through the section 4.4.2 exchange without logging
         * out. Per day so the roll time and initiator can differ between days.
         */
        @Value
        @Builder
        public static class NonStopScheduleEntry {

            /**
             * At most one entry per day.
             */
            @NonNull
            DayOfWeek dayOfWeek;

            /**
             * When the numbering restarts, in the schedule's zone, or null on a day that does not roll (a weekly roll
             * leaves six non-stop days without one). Set together with {@link #initiatesReset} or not at all.
             */
            LocalTime sequenceResetTime;

            /**
             * Whether this end sends the section 4.4.2 Logon or waits for the peer's; null on a day that does not roll.
             * Required with {@link #sequenceResetTime}: the initiator is a bilateral agreement staffix cannot infer, and
             * a primitive default of false would silently leave a roll nobody performs.
             */
            Boolean initiatesReset;
        }
    }
}