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

import lombok.Builder;
import lombok.Singular;
import lombok.Value;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.metadata.Max;
import org.lolaf.staffix.api.metadata.Min;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.NotEmpty;
import org.lolaf.staffix.api.metadata.Pattern;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.api.metadata.PowerOfTwo;
import org.lolaf.staffix.api.metadata.Secret;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestComponentsSettingsValidator {

    private static final ObjectRegistry OBJECTS = ObjectRegistry.of(Map.of("clock", Clock.systemUTC()));

    private static BoundedSettings.BoundedSettingsBuilder valid() {
        return BoundedSettings.builder().threads(1).queueSize(2).ratio(0.5).directory("data").url("http://localhost");
    }

    private static Arguments refused(UnaryOperator<BoundedSettings.BoundedSettingsBuilder> change, String message) {
        return Arguments.of(change.apply(valid()).build(), message);
    }

    static Stream<Arguments> refusedSettings() {
        return Stream.of(
                refused(b -> b.threads(0), "threads must be positive, got 0"),
                refused(b -> b.ratio(-0.1), "ratio must be positive, got -0.1"),
                refused(b -> b.interval(Duration.ZERO), "interval must be positive, got PT0S"),
                refused(b -> b.delay(Duration.ofMillis(-1)), "delay must not be negative, got PT-0.001S"),
                refused(b -> b.port(-1), "port must not be negative, got -1"),
                refused(b -> b.port(65536), "port must be at most 65535, got 65536"),
                refused(b -> b.queueSize(1), "queueSize must be at least 2, got 1"),
                refused(b -> b.queueSize(3), "queueSize must be a power of two, got 3"),
                refused(b -> b.directory(" "), "directory must be set, got ' '"),
                refused(b -> b.directory(null), "directory must be set"),
                refused(b -> b.tablePrefix("a;b"), "tablePrefix must match \\w*, got 'a;b'"),
                refused(BoundedSettings.BoundedSettingsBuilder::clearUrls, "urls must hold at least one element, got []"),
                refused(b -> b.queue(QueueSettings.builder().build()), "queue.size must be positive, got 0"),
                refused(b -> b.namedQueues(Map.of("a", QueueSettings.builder().build())), "namedQueues.a.size must be positive, got 0"),
                refused(b -> b.wrapped(BoundedSettings.builder().directory("data").url("u").queueSize(2).ratio(1).build()),
                        "wrapped.threads must be positive, got 0"));
    }

    @ParameterizedTest
    @MethodSource
    void refusedSettings(BoundedSettings settings, String message) {
        assertThatThrownBy(() -> ComponentsSettingsValidator.validate(List.of(settings), List.of(), OBJECTS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid component settings: BoundedSettings 'bounded': " + message);
    }

    @Test
    void acceptsBoundsAndUnsetSettings() {
        assertThatCode(() -> ComponentsSettingsValidator.validate(List.of(
                valid().port(65535).delay(Duration.ZERO).tablePrefix("").build(), valid().port(0).build()), List.of(), OBJECTS))
                .doesNotThrowAnyException();
    }

    @Test
    void aRefusedSecretIsNotShown() {
        assertThatThrownBy(() -> ComponentsSettingsValidator.validate(List.of(valid().token("not a token").build()), List.of(), OBJECTS))
                .hasMessage("Invalid component settings: BoundedSettings 'bounded': token must match \\w+");
    }

    @Test
    void namesEveryInvalidSettingOfEveryComponent() {
        assertThatThrownBy(() -> ComponentsSettingsValidator.validate(List.of(
                valid().threads(0).port(-1).build(), MemoryMessageStoreSettings.builder().maxEntriesInMemory(-1).build()), List.of(), OBJECTS))
                .hasMessage("Invalid component settings: BoundedSettings 'bounded': threads must be positive, got 0; "
                        + "BoundedSettings 'bounded': port must not be negative, got -1; "
                        + "MemoryMessageStoreSettings 'default': maxEntriesInMemory must not be negative, got -1");
    }

    @Test
    void acceptsRegisteredObjects() {
        ObjectRef<Clock> clock = ObjectRef.of("clock", Clock.class);

        assertThatCode(() -> ComponentsSettingsValidator.validate(List.of(
                valid().clock(clock).clocks(List.of(clock)).wrapped(valid().clock(clock).build()).build()), List.of(), OBJECTS))
                .doesNotThrowAnyException();
    }

    @Test
    void namesEveryMissingObjectNestedOnesIncluded() {
        ObjectRef<Clock> unknown = ObjectRef.of("unknown", Clock.class);
        ObjectRef<Clock> clock = ObjectRef.of("clock", Clock.class);
        BoundedSettings settings = valid().clocks(List.of(clock, unknown)).wrapped(valid().clock(unknown).build()).build();
        String missing = "No object is registered as 'unknown', the Clock ones are [clock]";

        assertThatThrownBy(() -> ComponentsSettingsValidator.validate(List.of(settings), List.of(), OBJECTS))
                .hasMessage("Invalid component settings: BoundedSettings 'bounded': wrapped.clock: " + missing
                        + "; BoundedSettings 'bounded': clocks[1]: " + missing);
    }

    @Test
    void anObjectOfAnotherTypeIsRefused() {
        assertThatThrownBy(() -> ComponentsSettingsValidator.validate(List.of(
                valid().clock(ObjectRef.of("clock", Clock.class)).build()), List.of(), ObjectRegistry.of(Map.of("clock", "noon"))))
                .hasMessageContaining("clock: 'clock' is a java.lang.String, not a java.time.Clock");
    }

    @Test
    void theEngineIsNotBuiltWithInvalidSettings() {
        FixEngineBuilder engine = FixEngineBuilder.builder()
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().maxEntriesInMemory(-1).build())
                        .build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().build())
                .build();

        assertThatThrownBy(engine::instance)
                .hasStackTraceContaining("MemoryMessageStoreSettings 'default': maxEntriesInMemory must not be negative, got -1");
    }

    @Value
    @Builder
    static class BoundedSettings implements InstanceProvider<Object> {

        @Positive
        int threads;
        @Positive
        double ratio;
        @Positive
        Duration interval;
        @PositiveOrZero
        Duration delay;
        @PositiveOrZero
        @Max(65535)
        int port;
        @Min(2)
        @PowerOfTwo
        int queueSize;
        @NotBlank
        String directory;
        @Pattern(regexp = "\\w*")
        String tablePrefix;
        @Secret
        @Pattern(regexp = "\\w+")
        String token;
        @NotEmpty
        @Singular
        List<String> urls;
        QueueSettings queue;
        Map<String, QueueSettings> namedQueues;
        BoundedSettings wrapped;
        ObjectRef<Clock> clock;
        List<ObjectRef<Clock>> clocks;

        @Override
        public String getInstanceId() {
            return "bounded";
        }

        @Override
        public Object instance(ObjectRegistry objects) {
            throw new UnsupportedOperationException();
        }
    }

    @Value
    @Builder
    static class QueueSettings {

        @Positive
        int size;
    }
}
