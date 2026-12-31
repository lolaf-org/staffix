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

import lombok.experimental.UtilityClass;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Tells whether a component could keep its files in a directory, for its
 * {@link org.lolaf.staffix.api.components.Component#test test}.
 */
@UtilityClass
public class DirectoryAccess {

    /**
     * Neither writes to the directory nor creates it.
     *
     * @param path the directory, which may not exist yet
     * @return what works, in a few words
     * @throws IOException if files cannot be written there
     */
    public static String test(String path) throws IOException {
        File directory = new File(path).getAbsoluteFile();
        if (directory.exists()) {
            requireWritable(directory);
            return "The directory can be written to";
        }
        File parent = directory.getParentFile();
        while (!parent.exists()) {
            parent = parent.getParentFile();
        }
        requireWritable(parent);
        return "The directory does not exist yet and can be created";
    }

    private static void requireWritable(File directory) throws IOException {
        if (!directory.isDirectory()) {
            throw new IOException(directory + " is not a directory");
        }
        if (!Files.isWritable(directory.toPath()) || !Files.isExecutable(directory.toPath())) {
            throw new IOException(directory + " cannot be written to");
        }
    }
}
