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
package org.lolaf.staffix.sessions.settings.document;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.*;
import org.lolaf.staffix.api.session.*;

import java.net.InetAddress;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

/**
 * A session's settings as a document, YAML in a file or JSON over HTTP, and the model the JSON schema is generated
 * from.
 *
 * <p>Separate from {@code FixSessionSettings} on purpose: this is the shape a document may take, including the
 * placeholders and the loose forms a human writes, before any of it is resolved.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FixSessionSettingsDocument {

    /**
     * The {@link #schemaVersion} this staffix writes, and the latest it reads.
     */
    public static final int CURRENT_SCHEMA_VERSION = 1;

    /**
     * The version of the document's shape: a document of an earlier version is upgraded when read, one of a later
     * version refused.
     */
    @NotNull
    private Integer schemaVersion;
    @Valid
    @NotNull
    private FixSessionId fixSessionId;
    @NotNull
    private FixSession.FixSessionType fixSessionType;
    @Valid
    private HeartbeatInterval heartBeatInterval;
    private TimeUnit sendingTimeAccuracy;

    private Map<String, String> fixApplicationSessionSettings;
    private Boolean advertiseMsgTypeGrpOnLogon;
    private Boolean advertiseEngineOnLogon;
    private Boolean advertiseApplicationOnLogon;
    private Boolean enabledLogonNextExpectedMsgSeqNum;

    private List<InetAddress> allowedAddresses;
    /**
     * Read only: a parsed {@link java.security.cert.Certificate} cannot be traced back to its file, so a session
     * written back out loses its certificates.
     */
    private List<Certificate> allowedCertificates;
    private Boolean resetSeqNumOnLogon;
    private FixSessionDesiredState desiredSessionState;
    private Duration logInOrOutResponseTimeout;
    private Duration resendRequestResponseTimeout;
    private Integer maxOutOfSequenceMessagesQueued;
    private Integer maxOutgoingMessagesHeldDuringRecovery;
    private Integer maxMessagesResentPerRequest;
    private ResendRequestRange resendRequestRange;
    private String fixApplicationFactoryInstanceId;
    private String fixApplicationInstanceId;
    private String fixMessageStoreInstanceId;
    private String fixMessageLoggerInstanceId;
    private String fixMessagesPipelineInstanceId;
    private String fixAlertsPublisherInstanceId;
    private Map<String, String> fixSessionPluginsInstanceIds;
    @Valid
    private ValidationSettings validationSettings;
    private Boolean testingMode;
    private Duration disconnectMessagesFlushDeadline;
    private Duration sessionDownAlertDelay;
    @Valid
    private CancelOnDisconnectSettings cancelOnDisconnectSettings;
    @Valid
    private RttMeasurementSettings rttMeasurementSettings;
    @Valid
    private HaSessionSettings highAvailability;
    @Valid
    private SessionScheduleSettings sessionScheduleSettings;
    private Boolean messageEncodersDirectByteBuffers;
    private Boolean pooledMessageEncodersDirectByteBuffers;


    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FixSessionId {

        @NotBlank
        private String name;
        /**
         * The FIX version, as BeginString(8) writes it, e.g. {@code FIX.4.4}; for a FIXT session, the application
         * version its DefaultApplVerID(1137) names.
         */
        @NotBlank
        private String fixVersion;
        /**
         * Whether the session runs over FIXT.1.1, FIX 5.0 and later's session layer, with {@code fixVersion} as its
         * application version.
         */
        private boolean fixTSession;
        private String group;
        @NotBlank
        private String senderCompID;
        private String senderSubID;
        private String senderLocationID;
        @NotBlank
        private String targetCompID;
        private String targetSubID;
        private String targetLocationID;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class HeartbeatInterval {

        private Duration initiatorInterval;
        private Duration acceptorLowerBoundInterval;
        private Duration acceptorUpperBoundInterval;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ValidationSettings {

        private Boolean validateChecksum;
        private Boolean validateFieldsHaveValues;
        private Boolean allowUserDefinedFields;
        private Boolean allowUnknownFields;
        private Boolean validateRequiredFields;
        private Boolean allowUndefinedTagsForMessage;
        private Boolean validateFieldsOutOfOrder;
        private Boolean validateDuplicateTags;
        private Boolean validateCompId;
        // lists rather than sets, YAML having no set notation, converted on the way into the settings
        private List<String> expectedOnBehalfOfCompIds;
        private List<String> expectedDeliverToCompIds;
        private Boolean validateBeginString;
        private Boolean detectGarbledMessages;
        private Duration maxSendingTime;

        @Positive
        private Integer maxMessageSize;

        @Positive
        private Integer requiredPeerMaxMessageSize;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Certificate {

        /**
         * The certificate file to accept the session's client certificate from.
         */
        private String filePath;
        /**
         * The certificate type, as {@code CertificateFactory} names it, e.g. {@code X.509}.
         */
        private String type;

    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CancelOnDisconnectSettings {

        boolean enabled;
        CancelOnDisconnectType cancelOnDisconnectType;
        Map<CancelOnDisconnectType, Character> cancelOnDisconnectTypeFieldCodes;
        int cancelOnDisconnectTypeFieldCode;
        int codTimeoutWindowFieldCode;
        Duration codTimeoutWindow;
        TimeUnit codTimeoutWindowScale;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RttMeasurementSettings {

        private Duration probeInterval;
        private Duration emaTimeWindow;
        private Duration maxAcceptedRtt;
        private String probeTestReqIdPrefix;
        private Duration clockOffsetCorrection;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class HaSessionSettings {

        private FixSessionSettings.HaSessionSettings.ReplicationMode replicationMode;
        private Duration replicationAckTimeout;
        private Integer replicationQuorum;
        private Boolean syncAckLatencyEnabled;
        private List<String> unencryptedMessageTypes;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SessionScheduleSettings {

        private Duration outsideSessionTimePreTriggerDelay;
        private TimeZone timeZone;
        private Duration withinSessionTimeCheckInterval;
        @Singular
        private List<@Valid ScheduleEntry> sessionSchedules;
        @Singular
        private List<@Valid NonStopScheduleEntry> nonStopSchedules;

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class ScheduleEntry {

            @NotNull
            DayOfWeek startDay;
            @NotNull
            DayOfWeek endDay;
            @NotNull
            LocalTime startTime;
            @NotNull
            LocalTime endTime;

        }

        @Data
        @Builder
        @NoArgsConstructor
        @AllArgsConstructor
        public static class NonStopScheduleEntry {

            @NotNull
            DayOfWeek dayOfWeek;
            LocalTime sequenceResetTime;
            Boolean initiatesReset;

        }
    }
}