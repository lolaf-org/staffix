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
package org.lolaf.staffix.stores.messages.file;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.DirectoryStorageIdentity;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.StoredMessageFilter;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.stores.messages.testkit.AbstractMessagesStoreTest;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class TestFileMessagesStore extends AbstractMessagesStoreTest {

    File storeFile;

    @Override
    protected FixMessagesStore createStore() {
        storeFile = new File("./target/store/" + System.currentTimeMillis());
        FileMessageStoreSettings settings = FileMessageStoreSettings.builder()
                .storageDirectoryPath(storeFile.getPath())
                .syncWrites(false)
                .blockSize(32)
                .blocksCount(16)
                .build();
        return new FileMessagesStore(settings, ObjectRegistry.empty());
    }

    private final Probes probes = mock(Probes.class);

    private static FileMessagesStore storeIn(File directory) {
        return new FileMessagesStore(FileMessageStoreSettings.builder().storageDirectoryPath(directory.getPath()).syncWrites(false).build(), ObjectRegistry.empty());
    }

    @Test
    void theNamedFilterChoosesWhatIsNotStored() {
        StoredMessageFilter adminMessages = (messageType, message) -> messageType.isAdmin();
        FixMessagesStore store = FileMessageStoreSettings.builder().storageDirectoryPath(storeFile.getPath())
                .messageFilter(ObjectRef.of("admin", StoredMessageFilter.class))
                .build().instance(ObjectRegistry.of(Map.of("admin", adminMessages)));

        store.start();

        assertThat(store.getStore(sessionId, probes).filter(MessageType.of("0", true), ByteBuffer.allocate(0))).isTrue();
        assertThat(store.getStore(sessionId, probes).filter(MessageType.of("D", false), ByteBuffer.allocate(0))).isFalse();
    }

    @Test
    void sessionStoresShareTheStorageIdentityKeptInTheDirectory() {
        messagesStore.start();
        FixSessionId other = FixSessionId.of("other", FixRegularVersion.VERSION_44, "A", "B");

        assertThat(messagesStore.getStore(sessionId, probes).getStorageIdentity())
                .hasValueSatisfying(id -> assertThat(id).startsWith("file:"))
                .isEqualTo(messagesStore.getStore(other, probes).getStorageIdentity());
        assertThat(new File(storeFile, DirectoryStorageIdentity.FILE_NAME)).exists();
    }

    @Test
    void anotherEngineOnTheSameDirectoryReadsTheSameStorageIdentity() {
        messagesStore.start();
        FileMessagesStore sameDirectory = storeIn(storeFile);
        sameDirectory.start();

        assertThat(sameDirectory.getStore(sessionId, probes).getStorageIdentity())
                .isEqualTo(messagesStore.getStore(sessionId, probes).getStorageIdentity());
    }

    @Test
    void anotherDirectoryIsAnotherStorage() throws IOException {
        messagesStore.start();
        File otherDirectory = new File(storeFile.getPath() + "-other");
        try {
            FileMessagesStore other = storeIn(otherDirectory);
            other.start();

            assertThat(other.getStore(sessionId, probes).getStorageIdentity()).isPresent()
                    .isNotEqualTo(messagesStore.getStore(sessionId, probes).getStorageIdentity());
        } finally {
            deleteDir(otherDirectory);
        }
    }

    @Override
    protected void tearDown() throws Exception {
        if (storeFile.exists()) {
            deleteDir(storeFile);
        }
        super.tearDown();
    }

    void deleteDir(File f) throws IOException {
        if (f.isDirectory()) {
            for (File c : f.listFiles()) {
                deleteDir(c);
            }
        }
        if (!f.delete()) {
            throw new IOException("Failed to delete file: " + f);
        }
    }

    @Test
    void theTestSaysWhetherItsDirectoryCanBeUsedWithoutCreatingIt(@TempDir File parent) throws IOException {
        File missing = new File(parent, "store");
        assertThat(storeIn(missing).test(Deadline.unlimited())).contains("The directory does not exist yet and can be created");
        assertThat(missing).doesNotExist();

        File file = new File(parent, "file");
        assertThat(file.createNewFile()).isTrue();
        FileMessagesStore wrong = storeIn(file);
        assertThatThrownBy(() -> wrong.test(Deadline.unlimited())).isInstanceOf(IOException.class).hasMessage(file + " is not a directory");
    }
}
