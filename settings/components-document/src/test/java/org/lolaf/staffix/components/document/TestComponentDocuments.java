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
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.logging.LogObfuscator;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManagerSettings;
import org.lolaf.staffix.monitoring.micrometer.otlp.OtlpMicrometerMonitoringManagerSettings;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.pipeline.async.AsyncQueueSettings;
import org.lolaf.staffix.pipeline.async.StoreReaderSettings;
import org.lolaf.staffix.plugins.async.AsyncFixSessionsPluginSettings;
import org.lolaf.staffix.stores.loggers.demux.DemuxMessagesLoggerSettings;
import org.lolaf.staffix.stores.loggers.file.FileMessagesLoggerSettings;
import org.lolaf.staffix.stores.loggers.otlp.OtlpMessagesLoggerSettings;
import org.lolaf.staffix.stores.loggers.slf4j.Slf4jMessagesLoggerSettings;
import org.lolaf.staffix.stores.messages.jdbc.JdbcMessageStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.tracing.otlp.OtelTracingSettings;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class TestComponentDocuments {

    private static final String PROPERTY = "staffix.test.component.document";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private ComponentDocuments documents;

    @BeforeEach
    void setUp() {
        documents = new ComponentDocuments(List.of());
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(PROPERTY);
    }

    static List<String> oneOfEach() {
        return List.of(
                "type: MemoryMessageStoreSettings",
                "type: FileMessageStoreSettings\nstorageDirectoryPath: /tmp/store",
                "type: JdbcMessageStoreSettings\ndataSource: ordersDb",
                "type: Slf4jMessagesLoggerSettings",
                "type: FileMessagesLoggerSettings\nlogDirectory: /tmp/logs",
                "type: OtlpMessagesLoggerSettings\notlpEndpointUrl: http://collector:4318",
                "type: DemuxMessagesLoggerSettings\ndemuxedLoggers: [ { type: Slf4jMessagesLoggerSettings }, { type: FileMessagesLoggerSettings, logDirectory: /tmp/logs } ]",
                "type: AsyncMessagesPipelineSettings\nqueue: { directory: /tmp/queue }",
                "type: Slf4jAlertsPublisherSettings",
                "type: AlertmanagerAlertsPublisherSettings",
                "type: MicrometerMonitoringManagerSettings\nmeterRegistry: meters",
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
        Class<?> settingsClass = new ComponentTypes().find(document(yaml).get("type").textValue(), null);
        Set<String> described = new TreeSet<>();
        ComponentSchemas.ofSettings(settingsClass).orElseThrow().get("properties").fieldNames().forEachRemaining(described::add);

        Map<String, Setting> read = Setting.of(settingsClass);

        assertThat(read.keySet()).containsExactlyInAnyOrderElementsOf(described);
        assertThat(read.values()).allMatch(setting -> isData(setting.getType()));
    }

    @Test
    void listsEveryTypeByKindWithWhatItIsFor() {
        assertThat(documents.getTypes()).extracting(ComponentType::getType).contains("JdbcMessageStoreSettings", "OtlpMessagesLoggerSettings",
                "AsyncMessagesPipelineSettings", "Slf4jAlertsPublisherSettings", "ThrottlingFixSessionsPluginSettings")
                .doesNotHaveDuplicates();
        assertThat(documents.getTypes()).filteredOn(type -> type.getType().equals("JdbcMessageStoreSettings")).singleElement()
                .satisfies(jdbc -> {
                    assertThat(jdbc.getKind()).isEqualTo("messages-store");
                    assertThat(jdbc.getSummary()).startsWith("Keeps outgoing messages and sequence numbers in a database table.");
                    assertThat(jdbc.isDescribed()).isTrue();
                });
    }

    @Test
    void aTypeBuiltWithoutMetadataIsListedAsNotDescribed() {
        String type = "UndescribedAlertsPublisherSettings";

        assertThat(documents.getTypes()).contains(new ComponentType(type, "alerts-publisher", null, false));
        assertThat(documents.getFormSchema(type, (objectType, settingsClass) -> List.of())).isEmpty();
    }

    @Test
    void everyDescribedTypeHasAForm() {
        assertThat(documents.getTypes()).filteredOn(ComponentType::isDescribed).hasSizeGreaterThan(10)
                .allSatisfy(type -> assertThat(documents.getFormSchema(type.getType(), (objectType, settingsClass) -> List.of())).isPresent());
    }

    @Test
    void anObjectsTypeIsFoundFromWhatTheMetadataCallsIt() {
        assertThat(ComponentSchemas.referencedClass("java.util.Map.Entry<java.lang.String,java.util.List<X>>", Setting.class)).isEqualTo(Map.Entry.class);
        assertThatThrownBy(() -> ComponentSchemas.referencedClass("org.example.Unknown", Setting.class))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("org.example.Unknown");
    }

    @Test
    void aFormOffersTheObjectsASettingCanName() {
        ObjectNode schema = documents.getFormSchema("JdbcMessageStoreSettings", (type, settingsClass) ->
                type == DataSource.class && settingsClass == JdbcMessageStoreSettings.class
                        ? List.of(ObjectRef.of("orders", DataSource.class).describedAs("Orders database"), ObjectRef.of("reports", DataSource.class))
                        : List.of()).orElseThrow();

        assertThat(schema.at("/properties/dataSource/x-staffix-objects").toString())
                .isEqualTo("[{\"name\":\"orders\",\"description\":\"Orders database\"},{\"name\":\"reports\"}]");
        assertThat(schema.at("/properties/messageFilter/x-staffix-objects").toString()).isEqualTo("[]");
        assertThat(schema.at("/properties/tablePrefix").has("x-staffix-objects")).isFalse();
        assertThat(schema.at("/x-staffix/guide/production")).isNotEmpty();
        assertThat(schema.at("/properties/pruningCheckInterval").has("anyOf")).as("no placeholder alternative").isFalse();
    }

    @ParameterizedTest
    @MethodSource("oneOfEach")
    void everySettingIsWrittenAndReadBack(String yaml) {
        Class<?> settingsClass = new ComponentTypes().find(document(yaml).get("type").textValue(), null);
        ComponentSettings<?> settings = (ComponentSettings<?>) NonDefaultSettings.of(settingsClass);

        ObjectNode document = documents.toDocument(settings);

        assertThat(document.fieldNames()).toIterable().startsWith("schemaVersion", "type").containsAll(Setting.of(settingsClass).keySet());
        assertThat(documents.toSettings(document, "doc")).usingRecursiveComparison().isEqualTo(settings);
    }

    @ParameterizedTest
    @MethodSource("oneOfEach")
    void whatHasItsDefaultIsNotWritten(String yaml) {
        assertThat(documents.toDocument(read(yaml))).isEqualTo(document(yaml));
    }

    @Test
    void nullIsWrittenAndReadWhereItIsNotTheDefault() {
        AsyncMessagesPipelineSettings pipeline = AsyncMessagesPipelineSettings.builder()
                .queue(AsyncQueueSettings.builder().directory("/tmp/queue").build())
                .storeReader(StoreReaderSettings.builder().flushPendingMessagesOnStartupDelay(null).build())
                .build();

        ObjectNode document = documents.toDocument(pipeline);

        assertThat(document).isEqualTo(document("type: AsyncMessagesPipelineSettings\nqueue: { directory: /tmp/queue }"
                + "\nstoreReader: { flushPendingMessagesOnStartupDelay: null }"));
        assertThat(errors("AsyncMessagesPipelineSettings", true, document)).isEmpty();
        assertThat(errors("AsyncMessagesPipelineSettings", false, document)).isEmpty();
        assertThat(documents.toSettings(document, "doc")).usingRecursiveComparison().isEqualTo(pipeline);
    }

    @Test
    void nullIsRefusedWhereItIsNoValue() {
        refused("type: MemoryMessageStoreSettings\ninstanceId: null", "doc at instanceId: null is not one of its values");
        assertThat(errors("MemoryMessageStoreSettings", true, document("type: MemoryMessageStoreSettings\ninstanceId: null"))).isNotEmpty();
        assertThatThrownBy(() -> documents.toDocument(Slf4jMessagesLoggerSettings.builder().instanceId("audit").logInTemplate(null).build()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Slf4jMessagesLoggerSettings 'audit' at logInTemplate: null is not one of its values");
    }

    @Test
    void textThatWouldBeReadAsAPlaceholderIsNotWritten() {
        OtelTracingSettings settings = OtelTracingSettings.builder().otlpEndpointUrl("http://collector:4318")
                .headers(Map.of("Authorization", "s3cret${")).build();

        assertThatThrownBy(() -> documents.toDocument(settings))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OtelTracingSettings 'default' at headers.Authorization: its value holds ${")
                .hasMessageNotContaining("s3cret");
    }

    @Test
    void onlyAComponentIsWritten() {
        assertThatThrownBy(() -> documents.toDocument(mock(ComponentSettings.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not the settings class of a component on the classpath");
    }

    private static boolean isData(Type type) {
        Class<?> raw = SettingType.raw(type);
        return SettingType.isScalar(raw) || SettingType.isReference(raw) || SettingType.isCollection(type) || SettingType.isMap(type)
                || SettingType.isNestedSettings(raw) || ComponentTypes.kindOf(raw).isPresent();
    }

    @Test
    void valuesAreConvertedAndTheRestKeepsItsDefault() {
        JdbcMessageStoreSettings settings = read("type: JdbcMessageStoreSettings\ninstanceId: orders\ndataSource: ordersDb"
                + "\nmaxMessagesPerSession: 100\npruningCheckInterval: PT1M");

        assertThat(settings.getInstanceId()).isEqualTo("orders");
        assertThat(settings.getDataSource()).isEqualTo(ObjectRef.of("ordersDb", DataSource.class));
        assertThat(settings.getMaxMessagesPerSession()).isEqualTo(100);
        assertThat(settings.getPruningCheckInterval()).isEqualTo(Duration.ofMinutes(1));
        assertThat(settings.getResourceCheckInterval())
                .isEqualTo(JdbcMessageStoreSettings.builder().dataSource(settings.getDataSource()).build().getResourceCheckInterval());
    }

    @Test
    void timeZonesAndAddressesAreReadAsInASessionDocument() {
        UndescribedAlertsPublisherSettings settings = read("type: UndescribedAlertsPublisherSettings\nreportsTimeZone: EST\nrelay: localhost");

        assertThat(settings.getReportsTimeZone()).isEqualTo(TimeZone.getTimeZone("EST"));
        assertThat(settings.getRelay().isLoopbackAddress()).isTrue();
        assertThat((Object) documents.toSettings(documents.toDocument(settings), "doc")).isEqualTo(settings);
    }

    @ParameterizedTest
    @ValueSource(strings = {"reportsTimeZone: Europe/Pariss", "reportsTimeZone: ''", "relay: ''", "relay: ' '"})
    void aTimeZoneOrAddressThatIsNotOneIsRefused(String setting) {
        assertThatThrownBy(() -> read("type: UndescribedAlertsPublisherSettings\n" + setting))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("expected a value of type ");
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
    void referencesAreReadFromTheirNames() {
        System.setProperty(PROPERTY, "secrets");

        Slf4jMessagesLoggerSettings settings = read("type: Slf4jMessagesLoggerSettings\nmessageFilter: heartbeats"
                + "\nlogObfuscators: [ passwords, '${sysprop:" + PROPERTY + "}' ]");

        assertThat(settings.getMessageFilter()).isEqualTo(ObjectRef.of("heartbeats", LoggedMessageFilter.class));
        assertThat(settings.getLogObfuscators()).containsExactly(ObjectRef.of("passwords", LogObfuscator.class),
                ObjectRef.of("secrets", LogObfuscator.class));
    }

    @Test
    void aListHoldsComponents() {
        DemuxMessagesLoggerSettings settings = read("type: DemuxMessagesLoggerSettings\ndemuxedLoggers:"
                + "\n  - type: Slf4jMessagesLoggerSettings\n  - { type: FileMessagesLoggerSettings, logDirectory: /tmp/logs }");

        assertThat(settings.getDemuxedLoggers()).hasExactlyElementsOfTypes(Slf4jMessagesLoggerSettings.class, FileMessagesLoggerSettings.class);
    }

    @Test
    void aReferenceIsOnlyAName() {
        refused("type: JdbcMessageStoreSettings\ndataSource: { ref: ordersDb }",
                "doc at dataSource: expected the name of a DataSource registered on the engine");
        refused("type: JdbcMessageStoreSettings\ndataSource: ''", "doc at dataSource: expected the name of a DataSource");
    }

    @Test
    void aWrongDocumentIsRefused() {
        refused("instanceId: a", "doc: type is required");
        refused("type: Unknown", "doc: no component of type 'Unknown' on the classpath");
        refused("type: JdbcMessageStoreSettings", "doc: required settings are missing: [dataSource]");
        refused("type: AsyncMessagesPipelineSettings\nqueue: {}", "doc at queue: required settings are missing: [directory]");
        refused("type: FileMessagesLoggerSettings", "doc: required settings are missing: [logDirectory]");
        refused("type: OtelTracingSettings", "doc: required settings are missing: [otlpEndpointUrl]");
        refused("type: MemoryMessageStoreSettings\nmaxEntries: 1", "doc at maxEntries: no such setting");
        refused("type: JdbcMessageStoreSettings\ndataSource: ordersDb\nresourceCheckInterval: 5", "doc at resourceCheckInterval: expected an ISO-8601 duration");
    }

    @Test
    void aSchemaVersionThatCannotBeReadIsRefused() throws IOException {
        JsonNode document = YAML.readTree("schemaVersion: 2\ntype: MemoryMessageStoreSettings");

        for (ThrowingCallable use : List.<ThrowingCallable>of(() -> documents.toSettings(document, "doc"),
                () -> documents.maskSecrets(document), () -> documents.restoreSecrets(document, document, "doc"))) {
            assertThatThrownBy(use).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("is of schemaVersion 2");
        }
    }

    @Test
    void aComponentHasAKind() {
        assertThat(ComponentDocuments.getKind(MemoryMessageStoreSettings.builder().build())).isEqualTo("messages-store");
        assertThat(ComponentDocuments.getKind(MicrometerMonitoringManagerSettings.builder().build())).isEqualTo("session-plugin");
    }

    @Test
    void theSchemaRefusesWhatReadingDoes() {
        assertThat(errors("MemoryMessageStoreSettings", true, document("type: MemoryMessageStoreSettings\nmaxEntries: 1"))).hasSize(1);
        assertThat(errors("MemoryMessageStoreSettings", true, document("type: MemoryMessageStoreSettings\nmaxEntriesInMemory: -1"))).isNotEmpty();
        assertThat(errors("JdbcMessageStoreSettings", true, document("type: JdbcMessageStoreSettings\ndataSource: { ref: ordersDb }"))).isNotEmpty();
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

        ObjectNode masked = documents.maskSecrets(stored);

        assertThat(masked.at("/delegateSettings/headers")).isEqualTo(tree("{ Authorization: '******', Tenant: '${env:TENANT}', Key: '******' }"));
        assertThat(masked.at("/delegateSettings/otlpEndpointUrl").textValue()).isEqualTo("http://collector:4318");
        assertThat(documents.restoreSecrets(masked, stored, "doc")).isEqualTo(stored);
    }

    @Test
    void aSecretIsRestoredHoweverTheTypeIsWritten() {
        String settings = "\notlpEndpointUrl: http://a\nheaders: { Authorization: ";
        JsonNode stored = document("type: " + OtelTracingSettings.class.getName() + settings + "abc }");

        assertThat(documents.restoreSecrets(document("type: OtelTracingSettings" + settings + "'******' }"), stored, "doc"))
                .isEqualTo(document("type: OtelTracingSettings" + settings + "abc }"));
    }

    @Test
    void aPlaceholderSentBackKeepsItsValueHoweverTheTypeIsWritten() {
        String entries = "\nmaxEntriesInMemory: '${sysprop:" + PROPERTY + "}'";
        JsonNode simple = document("type: MemoryMessageStoreSettings" + entries);
        JsonNode full = document("type: " + MemoryMessageStoreSettings.class.getName() + entries);
        System.setProperty(PROPERTY, "42");
        ComponentSettings<?> running = documents.toSettings(simple, "doc");
        System.setProperty(PROPERTY, "77");

        assertThat(documents.toSettings(full, full, running, "doc")).extracting("maxEntriesInMemory").isEqualTo(42);
        assertThat(documents.toSettings(simple, full, running, "doc")).extracting("maxEntriesInMemory").isEqualTo(42);
        assertThat(documents.toSettings(full, simple, running, "doc")).extracting("maxEntriesInMemory").isEqualTo(42);
    }

    @Test
    void nestedSettingsOfTheSameSimpleNameEachRequireTheirOwn() {
        String twin = "type: " + TwinComponents.First.TwinAlertsPublisherSettings.class.getName();

        refused(twin + "\ntls: {}", "doc at tls: required settings are missing: [certificate]");
        refused(twin + "\nkafka: {}", "doc at kafka: required settings are missing: [topic]");
        assertThat(documents.toSettings(document(twin + "\nkafka: { topic: a }\ntls: { certificate: b }"), "doc"))
                .isInstanceOf(TwinComponents.First.TwinAlertsPublisherSettings.class);
    }

    @Test
    void theFormOfAComponentSharingItsSimpleNameGivesItsFullName() {
        String twin = TwinComponents.First.TwinAlertsPublisherSettings.class.getName();

        assertThat(documents.getFormSchema(twin, (type, settingsClass) -> List.of()).orElseThrow().at("/properties/type/const").textValue())
                .isEqualTo(twin);
        assertThat(documents.getSchema(twin, true).orElseThrow().at("/properties/type/const").textValue()).isEqualTo(twin);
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
    private <T extends ComponentSettings<?>> T read(String yaml) {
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
}
