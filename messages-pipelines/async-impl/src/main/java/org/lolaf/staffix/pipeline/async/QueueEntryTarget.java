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

/**
 * What an entry of the queue is for.
 */
@Getter
enum QueueEntryTarget {

    STORE(1),
    LOGGER(2),
    STORE_AND_LOGGER(3);

    private static final QueueEntryTarget[] TARGETS = values();

    /**
     * What the queue's files hold: never changed, only added to.
     */
    private final byte code;

    QueueEntryTarget(int code) {
        this.code = (byte) code;
    }

    static QueueEntryTarget from(byte code) {
        if (code < 1 || code > TARGETS.length) {
            throw new IllegalStateException("Unknown entry target " + code);
        }
        return TARGETS[code - 1];
    }

    boolean isForStore() {
        return this != LOGGER;
    }

    boolean isForLogger() {
        return this != STORE;
    }
}
