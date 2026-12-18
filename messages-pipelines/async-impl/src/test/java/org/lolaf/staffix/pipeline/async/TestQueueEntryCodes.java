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
package org.lolaf.staffix.pipeline.async;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/**
 * The codes are in the queue's files, and are the index a type or a target is found at.
 */
class TestQueueEntryCodes {

    @Test
    void typeCodesNeverChange() {
        assertThat(QueueEntryType.values())
                .containsExactly(QueueEntryType.SENT_MESSAGE, QueueEntryType.SENT_MESSAGE_NOT_KEPT, QueueEntryType.RECEIVED_MESSAGE,
                        QueueEntryType.INCOMING_SEQ_NUM, QueueEntryType.OUTGOING_SEQ_NUM, QueueEntryType.RESET_SEQ_NUMS,
                        QueueEntryType.EVENT, QueueEntryType.EVENT_WITH_PARAMS)
                .allSatisfy(value -> assertThat(QueueEntryType.from(value.getCode())).isEqualTo(value));
    }

    @Test
    void anUnknownTypeCodeIsRefused() {
        assertThatIllegalStateException().isThrownBy(() -> QueueEntryType.from((byte) -1)).withMessageEndingWith(" -1");
        assertThatIllegalStateException().isThrownBy(() -> QueueEntryType.from((byte) 8)).withMessageEndingWith(" 8");
    }

    @Test
    void targetCodesNeverChange() {
        assertThat(QueueEntryTarget.values())
                .containsExactly(QueueEntryTarget.STORE, QueueEntryTarget.LOGGER, QueueEntryTarget.STORE_AND_LOGGER)
                .allSatisfy(value -> assertThat(QueueEntryTarget.from(value.getCode())).isEqualTo(value));
    }

    @Test
    void anUnknownTargetCodeIsRefused() {
        assertThatIllegalStateException().isThrownBy(() -> QueueEntryTarget.from((byte) -1)).withMessageEndingWith(" -1");
        assertThatIllegalStateException().isThrownBy(() -> QueueEntryTarget.from((byte) 3)).withMessageEndingWith(" 3");
    }
}
