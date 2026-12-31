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
package org.lolaf.staffix.monitoring.micrometer.otlp;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.registry.otlp.OtlpConfig;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.http.Header;
import org.lolaf.staffix.api.http.HttpResponseException;
import org.lolaf.staffix.api.http.HttpSender;
import org.lolaf.staffix.api.http.HttpSenderFactory;
import org.lolaf.staffix.api.http.HttpSenderSettings;
import org.lolaf.staffix.monitoring.micrometer.MeterRegistryConsumer;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

class OtlpMicrometerMonitoringManagerTest {

    private final List<String> senderCalls = new CopyOnWriteArrayList<>();
    private final AtomicReference<MeterRegistry> registry = new AtomicReference<>();
    private volatile HttpSenderSettings lastSenderSettings;
    private volatile boolean refusing;

    @Test
    void closesTheRegistryItBuiltWithALastPushBeforeItsSenderCloses() {
        OtlpMicrometerMonitoringManager manager = newManager(registry::set, MeterRegistryConsumer.NONE);
        manager.start();
        registry.get().counter("orders").increment();

        manager.stop(Deadline.unlimited());

        assertThat(registry.get().isClosed()).isTrue();
        assertThat(senderCalls).containsExactly("send", "close");
    }

    @Test
    void closesTheRegistryAndItsSenderWhenTheStartedConsumerFails() {
        OtlpMicrometerMonitoringManager manager = newManager(meterRegistry -> {
            registry.set(meterRegistry);
            throw new IllegalStateException("cannot bind");
        }, MeterRegistryConsumer.NONE);

        assertThatThrownBy(manager::start).hasMessage("cannot bind");

        assertThat(manager.isStarted()).isFalse();
        assertThat(registry.get().isClosed()).isTrue();
        assertThat(senderCalls).endsWith("close");
    }

    @Test
    void closesTheRegistryAndItsSenderWhenTheStoppingConsumerFails() {
        OtlpMicrometerMonitoringManager manager = newManager(registry::set, meterRegistry -> {
            throw new IllegalStateException("cannot unbind");
        });
        manager.start();
        Deadline deadline = Deadline.unlimited();

        assertThatThrownBy(() -> manager.stop(deadline)).hasMessage("cannot unbind");

        assertThat(registry.get().isClosed()).isTrue();
        assertThat(senderCalls).endsWith("close");
    }

    private OtlpMicrometerMonitoringManager newManager(MeterRegistryConsumer started, MeterRegistryConsumer stopping) {
        HttpSenderFactory senders = (senderSettings, objects) -> {
            lastSenderSettings = senderSettings;
            return new HttpSender() {
                @Override
                public int send(byte[] data, int offset, int length, Header[] extraHeaders) throws IOException {
                    senderCalls.add("send");
                    if (refusing) {
                        throw new HttpResponseException(401, null, null);
                    }
                    return 200;
                }

                @Override
                public void close() {
                    senderCalls.add("close");
                }
            };
        };
        return new OtlpMicrometerMonitoringManager(OtlpMicrometerMonitoringManagerSettings.builder()
                .otlpEndpointUrl("http://localhost:4318")
                .header("api-key", "secret")
                .httpSenderFactory(ObjectRef.of("senders", HttpSenderFactory.class))
                .startedMeterRegistryConsumer(ObjectRef.of("started", MeterRegistryConsumer.class))
                .stoppingMeterRegistryConsumer(ObjectRef.of("stopping", MeterRegistryConsumer.class))
                .build(), ObjectRegistry.of(Map.of("senders", senders, "started", started, "stopping", stopping)));
    }

    @Test
    void anEndpointIsNeededWithoutAnOtlpConfigAndMustBeAUrl() {
        assertThat(SettingsChecker.violations(OtlpMicrometerMonitoringManagerSettings.builder().build()))
                .containsExactly("otlpEndpointUrl must be set when otlpConfig is not");
        assertThat(SettingsChecker.violations(OtlpMicrometerMonitoringManagerSettings.builder().otlpConfig(ObjectRef.of("otlp", OtlpConfig.class)).build()))
                .isEmpty();
        assertThat(SettingsChecker.violations(OtlpMicrometerMonitoringManagerSettings.builder().otlpEndpointUrl("collector:4318").build()))
                .containsExactly("otlpEndpointUrl must be an http or https URL, got 'collector:4318'");
    }

    @Test
    void theTestSaysWhetherTheCollectorAcceptsMetricsAndClosesItsSender() throws IOException {
        OtlpMicrometerMonitoringManager manager = newManager(MeterRegistryConsumer.NONE, MeterRegistryConsumer.NONE);

        assertThat(manager.test(Deadline.unlimited())).contains("The collector accepts metrics");
        assertThat(senderCalls).containsExactly("send", "close");
        assertThat(lastSenderSettings.getHeaders()).containsExactly(entry("api-key", "secret"));

        refusing = true;
        assertThatThrownBy(() -> manager.test(Deadline.unlimited())).isInstanceOf(IOException.class).hasMessage("HTTP 401");
        assertThat(senderCalls).containsExactly("send", "close", "send", "close");
        assertThat(manager.isStarted()).isFalse();
    }
}
