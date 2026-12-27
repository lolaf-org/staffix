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

import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.version.FixApplVerID;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.settings.constraints.ObjectMerger;

import java.io.FileInputStream;
import java.io.InputStream;
import java.security.cert.CertificateFactory;
import java.util.LinkedHashSet;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Turns a {@link FixSessionSettingsDocument} into the settings the engine uses, applying the settings' defaults to what
 * it leaves out.
 */
@UtilityClass
public class FromFixSessionSettingsDocumentTransformer {

    /**
     * Fields {@code settings} leaves null are taken from {@code defaultSettings}; {@code settings} itself when there
     * are no defaults.
     */
    public static FixSessionSettingsDocument mergeWithDefault(FixSessionSettingsDocument defaultSettings, FixSessionSettingsDocument settings) {
        if (defaultSettings == null) {
            return settings;
        }
        return ObjectMerger.merge(defaultSettings, settings);
    }

    private <T> void mergeIfNeeded(Supplier<T> source, Function<T, ?> target) {
        T value = source.get();
        if (value != null) {
            target.apply(value);
        }
    }

    public static FixSessionSettings toFixSessionSettings(FixSessionSettingsDocument settings) {
        FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder = FixSessionSettings.builder();
        mergeFixSessionId(settings, builder);
        mergeIfNeeded(settings::getFixSessionType, builder::fixSessionType);
        mergeHeartbeatIntervalSettings(settings, builder);

        mergeIfNeeded(settings::getSendingTimeAccuracy, builder::sendingTimeAccuracy);
        if (settings.getFixApplicationSessionSettings() != null) {
            settings.getFixApplicationSessionSettings()
                    .forEach((k, v) -> builder.fixApplicationSessionSetting(FixApplicationSessionSettingDescriptor.of(k), v));
        }
        mergeIfNeeded(settings::getAdvertiseMsgTypeGrpOnLogon, builder::advertiseMsgTypeGrpOnLogon);
        mergeIfNeeded(settings::getAdvertiseEngineOnLogon, builder::advertiseEngineOnLogon);
        mergeIfNeeded(settings::getAdvertiseApplicationOnLogon, builder::advertiseApplicationOnLogon);
        mergeIfNeeded(settings::getEnabledLogonNextExpectedMsgSeqNum, builder::enabledLogonNextExpectedMsgSeqNum);
        if (settings.getAllowedAddresses() != null) {
            settings.getAllowedAddresses().forEach(builder::allowedAddress);
        }
        mergeAllowedCertificates(settings, builder);
        mergeIfNeeded(settings::getResetSeqNumOnLogon, builder::resetSeqNumOnLogon);
        mergeIfNeeded(settings::getDesiredSessionState, builder::desiredSessionState);
        mergeIfNeeded(settings::getLogInOrOutResponseTimeout, builder::logInOrOutResponseTimeout);
        mergeIfNeeded(settings::getResendRequestResponseTimeout, builder::resendRequestResponseTimeout);
        mergeIfNeeded(settings::getMaxOutOfSequenceMessagesQueued, builder::maxOutOfSequenceMessagesQueued);
        mergeIfNeeded(settings::getMaxOutgoingMessagesHeldDuringRecovery, builder::maxOutgoingMessagesHeldDuringRecovery);
        mergeIfNeeded(settings::getMaxMessagesResentPerRequest, builder::maxMessagesResentPerRequest);
        mergeIfNeeded(settings::getResendRequestRange, builder::resendRequestRange);
        mergeIfNeeded(settings::getFixApplicationFactoryInstanceId, builder::fixApplicationFactoryInstanceId);
        mergeIfNeeded(settings::getFixApplicationInstanceId, builder::fixApplicationInstanceId);
        mergeIfNeeded(settings::getFixMessageStoreInstanceId, builder::fixMessageStoreInstanceId);
        mergeIfNeeded(settings::getFixMessageLoggerInstanceId, builder::fixMessageLoggerInstanceId);
        mergeIfNeeded(settings::getFixMessagesPipelineInstanceId, builder::fixMessagesPipelineInstanceId);
        mergeIfNeeded(settings::getFixAlertsPublisherInstanceId, builder::fixAlertsPublisherInstanceId);
        if (settings.getFixSessionPluginsInstanceIds() != null) {
            settings.getFixSessionPluginsInstanceIds().forEach((k, v) -> {
                try {
                    Class<? extends FixSessionsPlugin<?>> pluginClass = (Class<? extends FixSessionsPlugin<?>>) Class.forName(k);
                    builder.fixSessionPluginsInstanceId(pluginClass, v);
                } catch (ClassNotFoundException e) {
                    throw new IllegalArgumentException(e);
                }
            });
        }
        mergeValidationSettings(settings, builder);
        mergeIfNeeded(settings::getTestingMode, builder::testingMode);
        mergeIfNeeded(settings::getDisconnectMessagesFlushDeadline, builder::disconnectMessagesFlushDeadline);
        mergeIfNeeded(settings::getSessionDownAlertDelay, builder::sessionDownAlertDelay);
        mergeCancelOnDisconnectSettings(settings, builder);
        mergeRttMeasurementSettings(settings, builder);
        mergeHaSessionSettings(settings, builder);
        mergeIfNeeded(settings::getMessageEncodersDirectByteBuffers, builder::messageEncodersDirectByteBuffers);
        mergeIfNeeded(settings::getPooledMessageEncodersDirectByteBuffers, builder::pooledMessageEncodersDirectByteBuffers);
        mergeSessionScheduleSettings(settings, builder);
        return builder.build();
    }

    private static void mergeCancelOnDisconnectSettings(FixSessionSettingsDocument settings, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder) {
        FixSessionSettingsDocument.CancelOnDisconnectSettings ycodSettings = settings.getCancelOnDisconnectSettings();
        if (ycodSettings != null) {
            FixSessionSettings.CancelOnDisconnectSettings.CancelOnDisconnectSettingsBuilder<?, ?> codBuilder = FixSessionSettings.CancelOnDisconnectSettings.builder();
            mergeIfNeeded(ycodSettings::getEnabled, codBuilder::enabled);
            mergeIfNeeded(ycodSettings::getCancelOnDisconnectType, codBuilder::cancelOnDisconnectType);
            mergeIfNeeded(ycodSettings::getCancelOnDisconnectTypeFieldCodes, codBuilder::cancelOnDisconnectTypeFieldCodes);
            mergeIfNeeded(ycodSettings::getCancelOnDisconnectTypeFieldCode, codBuilder::cancelOnDisconnectTypeFieldCode);
            mergeIfNeeded(ycodSettings::getCodTimeoutWindowFieldCode, codBuilder::codTimeoutWindowFieldCode);
            mergeIfNeeded(ycodSettings::getCodTimeoutWindow, codBuilder::codTimeoutWindow);
            mergeIfNeeded(ycodSettings::getCodTimeoutWindowScale, codBuilder::codTimeoutWindowScale);
            builder.cancelOnDisconnectSettings(codBuilder.build());
        }
    }

    private static void mergeRttMeasurementSettings(FixSessionSettingsDocument settings, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder) {
        FixSessionSettingsDocument.RttMeasurementSettings yrtt = settings.getRttMeasurementSettings();
        if (yrtt != null) {
            FixSessionSettings.RttMeasurementSettings.RttMeasurementSettingsBuilder<?, ?> rb = FixSessionSettings.RttMeasurementSettings.builder();
            mergeIfNeeded(yrtt::getProbeInterval, rb::probeInterval);
            mergeIfNeeded(yrtt::getEmaTimeWindow, rb::emaTimeWindow);
            mergeIfNeeded(yrtt::getMaxAcceptedRtt, rb::maxAcceptedRtt);
            mergeIfNeeded(yrtt::getProbeTestReqIdPrefix, rb::probeTestReqIdPrefix);
            mergeIfNeeded(yrtt::getClockOffsetCorrection, rb::clockOffsetCorrection);
            builder.rttMeasurementSettings(rb.build());
        }
    }

    private static void mergeHaSessionSettings(FixSessionSettingsDocument settings, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder) {
        FixSessionSettingsDocument.HaSessionSettings yha = settings.getHighAvailability();
        if (yha != null) {
            FixSessionSettings.HaSessionSettings.HaSessionSettingsBuilder<?, ?> hb = FixSessionSettings.HaSessionSettings.builder();
            mergeIfNeeded(yha::getReplicationMode, hb::replicationMode);
            mergeIfNeeded(yha::getReplicationAckTimeout, hb::replicationAckTimeout);
            mergeIfNeeded(yha::getReplicationQuorum, hb::replicationQuorum);
            mergeIfNeeded(yha::getSyncAckLatencyEnabled, hb::syncAckLatencyEnabled);
            mergeIfNeeded(yha::getUnencryptedMessageTypes, hb::unencryptedMessageTypes);
            builder.highAvailability(hb.build());
        }
    }

    private static void mergeFixSessionId(FixSessionSettingsDocument settings, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder) {
        FixRegularVersion fixRegularVersion = FixRegularVersion.fromString(settings.getFixSessionId().getFixVersion()).orElseThrow();
        FixSessionId.FixSessionIdBuilder b = FixSessionId.FixSessionIdBuilder.builder()
                .name(settings.getFixSessionId().getName())
                .group(settings.getFixSessionId().getGroup())
                .senderCompID(settings.getFixSessionId().getSenderCompID())
                .senderSubID(settings.getFixSessionId().getSenderSubID())
                .senderLocationID(settings.getFixSessionId().getSenderLocationID())
                .targetCompID(settings.getFixSessionId().getTargetCompID())
                .targetSubID(settings.getFixSessionId().getTargetSubID())
                .targetLocationID(settings.getFixSessionId().getTargetLocationID())
                .build();

        builder.fixSessionId(Boolean.TRUE.equals(settings.getFixSessionId().getFixTSession())
                ? FixSessionId.ofFIXT11(FixApplVerID.forFixVersion(fixRegularVersion), b)
                : FixSessionId.of(fixRegularVersion, b));
    }

    private static void mergeHeartbeatIntervalSettings(FixSessionSettingsDocument settings, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder) {
        if (settings.getHeartBeatInterval() != null) {
            FixSessionSettings.HeartbeatInterval.HeartbeatIntervalBuilder<?, ?> hbb = FixSessionSettings.HeartbeatInterval.builder();
            FixSessionSettingsDocument.HeartbeatInterval yhbi = settings.getHeartBeatInterval();
            mergeIfNeeded(yhbi::getInitiatorInterval, hbb::initiatorInterval);
            mergeIfNeeded(yhbi::getAcceptorUpperBoundInterval, hbb::acceptorUpperBoundInterval);
            mergeIfNeeded(yhbi::getAcceptorLowerBoundInterval, hbb::acceptorLowerBoundInterval);
            builder.heartBeatInterval(hbb.build());
        }
    }

    private static void mergeAllowedCertificates(FixSessionSettingsDocument settings, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder) {
        if (settings.getAllowedCertificates() != null) {
            for (int i = 0; i < settings.getAllowedCertificates().size(); i++) {
                FixSessionSettingsDocument.Certificate cert = settings.getAllowedCertificates().get(i);
                try (InputStream certStream = new FileInputStream(cert.getFilePath())) {
                    CertificateFactory certFactory = CertificateFactory.getInstance(cert.getType());
                    builder.allowedCertificate(certFactory.generateCertificate(certStream));
                } catch (Exception ex) {
                    // neither the type nor the path is shown, as a placeholder's resolved value may be a secret
                    throw new IllegalArgumentException("Unable to read the certificate of allowedCertificates[" + i + "]: "
                            + ex.getClass().getSimpleName(), ex);
                }
            }
        }
    }

    private static void mergeValidationSettings(FixSessionSettingsDocument settings, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder) {
        if (settings.getValidationSettings() != null) {
            FixSessionSettings.ValidationSettings.ValidationSettingsBuilder<?, ?> vsb = FixSessionSettings.ValidationSettings.builder();
            FixSessionSettingsDocument.ValidationSettings yvs = settings.getValidationSettings();
            mergeIfNeeded(yvs::getValidateChecksum, vsb::validateChecksum);
            mergeIfNeeded(yvs::getValidateFieldsHaveValues, vsb::validateFieldsHaveValues);
            mergeIfNeeded(yvs::getAllowUserDefinedFields, vsb::allowUserDefinedFields);
            mergeIfNeeded(yvs::getAllowUnknownFields, vsb::allowUnknownFields);
            mergeIfNeeded(yvs::getValidateRequiredFields, vsb::validateRequiredFields);
            mergeIfNeeded(yvs::getAllowUndefinedTagsForMessage, vsb::allowUndefinedTagsForMessage);
            mergeIfNeeded(yvs::getValidateCompId, vsb::validateCompId);
            // not mergeIfNeeded: the settings hold sets while YAML can only give a list
            if (yvs.getExpectedOnBehalfOfCompIds() != null) {
                vsb.expectedOnBehalfOfCompIds(new LinkedHashSet<>(yvs.getExpectedOnBehalfOfCompIds()));
            }
            if (yvs.getExpectedDeliverToCompIds() != null) {
                vsb.expectedDeliverToCompIds(new LinkedHashSet<>(yvs.getExpectedDeliverToCompIds()));
            }
            mergeIfNeeded(yvs::getValidateBeginString, vsb::validateBeginString);
            mergeIfNeeded(yvs::getDetectGarbledMessages, vsb::detectGarbledMessages);
            mergeIfNeeded(yvs::getMaxSendingTime, vsb::maxSendingTime);
            mergeIfNeeded(yvs::getMaxMessageSize, vsb::maxMessageSize);
            mergeIfNeeded(yvs::getRequiredPeerMaxMessageSize, vsb::requiredPeerMaxMessageSize);
            mergeIfNeeded(yvs::getValidateFieldsOutOfOrder, vsb::validateFieldsOutOfOrder);
            mergeIfNeeded(yvs::getValidateDuplicateTags, vsb::validateDuplicateTags);
            builder.validationSettings(vsb.build());
        }
    }

    private static void mergeSessionScheduleSettings(FixSessionSettingsDocument settings, FixSessionSettings.FixSessionSettingsBuilder<?, ?> builder) {
        if (settings.getSessionScheduleSettings() != null) {
            FixSessionSettings.SessionScheduleSettings.SessionScheduleSettingsBuilder ssb = FixSessionSettings.SessionScheduleSettings.builder();
            FixSessionSettingsDocument.SessionScheduleSettings yssSettings = settings.getSessionScheduleSettings();
            mergeIfNeeded(yssSettings::getOutsideSessionTimePreTriggerDelay, ssb::outsideSessionTimePreTriggerDelay);
            mergeIfNeeded(yssSettings::getTimeZone, ssb::timeZone);
            mergeIfNeeded(yssSettings::getWithinSessionTimeCheckInterval, ssb::withinSessionTimeCheckInterval);
            if (yssSettings.getSessionSchedules() != null) {
                yssSettings.getSessionSchedules().forEach(yamlEntry -> {
                    FixSessionSettings.SessionScheduleSettings.ScheduleEntry entry = FixSessionSettings.SessionScheduleSettings.ScheduleEntry.builder()
                            .startDay(yamlEntry.getStartDay())
                            .endDay(yamlEntry.getEndDay())
                            .startTime(yamlEntry.getStartTime())
                            .endTime(yamlEntry.getEndTime())
                            .build();
                    ssb.sessionSchedule(entry);
                });
            }
            if (yssSettings.getNonStopSchedules() != null) {
                yssSettings.getNonStopSchedules().forEach(nonStop -> ssb.nonStopSchedule(
                        FixSessionSettings.SessionScheduleSettings.NonStopScheduleEntry.builder()
                                .dayOfWeek(nonStop.getDayOfWeek())
                                .sequenceResetTime(nonStop.getSequenceResetTime())
                                .initiatesReset(nonStop.getInitiatesReset())
                                .build()));
            }
            builder.sessionScheduleSettings(ssb.build());
        }
    }
}