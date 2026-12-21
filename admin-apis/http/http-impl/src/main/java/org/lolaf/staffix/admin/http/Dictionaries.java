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
package org.lolaf.staffix.admin.http;

import org.lolaf.staffix.admin.http.dto.DictionaryRef;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.utils.Sha256;
import org.lolaf.staffix.api.version.FixtVersion;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The dictionaries the encoders generator ships as {@code staffix-dictionaries/<id>.xml} beside the encoders, so
 * an admin tool decodes a session's messages with exactly the dictionary it runs.
 */
public final class Dictionaries {

    private static final String DIRECTORY = "staffix-dictionaries/";
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]*");
    /**
     * Of the dictionaries shipped only, and not their XML: it is large, and a console reads each once.
     */
    static final Map<String, String> HASHES = new ConcurrentHashMap<>();

    private Dictionaries() {
    }

    /**
     * For FIXT the transport's first, then the application's; a dictionary not shipped is left out.
     */
    static List<DictionaryRef> of(FixSessionId fixSessionId, FixDictionaryId applicationDictionaryId) {
        List<String> ids = new ArrayList<>();
        if (fixSessionId.getFixVersion() instanceof FixtVersion) {
            ids.add(fixSessionId.getFixVersion().toString());
        }
        ids.add(applicationDictionaryId.getId());
        List<DictionaryRef> refs = new ArrayList<>();
        for (String id : ids) {
            hash(id).ifPresent(hash -> refs.add(new DictionaryRef(id, hash)));
        }
        return refs;
    }

    public static Optional<String> hash(String id) {
        return Optional.ofNullable(HASHES.computeIfAbsent(id, shippedId -> xml(shippedId).map(Sha256::hex).orElse(null)));
    }

    public static Optional<byte[]> xml(String id) {
        if (!VALID_ID.matcher(id).matches() || id.contains("..")) {
            return Optional.empty();
        }
        try (InputStream in = Dictionaries.class.getClassLoader().getResourceAsStream(DIRECTORY + id + ".xml")) {
            return in == null ? Optional.empty() : Optional.of(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read dictionary " + id, e);
        }
    }
}
