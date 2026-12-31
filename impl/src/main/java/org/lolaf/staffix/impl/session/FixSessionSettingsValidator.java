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
package org.lolaf.staffix.impl.session;

import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.application.FixApplicationSessionSettingDescriptor;
import org.lolaf.staffix.api.msg.CoreMessageType;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.time.DayOfWeek;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Validates the semantic, cross-field invariants of a {@link FixSessionSettings} regardless of where the settings come
 * from (programmatically built via the builder or loaded from a settings store). This is the single authoritative
 * validation choke point: the engine runs it for every configured session at start-up and for sessions resolved
 * on-the-fly when an acceptor receives a logon.
 * <p>
 * The limits of a single setting are declared on {@link FixSessionSettings}; this class adds the rules between settings. What
 * a document must hold, such as its ids, is checked when it is read.
 * <p>
 * All detected problems are collected and reported together in a single {@link IllegalArgumentException} so a
 * misconfiguration surfaces all at once rather than one round-trip at a time.
 */
@UtilityClass
public class FixSessionSettingsValidator {

    public static void requireValid(FixSessionSettings settings) {
        List<String> violations = new ArrayList<>(SettingsChecker.violations(settings, settings.getPlaceholders()));

        validateHeartbeatInterval(settings, violations);
        validateScheduleSettings(settings, violations);
        validateHaSessionSettings(settings, violations);

        throwIfAny(settings, violations);
    }

    /**
     * The checks needing the session's dictionary, which {@link #requireValid} runs without: a code in
     * {@code highAvailability.unencryptedMessageTypes} must be one of its message types, or user defined.
     */
    public static void requireValidUnencryptedMessageTypes(FixSessionSettings settings, MessageTypeRegistry messageTypes) {
        List<String> violations = new ArrayList<>();
        for (String code : settings.getHighAvailability().getUnencryptedMessageTypes()) {
            if (!FixSessionSettings.HaSessionSettings.ALL_MESSAGE_TYPES.equals(code)
                    && messageTypes.find(code) == null
                    && !MessageType.of(code, false).isUserDefined()) {
                violations.add("highAvailability.unencryptedMessageTypes names " + code
                        + ", which is no message type of the session's dictionary");
            }
        }
        throwIfAny(settings, violations);
    }

    private static void throwIfAny(FixSessionSettings settings, List<String> violations) {
        if (!violations.isEmpty()) {
            String details = violations.stream().sorted().reduce("", (a, b) -> a + "\n  - " + b);
            throw new IllegalArgumentException("Invalid FIX session settings for " + settings.getFixSessionId() + ":" + details);
        }
    }

    private static void validateHeartbeatInterval(FixSessionSettings settings, List<String> violations) {
        FixSessionSettings.HeartbeatInterval heartbeat = settings.getHeartBeatInterval();
        Duration lower = heartbeat.getAcceptorLowerBoundInterval();
        Duration upper = heartbeat.getAcceptorUpperBoundInterval();
        if (lower != null && upper != null && lower.compareTo(upper) > 0) {
            violations.add("heartBeatInterval.acceptorLowerBoundInterval (" + lower
                    + ") must not be greater than acceptorUpperBoundInterval (" + upper + ")");
        }
    }

    private static void validateScheduleSettings(FixSessionSettings settings, List<String> violations) {
        FixSessionSettings.SessionScheduleSettings schedule = settings.getSessionScheduleSettings();
        Duration preTrigger = schedule.getOutsideSessionTimePreTriggerDelay();
        Duration checkInterval = schedule.getWithinSessionTimeCheckInterval();
        if (preTrigger != null && checkInterval != null && preTrigger.compareTo(checkInterval) < 0) {
            violations.add("sessionScheduleSettings.outsideSessionTimePreTriggerDelay (" + preTrigger
                    + ") must be greater than withinSessionTimeCheckInterval (" + checkInterval + ")");
        }

        violations.addAll(scheduleViolations(schedule));
    }

    /**
     * The violations that concern the schedule entries themselves and how the two lists divide the week, kept apart
     * from the rest so that {@link FixSessionScheduleManager} - which is handed a schedule without necessarily
     * coming through {@link #requireValid} - can apply exactly the same rules.
     */
    static List<String> scheduleViolations(FixSessionSettings.SessionScheduleSettings schedule) {
        List<String> violations = new ArrayList<>();

        int index = 0;
        for (FixSessionSettings.SessionScheduleSettings.ScheduleEntry entry : schedule.getSessionSchedules()) {
            int finalIndex = index++;
            scheduleEntryViolation(entry).ifPresent(
                    msg -> violations.add("sessionScheduleSettings.sessionSchedules[" + finalIndex + "] " + msg));
        }

        Set<DayOfWeek> nonStopDays = EnumSet.noneOf(DayOfWeek.class);
        index = 0;
        for (FixSessionSettings.SessionScheduleSettings.NonStopScheduleEntry entry : schedule.getNonStopSchedules()) {
            int finalIndex = index++;
            if (!nonStopDays.add(entry.getDayOfWeek())) {
                // one day restarts its numbering at one time: a second entry for it would either be ignored or reset
                // twice, and neither is a safe guess at what was meant
                violations.add("sessionScheduleSettings.nonStopSchedules[" + finalIndex + "] repeats "
                        + entry.getDayOfWeek() + ", which is already non-stop: a day may appear once");
            }
            // the two say one thing between them - when the day rolls and who rolls it - so a day states both or
            // neither. A time without a role has nobody to perform it; a role without a time is what a forgotten
            // time leaves behind, and would silently be a day that never rolls
            if (entry.getSequenceResetTime() != null && entry.getInitiatesReset() == null) {
                violations.add("sessionScheduleSettings.nonStopSchedules[" + finalIndex + "] sets a sequenceResetTime "
                        + "without initiatesReset: section 4.4.2 has the counterparties agree which end rolls, so "
                        + "there is no default to fall back on");
            }
            if (entry.getSequenceResetTime() == null && entry.getInitiatesReset() != null) {
                violations.add("sessionScheduleSettings.nonStopSchedules[" + finalIndex + "] sets initiatesReset "
                        + "without a sequenceResetTime: leave both unset for a non-stop day that does not roll");
            }
        }

        index = 0;
        for (FixSessionSettings.SessionScheduleSettings.ScheduleEntry entry : schedule.getSessionSchedules()) {
            int finalIndex = index++;
            for (DayOfWeek day : FixSessionScheduleManager.coveredDays(entry)) {
                if (nonStopDays.contains(day)) {
                    // the two say contradictory things about that day: a window has a close, a non-stop day has none.
                    // Honouring both would mean choosing which one to ignore
                    violations.add("sessionScheduleSettings.sessionSchedules[" + finalIndex + "] covers " + day
                            + ", which nonStopSchedules also claims: a day either keeps trading windows or runs non-stop");
                }
            }
        }
        return violations;
    }

    private static void validateHaSessionSettings(FixSessionSettings settings, List<String> violations) {
        FixSessionSettings.HaSessionSettings ha = settings.getHighAvailability();
        if (ha.getReplicationQuorum() > 0 && ha.getReplicationMode() != null && !ha.getReplicationMode().isSync()) {
            violations.add("highAvailability.replicationQuorum applies to a SYNC replicationMode only");
        }
        List<String> unencrypted = ha.getUnencryptedMessageTypes();
        if (unencrypted.contains(CoreMessageType.LOGON.code())) {
            violations.add("highAvailability.unencryptedMessageTypes must not name Logon (A): it carries the password");
        }
        if (unencrypted.contains(FixSessionSettings.HaSessionSettings.ALL_MESSAGE_TYPES) && unencrypted.size() > 1) {
            violations.add("highAvailability.unencryptedMessageTypes names every type with *, which stands alone");
        }
        if (unencrypted.stream().anyMatch(code -> code == null || code.isBlank())) {
            violations.add("highAvailability.unencryptedMessageTypes must not hold a blank code");
        }
    }

    /**
     * @param declared what the session's application requires
     * @return what the session lacks, or empty if it has every setting declared
     */
    public static Optional<String> missingApplicationSettings(FixSessionSettings settings, Collection<FixApplicationSessionSettingDescriptor> declared) {
        String missing = declared.stream()
                .filter(descriptor -> !settings.getFixApplicationSessionSettings().containsKey(descriptor))
                .map(descriptor -> "'" + descriptor.getId() + "'")
                .collect(Collectors.joining(", "));
        return missing.isEmpty() ? Optional.empty() : Optional.of("Session " + settings.getFixSessionId().getQualifiedName()
                + " lacks application settings its application declares: " + missing);
    }

    /**
     * Shared zero-duration check for a schedule entry, reused by {@link FixSessionScheduleManager} so there is a single
     * source of truth for what makes a schedule entry valid.
     *
     * @return a human-readable violation message, or empty if the entry is valid
     */
    static Optional<String> scheduleEntryViolation(FixSessionSettings.SessionScheduleSettings.ScheduleEntry entry) {
        if (entry.getStartDay().getValue() == entry.getEndDay().getValue()
                && entry.getStartTime().equals(entry.getEndTime())) {
            return Optional.of(String.format(
                    "same day %s with equal start and end times %s. Session has zero duration.",
                    entry.getStartDay(), entry.getStartTime()));
        }
        return Optional.empty();
    }
}
