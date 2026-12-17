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

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Alert;
import org.lolaf.staffix.api.alerting.Probe;
import org.lolaf.staffix.api.alerting.ProbeEvaluator;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Checks a store or logger that went down until it is back, so a reader can write again what failed. Its probe raises a
 * {@code MAJOR} alert meanwhile.
 */
@Slf4j
final class ResourceWatch extends Startable.SimpleStartable<ResourceWatch> {

    private final BooleanSupplier resourceAvailable;
    private final String name;
    private final Duration checkInterval;
    private final Runnable onStart;
    private final Runnable onResourceBack;
    @Getter
    private final Probe probe;
    private volatile Optional<Alert> resourceDownAlert;
    private ScheduledExecutorService checker;
    private String resourceDescription;

    /**
     * @param name           what the logs and the thread say
     * @param onStart        run as the watch starts
     * @param onResourceBack run once the resource is back, the watch stopped
     * @param alertClearDelay how long the resource must stay up before the alert clears
     */
    ResourceWatch(BooleanSupplier resourceAvailable, String name, Duration checkInterval, Runnable onStart, Runnable onResourceBack,
                  String probeName, String probeDescription, Duration alertClearDelay) {
        this.resourceAvailable = resourceAvailable;
        this.name = name;
        this.checkInterval = checkInterval;
        this.onStart = onStart;
        this.onResourceBack = onResourceBack;
        this.resourceDownAlert = Optional.empty();
        ProbeEvaluator resourceDown = () -> resourceDownAlert;
        this.probe = Probe.builder()
                .name(probeName)
                .description(probeDescription)
                .evaluator(resourceDown.withClearDelay(alertClearDelay))
                .onlyWhileActive(false)
                .build();
    }

    /**
     * @param resourceDescription what went down, as the alert names it
     */
    void watch(String resourceDescription) {
        this.resourceDescription = resourceDescription;
        start();
    }

    @Override
    protected void startMe() throws StartStopException {
        resourceDownAlert = Optional.of(Alert.major(name + " underlying resource '" + resourceDescription + "' is unavailable"));
        onStart.run();
        checker = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, name + "-underlying-resource-state-watchdog"));
        long delay = checkInterval.toMillis();
        checker.scheduleAtFixedRate(this::check, delay, delay, TimeUnit.MILLISECONDS);
    }

    @Override
    protected void stopMe(Deadline stopDeadline) throws StartStopException {
        checker.shutdownNow();
        checker = null;
        resourceDescription = null;
        resourceDownAlert = Optional.empty();
    }

    private void check() {
        if (resourceAvailable.getAsBoolean()) {
            log.info("{} underlying resource is back up", name);
            stop(Deadline.immediate());
            onResourceBack.run();
        }
    }
}
