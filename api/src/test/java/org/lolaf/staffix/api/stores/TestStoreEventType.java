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
package org.lolaf.staffix.api.stores;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.stores.FixMessagesStore.StoreEventType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/**
 * The codes are replicated between engines, and are the index a type is found at.
 */
class TestStoreEventType {

    @Test
    void typeCodesNeverChange() {
        assertThat(StoreEventType.values())
                .containsExactly(StoreEventType.STORE_MESSAGE, StoreEventType.STORE_INCOMING_SEQ_NUM, StoreEventType.STORE_OUTGOING_SEQ_NUM,
                        StoreEventType.RESET_SEQ_NUM)
                .allSatisfy(value -> assertThat(StoreEventType.from(value.getCode())).isEqualTo(value));
    }

    @Test
    void anUnknownTypeCodeIsRefused() {
        assertThatIllegalStateException().isThrownBy(() -> StoreEventType.from((byte) -1)).withMessageEndingWith(" -1");
        assertThatIllegalStateException().isThrownBy(() -> StoreEventType.from((byte) 4)).withMessageEndingWith(" 4");
    }
}
