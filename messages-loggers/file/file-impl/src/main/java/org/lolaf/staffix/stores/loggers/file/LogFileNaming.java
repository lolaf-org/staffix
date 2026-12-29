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
package org.lolaf.staffix.stores.loggers.file;

import org.lolaf.staffix.api.session.FixSessionId;

import java.io.File;

/**
 * Names the log file of each session.
 */
@FunctionalInterface
public interface LogFileNaming {

    /**
     * Names a session's file by its group and name.
     */
    LogFileNaming DEFAULT = (fixSessionId, logDirectory) -> new File(logDirectory, fixSessionId.forFileName(".log"));

    /**
     * Gives the file a session is logged to, which no other session may share.
     *
     * @param fixSessionId the session
     * @param logDirectory the logger's directory
     * @return the file, created when it does not exist
     */
    File fileOf(FixSessionId fixSessionId, File logDirectory);
}
