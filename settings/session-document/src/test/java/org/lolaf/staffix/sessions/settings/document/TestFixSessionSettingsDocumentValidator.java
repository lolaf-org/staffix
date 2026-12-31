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

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.sessions.settings.document.FixSessionSettingsDocument.FixSessionId;
import org.lolaf.staffix.sessions.settings.document.FixSessionSettingsDocument.SessionScheduleSettings;
import org.lolaf.staffix.sessions.settings.document.FixSessionSettingsDocument.SessionScheduleSettings.ScheduleEntry;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestFixSessionSettingsDocumentValidator {

    @Test
    void aMinimalDocumentIsValid() {
        assertThatCode(() -> FixSessionSettingsDocumentValidator.requireValid(minimal().build(), "session.yaml")).doesNotThrowAnyException();
    }

    @Test
    void everythingMissingIsReportedAtOnceWithTheSource() {
        FixSessionSettingsDocument document = minimal()
                .fixSessionType(null)
                .fixSessionId(FixSessionId.builder().name(" ").fixVersion("FIX.4.4").senderCompID("A").build())
                .sessionScheduleSettings(SessionScheduleSettings.builder().sessionSchedule(ScheduleEntry.builder().build()).build())
                .build();

        assertThatThrownBy(() -> FixSessionSettingsDocumentValidator.requireValid(document, "session.yaml"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Invalid FIX session settings in session.yaml:"
                        + "\n  - fixSessionId.name must be set, got ' '"
                        + "\n  - fixSessionId.targetCompID must be set"
                        + "\n  - fixSessionType must be set"
                        + "\n  - sessionScheduleSettings.sessionSchedules[0].endDay must be set"
                        + "\n  - sessionScheduleSettings.sessionSchedules[0].endTime must be set"
                        + "\n  - sessionScheduleSettings.sessionSchedules[0].startDay must be set"
                        + "\n  - sessionScheduleSettings.sessionSchedules[0].startTime must be set");
    }

    private static FixSessionSettingsDocument.FixSessionSettingsDocumentBuilder minimal() {
        return FixSessionSettingsDocument.builder()
                .schemaVersion(FixSessionSettingsDocument.CURRENT_SCHEMA_VERSION)
                .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
                .fixSessionId(FixSessionId.builder().name("a").fixVersion("FIX.4.4").senderCompID("A").targetCompID("B").build());
    }
}
