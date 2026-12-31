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
package org.lolaf.staffix.settings.constraints;

import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.Singular;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.Component;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.metadata.HttpUrl;
import org.lolaf.staffix.api.metadata.Max;
import org.lolaf.staffix.api.metadata.Min;
import org.lolaf.staffix.api.metadata.MultipleOf;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.NotEmpty;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.metadata.OneOf;
import org.lolaf.staffix.api.metadata.Pattern;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.api.metadata.PowerOfTwo;
import org.lolaf.staffix.api.metadata.Secret;
import org.lolaf.staffix.api.metadata.WritableDirectory;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

class TestSettingsChecker {

    @Test
    void validSettingsBreakNothing() {
        assertThat(SettingsChecker.violations(valid().build())).isEmpty();
    }

    @Test
    void everyViolationIsNamedByItsPath() {
        Outer settings = valid().timeout(Duration.ZERO)
                .nested(Inner.builder().build())
                .element(Inner.builder().name("a").build()).element(Inner.builder().name(" ").build())
                .entry("key", Inner.builder().build())
                .build();

        assertThat(SettingsChecker.violations(settings)).containsExactlyInAnyOrder(
                "timeout must be positive, got PT0S",
                "nested.name must be set",
                "elements[1].name must be set, got ' '",
                "entries.key.name must be set");
    }

    @Test
    void aSettingThatMustBeSetIsRefusedWithoutAValue() {
        assertThat(SettingsChecker.violations(valid().timeout(null).build())).containsExactly("timeout must be set");
    }

    @Test
    void anOptionalSettingIsOnlyCheckedWhenSet() {
        assertThat(SettingsChecker.violations(valid().size(null).build())).isEmpty();
        assertThat(SettingsChecker.violations(valid().size(-1).build())).containsExactly("size must be positive, got -1");
    }

    @Test
    void aSecretIsNotShown() {
        assertThat(SettingsChecker.violations(valid().password(" ").build())).containsExactly("password must be set");
        assertThat(SettingsChecker.violations(bounded().token("not a token").build())).containsExactly("token must match \\w+");
    }

    private static Bounded.BoundedBuilder bounded() {
        return Bounded.builder().threads(1).queueSize(2).ratio(0.5).directory("data").url(URI.create("http://localhost"));
    }

    private static Arguments refused(UnaryOperator<Bounded.BoundedBuilder> change, String violation) {
        return Arguments.of(change.apply(bounded()).build(), violation);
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
                refused(b -> b.blockSize(36), "blockSize must be a multiple of 8, got 36"),
                refused(b -> b.unit(TimeUnit.DAYS), "unit must be one of SECONDS, MINUTES, got DAYS"),
                refused(b -> b.directory(" "), "directory must be set, got ' '"),
                refused(b -> b.directory(null), "directory must be set"),
                refused(b -> b.tablePrefix("a;b"), "tablePrefix must match \\w*, got 'a;b'"),
                refused(b -> b.endpoint("localhost:4318"), "endpoint must be an http or https URL, got 'localhost:4318'"),
                refused(b -> b.endpoint("http:/localhost"), "endpoint must be an http or https URL, got 'http:/localhost'"),
                refused(b -> b.endpoint("http://["), "endpoint must be an http or https URL, got 'http://['"),
                refused(b -> b.url(URI.create("ftp://localhost")), "urls[1] must be an http or https URL, got ftp://localhost"),
                refused(Bounded.BoundedBuilder::clearUrls, "urls must hold at least one element, got []"));
    }

    @ParameterizedTest
    @MethodSource
    void refusedSettings(Bounded settings, String violation) {
        assertThat(SettingsChecker.violations(settings)).containsExactly(violation);
    }

    @Test
    void aValueOnItsBoundIsAccepted() {
        assertThat(SettingsChecker.violations(bounded().port(65535).delay(Duration.ZERO).tablePrefix("").build())).isEmpty();
        assertThat(SettingsChecker.violations(bounded().port(0).build())).isEmpty();
        assertThat(SettingsChecker.violations(bounded().endpoint("https://collector_1:4318/otlp").build())).isEmpty();
        assertThat(SettingsChecker.violations(bounded().blockSize(64).unit(TimeUnit.MINUTES).build())).isEmpty();
    }

    @Test
    void aDirectoryThatCanBeWrittenToOrCreatedIsAcceptedWithoutBeingCreated(@TempDir Path directory) {
        assertThat(SettingsChecker.violations(bounded().directory(directory.toString()).build())).isEmpty();
        assertThat(SettingsChecker.violations(bounded().directory(directory.resolve("fix/store").toString()).build())).isEmpty();

        assertThat(directory).isEmptyDirectory();
    }

    @Test
    void aFileIsRefusedAsADirectoryAndAsItsParent(@TempDir Path directory) throws IOException {
        Path file = Files.createFile(directory.resolve("file"));

        assertDirectoryRefused(file);
        assertDirectoryRefused(file.resolve("store"));
    }

    @Test
    void aReadOnlyDirectoryIsRefusedAsADirectoryAndAsItsParent(@TempDir Path directory) {
        assertThat(directory.toFile().setWritable(false)).isTrue();
        try {
            assumeThat(Files.isWritable(directory)).as("root writes anywhere").isFalse();

            assertDirectoryRefused(directory);
            assertDirectoryRefused(directory.resolve("store"));
        } finally {
            assertThat(directory.toFile().setWritable(true)).isTrue();
        }
    }

    private static void assertDirectoryRefused(Path directory) {
        assertThat(SettingsChecker.violations(bounded().directory(directory.toString()).build()))
                .containsExactly("directory must be a directory that can be written to or created, got '" + directory + "'");
    }

    @Test
    void aValueFromAPlaceholderIsNamedByIt() {
        Outer settings = valid().timeout(Duration.ZERO).size(-1)
                .element(Inner.builder().name("a").build()).element(Inner.builder().name(" ").build())
                .build();

        assertThat(SettingsChecker.violations(settings, Map.of("/timeout", "${env:TIMEOUT}", "/size", "${env:SIZE:-1}",
                "/elements/1/name", "${NAME}"))).containsExactlyInAnyOrder(
                "timeout must be positive, got the value of ${env:TIMEOUT}, not shown as it may be a secret",
                "size must be positive, got the value of a placeholder, not shown as it may be a secret",
                "elements[1].name must be set, got the value of ${NAME}, not shown as it may be a secret");
    }

    @Test
    void anObjectNamedByAPlaceholderIsRefusedWithoutItsName() {
        NamingSettings settings = new NamingSettings(ObjectRef.of("hunter2", String.class), null, null);

        assertThat(SettingsChecker.unusableObjects(settings, Map.of("/ref", "${env:NAME}"), ObjectRegistry.of(Map.of("text", ""))))
                .containsExactly("ref: the value of ${env:NAME} is not an object it can name, which are [text]");
    }

    @Test
    void whatComponentsRefuseThemselvesIsNamedByItsPath() {
        RangeSettings settings = range(5, 1).delegate(range(3, 2).build()).build();

        assertThat(SettingsChecker.violations(settings)).containsExactly(
                "delegate.from must not be after to", "from must not be after to");
        assertThat(SettingsChecker.violations(range(1, 5).build())).isEmpty();
    }

    @Test
    void theComponentsAStoreDeclaresAreLeftToTheirOwnCheck() {
        assertThat(SettingsChecker.violations(StoreSettings.builder().components(List.of(RangeSettings.builder().build())).build()))
                .containsExactly("directory must be set");
    }

    @Test
    void aComponentIsOnlyAskedOnceNoConstraintIsBrokenInIt() {
        RangeSettings brokenDelegate = range(5, 1).delegate(range(3, 2).to(null).build()).build();
        RangeSettings brokenWrapper = range(5, 1).to(null).delegate(range(3, 2).build()).build();

        assertThat(SettingsChecker.violations(brokenDelegate)).containsExactly("delegate.to must be set");
        assertThat(SettingsChecker.violations(brokenWrapper)).containsExactly(
                "to must be set", "delegate.from must not be after to");
    }

    private static RangeSettings.RangeSettingsBuilder range(int from, int to) {
        return RangeSettings.builder().from(from).to(to);
    }

    private static Outer.OuterBuilder valid() {
        return Outer.builder().timeout(Duration.ofSeconds(1)).password("secret");
    }

    @Test
    void anObjectIsUsableByTheNearestComponentAroundTheSettingNamingIt() {
        ObjectRef<String> ref = ObjectRef.of("text", String.class);
        NamingSettings settings = new NamingSettings(ref, new Part(ref), new OtherSettings(ref));

        assertThat(SettingsChecker.unusableObjects(settings, Map.of(), ObjectRegistry.of(Map.of("text", "")))).isEmpty();
        assertThat(SettingsChecker.unusableObjects(settings, Map.of(), ObjectRegistry.ofRefs(Map.of(ref.forComponents(NamingSettings.class), ""))))
                .as("a kind of component").isEmpty();
        assertThat(SettingsChecker.unusableObjects(settings, Map.of(), ObjectRegistry.ofRefs(Map.of(ref.forComponents(OtherSettings.class), "",
                ObjectRef.of("usable", String.class), "", ObjectRef.of("number", Integer.class), 1)))).containsExactly(
                "ref: 'text' is registered for OtherSettings, not for NamingSettings, which can name [usable]",
                "part.ref: 'text' is registered for OtherSettings, not for NamingSettings, which can name [usable]");
    }

    @Test
    void anObjectThatIsMissingOrOfAnotherTypeIsNotUsable() {
        NamingSettings settings = new NamingSettings(ObjectRef.of("text", String.class), null, new OtherSettings(ObjectRef.of("number", String.class)));

        assertThat(SettingsChecker.unusableObjects(settings, Map.of(), ObjectRegistry.of(Map.of("number", 1)))).containsExactly(
                "ref: No object is registered as 'text', the String ones are []",
                "delegate.ref: 'number' is a java.lang.Integer, not a java.lang.String");
    }

    @Test
    void anObjectInAListIsNamedByItsIndex() {
        Bounded settings = bounded().ref(ObjectRef.of("text", String.class)).ref(ObjectRef.of("unknown", String.class)).build();

        assertThat(SettingsChecker.unusableObjects(settings, Map.of(), ObjectRegistry.of(Map.of("text", "")))).containsExactly(
                "refs[1]: No object is registered as 'unknown', the String ones are [text]");
    }

    @Builder
    static final class Bounded {

        @Positive
        private final int threads;
        @Positive
        private final double ratio;
        @Positive
        private final Duration interval;
        @PositiveOrZero
        private final Duration delay;
        @PositiveOrZero
        @Max(65535)
        private final int port;
        @Min(2)
        @PowerOfTwo
        private final int queueSize;
        @MultipleOf(8)
        private final int blockSize;
        @OneOf({"SECONDS", "MINUTES"})
        private final TimeUnit unit;
        @NotBlank
        @WritableDirectory
        private final String directory;
        @HttpUrl
        private final String endpoint;
        @Pattern(regexp = "\\w*")
        private final String tablePrefix;
        @Secret
        @Pattern(regexp = "\\w+")
        private final String token;
        @NotEmpty
        @HttpUrl
        @Singular
        private final List<URI> urls;
        @Singular
        private final List<ObjectRef<String>> refs;
    }

    @Builder
    static final class Outer {

        @NotNull
        @Positive
        private final Duration timeout;
        @Positive
        private final Integer size;
        @Secret
        @NotBlank
        private final String password;
        private final Inner nested;
        @Singular
        private final List<Inner> elements;
        @Singular
        private final Map<String, Inner> entries;
    }

    @Builder
    static final class Inner {

        @NotBlank
        private final String name;
    }

    @Builder
    static final class RangeSettings implements ComponentSettings<Component> {

        @NotNull
        private final Integer from;
        @NotNull
        private final Integer to;
        private final RangeSettings delegate;

        @Override
        public String getInstanceId() {
            return DEFAULT_INSTANCE_ID;
        }

        @Override
        public List<String> validate() {
            return from > to ? List.of("from must not be after to") : List.of();
        }
    }

    @Builder
    static final class StoreSettings implements ComponentsStoreSettings {

        @NotBlank
        private final String directory;
        private final List<ComponentSettings<?>> components;

        @Override
        public String getInstanceId() {
            return DEFAULT_INSTANCE_ID;
        }
    }

    @RequiredArgsConstructor
    private static class NamingSettings implements ComponentSettings<Component> {

        private final ObjectRef<String> ref;
        private final Part part;
        private final NamingSettings delegate;

        @Override
        public String getInstanceId() {
            return DEFAULT_INSTANCE_ID;
        }

        @Override
        public Component instance(ObjectRegistry objects) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class OtherSettings extends NamingSettings {

        private OtherSettings(ObjectRef<String> ref) {
            super(ref, null, null);
        }
    }

    @Builder
    static final class Part {

        private final ObjectRef<String> ref;
    }
}
