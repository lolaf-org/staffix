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
package org.lolaf.staffix.api.logging;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/**
 * The codes are the index a type is found at, so the types stay in the order of their codes.
 */
class TestLogEventType {

    @Test
    void typeCodesNeverChange() {
        assertThat(LogEventType.values())
                .containsExactly(LogEventType.INCOMING_MSG, LogEventType.OUTGOING_MSG, LogEventType.EVENT,
                        LogEventType.EVENT_WITH_PARAMS)
                .allSatisfy(value -> assertThat(LogEventType.from(value.getCode())).isEqualTo(value));
    }

    @Test
    void anUnknownTypeCodeIsRefused() {
        assertThatIllegalStateException().isThrownBy(() -> LogEventType.from((byte) -1)).withMessageEndingWith(" -1");
        assertThatIllegalStateException().isThrownBy(() -> LogEventType.from((byte) 4)).withMessageEndingWith(" 4");
    }
}
