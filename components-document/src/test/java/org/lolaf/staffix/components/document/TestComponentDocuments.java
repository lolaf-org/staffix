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
package org.lolaf.staffix.components.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.networknt.schema.Error;
import com.networknt.schema.InputFormat;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialect;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.keyword.NonValidationKeyword;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.NamedObjects;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManagerSettings;
import org.lolaf.staffix.monitoring.micrometer.otlp.OtlpMicrometerMonitoringManagerSettings;
import org.lolaf.staffix.plugins.async.AsyncFixSessionsPluginSettings;
import org.lolaf.staffix.stores.loggers.otlp.OtlpMessagesLoggerSettings;
import org.lolaf.staffix.stores.messages.jdbc.JdbcMessageStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class TestComponentDocuments {

    private static final String PROPERTY = "staffix.test.component.document";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private Map<String, Object> registered;
    private ComponentDocuments documents;

    @BeforeEach
    void setUp() {
        registered = new HashMap<>();
        registered.put("ordersDb", mock(DataSource.class));
        registered.put("meters", new SimpleMeterRegistry());
        documents = new ComponentDocuments(new RegisteredObjects(registered), List.of());
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(PROPERTY);
    }

    static List<String> oneOfEach() {
        return List.of(
                "type: MemoryMessageStoreSettings",
                "type: FileMessageStoreSettings\nstorageDirectoryPath: /tmp/store",
                "type: JdbcMessageStoreSettings\ndataSource: { ref: ordersDb }",
                "type: Slf4jMessagesLoggerSettings",
                "type: FileMessagesLoggerSettings\nlogDirectory: /tmp/logs",
                "type: OtlpMessagesLoggerSettings\notlpEndpointUrl: http://collector:4318",
                "type: AsyncMessagesPipelineSettings\nqueue: { directory: /tmp/queue }",
                "type: Slf4jAlertsPublisherSettings",
                "type: AlertmanagerAlertsPublisherSettings",
                "type: MicrometerMonitoringManagerSettings\nmeterRegistrySupplier: { ref: meters }",
                "type: OtlpMicrometerMonitoringManagerSettings\notlpEndpointUrl: http://collector:4318",
                "type: OtelTracingSettings\notlpEndpointUrl: http://collector:4318",
                "type: ThrottlingFixSessionsPluginSettings\ndelegateSettings: { type: MicrometerMonitoringManagerSettings }",
                "type: AsyncFixSessionsPluginSettings\ndelegateSettings: { type: MicrometerMonitoringManagerSettings }");
    }

    @ParameterizedTest
    @MethodSource("oneOfEach")
    void everyComponentIsReadAndItsDocumentFollowsItsSchema(String yaml) {
        JsonNode document = document(yaml);
        String type = document.get("type").textValue();

        assertThat(documents.toSettings(document, "doc").getClass().getSimpleName()).isEqualTo(type);
        assertThat(errors(type, true, document)).isEmpty();
        assertThat(errors(type, false, document)).isEmpty();
    }

    /**
     * The schemas are generated from the sources and the documents read by reflection, so the two could disagree.
     */
    @ParameterizedTest
    @MethodSource("oneOfEach")
    void theSchemaAndTheReaderAgreeOnEverySetting(String yaml) {
        ComponentTypes types = new ComponentTypes();
        Class<?> settingsClass = types.find(document(yaml).get("type").textValue(), null);
        Set<String> data = new TreeSet<>();
        Set<String> code = new TreeSet<>();
        ComponentSchemas.ofSettings(settingsClass).orElseThrow().get("properties").properties().forEach(setting ->
                (setting.getValue().has("x-staffix-javaType") && !setting.getValue().has("x-staffix-kind") ? code : data).add(setting.getKey()));

        Map<Boolean, Set<String>> read = Setting.of(settingsClass).entrySet().stream().collect(Collectors.partitioningBy(
                setting -> isData(setting.getValue().getType()), Collectors.mapping(Map.Entry::getKey, Collectors.toCollection(TreeSet::new))));

        assertThat(read.get(true)).isEqualTo(data);
        assertThat(read.get(false)).isEqualTo(code);
    }

    private static boolean isData(Type type) {
        Class<?> raw = SettingType.raw(type);
        return SettingType.isScalar(raw) || SettingType.isCollection(type) || SettingType.isMap(type)
                || SettingType.isNestedSettings(raw) || ComponentTypes.kindOf(raw).isPresent();
    }

    @Test
    void valuesAreConvertedAndTheRestKeepsItsDefault() {
        JdbcMessageStoreSettings settings = read("type: JdbcMessageStoreSettings\ninstanceId: orders\ndataSource: { ref: ordersDb }"
                + "\nmaxMessagesPerSession: 100\npruningCheckInterval: PT1M");

        assertThat(settings.getInstanceId()).isEqualTo("orders");
        assertThat(settings.getDataSource()).isSameAs(registered.get("ordersDb"));
        assertThat(settings.getMaxMessagesPerSession()).isEqualTo(100);
        assertThat(settings.getPruningCheckInterval()).isEqualTo(Duration.ofMinutes(1));
        assertThat(settings.getResourceCheckInterval())
                .isEqualTo(JdbcMessageStoreSettings.builder().dataSource(settings.getDataSource()).build().getResourceCheckInterval());
    }

    @Test
    void nestedSettingsAndMapsAreRead() {
        OtlpMessagesLoggerSettings settings = read("type: OtlpMessagesLoggerSettings\notlpEndpointUrl: http://collector:4318"
                + "\nhttpSenderSettings: { headers: { Authorization: Bearer abc } }");

        assertThat(settings.getHttpSenderSettings().getHeaders()).isEqualTo(Map.of("Authorization", "Bearer abc"));
    }

    @Test
    void aWrappingPluginHoldsTheOtherOne() {
        AsyncFixSessionsPluginSettings settings = read("type: AsyncFixSessionsPluginSettings\ndelegateSettings:"
                + "\n  type: OtlpMicrometerMonitoringManagerSettings\n  instanceId: metrics\n  otlpEndpointUrl: http://collector:4318");

        assertThat(settings.getInstanceId()).isEqualTo("metrics");
        assertThat(settings.getDelegateSettings()).isInstanceOf(OtlpMicrometerMonitoringManagerSettings.class);
    }

    @Test
    void aWrappingPluginOnlyHoldsAPlugin() {
        refused("type: AsyncFixSessionsPluginSettings\ndelegateSettings: { type: MemoryMessageStoreSettings }",
                "doc at delegateSettings: no session-plugin of type 'MemoryMessageStoreSettings'");
    }

    @Test
    void placeholdersAreResolvedForAnyType() {
        System.setProperty(PROPERTY, "42");

        MemoryMessageStoreSettings settings = read("type: MemoryMessageStoreSettings\ninstanceId: 'store-${sysprop:" + PROPERTY + "}'"
                + "\nmaxEntriesInMemory: '${sysprop:" + PROPERTY + "}'");

        assertThat(settings.getInstanceId()).isEqualTo("store-42");
        assertThat(settings.getMaxEntriesInMemory()).isEqualTo(42);
    }

    @Test
    void aWrongPlaceholderValueIsNotShown() {
        System.setProperty(PROPERTY, "s3cret");

        assertThatThrownBy(() -> read("type: MemoryMessageStoreSettings\nmaxEntriesInMemory: '${sysprop:" + PROPERTY + "}'"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("doc at maxEntriesInMemory: expected a value of type")
                .hasMessageContaining(PROPERTY)
                .hasMessageNotContaining("s3cret");
    }

    @Test
    void aSharedInstanceIsNamedDirectlyOrThroughItsSupplier() {
        Supplier<MeterRegistry> supplier = SimpleMeterRegistry::new;
        registered.put("supplier", supplier);

        MicrometerMonitoringManagerSettings direct = read("type: MicrometerMonitoringManagerSettings\nmeterRegistrySupplier: { ref: meters }");
        MicrometerMonitoringManagerSettings supplied = read("type: MicrometerMonitoringManagerSettings\nmeterRegistrySupplier: { ref: supplier }");

        assertThat(direct.getMeterRegistrySupplier().get()).isSameAs(registered.get("meters"));
        assertThat(supplied.getMeterRegistrySupplier()).isSameAs(supplier);
    }

    @Test
    void aPerThreadObjectIsOnlyNamedThroughItsSupplier() {
        refused("type: AsyncFixSessionsPluginSettings\ndelegateSettings: { type: MicrometerMonitoringManagerSettings }"
                + "\nconsumerIdleStrategySupplier: { ref: meters }", "doc at consumerIdleStrategySupplier: 'meters' is a "
                + SimpleMeterRegistry.class.getName() + ", not a java.util.function.Supplier");
    }

    @Test
    void aWrongReferenceIsRefused() {
        refused("type: JdbcMessageStoreSettings\ndataSource: { ref: other }",
                "doc at dataSource: no object is registered as 'other', the DataSource ones are [ordersDb]");
        refused("type: JdbcMessageStoreSettings\ndataSource: { ref: meters }", "doc at dataSource: 'meters' is a ");
        refused("type: JdbcMessageStoreSettings\ndataSource: jdbc:h2:mem", "doc at dataSource: a document cannot hold a DataSource");
    }

    @Test
    void aWrongDocumentIsRefused() {
        refused("instanceId: a", "doc: type is required");
        refused("type: Unknown", "doc: no component of type 'Unknown' on the classpath");
        refused("type: JdbcMessageStoreSettings", "doc: required settings are missing: [dataSource]");
        refused("type: AsyncMessagesPipelineSettings\nqueue: {}", "doc at queue: required settings are missing: [directory]");
        refused("type: MemoryMessageStoreSettings\nmaxEntries: 1", "doc at maxEntries: no such setting");
        refused("type: JdbcMessageStoreSettings\ndataSource: { ref: ordersDb }\nresourceCheckInterval: 5", "doc at resourceCheckInterval: expected an ISO-8601 duration");
    }

    @Test
    void anotherSchemaVersionIsRefused() throws IOException {
        for (String version : List.of("", "schemaVersion: 2\n", "schemaVersion: one\n")) {
            JsonNode document = YAML.readTree(version + "type: MemoryMessageStoreSettings");
            assertThatThrownBy(() -> documents.toSettings(document, "doc"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("doc: schemaVersion must be 1");
        }
    }

    @Test
    void theSchemaRefusesWhatReadingDoes() {
        assertThat(errors("MemoryMessageStoreSettings", true, document("type: MemoryMessageStoreSettings\nmaxEntries: 1"))).hasSize(1);
        assertThat(errors("MemoryMessageStoreSettings", true, document("type: MemoryMessageStoreSettings\nmaxEntriesInMemory: -1"))).isNotEmpty();
        assertThat(errors("JdbcMessageStoreSettings", true, document("type: JdbcMessageStoreSettings\ndataSource: ordersDb"))).isNotEmpty();
        assertThat(errors("JdbcMessageStoreSettings", true, document("type: JdbcMessageStoreSettings"))).isNotEmpty();
    }

    @Test
    void onlyTheFileSchemaTakesPlaceholders() {
        JsonNode document = document("type: MemoryMessageStoreSettings\nmaxEntriesInMemory: '${env:MAX}'");

        assertThat(errors("MemoryMessageStoreSettings", true, document)).isEmpty();
        assertThat(errors("MemoryMessageStoreSettings", false, document)).isNotEmpty();
    }

    @Test
    void secretsAreMaskedAndRestored() {
        JsonNode stored = document("type: AsyncFixSessionsPluginSettings\ndelegateSettings:\n  type: OtlpMicrometerMonitoringManagerSettings"
                + "\n  otlpEndpointUrl: http://collector:4318\n  headers: { Authorization: Bearer abc, Tenant: '${env:TENANT}', Key: '${env:KEY:abc}' }");

        ObjectNode masked = documents.mask(stored);

        assertThat(masked.at("/delegateSettings/headers")).isEqualTo(tree("{ Authorization: '******', Tenant: '${env:TENANT}', Key: '******' }"));
        assertThat(masked.at("/delegateSettings/otlpEndpointUrl").textValue()).isEqualTo("http://collector:4318");
        assertThat(documents.restoreSecrets(masked, stored, "doc")).isEqualTo(stored);
    }

    @Test
    void aMaskWithNothingStoredIsRefused() {
        JsonNode stored = document("type: OtelTracingSettings\notlpEndpointUrl: http://a\nheaders: { Authorization: abc }");
        JsonNode otherHeader = document("type: OtelTracingSettings\notlpEndpointUrl: http://a\nheaders: { Other: '******' }");
        JsonNode otherType = document("type: OtlpMicrometerMonitoringManagerSettings\notlpEndpointUrl: http://a\nheaders: { Authorization: '******' }");

        assertThatThrownBy(() -> documents.restoreSecrets(otherHeader, stored, "doc"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("[headers.Other]");
        assertThatThrownBy(() -> documents.restoreSecrets(otherType, stored, "doc"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("[headers.Authorization]");
    }

    private void refused(String yaml, String message) {
        assertThatThrownBy(() -> read(yaml)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(message);
    }

    @SuppressWarnings("unchecked")
    private <T extends InstanceProvider<?>> T read(String yaml) {
        return (T) documents.toSettings(document(yaml), "doc");
    }

    private List<Error> errors(String type, boolean placeholders, JsonNode document) {
        return SchemaRegistry.withDefaultDialect(Dialect.builder(Dialects.getDraft202012())
                        .unknownKeywordFactory((keyword, ignored) -> new NonValidationKeyword(keyword)).build())
                .getSchema(documents.getSchema(type, placeholders).orElseThrow().toString())
                .validate(document.toString(), InputFormat.JSON);
    }

    private static JsonNode document(String yaml) {
        return tree("schemaVersion: 1\n" + yaml);
    }

    private static JsonNode tree(String yaml) {
        try {
            return YAML.readTree(yaml);
        } catch (IOException e) {
            throw new IllegalArgumentException(yaml, e);
        }
    }

    private static final class RegisteredObjects implements NamedObjects {

        private final Map<String, Object> objects;

        private RegisteredObjects(Map<String, Object> objects) {
            this.objects = objects;
        }

        @Override
        public Optional<Object> find(String name) {
            return Optional.ofNullable(objects.get(name));
        }

        @Override
        public Set<String> getNames(Class<?> type) {
            return objects.entrySet().stream().filter(entry -> type.isInstance(entry.getValue())).map(Map.Entry::getKey)
                    .collect(Collectors.toSet());
        }
    }
}
