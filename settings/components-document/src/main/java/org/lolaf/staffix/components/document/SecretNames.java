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
package org.lolaf.staffix.components.document;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.experimental.UtilityClass;

import java.util.regex.Pattern;

/**
 * Tells a secret nobody declared as one by its name, which is all there is to go on.
 */
@UtilityClass
public class SecretNames {

    private static final Pattern SECRET_NAME = Pattern.compile("(?i)password|passwd|secret|token|credential|private.?key|authorization|api.?key");

    /**
     * @param name the name of a setting, or of an entry of one
     * @return whether its value is to be masked
     */
    public static boolean looksSecret(String name) {
        return SECRET_NAME.matcher(name).find();
    }

    /**
     * @param name  the name of a setting, or of an entry of one
     * @param value its value
     * @return whether that value is to be masked
     */
    public static boolean isSecret(String name, JsonNode value) {
        return value.isValueNode() && !value.isNull() && looksSecret(name);
    }

    /**
     * @param name the name of a setting that is a map
     * @return whether every value of the map is to be masked
     */
    public static boolean holdsSecrets(String name) {
        return name.equals("headers");
    }
}
