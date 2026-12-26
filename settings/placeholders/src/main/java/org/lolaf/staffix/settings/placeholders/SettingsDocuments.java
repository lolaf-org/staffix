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
package org.lolaf.staffix.settings.placeholders;

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.experimental.UtilityClass;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;

/**
 * How a store reads and writes the documents of sessions and components, which may hold secrets.
 */
@UtilityClass
public class SettingsDocuments {

    /**
     * Parses a document. The parser's own message quotes the document, secrets included, so neither it nor its exception
     * goes any further.
     *
     * @param mapper   of the document's format
     * @param document the document as stored
     * @param source   named in a failure
     * @throws IllegalArgumentException if it is not a valid document, saying where
     */
    public static JsonNode parse(ObjectMapper mapper, String document, String source) {
        try {
            return mapper.readTree(document);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException(source + " is not valid " + mapper.getFactory().getFormatName() + position(e));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(source + ": " + e.getOriginalMessage() + position(e));
        }
    }

    private static String position(JsonProcessingException e) {
        JsonLocation location = e.getLocation();
        return location == null ? "" : ", at line " + location.getLineNr() + ", column " + location.getColumnNr();
    }

    /**
     * Writes a document to a file at once, never leaving half of it. A new file is only readable by its owner; one that is
     * replaced keeps its permissions, and stays where a symbolic link to it points.
     *
     * @param file     in a directory that exists and can be written to
     * @param document the whole content
     * @throws IOException if it cannot be written, the file being as it was
     */
    public static void write(Path file, String document) throws IOException {
        boolean replaced = Files.exists(file);
        Path target = replaced ? file.toRealPath() : file.toAbsolutePath();
        Path written = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");
        try {
            Files.write(written, document.getBytes(StandardCharsets.UTF_8));
            if (replaced && Files.getFileAttributeView(target, PosixFileAttributeView.class) != null) {
                Files.setPosixFilePermissions(written, Files.getPosixFilePermissions(target));
            }
            Files.move(written, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(written);
        }
    }
}
