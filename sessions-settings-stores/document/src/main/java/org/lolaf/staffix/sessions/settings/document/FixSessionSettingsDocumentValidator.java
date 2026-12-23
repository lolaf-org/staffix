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
import org.lolaf.staffix.settings.constraints.SettingsConstraints;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Checks that a document holds what a session cannot do without. The limits of the values it holds are declared on
 * {@link org.lolaf.staffix.api.session.FixSessionSettings}, and checked by the engine.
 */
@UtilityClass
public class FixSessionSettingsDocumentValidator {

    /**
     * @param settings the document to validate
     * @param source   where it comes from, such as its file, named in the error
     * @throws IllegalStateException listing everything that is missing
     */
    public static void validate(FixSessionSettingsDocument settings, String source) {
        List<String> violations = SettingsConstraints.violations(settings);
        if (!violations.isEmpty()) {
            String details = violations.stream().sorted().collect(Collectors.joining("\n  - ", "\n  - ", ""));
            throw new IllegalStateException("Invalid FIX session settings in " + source + ":" + details);
        }
    }
}
