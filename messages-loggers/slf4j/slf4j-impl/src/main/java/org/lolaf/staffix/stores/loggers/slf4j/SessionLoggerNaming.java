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
package org.lolaf.staffix.stores.loggers.slf4j;

import org.lolaf.staffix.api.session.FixSessionId;

/**
 * Names the SLF4J logger of each session.
 */
@FunctionalInterface
public interface SessionLoggerNaming {

    /**
     * Logs every session under {@link Slf4jMessagesLogger}.
     */
    SessionLoggerNaming DEFAULT = fixSessionId -> Slf4jMessagesLogger.class.getName();

    /**
     * Gives the name of the logger a session is logged under.
     *
     * @param fixSessionId the session
     * @return the logger's name
     */
    String loggerNameOf(FixSessionId fixSessionId);
}
