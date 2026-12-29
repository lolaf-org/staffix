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

import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class TestResourceWatch {

    @Test
    void aResourceIsCheckedAtAnIntervalUnderAMillisecond() throws InterruptedException {
        CountDownLatch back = new CountDownLatch(1);
        ResourceWatch watch = new ResourceWatch("store", () -> true, () -> "database", Duration.ofNanos(1), Duration.ZERO, () -> {
        }, back::countDown);
        try {
            watch.start();

            assertThat(back.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            watch.stop(Deadline.immediate());
        }
    }
}
