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

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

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

    private static List<String> threadsNamed(String prefix) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .map(Thread::getName)
                .filter(name -> name.startsWith(prefix))
                .collect(Collectors.toList());
    }

    @Test
    void aPretouchThreadRunsByDefault() {
        fixture.start(fixture.settings().instanceId(INSTANCE_ID).build());

        await().untilAsserted(() -> assertThat(threadsNamed("Staffix-async-queue-pretoucher-" + INSTANCE_ID)).hasSize(1));
    }

    @Test
    void aZeroPretouchIntervalStartsNoPretouchThread() {
        fixture.start(fixture.settings().instanceId(INSTANCE_ID)
                .queue(AsyncQueueSettings.builder().asyncQueueDirectory(fixture.queueDirectory).pretouchInterval(Duration.ZERO).build())
                .build());

        assertThat(threadsNamed("Staffix-async-queue-reader-" + INSTANCE_ID)).isNotEmpty();
        assertThat(threadsNamed("Staffix-async-queue-pretoucher-" + INSTANCE_ID)).isEmpty();
    }
}
