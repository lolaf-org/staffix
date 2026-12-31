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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;

import java.io.File;
import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.threadsNamed;

/**
 * The threads one provider runs for all its sessions.
 */
class TestAsyncMessagesPipelines {

    private static final String INSTANCE_ID = "threads-test";

    private PipelineFixture fixture;

    @BeforeEach
    void setup() {
        fixture = new PipelineFixture();
    }

    @AfterEach
    void shutdown() {
        fixture.close();
    }

    @Test
    void aPretouchThreadRunsByDefault() {
        fixture.start(fixture.settings().instanceId(INSTANCE_ID).build());

        await().untilAsserted(() -> assertThat(threadsNamed("Staffix-async-queue-pretoucher-" + INSTANCE_ID)).hasSize(1));
    }

    @Test
    void aZeroPretouchIntervalStartsNoPretouchThread() {
        fixture.start(fixture.settings().instanceId(INSTANCE_ID)
                .queue(AsyncQueueSettings.builder().directory(fixture.queueDirectory).pretouchInterval(Duration.ZERO).build())
                .build());

        assertThat(threadsNamed("Staffix-async-queue-reader-" + INSTANCE_ID)).isNotEmpty();
        assertThat(threadsNamed("Staffix-async-queue-pretoucher-" + INSTANCE_ID)).isEmpty();
    }

    @Test
    void theTestSaysWhetherItsQueueDirectoryCanBeUsedWithoutCreatingIt(@TempDir File parent) throws IOException {
        File missing = new File(parent, "queue");
        assertThat(pipelinesIn(missing).test(Deadline.unlimited())).contains("The directory does not exist yet and can be created");
        assertThat(missing).doesNotExist();

        File file = new File(parent, "file");
        assertThat(file.createNewFile()).isTrue();
        AsyncMessagesPipelines wrong = pipelinesIn(file);
        assertThatThrownBy(() -> wrong.test(Deadline.unlimited())).isInstanceOf(IOException.class).hasMessage(file + " is not a directory");
    }

    private static AsyncMessagesPipelines pipelinesIn(File directory) {
        return new AsyncMessagesPipelines(AsyncMessagesPipelineSettings.builder()
                .queue(AsyncQueueSettings.builder().directory(directory.getPath()).build()).build(), ObjectRegistry.empty());
    }
}
