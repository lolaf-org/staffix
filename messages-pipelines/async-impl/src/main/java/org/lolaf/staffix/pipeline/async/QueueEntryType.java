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

import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.logging.FixMessagesLogger.LogEventType;
import org.lolaf.staffix.api.stores.FixMessagesStore.StoreEventType;

/**
 * What an entry of the queue holds, and what it means to the store and to the logger; null when nothing.
 */
@Getter
enum QueueEntryType {

    SENT_MESSAGE(0, StoreEventType.STORE_MESSAGE, LogEventType.OUTGOING_MSG),
    /**
     * A sent message the store does not keep, which still moves its sequence number.
     */
    SENT_MESSAGE_NOT_KEPT(1, StoreEventType.STORE_OUTGOING_SEQ_NUM, LogEventType.OUTGOING_MSG),
    RECEIVED_MESSAGE(2, StoreEventType.STORE_INCOMING_SEQ_NUM, LogEventType.INCOMING_MSG),
    INCOMING_SEQ_NUM(3, StoreEventType.STORE_INCOMING_SEQ_NUM, null),
    OUTGOING_SEQ_NUM(4, StoreEventType.STORE_OUTGOING_SEQ_NUM, null),
    RESET_SEQ_NUMS(5, StoreEventType.RESET_SEQ_NUM, null),
    EVENT(6, null, LogEventType.EVENT),
    EVENT_WITH_PARAMS(7, null, LogEventType.EVENT_WITH_PARAMS);

    private static final QueueEntryType[] BY_CODE = values();

    /**
     * What the queue's files hold: never changed, only added to.
     */
    private final byte code;
    @Nullable
    private final StoreEventType storeEventType;
    @Nullable
    private final LogEventType logEventType;

    QueueEntryType(int code, @Nullable StoreEventType storeEventType, @Nullable LogEventType logEventType) {
        this.code = (byte) code;
        this.storeEventType = storeEventType;
        this.logEventType = logEventType;
    }

    static QueueEntryType from(byte code) {
        if (code < 0 || code >= BY_CODE.length) {
            throw new IllegalStateException("Unknown entry type " + code);
        }
        return BY_CODE[code];
    }
}
