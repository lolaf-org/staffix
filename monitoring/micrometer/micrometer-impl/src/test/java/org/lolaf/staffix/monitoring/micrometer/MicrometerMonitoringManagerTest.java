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
package org.lolaf.staffix.monitoring.micrometer;

import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.core.instrument.step.StepMeterRegistry;
import io.micrometer.core.instrument.step.StepRegistryConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.monitoring.FixEngineMonitoringContext;
import org.lolaf.staffix.api.monitoring.FixMeterDescriptor;
import org.lolaf.staffix.api.monitoring.FixMonitoringAttributes;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.serde.Hashing;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionStatus;
import org.lolaf.staffix.api.session.RttMeasurement;
import org.lolaf.staffix.api.session.plugins.FixSessionPlugin;
import org.lolaf.staffix.api.session.plugins.PluginCallback;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.settings.constraints.SettingsChecker;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManager.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for MicrometerMonitoringManager.
 * Tests monitoring manager lifecycle, session management, custom timers, and event tracking.
 */
class MicrometerMonitoringManagerTest {

    private MeterRegistry meterRegistry;
    private MicrometerMonitoringManager monitoringManager;
    private AtomicBoolean registryStarted;
    private AtomicBoolean registryStopped;
    private FixSession fixSession;
    private FixSessionId fixSessionId;
    private MicrometerMonitoringManagerSettings settings;
    private int msgTypeIndex;

    MicrometerMonitoringManagerTest() {
        this.msgTypeIndex = 0;
    }

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        registryStarted = new AtomicBoolean(false);
        registryStopped = new AtomicBoolean(false);
        fixSession = mock(FixSession.class);
        fixSessionId = FixSessionId.of("test", FixRegularVersion.VERSION_44, "TEST_SENDER", "TEST_TARGET");
        when(fixSession.getFixSessionId()).thenReturn(fixSessionId);
        when(fixSession.getStatus()).thenReturn(FixSessionStatus.LOGGED_OUT_INSIDE_SESSION_TIME);
        settings = MicrometerMonitoringManagerSettings.builder()
                .instanceId("test-instance")
                .meterRegistry(ObjectRef.of("registry", MeterRegistry.class))
                .startedMeterRegistryConsumer(ObjectRef.of("started", MeterRegistryConsumer.class))
                .stoppingMeterRegistryConsumer(ObjectRef.of("stopping", MeterRegistryConsumer.class))
                .timerSetting("timer.with.no.histogram",
                        MicrometerMonitoringManagerSettings.TimerSettings.builder()
                                .publishPercentileHistogram(false)
                                .histogramsPercentiles(List.of())
                                .build())
                .build();

        monitoringManager = createManager(settings);
    }

    private MicrometerMonitoringManager createManager(MicrometerMonitoringManagerSettings settings) {
        MeterRegistryConsumer started = registry -> registryStarted.set(true);
        MeterRegistryConsumer stopping = registry -> registryStopped.set(true);
        MeterRegistryConsumer closing = MeterRegistry::close;
        return new MicrometerMonitoringManager(settings, ObjectRegistry.of(Map.of("registry", meterRegistry,
                "started", started, "stopping", stopping, "closing", closing)));
    }

    @Test
    void testStartMe_shouldInitializeMeterRegistry() {
        // When
        monitoringManager.start();

        // Then
        assertThat(registryStarted.get()).isTrue();
        assertThat(monitoringManager.isStarted()).isTrue();
    }

    @Test
    void testStopMe_shouldCleanupMeterRegistry() {
        // Given
        monitoringManager.start();
        assertThat(monitoringManager.isStarted()).isTrue();

        // When
        monitoringManager.stop(Deadline.unlimited());

        // Then
        assertThat(registryStopped.get()).isTrue();
        assertThat(monitoringManager.isStarted()).isFalse();
    }

    @Test
    void testGetInstanceId_shouldReturnConfiguredInstanceId() {
        // Then
        assertThat(monitoringManager.getInstanceId()).isEqualTo("test-instance");
    }

    @Test
    void testOnSessionCreated_shouldCreateFixEventsListener() {
        // Given
        monitoringManager.start();
        List<MessageType> messageTypes = List.of(getMessageType("A"), getMessageType("D"));

        // When
        FixSessionPlugin listener =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, messageTypes, List.of()).orElseThrow();

        // Then
        assertThat(listener).isNotNull();

        // Verify session state gauge is registered
        Gauge gauge = meterRegistry.find(SESSION_LOGON_STATUS)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .gauge();
        assertThat(gauge).isNotNull();
        assertThat(gauge.value()).isEqualTo(0.0);

        // Verify timers are registered for each message type
        Timer readTimer = meterRegistry.find(MESSAGES_READ_LATENCY)
                .tag(FixMonitoringAttributes.FIX_MESSAGE_TYPE.getKey(), "A")
                .timer();
        assertThat(readTimer).isNotNull();

        Timer writeTimer = meterRegistry.find(MESSAGES_WRITE_LATENCY)
                .tag(FixMonitoringAttributes.FIX_MESSAGE_TYPE.getKey(), "D")
                .timer();
        assertThat(writeTimer).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordsDurationsUpToTheEndTimeItIsGiven() {
        MicrometerMonitoringManager manager = createManager(settings.toBuilder()
                .decodingLatencyEnabled(true)
                .encodingLatencyEnabled(true)
                .build());
        manager.start();
        MessageType newOrder = getMessageType("D");
        FixSessionPlugin<?, Void> plugin =
                manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(newOrder), List.of()).orElseThrow();

        plugin.onMessageDecodingFinished(newOrder, 1_000L, UTCTime.of(0), 1_100L);
        plugin.onMessageReceived(newOrder, 10, 1_000L, UTCTime.of(0), 1_200L);
        plugin.onMessageEncodingFinished(newOrder, 1_000L, null, 1_300L);
        plugin.onMessageSent(newOrder, 10, 1_000L, UTCTime.of(0), 1_400L);

        assertThat(List.of(MESSAGES_DECODING_LATENCY, MESSAGES_READ_LATENCY, MESSAGES_ENCODING_LATENCY, MESSAGES_WRITE_LATENCY))
                .extracting(name -> meterRegistry.find(name).timer().totalTime(TimeUnit.NANOSECONDS))
                .containsExactly(100.0, 200.0, 300.0, 400.0);
    }

    @Test
    void appliesATimerSettingKeyedByMsgType() {
        MicrometerMonitoringManager manager = createManager(settings.toBuilder()
                .builtInTimerSetting("D", MicrometerMonitoringManagerSettings.TimerSettings.builder()
                        .publishPercentileHistogram(false)
                        .histogramsPercentiles(List.of(0.75))
                        .build())
                .build());
        manager.start();
        MessageType sessionNewOrder = getMessageType("D");
        FixSessionPlugin<?, ?> plugin =
                manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(sessionNewOrder), List.of()).orElseThrow();

        plugin.onMessageReceived(sessionNewOrder, 10, System.nanoTime(), UTCTime.of(0), System.nanoTime());

        assertThat(meterRegistry.find(MESSAGES_READ_LATENCY).timer().takeSnapshot().percentileValues())
                .extracting(ValueAtPercentile::percentile)
                .containsExactly(0.75);
    }

    @Test
    void testOnSessionCreated_shouldReuseSameListenerForSameSession() {
        // Given
        monitoringManager.start();
        List<MessageType> messageTypes = List.of(getMessageType("A"));

        // When
        FixSessionPlugin listener1 =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, messageTypes, List.of()).orElseThrow();
        FixSessionPlugin listener2 =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, messageTypes, List.of()).orElseThrow();
        monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, messageTypes, List.of()).orElseThrow();

        // Then
        assertThat(listener1).isSameAs(listener2);
    }

    @Test
    void testOnSessionDestroyed_shouldCleanupMetrics() {
        // Given
        monitoringManager.start();

        List<MessageType> messageTypes = List.of(getMessageType("A"));

        FixSessionPlugin listener = monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, messageTypes, List.of()).orElseThrow();

        // Verify metrics exist
        assertThat(meterRegistry.find(SESSION_LOGON_STATUS)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .gauge()).isNotNull();
        assertThat(meterRegistry.find(MESSAGES_READ_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNotNull();
        assertThat(meterRegistry.find(MESSAGES_WRITE_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNotNull();

        // When
        listener.onSessionDestroyed("fix-instance-1", fixSessionId);

        // Then - metrics should be removed, the status kept as logged out
        assertThat(meterRegistry.find(SESSION_LOGON_STATUS)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName()).gauge().value())
                .isEqualTo(FixSessionStatus.LOGGED_OUT_BY_OPERATOR.getCode());
        assertThat(meterRegistry.find(MESSAGES_READ_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName()).timer()).isNull();
        assertThat(meterRegistry.find(MESSAGES_WRITE_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName()).timer()).isNull();
    }

    @Test
    void refusesToStartWithoutARegistry() {
        MicrometerMonitoringManager manager = createManager(MicrometerMonitoringManagerSettings.builder().instanceId("metrics").build());

        assertThatThrownBy(manager::start).hasStackTraceContaining("Monitoring metrics names no meterRegistry");
    }

    @Test
    void theRegistryItIsGivenStaysOpenWhenItStops() {
        monitoringManager.start();
        monitoringManager.stop(Deadline.unlimited());

        assertThat(meterRegistry.isClosed()).isFalse();
    }

    @Test
    void theFinalPublishOnCloseReportsADestroyedSessionLoggedOut() {
        RecordingStepMeterRegistry pushRegistry = new RecordingStepMeterRegistry();
        meterRegistry = pushRegistry;
        monitoringManager = createManager(settings.toBuilder().stoppingMeterRegistryConsumer(ObjectRef.of("closing", MeterRegistryConsumer.class)).build());
        when(fixSession.getStatus()).thenReturn(FixSessionStatus.LOGGED_IN);
        monitoringManager.start();
        FixSessionPlugin<?, ?> listener =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();

        listener.onSessionDestroyed("fix-instance-1", fixSessionId);
        monitoringManager.stop(Deadline.unlimited());

        assertThat(pushRegistry.publishedStatuses).containsExactly((double) FixSessionStatus.LOGGED_OUT_BY_OPERATOR.getCode());
    }

    @Test
    void aRecreatedSessionReportsItsLiveStatus() {
        monitoringManager.start();
        FixSessionPlugin<?, ?> listener =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        listener.onSessionDestroyed("fix-instance-1", fixSessionId);
        when(fixSession.getStatus()).thenReturn(FixSessionStatus.LOGGED_IN);

        monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();

        assertThat(meterRegistry.find(SESSION_LOGON_STATUS).gauges())
                .singleElement()
                .extracting(Gauge::value)
                .isEqualTo((double) FixSessionStatus.LOGGED_IN.getCode());
    }

    @Test
    void aSessionMovedToAReplacementOnTheSameRegistryReportsItsLiveStatus() {
        monitoringManager.start();
        FixSessionPlugin<?, ?> listener =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        MicrometerMonitoringManager replacement = createManager(settings);
        replacement.start();
        listener.onSessionDestroyed("fix-instance-1", fixSessionId);
        when(fixSession.getStatus()).thenReturn(FixSessionStatus.LOGGED_IN);

        replacement.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        monitoringManager.stop(Deadline.unlimited());

        assertThat(meterRegistry.find(SESSION_LOGON_STATUS).gauges())
                .singleElement()
                .extracting(Gauge::value)
                .isEqualTo((double) FixSessionStatus.LOGGED_IN.getCode());
    }

    private static final class RecordingStepMeterRegistry extends StepMeterRegistry {

        private final List<Double> publishedStatuses;

        RecordingStepMeterRegistry() {
            super(new StepRegistryConfig() {
                @Override
                public String prefix() {
                    return "recording";
                }

                @Override
                public String get(String key) {
                    return null;
                }
            }, Clock.SYSTEM);
            this.publishedStatuses = new ArrayList<>();
        }

        @Override
        protected void publish() {
            find(SESSION_LOGON_STATUS).gauges().forEach(gauge -> publishedStatuses.add(gauge.value()));
        }

        @Override
        protected TimeUnit getBaseTimeUnit() {
            return TimeUnit.SECONDS;
        }
    }

    @Test
    void testGetTimer_shouldCreateCustomTimerWithTags() {
        // Given
        monitoringManager.start();

        Map<String, String> customTags = new HashMap<>();
        customTags.put("custom.tag1", "value1");
        customTags.put("custom.tag2", "value2");

        // When
        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        org.lolaf.staffix.api.monitoring.Timer timer = listener.getPluginContext().orElseThrow().getTimer(
                "custom.timer",
                "Custom timer for testing",
                customTags);

        // Then
        assertThat(timer).isNotNull();

        // Verify timer is registered with all tags
        Timer micrometerTimer = meterRegistry.find("custom.timer")
                .tag(FixMonitoringAttributes.FIX_ENGINE_ID.getKey(), "engine-1")
                .tag(FixMonitoringAttributes.FIX_INSTANCE_ID.getKey(), "fix-instance-1")
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .tag("custom.tag1", "value1")
                .tag("custom.tag2", "value2")
                .timer();
        assertThat(micrometerTimer).isNotNull();
    }

    @Test
    void describesTheBuiltInMetersItsSettingsSwitchOn() {
        monitoringManager.start();

        List<FixMeterDescriptor> meters = monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of())
                .orElseThrow().getPluginContext().orElseThrow().getMeterDescriptors();

        assertThat(meters).extracting(FixMeterDescriptor::getName)
                .containsExactly(MESSAGES_READ_LATENCY, MESSAGES_WRITE_LATENCY, SESSION_LOGON_STATUS);
        assertThat(meters.get(0)).satisfies(read -> {
            assertThat(read.getType()).isEqualTo(FixMeterDescriptor.Type.TIMER);
            assertThat(read.getTagKeys()).containsExactly(FixMonitoringAttributes.FIX_MESSAGE_TYPE.getKey(),
                    FixMonitoringAttributes.FIX_MESSAGE_DIRECTION.getKey());
            assertThat(read.isPercentiles()).isTrue();
            assertThat(read.isCustom()).isFalse();
            assertThat(read.getDescription()).startsWith("Time to fully process a received message");
        });
    }

    @Test
    void describesTheClockOffsetAsAGaugeInNanoseconds() {
        MicrometerMonitoringManager manager = createManager(settings.toBuilder().clockOffsetEnabled(true).rttLatencyEnabled(true).build());
        manager.start();

        List<FixMeterDescriptor> meters = manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of())
                .orElseThrow().getPluginContext().orElseThrow().getMeterDescriptors();

        assertThat(meters).filteredOn(meter -> meter.getName().equals(SESSION_CLOCK_OFFSET)).singleElement().satisfies(offset -> {
            assertThat(offset.getType()).isEqualTo(FixMeterDescriptor.Type.GAUGE);
            assertThat(offset.getUnit()).isEqualTo(TimeUnit.NANOSECONDS);
        });
        assertThat(meters).extracting(FixMeterDescriptor::getName).contains(SESSION_RTT);
    }

    @Test
    void describesEachCustomTimerOnceWithEveryTagKeyItWasRecordedUnder() {
        monitoringManager.start();
        FixSessionsMonitoringContext context = monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of())
                .orElseThrow().getPluginContext().orElseThrow();

        context.getTimer("orders.pricing", "Pricing an order", Map.of("venue", "alpha"));
        context.getTimer("orders.pricing", "Pricing an order", Map.of("venue", "beta"));
        context.getTimer("orders.pricing", "Pricing an order", Map.of("venue", "beta", "desk", "fx"));
        context.getTimer("timer.with.no.histogram", "Without percentiles", Map.of());

        assertThat(context.getMeterDescriptors()).filteredOn(FixMeterDescriptor::isCustom)
                .extracting(FixMeterDescriptor::getName, FixMeterDescriptor::getTagKeys, FixMeterDescriptor::isPercentiles)
                .containsExactlyInAnyOrder(
                        tuple("orders.pricing", List.of("venue", "desk"), true),
                        tuple("timer.with.no.histogram", List.of(), false));
    }

    @Test
    void aCounterAddsUpEveryIncrementOfTheSameIdAndTags() {
        monitoringManager.start();
        FixSessionsMonitoringContext context = monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of())
                .orElseThrow().getPluginContext().orElseThrow();

        org.lolaf.staffix.api.monitoring.Counter orders = context.getCounter("orders.received", "Orders received", Map.of("venue", "xpar"));
        orders.increment();
        orders.increment(3);
        context.getCounter("orders.received", "Orders received", Map.of("venue", "xpar")).increment();

        assertThat(meterRegistry.find("orders.received").tag("venue", "xpar")
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName()).counter().count()).isEqualTo(5);
        assertThat(context.getMeterDescriptors()).filteredOn(FixMeterDescriptor::isCustom).singleElement().satisfies(counter -> {
            assertThat(counter.getType()).isEqualTo(FixMeterDescriptor.Type.COUNTER);
            assertThat(counter.getTagKeys()).containsExactly("venue");
        });
    }

    @Test
    void countersGoWithTheirSession() {
        monitoringManager.start();
        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener = monitoringManager
                .onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        listener.getPluginContext().orElseThrow().getCounter("orders.received", "Orders received", Map.of()).increment();

        listener.onSessionDestroyed("fix-instance-1", fixSessionId);

        assertThat(meterRegistry.find("orders.received").counter()).isNull();
    }

    @Test
    void aPulledCounterStillReadsItsTotalOnceNothingElseHoldsItsSupplier() {
        monitoringManager.start();
        AtomicLong total = new AtomicLong(1);
        monitoringManager.engineContext("engine-1").getCounter("pulled", "A total read on demand", Map.of(), total::get);

        for (int i = 0; i < 5; i++) {
            System.gc();
        }
        total.set(7);

        assertThat(meterRegistry.find("pulled").functionCounter().count()).isEqualTo(7);
    }

    @Test
    void engineMetersAreTaggedWithTheEngineAloneAndRemovedOnStop() {
        monitoringManager.start();
        FixEngineMonitoringContext engine = monitoringManager.engineContext("engine-1");
        AtomicLong written = new AtomicLong(1024);

        engine.getCounter("ha.log.written", "Bytes written", Map.of(), written::get);
        engine.getGauge("ha.role", "Role", Map.of(), () -> 2);
        engine.getCounter("ha.sync.unacknowledged", "Sends unacked", Map.of("reason", "timed_out")).increment();
        written.addAndGet(1024);

        assertThat(monitoringManager.engineContext("engine-1")).isSameAs(engine);
        assertThat(meterRegistry.find("ha.log.written").tag(FixMonitoringAttributes.FIX_ENGINE_ID.getKey(), "engine-1")
                .functionCounter().count()).isEqualTo(2048);
        assertThat(meterRegistry.find("ha.role").gauge().getId().getTags())
                .containsExactly(io.micrometer.core.instrument.Tag.of(FixMonitoringAttributes.FIX_ENGINE_ID.getKey(), "engine-1"));
        assertThat(meterRegistry.find("ha.sync.unacknowledged").tag("reason", "timed_out").counter().count()).isEqualTo(1);
        assertThat(engine.getMeterDescriptors()).extracting(FixMeterDescriptor::getName, FixMeterDescriptor::isCustom)
                .containsExactlyInAnyOrder(tuple("ha.log.written", false), tuple("ha.role", false),
                        tuple("ha.sync.unacknowledged", false));

        monitoringManager.stop(Deadline.unlimited());

        assertThat(meterRegistry.find("ha.log.written").meters()).isEmpty();
        assertThat(meterRegistry.find("ha.role").meters()).isEmpty();
    }

    @Test
    void metersWhoseTagsReadTheSameRunTogetherAreDistinct() {
        monitoringManager.start();
        FixEngineMonitoringContext engine = monitoringManager.engineContext("engine-1");

        engine.getCounter("split", "Split tags", Map.of("a", "bc")).increment();
        engine.getCounter("split", "Split tags", Map.of("ab", "c")).increment(2);

        assertThat(meterRegistry.find("split").tag("a", "bc").counter().count()).isEqualTo(1);
        assertThat(meterRegistry.find("split").tag("ab", "c").counter().count()).isEqualTo(2);
    }

    @Test
    void engineMetersAreRefusedBeforeStart() {
        assertThatThrownBy(() -> monitoringManager.engineContext("engine-1")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aSessionsPulledCounterReadsItsSupplier() {
        monitoringManager.start();
        FixSessionsMonitoringContext context = monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of())
                .orElseThrow().getPluginContext().orElseThrow();
        AtomicLong fills = new AtomicLong(5);

        context.getCounter("orders.filled", "Fills", Map.of(), fills::get).increment();

        assertThat(meterRegistry.find("orders.filled").tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .functionCounter().count()).isEqualTo(5);
    }

    @Test
    void aPushedGaugeReadsWhatTheApplicationSetsAndAdds() {
        monitoringManager.start();
        FixSessionsMonitoringContext context = monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of())
                .orElseThrow().getPluginContext().orElseThrow();

        org.lolaf.staffix.api.monitoring.Gauge inFlight = context.getGauge("orders.in.flight", "Orders sent, not yet acknowledged", Map.of("venue", "xpar"));
        inFlight.set(3);
        inFlight.add(2);
        context.getGauge("orders.in.flight", "Orders sent, not yet acknowledged", Map.of("venue", "xpar")).add(-1);

        assertThat(meterRegistry.find("orders.in.flight").tag("venue", "xpar")
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName()).gauge().value()).isEqualTo(4);
        assertThat(context.getMeterDescriptors()).filteredOn(FixMeterDescriptor::isCustom).singleElement().satisfies(gauge -> {
            assertThat(gauge.getType()).isEqualTo(FixMeterDescriptor.Type.GAUGE);
            assertThat(gauge.getTagKeys()).containsExactly("venue");
        });
    }

    @Test
    void aPulledGaugeReadsItsSupplierAndIgnoresSets() {
        monitoringManager.start();
        FixSessionsMonitoringContext context = monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of())
                .orElseThrow().getPluginContext().orElseThrow();
        AtomicInteger pending = new AtomicInteger(7);

        org.lolaf.staffix.api.monitoring.Gauge gauge = context.getGauge("quotes.pending", "Quotes pending", Map.of(), pending::get);
        gauge.set(100);
        pending.set(9);

        assertThat(meterRegistry.find("quotes.pending").gauge().value()).isEqualTo(9);
    }

    @Test
    void gaugesGoWithTheirSession() {
        monitoringManager.start();
        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener = monitoringManager
                .onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        listener.getPluginContext().orElseThrow().getGauge("orders.in.flight", "Orders in flight", Map.of()).set(1);

        listener.onSessionDestroyed("fix-instance-1", fixSessionId);

        assertThat(meterRegistry.find("orders.in.flight").gauge()).isNull();
    }

    @Test
    void describesNoCustomTimerBeforeTheApplicationAsksForOne() {
        monitoringManager.start();

        assertThat(monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of())
                .orElseThrow().getPluginContext().orElseThrow().getMeterDescriptors()).noneMatch(FixMeterDescriptor::isCustom);
    }

    @Test
    void testGetTimer_shouldReuseSameTimerForSameIdAndTags() {
        // Given
        monitoringManager.start();

        // When
        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener = monitoringManager
                .onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        org.lolaf.staffix.api.monitoring.Timer timer1 = listener.getPluginContext().orElseThrow().getTimer(
                "timer1", "Timer 1", Map.of("tag1", "value1"));

        org.lolaf.staffix.api.monitoring.Timer timer2 = listener.getPluginContext().orElseThrow().getTimer(
                "timer1", "Timer 1", Map.of("tag1", "value1"));

        // Then
        assertThat(timer1).isSameAs(timer2);
    }

    @Test
    void testGetTimer_shouldCreateDifferentTimersForDifferentTags() {
        // Given
        monitoringManager.start();

        // When
        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener = monitoringManager
                .onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        org.lolaf.staffix.api.monitoring.Timer timer1 = listener.getPluginContext().orElseThrow().getTimer(
                "timer1", "Timer 1", Map.of("tag1", "value1"));
        org.lolaf.staffix.api.monitoring.Timer timer2 = listener.getPluginContext().orElseThrow().getTimer(
                "timer1", "Timer 1", Map.of("tag1", "value2"));

        // Then
        assertThat(timer1).isNotSameAs(timer2);
    }

    @Test
    void testCustomTimer_with_custom_settings() {
        // Given
        monitoringManager.start();

        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener = monitoringManager
                .onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        org.lolaf.staffix.api.monitoring.Timer timerWithNoHistogramSettings = listener.getPluginContext().orElseThrow().getTimer(
                "timer.with.no.histogram", "Test timer", Map.of());

        org.lolaf.staffix.api.monitoring.Timer timer = listener.getPluginContext().orElseThrow().getTimer(
                "timer.normal", "Test timer", Map.of());

        // When
        timerWithNoHistogramSettings.start();
        timer.start();
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));// Simulate some work
        timer.stop();
        timerWithNoHistogramSettings.stop();

        // Then
        Timer micrometerTimerWithNoHistograms = meterRegistry.find("timer.with.no.histogram").timer();
        assertThat(micrometerTimerWithNoHistograms).isNotNull();
        assertThat(micrometerTimerWithNoHistograms.takeSnapshot().percentileValues()).isEmpty();

        Timer micrometerTimer = meterRegistry.find("timer.normal").timer();
        assertThat(micrometerTimer).isNotNull();
        assertThat(micrometerTimer.takeSnapshot().percentileValues()).isNotEmpty();

    }

    @Test
    void testCustomTimer_startAndStop_shouldRecordDuration() {
        // Given
        monitoringManager.start();

        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener = monitoringManager
                .onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        org.lolaf.staffix.api.monitoring.Timer timer = listener.getPluginContext().orElseThrow().getTimer(
                "test.timer", "Test timer", Map.of());

        // When
        timer.start();
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));// Simulate some work
        timer.stop();

        // Then
        Timer micrometerTimer = meterRegistry.find("test.timer").timer();
        assertThat(micrometerTimer).isNotNull();
        assertThat(micrometerTimer.count()).isEqualTo(1);
        assertThat(micrometerTimer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThan(9);
    }

    @Test
    void testCustomTimer_record_shouldRecordSpecifiedDuration() {
        // Given
        monitoringManager.start();

        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener = monitoringManager
                .onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        org.lolaf.staffix.api.monitoring.Timer timer = listener.getPluginContext().orElseThrow().getTimer(
                "test.timer", "Test timer", Map.of());

        // When
        timer.record(100, TimeUnit.MILLISECONDS);

        // Then
        Timer micrometerTimer = meterRegistry.find("test.timer")
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer();
        assertThat(micrometerTimer).isNotNull();
        assertThat(micrometerTimer.count()).isEqualTo(1);
        assertThat(micrometerTimer.totalTime(TimeUnit.MILLISECONDS))
                .isGreaterThanOrEqualTo(99.0)
                .isLessThan(101.0);
    }

    /**
     * Read from the session at each export: a session crossing its window changes status with no event to push.
     */
    @Test
    void testLogonStatusGauge_followsTheSessionStatus() {
        monitoringManager.start();
        monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        Gauge gauge = meterRegistry.find(SESSION_LOGON_STATUS)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .gauge();

        for (FixSessionStatus status : FixSessionStatus.values()) {
            when(fixSession.getStatus()).thenReturn(status);

            assertThat(gauge.value()).as(status.name()).isEqualTo(status.getCode());
        }
    }

    @Test
    void testLogonStatusGauge_codesAreTheOnesDocumented() {
        assertThat(FixSessionStatus.values())
                .extracting(FixSessionStatus::getCode)
                .containsExactly(1, 3, 2, 0);
    }

    @Test
    void testFixEventsListener_onMessageReceived_shouldRecordLatency() {
        // Given
        monitoringManager.start();
        MessageType messageType = getMessageType("A");

        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(messageType), List.of()).orElseThrow();

        // When
        long receiveTime = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(50);
        listener.onMessageReceived(messageType, 100, receiveTime, null, System.nanoTime());

        // Then
        Timer timer = meterRegistry.find(MESSAGES_READ_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThan(0);
    }

    @Test
    void testFixEventsListener_onMessageSent_shouldRecordLatency() {
        // Given
        monitoringManager.start();
        MessageType messageType = getMessageType("D");

        FixSessionPlugin listener =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(messageType), List.of()).orElseThrow();

        // When
        long sendTime = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(30);
        listener.onMessageSent(messageType, 150, sendTime, null, System.nanoTime());

        // Then
        Timer timer = meterRegistry.find(MESSAGES_WRITE_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThan(0);
    }

    @Test
    void testFixEventsListener_onMessageReceivedWithUnknownType_shouldHandleGracefully() {
        // Given
        monitoringManager.start();
        MessageType knownType = getMessageType("A");
        MessageType unknownType = getMessageType("Z");

        FixSessionPlugin listener =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(knownType), List.of()).orElseThrow();

        // When - receive message with unknown type (should not throw exception)
        long receiveTime = System.nanoTime();
        listener.onMessageReceived(unknownType, 100, receiveTime, null, System.nanoTime());

        // Then - no timer should be created for unknown type
        Timer timer = meterRegistry.find(MESSAGES_READ_LATENCY)
                .tag(FixMonitoringAttributes.FIX_MESSAGE_TYPE.getKey(), knownType.code())
                .timer();
        assertThat(timer).isNotNull();

        timer = meterRegistry.find(MESSAGES_READ_LATENCY)
                .tag(FixMonitoringAttributes.FIX_MESSAGE_TYPE.getKey(), unknownType.code())
                .timer();
        assertThat(timer).isNull();
    }

    @Test
    void testOnSessionDestroyed_shouldCleanupCustomTimers() {
        // Given
        monitoringManager.start();

        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener =
                monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();

        listener.getPluginContext().orElseThrow().getTimer(
                "custom.timer", "Custom timer", Map.of());

        // Verify timer exists
        assertThat(meterRegistry.find("custom.timer")
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNotNull();

        // When
        listener.onSessionDestroyed("fix-instance-1", fixSessionId);

        // Then - custom timer should be removed
        assertThat(meterRegistry.find("custom.timer")
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNull();
    }

    @Test
    void testMultipleSessions_shouldMaintainSeparateMetrics() {
        // Given
        monitoringManager.start();

        FixSession fixSession2 = mock(FixSession.class);
        FixSessionId fixSessionId2 = FixSessionId.of("test2", FixRegularVersion.VERSION_44, "TEST_SENDER2", "TEST_TARGET2");
        when(fixSession2.getFixSessionId()).thenReturn(fixSessionId2);
        when(fixSession.getStatus()).thenReturn(FixSessionStatus.LOGGED_IN);
        when(fixSession2.getStatus()).thenReturn(FixSessionStatus.LOGGED_OUT_BY_OPERATOR);
        MessageType messageType = getMessageType("A");

        // When
        monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(messageType), List.of()).orElseThrow();
        monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession2, List.of(messageType), List.of()).orElseThrow();

        // Then
        Gauge gauge1 = meterRegistry.find(SESSION_LOGON_STATUS)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .gauge();
        Gauge gauge2 = meterRegistry.find(SESSION_LOGON_STATUS)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId2.getName())
                .gauge();

        assertThat(gauge1.value()).isEqualTo(1.0);
        assertThat(gauge2.value()).isEqualTo(3.0);
    }

    @Test
    void testCustomTimerSettings_shouldApplyToSpecificTimer() {
        // Given
        MicrometerMonitoringManagerSettings.TimerSettings customSettings =
                MicrometerMonitoringManagerSettings.TimerSettings.builder()
                        .publishPercentileHistogram(false)
                        .histogramsPercentiles(List.of(0.99))
                        .minExpectedValue(Duration.ofNanos(100))
                        .maxExpectedValue(Duration.ofMillis(10))
                        .build();

        MicrometerMonitoringManagerSettings settings = MicrometerMonitoringManagerSettings.builder()
                .instanceId("test-instance")
                .meterRegistry(ObjectRef.of("registry", MeterRegistry.class))
                .timerSetting("special.timer", customSettings)
                .build();

        MicrometerMonitoringManager customManager = createManager(settings);
        customManager.start();

        // When
        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener =
                customManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();
        listener.getPluginContext().orElseThrow().getTimer("special.timer", "Special timer", Map.of());

        // Then
        Timer timer = meterRegistry.find("special.timer")
                .timer();
        assertThat(timer).isNotNull();

        customManager.stop(Deadline.unlimited());
    }

    @Test
    void testReadLatencyDisabled_shouldNotRegisterReadTimers() {
        // Given
        MicrometerMonitoringManager manager = createManager(settings.toBuilder()
                .readLatencyEnabled(false)
                .build());
        manager.start();
        MessageType messageType = getMessageType("A");

        // When
        manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(messageType), List.of());

        // Then
        assertThat(meterRegistry.find(MESSAGES_READ_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNull();
        // Write timer should still be registered (enabled by default)
        assertThat(meterRegistry.find(MESSAGES_WRITE_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNotNull();

        manager.stop(Deadline.unlimited());
    }

    @Test
    void testWriteLatencyDisabled_shouldNotRegisterWriteTimers() {
        // Given
        MicrometerMonitoringManager manager = createManager(settings.toBuilder()
                .writeLatencyEnabled(false)
                .build());
        manager.start();
        MessageType messageType = getMessageType("D");

        // When
        manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(messageType), List.of());

        // Then
        assertThat(meterRegistry.find(MESSAGES_WRITE_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNull();
        // Read timer should still be registered (enabled by default)
        assertThat(meterRegistry.find(MESSAGES_READ_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNotNull();

        manager.stop(Deadline.unlimited());
    }

    @Test
    void testDecodingLatencyDisabledByDefault_shouldNotRegisterDecodingTimers() {
        // Given - default settings (decodingLatencyEnabled = false)
        monitoringManager.start();
        MessageType messageType = getMessageType("A");

        // When
        monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(messageType), List.of());

        // Then
        assertThat(meterRegistry.find(MESSAGES_DECODING_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNull();
    }

    @Test
    void testEncodingLatencyDisabledByDefault_shouldNotRegisterEncodingTimers() {
        // Given - default settings (encodingLatencyEnabled = false)
        monitoringManager.start();
        MessageType messageType = getMessageType("D");

        // When
        monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(messageType), List.of());

        // Then
        assertThat(meterRegistry.find(MESSAGES_ENCODING_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNull();
    }

    @Test
    void testDecodingLatencyEnabled_shouldRecordDecodingLatency() {
        // Given
        MicrometerMonitoringManager manager = createManager(settings.toBuilder()
                .decodingLatencyEnabled(true)
                .build());
        manager.start();
        MessageType messageType = getMessageType("A");

        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener =
                manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(messageType), List.of()).orElseThrow();

        // When
        long receiveTime = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(50);
        listener.onMessageDecodingFinished(messageType, receiveTime, null, System.nanoTime());

        // Then
        Timer timer = meterRegistry.find(MESSAGES_DECODING_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(50);

        manager.stop(Deadline.unlimited());
    }

    @Test
    void testEncodingLatencyEnabled_shouldRecordEncodingLatency() {
        // Given
        MicrometerMonitoringManager manager = createManager(settings.toBuilder()
                .encodingLatencyEnabled(true)
                .build());
        manager.start();
        MessageType messageType = getMessageType("D");

        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener =
                manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(messageType), List.of()).orElseThrow();

        // When
        long encodingTime = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(30);
        listener.onMessageEncodingFinished(messageType, encodingTime, null, System.nanoTime());

        // Then
        Timer timer = meterRegistry.find(MESSAGES_ENCODING_LATENCY)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(30);

        manager.stop(Deadline.unlimited());
    }

    @Test
    void usesOnlyTheCallbacksOfTheTimersThatAreOn() {
        assertThat(timedCallbacksUsed(settings))
                .containsExactly(PluginCallback.MESSAGE_RECEIVED, PluginCallback.MESSAGE_SENT);
        assertThat(timedCallbacksUsed(settings.toBuilder().readLatencyEnabled(false).decodingLatencyEnabled(true).build()))
                .containsExactly(PluginCallback.MESSAGE_DECODING_FINISHED, PluginCallback.MESSAGE_SENT);
        assertThat(timedCallbacksUsed(settings.toBuilder().writeLatencyEnabled(false).encodingLatencyEnabled(true).build()))
                .containsExactly(PluginCallback.MESSAGE_RECEIVED, PluginCallback.MESSAGE_ENCODING_FINISHED);
    }

    private List<PluginCallback> timedCallbacksUsed(MicrometerMonitoringManagerSettings managerSettings) {
        MicrometerMonitoringManager manager = createManager(managerSettings);
        manager.start();
        FixSessionPlugin<?, Void> plugin = manager.onSessionCreated("engine-1", "fix-instance-1", fixSession,
                List.of(getMessageType("D")), List.of()).orElseThrow();
        return Stream.of(PluginCallback.MESSAGE_DECODING_FINISHED, PluginCallback.MESSAGE_RECEIVED,
                        PluginCallback.MESSAGE_ENCODING_FINISHED, PluginCallback.MESSAGE_SENT)
                .filter(plugin::isUsing)
                .collect(Collectors.toList());
    }

    @Test
    void timesTheDecodingAloneWhenOnlyItIsEnabled() {
        MicrometerMonitoringManager manager = createManager(settings.toBuilder().decodingLatencyEnabled(true).build());
        manager.start();
        MessageType newOrder = getMessageType("D");
        FixSessionPlugin<?, Void> plugin =
                manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(newOrder), List.of()).orElseThrow();

        plugin.onMessageDecodingFinished(newOrder, System.nanoTime(), UTCTime.of(0), System.nanoTime());
        plugin.onMessageEncodingFinished(newOrder, System.nanoTime(), null, System.nanoTime());

        assertThat(meterRegistry.find(MESSAGES_DECODING_LATENCY).timer().count()).isEqualTo(1);
        assertThat(meterRegistry.find(MESSAGES_ENCODING_LATENCY).timer()).isNull();
    }

    @Test
    void recordsNothingWhenReadAndWriteLatenciesAreDisabled() {
        MicrometerMonitoringManager manager = createManager(settings.toBuilder()
                .readLatencyEnabled(false)
                .writeLatencyEnabled(false)
                .build());
        manager.start();
        MessageType newOrder = getMessageType("D");
        FixSessionPlugin<?, Void> plugin =
                manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(newOrder), List.of(newOrder)).orElseThrow();

        plugin.onMessageReceived(newOrder, 10, System.nanoTime(), UTCTime.of(0), System.nanoTime());
        plugin.onMessageSent(newOrder, 10, System.nanoTime(), UTCTime.of(0), System.nanoTime());

        assertThat(meterRegistry.getMeters()).noneMatch(Timer.class::isInstance);
    }

    @Test
    void testRttAndClockOffsetDisabledByDefault_shouldNotRegisterInstruments() {
        monitoringManager.start();

        monitoringManager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of());

        assertThat(meterRegistry.find(SESSION_RTT)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNull();
        assertThat(meterRegistry.find(SESSION_CLOCK_OFFSET)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .gauge()).isNull();
    }

    @Test
    void testOnRttMeasurement_shouldRecordRttAndSignedClockOffset() {

        MicrometerMonitoringManager manager = createManager(settings.toBuilder()
                .rttLatencyEnabled(true)
                .clockOffsetEnabled(true)
                .build());
        manager.start();

        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener =
                manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();

        Duration rtt = Duration.ofMillis(7);
        // Negative offset must be visible on the Gauge — DistributionSummary would silently drop it.
        Duration clockOffset = Duration.ofMillis(-3);
        listener.onRttMeasurement(new RttMeasurement(rtt, clockOffset, UTCTime.of(1_700_000_000_000_000_000L)));

        Timer rttTimer = meterRegistry.find(SESSION_RTT)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer();
        assertThat(rttTimer).isNotNull();
        assertThat(rttTimer.count()).isEqualTo(1);
        assertThat(rttTimer.totalTime(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(7.0);

        Gauge offsetGauge = meterRegistry.find(SESSION_CLOCK_OFFSET)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .gauge();
        assertThat(offsetGauge).isNotNull();
        assertThat(offsetGauge.value()).isEqualTo((double) clockOffset.toNanos());

        // A subsequent measurement should overwrite the gauge with the latest value.
        listener.onRttMeasurement(new RttMeasurement(rtt, Duration.ofMillis(5),
                UTCTime.of(1_700_000_000_000_000_000L)));
        assertThat(offsetGauge.value()).isEqualTo((double) Duration.ofMillis(5).toNanos());

        manager.stop(Deadline.unlimited());
    }

    @Test
    void testOnSessionDestroyed_shouldCleanupRttInstruments() {
        MicrometerMonitoringManager manager = createManager(settings.toBuilder()
                .rttLatencyEnabled(true)
                .clockOffsetEnabled(true)
                .build());
        manager.start();

        FixSessionPlugin<FixSessionsMonitoringContext, Void> listener =
                manager.onSessionCreated("engine-1", "fix-instance-1", fixSession, List.of(), List.of()).orElseThrow();

        assertThat(meterRegistry.find(SESSION_RTT)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNotNull();
        assertThat(meterRegistry.find(SESSION_CLOCK_OFFSET)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .gauge()).isNotNull();

        listener.onSessionDestroyed("fix-instance-1", fixSessionId);

        assertThat(meterRegistry.find(SESSION_RTT)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .timer()).isNull();
        assertThat(meterRegistry.find(SESSION_CLOCK_OFFSET)
                .tag(FixMonitoringAttributes.FIX_SESSION_NAME.getKey(), fixSessionId.getName())
                .gauge()).isNull();

        manager.stop(Deadline.unlimited());
    }

    private MessageType getMessageType(String code) {
        final int index = msgTypeIndex++;
        return new MessageType() {
            @Override
            public String code() {
                return code;
            }

            @Override
            public boolean isAdmin() {
                return false;
            }

            @Override
            public boolean isStorable() {
                return true;
            }

            @Override
            public byte[] serialized() {
                return new byte[0];
            }

            @Override
            public int getAsInt() {
                return index;
            }

            @Override
            public int codeHash() {
                return Hashing.hash(code);
            }
        };
    }

    @Test
    void timersAreRefusedWithEverythingWrongInThem() {
        MicrometerMonitoringManagerSettings refused = MicrometerMonitoringManagerSettings.builder()
                .defaultTimersSettings(MicrometerMonitoringManagerSettings.TimerSettings.builder().minExpectedValue(Duration.ofSeconds(1)).build())
                .rttTimerSettings(MicrometerMonitoringManagerSettings.TimerSettings.builder().histogramsPercentiles(List.of(0.5, 95d)).build())
                .builtInTimerSetting("D", MicrometerMonitoringManagerSettings.TimerSettings.builder().serviceLevelObjective(Duration.ZERO).build())
                .timerSetting("risk", MicrometerMonitoringManagerSettings.TimerSettings.builder().distributionStatisticExpiry(Duration.ofMillis(2)).build())
                .build();

        assertThat(SettingsChecker.violations(refused)).containsExactly(
                "defaultTimersSettings.minExpectedValue must not be above maxExpectedValue",
                "rttTimerSettings.histogramsPercentiles must be between 0 and 1, such as 0.95 for the 95th",
                "builtInTimerSettings.D.serviceLevelObjectives must be positive",
                "timerSettings.risk.distributionStatisticExpiry must be at least one millisecond per distributionStatisticBufferLength");
        assertThat(SettingsChecker.violations(MicrometerMonitoringManagerSettings.builder().build())).isEmpty();
    }
}
