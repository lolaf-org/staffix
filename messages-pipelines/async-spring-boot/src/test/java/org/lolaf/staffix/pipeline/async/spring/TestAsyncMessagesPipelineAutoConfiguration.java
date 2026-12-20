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
package org.lolaf.staffix.pipeline.async.spring;

import net.openhft.chronicle.queue.RollCycles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.pipeline.async.LoggerReaderSettings;
import org.lolaf.staffix.pipeline.async.StoreReaderSettings;
import org.lolaf.staffix.pipeline.async.AsyncQueueSettings;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadFactory;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestAsyncMessagesPipelineAutoConfiguration {

    private static final FixSessionId FIX_SESSION_ID = FixSessionId.of("test", FixRegularVersion.VERSION_44, "sender", "target");
    private static final String MAIN = "staffix.messages-pipelines-async.instances.main.";

    private ApplicationContextRunner runner;

    @BeforeEach
    void setup() {
        runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AsyncMessagesPipelineAutoConfiguration.class));
    }

    @Test
    void bindsEverySetting() {
        runner.withPropertyValues(MAIN + "queue.directory=target/queues",
                        MAIN + "queue.roll-cycle=five-minutely",
                        MAIN + "queue.pretouch-interval=0",
                        MAIN + "queue.pretouch-ahead-time=80ms",
                        MAIN + "queue.pretouch-min-ahead-bytes=4194304",
                        MAIN + "store-reader.events-batching=50",
                        MAIN + "store-reader.batching-flush-interval=20ms",
                        MAIN + "store-reader.reader-threads-count=3",
                        MAIN + "store-reader.reader-thread-max-events-per-session=64",
                        MAIN + "store-reader.flush-pending-messages-on-startup-delay=10s",
                        MAIN + "store-reader.find-wait-timeout=2s",
                        MAIN + "logger-reader.reader-threads-count=2",
                        MAIN + "logger-reader.flush-pending-messages-on-startup-delay=5s",
                        MAIN + "message-byte-buffer-size=4096",
                        MAIN + "use-direct-byte-buffer=false")
                .run(context -> {
                    AsyncMessagesPipelineSettings settings = contribute(context.getBean(AsyncMessagesPipelineContributor.class));

                    assertThat(settings.getInstanceId()).isEqualTo("main");
                    AsyncQueueSettings queue = settings.getQueue();
                    assertThat(queue.getDirectory()).isEqualTo("target/queues");
                    assertThat(queue.getRollCycleProvider().apply(FIX_SESSION_ID)).isEqualTo(RollCycles.FIVE_MINUTELY);
                    assertThat(queue.getPretouchInterval()).isZero();
                    assertThat(queue.getPretouchAheadTime()).isEqualTo(Duration.ofMillis(80));
                    assertThat(queue.getPretouchMinAheadBytes()).isEqualTo(4L << 20);
                    StoreReaderSettings store = settings.getStoreReader();
                    assertThat(store.getEventsBatching()).isEqualTo(50);
                    assertThat(store.getBatchingFlushInterval()).isEqualTo(Duration.ofMillis(20));
                    assertThat(store.getReaderThreadsCount()).isEqualTo(3);
                    assertThat(store.getReaderThreadMaxEventsPerSession()).isEqualTo(64);
                    assertThat(store.getFlushPendingMessagesOnStartupDelay()).isEqualTo(Duration.ofSeconds(10));
                    assertThat(store.getFindWaitTimeout()).isEqualTo(Duration.ofSeconds(2));
                    LoggerReaderSettings logger = settings.getLoggerReader();
                    assertThat(logger.getReaderThreadsCount()).isEqualTo(2);
                    assertThat(logger.getFlushPendingMessagesOnStartupDelay()).isEqualTo(Duration.ofSeconds(5));
                    assertThat(settings.getMessageByteBufferSize()).isEqualTo(4096);
                    assertThat(settings.isUseDirectByteBuffer()).isFalse();
                });
    }

    @Test
    void keepsTheDefaultsOfWhatIsNotSet() {
        runner.withPropertyValues(MAIN + "queue.directory=target/queues")
                .run(context -> {
                    AsyncMessagesPipelineSettings settings = contribute(context.getBean(AsyncMessagesPipelineContributor.class));

                    assertThat(settings).usingRecursiveComparison()
                            .ignoringFieldsOfTypes(Function.class, BiConsumer.class, Supplier.class, ThreadFactory.class)
                            .isEqualTo(AsyncMessagesPipelineSettings.builder().instanceId("main")
                                    .queue(AsyncQueueSettings.builder().directory("target/queues").build())
                                    .build());
                    assertThat(settings.getQueue().getRollCycleProvider().apply(FIX_SESSION_ID)).isEqualTo(RollCycles.FAST_HOURLY);
                });
    }

    @Test
    void refusesAPipelineWithoutItsQueueDirectory() {
        runner.withPropertyValues(MAIN + "store-reader.reader-threads-count=2")
                .run(context -> assertThatThrownBy(() -> contribute(context.getBean(AsyncMessagesPipelineContributor.class)))
                        .hasMessage(MAIN + "queue.directory is required"));
    }

    @Test
    void refusesAnInstanceIdAnotherModuleContributed() {
        runner.withPropertyValues(MAIN + "queue.directory=target/queues")
                .run(context -> {
                    Map<String, MessagesPipelineSettings> registry = new LinkedHashMap<>();
                    registry.put("main", AsyncMessagesPipelineSettings.builder().instanceId("main").build());

                    assertThatThrownBy(() -> context.getBean(AsyncMessagesPipelineContributor.class).contribute(registry))
                            .hasMessage("staffix.messages-pipelines-async.instances.main collides with another messages pipeline contributor for the same key");
                });
    }

    private static AsyncMessagesPipelineSettings contribute(AsyncMessagesPipelineContributor contributor) {
        Map<String, MessagesPipelineSettings> registry = new LinkedHashMap<>();
        contributor.contribute(registry);
        assertThat(registry).containsOnlyKeys("main");
        return (AsyncMessagesPipelineSettings) registry.get("main");
    }
}
