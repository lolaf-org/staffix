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
package org.lolaf.staffix.stores.components.file;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.github.valfirst.slf4jtest.TestLoggerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.session.ConfigValuePlaceholder;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.components.document.ComponentDocuments;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManagerSettings;
import org.lolaf.staffix.stores.loggers.slf4j.Slf4jMessagesLoggerSettings;
import org.lolaf.staffix.stores.messages.jdbc.JdbcMessageStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tracing.otlp.OtelTracingSettings;
import org.slf4j.event.Level;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestFileComponentsStore {

    private static final String PROPERTY = "staffix.test.components.store";
    private static final String STORE = "schemaVersion: 1\ntype: MemoryMessageStoreSettings\n";
    private static final String TRACING = "schemaVersion: 1\ntype: OtelTracingSettings\notlpEndpointUrl: http://collector:4318\n";

    @TempDir
    private Path directory;
    private ComponentsStore store;

    private static List<ComponentSettings<?>> load(ComponentsStore store) {
        return store.load().stream().map(ComponentDefinition::getSettings).collect(Collectors.toList());
    }

    private static ComponentDefinition<?> definition(ComponentSettings<?> settings) {
        return ComponentDefinition.of(settings);
    }

    private static List<String> warnings() {
        return TestLoggerFactory.getTestLogger(FileComponentsStore.class).getAllLoggingEvents().stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(event -> event.getFormattedMessage())
                .collect(Collectors.toList());
    }

    @BeforeEach
    void setUp() {
        store = storeOf(directory);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(PROPERTY);
        TestLoggerFactory.clearAll();
    }

    private static ComponentsStore storeOf(Path directory) {
        return FileComponentsStoreSettings.builder().directory(directory.toFile()).build().instance();
    }

    private Path write(String file, String document) throws IOException {
        return Files.writeString(directory.resolve(file), document);
    }

    private List<String> files() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).sorted().collect(Collectors.toList());
        }
    }

    private void refused(String message) {
        assertThatThrownBy(store::load).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }

    @Test
    void readsTheFilesInTheOrderOfTheirNames() throws IOException {
        write("b.yaml", STORE + "instanceId: first\n");
        write("c.yaml", "schemaVersion: 1\ntype: Slf4jMessagesLoggerSettings\n");
        write("a.yaml", STORE + "instanceId: second\n");

        List<ComponentSettings<?>> loaded = load(store);

        assertThat(loaded).extracting(ComponentSettings::getInstanceId).containsExactly("second", "first", "default");
        assertThat(loaded.get(2)).isInstanceOf(Slf4jMessagesLoggerSettings.class);
        assertThat(store.isPersistent()).isTrue();
    }

    @Test
    void keepsTheDocumentAsWrittenWithItsPlaceholders() throws IOException {
        System.setProperty(PROPERTY, "12");
        String document = "# the store of the orders\n" + STORE + "maxEntriesInMemory: ${sysprop:" + PROPERTY + "}\n";
        write("orders.yaml", document);

        ComponentDefinition<?> loaded = store.load().get(0);

        assertThat(((MemoryMessageStoreSettings) loaded.getSettings()).getMaxEntriesInMemory()).isEqualTo(12);
        assertThat(loaded.getDocument()).contains(document);
    }

    @Test
    void asksItsResolversRefreshedAtEachLoad() throws IOException {
        write("orders.yaml", STORE + "maxEntriesInMemory: ${max}\n");
        CountingResolver resolver = new CountingResolver();
        ComponentsStore resolving = FileComponentsStoreSettings.builder().directory(directory.toFile())
                .configValueResolver(resolver).build().instance();

        assertThat(resolving.getConfigValueResolvers()).containsExactly(resolver);
        assertThat(load(resolving)).extracting("maxEntriesInMemory").containsExactly(1);
        assertThat(load(resolving)).extracting("maxEntriesInMemory").containsExactly(2);
    }

    @Test
    void aFileThatCannotBeUsedIsNamedWithItsProblem() throws IOException {
        Path file = directory.resolve("orders.yaml");

        write("orders.yaml", "");
        refused(file + " has no schemaVersion");
        write("orders.yaml", "schemaVersion: 1\ntype: Unknown\n");
        refused(file + ": no component of type 'Unknown'");
        write("orders.yaml", STORE + "maxEntries: 1\n");
        refused(file + " at maxEntries: no such setting");
        write("orders.yaml", STORE + "maxEntriesInMemory: ${env:STAFFIX_TEST_NOT_SET}\n");
        refused(file.toString());
        write("orders.yaml", STORE + "instanceId: a\ninstanceId: b\n");
        refused(file + ": Duplicate field 'instanceId'");
        write("orders.yaml", STORE + "---\n" + STORE);
        refused(file + ": Trailing token");
    }

    @Test
    void aSecretIsNotShownWhenTheYamlIsWrong() throws IOException {
        Path file = write("tracing.yaml", TRACING + "headers: { Authorization: secret\n");

        assertThatThrownBy(store::load).isInstanceOf(IllegalArgumentException.class).hasNoCause()
                .hasMessageContaining(file + " is not valid YAML, at line ").hasMessageNotContaining("secret");
    }

    @Test
    void twoFilesCannotDefineTheSameComponent() throws IOException {
        Path first = write("a.yaml", STORE);
        Path second = write("b.yaml", "schemaVersion: 1\ntype: JdbcMessageStoreSettings\ndataSource: ordersDb\n");

        refused(second + " and " + first + " define the same component: messages-store 'default' (JdbcMessageStoreSettings)");
    }

    @Test
    void onlyYamlFilesAreComponents() throws IOException {
        write("README.md", "not a component");
        write("orders.yml", STORE);
        Files.createDirectory(directory.resolve("archive.yaml"));

        assertThat(store.load()).isEmpty();
        assertThat(warnings()).containsExactly("Ignored " + directory.resolve("orders.yml") + ": the file of a component ends in .yaml");
    }

    @Test
    void aMissingDirectoryIsEmptyUntilAComponentIsSaved() {
        Path missing = directory.resolve("a/b");
        ComponentsStore components = storeOf(missing);

        assertThat(components.load()).isEmpty();
        assertThat(missing).doesNotExist();
        assertThat(warnings()).containsExactly("No component loaded: there is no directory " + missing);

        components.save(definition(MemoryMessageStoreSettings.builder().build()));

        assertThat(missing.resolve("messages-store.default.yaml")).exists();
    }

    @Test
    void theDirectoryIsRequired() throws IOException {
        Path file = write("file", "");

        assertThatThrownBy(() -> FixEngineBuilder.builder().componentsStore(FileComponentsStoreSettings.builder().build()).build().instance())
                .hasStackTraceContaining("Invalid component settings: FileComponentsStoreSettings 'default': directory must be set");
        assertThatThrownBy(() -> storeOf(file).load()).isInstanceOf(IllegalArgumentException.class)
                .hasMessage(file + " is not a directory");
    }

    /**
     * {@link Files#createDirectories} refuses such a link on JDK 11 to 16, 18 and 19.
     */
    @Test
    void aComponentIsSavedInADirectoryThatIsASymbolicLink() throws IOException {
        Path target = Files.createDirectory(directory.resolve("target"));
        Path link = Files.createSymbolicLink(directory.resolve("link"), target);

        storeOf(link).save(definition(MemoryMessageStoreSettings.builder().instanceId("orders").build()));

        assertThat(target.resolve("messages-store.orders.yaml")).exists();
    }

    @Test
    void aNewComponentIsSavedToAFileNamedAfterIt() throws IOException {
        store.save(definition(MemoryMessageStoreSettings.builder().instanceId("orders").maxEntriesInMemory(5).build()));
        store.save(definition(MicrometerMonitoringManagerSettings.builder().instanceId("main").build()));
        store.save(ComponentDefinition.of(OtelTracingSettings.builder().instanceId("main").otlpEndpointUrl("http://collector:4318").build(),
                "# ours\n" + TRACING + "instanceId: main\n", Map.of()));

        assertThat(files()).containsExactly("messages-store.orders.yaml", "session-plugin.MicrometerMonitoringManagerSettings.main.yaml",
                "session-plugin.OtelTracingSettings.main.yaml");
        assertThat(directory.resolve("session-plugin.OtelTracingSettings.main.yaml")).hasContent("# ours\n" + TRACING + "instanceId: main\n");
        List<ComponentSettings<?>> loaded = load(storeOf(directory));
        assertThat(loaded).hasSize(3);
        assertThat(loaded.get(0)).usingRecursiveComparison()
                .isEqualTo(MemoryMessageStoreSettings.builder().instanceId("orders").maxEntriesInMemory(5).build());
    }

    @Test
    void aSecretAddedToARunningEngineIsSavedAsItsPlaceholder() throws IOException {
        System.setProperty(PROPERTY, "Bearer s3cret");
        write("store.yaml", STORE);
        String document = TRACING + "headers:\n  Authorization: ${sysprop:" + PROPERTY + "}\n";
        ComponentSettings<?> settings = new ComponentDocuments(List.of()).toSettings(new YAMLMapper().readTree(document), "tracing");
        FixEngine engine = FixEngineBuilder.builder()
                .componentsStore(FileComponentsStoreSettings.builder().instanceId("file").directory(directory.toFile()).build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().build())
                .build().instance();
        engine.start();

        try {
            ((AdminApi) engine).addComponent("file", ComponentDefinition.of(settings, document, Map.of()));
        } finally {
            engine.stop(Deadline.unlimited());
        }

        assertThat(((OtelTracingSettings) settings).getHeaders()).containsEntry("Authorization", "Bearer s3cret");
        assertThat(directory.resolve("session-plugin.OtelTracingSettings.default.yaml")).hasContent(document);
    }

    @Test
    void aReplacedComponentKeepsItsFile() throws IOException {
        Path file = write("our-orders.yaml", STORE);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
        store.load();
        String document = "schemaVersion: 1\ntype: JdbcMessageStoreSettings\ndataSource: ${sysprop:db:ordersDb}\n";
        ComponentSettings<?> replacement = JdbcMessageStoreSettings.builder()
                .dataSource(ObjectRef.of("ordersDb", DataSource.class)).build();

        store.save(ComponentDefinition.of(replacement, document, Map.of()));

        assertThat(files()).containsExactly("our-orders.yaml");
        assertThat(file).hasContent(document);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-r-----");
        assertThat(load(storeOf(directory))).singleElement().isInstanceOf(JdbcMessageStoreSettings.class);
    }

    @Test
    void onlyItsOwnerReadsANewFile() throws IOException {
        store.save(definition(MemoryMessageStoreSettings.builder().build()));

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve("messages-store.default.yaml"))))
                .isEqualTo("rw-------");
    }

    @Test
    void anIdThatCannotNameAFileIsRefused() throws IOException {
        for (String id : List.of("../orders", "orders main", "")) {
            assertThatThrownBy(() -> store.save(definition(MemoryMessageStoreSettings.builder().instanceId(id).build())))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("'" + id + "' cannot name a file");
        }
        assertThat(files()).isEmpty();
    }

    @Test
    void aComponentIsNotSavedOverTheFileOfAnother() throws IOException {
        Path file = write("messages-store.orders.yaml", STORE + "instanceId: other\n");
        store.load();

        assertThatThrownBy(() -> store.save(definition(MemoryMessageStoreSettings.builder().instanceId("orders").build())))
                .isInstanceOf(IllegalStateException.class).hasMessageStartingWith(file + " exists already");
        assertThat(file).hasContent(STORE + "instanceId: other\n");
    }

    @Test
    void aRemovedComponentLosesItsFile() throws IOException {
        write("our-orders.yaml", STORE + "instanceId: orders\n");
        write("other.yaml", STORE + "instanceId: other\n");
        store.load();

        store.remove(definition(MemoryMessageStoreSettings.builder().instanceId("orders").build()));
        store.remove(definition(MemoryMessageStoreSettings.builder().instanceId("unknown").build()));

        assertThat(files()).containsExactly("other.yaml");
    }

    private static class CountingResolver implements ConfigValueResolver {

        private int refreshes;

        @Override
        public void refresh() {
            refreshes++;
        }

        @Override
        public Optional<String> resolve(ConfigValuePlaceholder placeholder) {
            return Optional.of(String.valueOf(refreshes));
        }
    }
}
