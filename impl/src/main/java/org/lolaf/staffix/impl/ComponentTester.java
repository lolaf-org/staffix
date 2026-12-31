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
package org.lolaf.staffix.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentDefinition;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Tries components that are neither started nor kept.
 */
@Slf4j
@RequiredArgsConstructor
final class ComponentTester {

    /**
     * For a component that respects its deadline to say itself what did not answer.
     */
    private static final Duration GRACE = Duration.ofSeconds(1);

    private final ObjectRegistry objects;

    Optional<String> test(ComponentDefinition<?> definition, Duration timeout) {
        ComponentsSettingsValidator.validate(List.of(), List.of(definition), objects);
        String name = definition.getSettings().describe();
        FutureTask<Optional<String>> test = new FutureTask<>(() -> definition.getSettings().instance(objects).test(Deadline.of(timeout)));
        Thread testing = new Thread(test, "staffix-test-" + definition.getSettings().getInstanceId());
        testing.setDaemon(true);
        testing.start();
        try {
            return test.get(timeout.plus(GRACE).toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            log.info("The test of {} failed", name, e.getCause());
            throw new IllegalStateException("The test of " + name + " failed: " + e.getCause(), e.getCause());
        } catch (TimeoutException e) {
            throw new IllegalStateException("The test of " + name + " did not end within " + timeout.toMillis() + " ms", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The test of " + name + " was interrupted", e);
        } finally {
            test.cancel(true);
        }
    }
}
