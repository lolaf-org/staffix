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
package org.lolaf.staffix.admin.http;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.Value;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.StoredComponentDefinition;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.logging.LogObfuscator;
import org.lolaf.staffix.api.logging.LoggedMessageFilter;
import org.lolaf.staffix.api.metadata.Secret;
import org.lolaf.staffix.api.monitoring.FixSessionMonitoringManagerSettings;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.components.document.ComponentDocuments;
import org.lolaf.staffix.stores.components.file.FileComponentsStoreSettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;

import java.io.File;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ComponentsJsonTest {

    private final AdminApi adminApi = mock(AdminApi.class);

    private JsonNode emitters(List<FixMessagesLoggerSettings> loggers, List<FixSessionsPluginSettings<?>> plugins) {
        List<ComponentSettings<?>> components = new ArrayList<>(loggers);
        components.addAll(plugins);
        List<StoredComponentDefinition<?>> changeable = components.stream().map(ComponentsJsonTest::component).collect(Collectors.toList());
        when(adminApi.getChangeableComponents()).thenReturn(changeable);
        return componentsJson(components);
    }

    private static StoredComponentDefinition<?> component(ComponentSettings<?> settings) {
        StoredComponentDefinition<?> component = mock(StoredComponentDefinition.class);
        doReturn(settings).when(component).getSettings();
        return component;
    }

    private JsonNode componentsJson(List<ComponentSettings<?>> components) {
        when(adminApi.getComponentsSettings()).thenReturn(components);
        return ComponentsJson.of(adminApi);
    }

    @Test
    void listsEveryKindEvenWithoutAComponentOfIt() {
        JsonNode json = componentsJson(List.of(HttpAdminApiSettings.builder().instanceId("http").apiToken("alpha-token").build()));

        assertThat(json.fieldNames()).toIterable().containsExactly("applicationFactories", "sessionsSettingsStores",
                "messagesStores", "messagesLoggers", "messagesPipelines", "alertsPublishers", "sessionsPlugins",
                "adminApiExporters", "highAvailability", "componentsStores");
        assertThat(json.get("messagesStores")).isEmpty();
        JsonNode adminApiExporter = json.get("adminApiExporters").get(0);
        assertThat(adminApiExporter.get("type").asText()).isEqualTo("HttpAdminApiSettings");
        assertThat(adminApiExporter.get("instanceId").asText()).isEqualTo("http");
        assertThat(adminApiExporter.get("port").asInt()).isEqualTo(8686);
        assertThat(adminApiExporter.get("apiToken").asText()).isEqualTo(ComponentDocuments.MASK);
        assertThat(adminApiExporter.get("sslContext").isNull()).isTrue();
    }

    @Test
    void tellsWhichStoreHoldsAComponentAndHowThatStoreIsSetUp() {
        FixMessagesLoggerSettings held = new AlphaOtlpLoggerSettings("held", "http://collector:4318");
        StoredComponentDefinition<?> component = mock(StoredComponentDefinition.class);
        doReturn(held).when(component).getSettings();
        when(component.getComponentsStoreInstanceId()).thenReturn("files");
        when(adminApi.getChangeableComponents()).thenReturn(List.of(component));
        when(adminApi.isComponentsStorePersistent("files")).thenReturn(true);

        JsonNode json = componentsJson(List.of(held, HttpAdminApiSettings.builder().build(),
                MemoryComponentsStoreSettings.builder().instanceId("memory").fixMessagesLogger(held).build(),
                FileComponentsStoreSettings.builder().instanceId("files").directory(new File("components")).build()));

        assertThat(json.get("messagesLoggers").get(0).get("componentsStore").asText()).isEqualTo("files");
        assertThat(json.get("adminApiExporters").get(0).has("componentsStore")).isFalse();
        assertThat(json.get("componentsStores").toString())
                .isEqualTo("[{\"type\":\"MemoryComponentsStoreSettings\",\"instanceId\":\"memory\",\"configValueResolvers\":[],\"persistent\":false},"
                        + "{\"type\":\"FileComponentsStoreSettings\",\"instanceId\":\"files\",\"directory\":\"components\","
                        + "\"configValueResolvers\":[],\"persistent\":true}]");
    }

    @Test
    void tellsWhatUsesAComponentThatCanChange() {
        FixMessagesLoggerSettings held = new AlphaOtlpLoggerSettings("held", "http://collector:4318");
        StoredComponentDefinition<?> component = mock(StoredComponentDefinition.class);
        doReturn(held).when(component).getSettings();
        when(adminApi.getChangeableComponents()).thenReturn(List.of(component));
        when(adminApi.getSessionsUsing(component)).thenReturn(List.of(
                FixSessionId.of("alpha", FixRegularVersion.VERSION_44, "SENDER", "TARGET")));
        when(adminApi.isUsedByHighAvailability(component)).thenReturn(true);

        JsonNode json = componentsJson(List.of(held, HttpAdminApiSettings.builder().build()));

        JsonNode logger = json.get("messagesLoggers").get(0);
        assertThat(logger.get("usedBy").toString()).isEqualTo("[{\"group\":\"default\",\"name\":\"alpha\"}]");
        assertThat(logger.get("usedByHighAvailability").booleanValue()).isTrue();
        assertThat(json.get("adminApiExporters").get(0).has("usedBy")).isFalse();
    }

    /**
     * The request is served on another thread than the one changing components.
     */
    @Test
    void aComponentReplacedMeanwhileIsStillShownAsOneThatCanChange() {
        StoredComponentDefinition<?> component = mock(StoredComponentDefinition.class);
        doReturn(new AlphaOtlpLoggerSettings("held", "http://collector:4318")).when(component).getSettings();
        when(component.getComponentsStoreInstanceId()).thenReturn("files");
        when(component.getDocument()).thenReturn(Optional.of("schemaVersion: 1\ntype: AlphaOtlpLoggerSettings\notlpEndpointUrl: ${env:COLLECTOR}\n"));
        when(adminApi.getChangeableComponents()).thenReturn(List.of(component));

        JsonNode loggers = componentsJson(List.of(new AlphaOtlpLoggerSettings("held", "http://replaced:4318"))).get("messagesLoggers");

        assertThat(loggers).hasSize(1);
        assertThat(loggers.get(0).get("componentsStore").asText()).isEqualTo("files");
        assertThat(loggers.get(0).get("otlpEndpointUrl").asText()).isEqualTo("${env:COLLECTOR}");
    }

    private JsonNode loggerWithDocument(FixMessagesLoggerSettings settings, String document) {
        StoredComponentDefinition<?> component = mock(StoredComponentDefinition.class);
        doReturn(settings).when(component).getSettings();
        when(component.getComponentsStoreInstanceId()).thenReturn("files");
        when(component.getDocument()).thenReturn(Optional.of(document));
        when(adminApi.getChangeableComponents()).thenReturn(List.of(component));
        return componentsJson(List.of(settings)).get("messagesLoggers").get(0);
    }

    @Test
    void showsPlaceholdersInsteadOfWhatTheyResolveToWrappedComponentsIncluded() {
        JsonNode logger = loggerWithDocument(
                new AlphaAsyncLoggerSettings("clients", new AlphaOtlpLoggerSettings("default", "http://collector:4318")),
                "schemaVersion: 1\n"
                        + "type: AlphaAsyncLoggerSettings # a comment\n"
                        + "instanceId: clients\n"
                        + "wrappedLoggerSettings:\n"
                        + "  type: AlphaOtlpLoggerSettings\n"
                        + "  flushDelay: ${env:FLUSH_DELAY:PT1S}\n"
                        + "  otlpEndpointUrl: ${env:COLLECTOR}\n");

        JsonNode wrapped = logger.get("wrappedLoggerSettings");
        assertThat(logger.get("instanceId").asText()).isEqualTo("clients");
        assertThat(wrapped.get("flushDelay").asText()).isEqualTo("${env:FLUSH_DELAY:PT1S}");
        assertThat(wrapped.get("otlpEndpointUrl").asText()).isEqualTo("${env:COLLECTOR}");
        assertThat(wrapped.get("resolvedTelemetry").toString()).isEqualTo("{\"otlpEndpointUrl\":\"http://collector:4318\"}");
    }

    /**
     * The other requests name the component by it.
     */
    @Test
    void showsTheInstanceIdAPlaceholderResolvesTo() {
        JsonNode logger = loggerWithDocument(new AlphaOtlpLoggerSettings("clients", "http://collector:4318"),
                "schemaVersion: 1\ntype: AlphaOtlpLoggerSettings\ninstanceId: ${env:LOGGER_ID}\notlpEndpointUrl: ${env:COLLECTOR}\n");

        assertThat(logger.get("instanceId").asText()).isEqualTo("clients");
        assertThat(logger.get("otlpEndpointUrl").asText()).isEqualTo("${env:COLLECTOR}");
    }

    @Test
    void doesNotRepeatATelemetrySettingThatIsNoPlaceholder() {
        JsonNode logger = loggerWithDocument(new AlphaOtlpLoggerSettings("default", "http://collector:4318"),
                "schemaVersion: 1\ntype: AlphaOtlpLoggerSettings\notlpEndpointUrl: http://collector:4318\n");

        assertThat(logger.get("otlpEndpointUrl").asText()).isEqualTo("http://collector:4318");
        assertThat(logger.has("resolvedTelemetry")).isFalse();
    }

    @Test
    void showsTheSecretsPlaceholderUnlessItsDefaultMayBeTheSecret() {
        StoredComponentDefinition<?> component = mock(StoredComponentDefinition.class);
        AlphaSecretsSettings settings = new AlphaSecretsSettings();
        doReturn(settings).when(component).getSettings();
        when(component.getComponentsStoreInstanceId()).thenReturn("files");
        when(component.getDocument()).thenReturn(Optional.of("schemaVersion: 1\n"
                + "type: AlphaSecretsSettings\n"
                + "passphrase: ${env:PASSPHRASE}\n"
                + "requestHeaders: { X-Scope: '${env:SCOPE:hunter2}' }\n"));
        when(adminApi.getChangeableComponents()).thenReturn(List.of(component));

        JsonNode plugin = componentsJson(List.of(settings)).get("sessionsPlugins").get(0);

        assertThat(plugin.get("passphrase").asText()).isEqualTo("${env:PASSPHRASE}");
        assertThat(plugin.at("/requestHeaders/X-Scope").asText()).isEqualTo(ComponentDocuments.MASK);
    }

    @Test
    void namesWhatIsSetInCode() {
        JsonNode plugin = emitters(List.of(), List.of(new AlphaCodeSettings())).get("sessionsPlugins").get(0);

        assertThat(plugin.get("random").toString()).isEqualTo("{\"javaType\":\"java.util.Random\"}");
        assertThat(plugin.get("lambda").toString()).isEqualTo("{\"javaType\":\"java.util.function.Supplier\"}");
        assertThat(plugin.get("unset").isNull()).isTrue();
        assertThat(plugin.get("byName").toString()).isEqualTo("{\"alpha\":{\"javaType\":\"java.util.Random\"}}");
        assertThat(plugin.get("list").toString()).isEqualTo("[{\"javaType\":\"java.util.Random\"}]");
        assertThat(plugin.get("emptyList").toString()).isEqualTo("[]");
        assertThat(plugin.has("computed")).isFalse();
    }

    @Test
    void showsDirectoriesAndAddressesAsWritten() {
        JsonNode plugin = emitters(List.of(), List.of(new AlphaPlacesSettings())).get("sessionsPlugins").get(0);

        assertThat(plugin.get("directory").asText()).isEqualTo(new File("sessions").getPath());
        assertThat(plugin.get("stateDirectory").asText()).isEqualTo(Path.of("state").toString());
        assertThat(plugin.get("peers").get("beta").asText()).isEqualTo("beta-host:9000");
        assertThat(plugin.get("timeZone").asText()).isEqualTo("Europe/Paris");
    }

    @Test
    void describesEachLoggerWithItsTypeAndPlainSettingsIncludingWhatItWraps() {
        JsonNode logger = emitters(List.of(new AlphaAsyncLoggerSettings("clients", new AlphaOtlpLoggerSettings("default", "http://collector:4318"))), List.of())
                .get("messagesLoggers").get(0);

        assertThat(logger.get("type").asText()).isEqualTo("ComponentsJsonTest$AlphaAsyncLoggerSettings");
        assertThat(logger.get("instanceId").asText()).isEqualTo("clients");
        assertThat(logger.get("wrappedLoggerSettings").get("type").asText()).isEqualTo("ComponentsJsonTest$AlphaOtlpLoggerSettings");
        assertThat(logger.get("wrappedLoggerSettings").get("otlpEndpointUrl").asText()).isEqualTo("http://collector:4318");
        assertThat(logger.get("wrappedLoggerSettings").get("flushDelay").asText()).isEqualTo("PT1S");
        assertThat(logger.get("wrappedLoggerSettings").get("flushingExecutor").has("javaType")).isTrue();
        assertThat(logger.get("messageFilter").asText()).isEqualTo("heartbeats");
        assertThat(logger.get("logObfuscators").toString()).isEqualTo("[\"passwords\"]");
        assertThat(logger.get("wrappedLoggerSettings").get("messageFilter").isNull()).isTrue();
    }

    @Test
    void describesEveryPluginWithThePluginTypesItServesAndMasksCredentials() {
        JsonNode plugins = emitters(List.of(), List.of(new AlphaMonitoringSettings(), new AlphaThrottlingSettings(),
                new AlphaWrapperSettings(new AlphaMonitoringSettings()))).get("sessionsPlugins");

        assertThat(plugins).hasSize(3);
        assertThat(plugins.get(0).get("pluginTypes").toString()).isEqualTo("[\"FixSessionsMonitoringManager\"]");
        assertThat(plugins.get(1).get("pluginTypes").toString()).isEqualTo("[\"FixSessionsPlugin\"]");
        assertThat(plugins.get(2).get("pluginTypes").toString()).isEqualTo("[\"FixSessionsPlugin\",\"FixSessionsMonitoringManager\"]");
        assertThat(plugins.get(2).get("delegateSettings").get("type").asText()).isEqualTo("ComponentsJsonTest$AlphaMonitoringSettings");
        JsonNode monitoring = plugins.get(0);
        assertThat(monitoring.get("baseTimeUnit").asText()).isEqualTo("MICROSECONDS");
        assertThat(monitoring.get("decodingLatencyEnabled").asBoolean()).isTrue();
        assertThat(monitoring.get("headers").get("Authorization").asText()).isEqualTo(ComponentDocuments.MASK);
        assertThat(monitoring.get("apiToken").asText()).isEqualTo(ComponentDocuments.MASK);
        assertThat(monitoring.get("registrySupplier").get("javaType").asText()).isEqualTo("java.util.function.Supplier");
    }

    @Test
    void masksWhatIsDeclaredSecretWhateverItsNameAndShowsWhichHeadersAreSent() {
        JsonNode plugin = emitters(List.of(), List.of(new AlphaSecretsSettings())).get("sessionsPlugins").get(0);

        assertThat(plugin.get("passphrase").asText()).isEqualTo(ComponentDocuments.MASK);
        assertThat(plugin.get("requestHeaders").toString())
                .isEqualTo("{\"X-Scope\":\"" + ComponentDocuments.MASK + "\"}");
        assertThat(plugin.toString()).doesNotContain("alpha-");
    }

    @Test
    void showsASecretThatIsNotSetAsNull() {
        JsonNode plugin = emitters(List.of(), List.of(new AlphaSecretsSettings())).get("sessionsPlugins").get(0);

        assertThat(plugin.get("unsetPassphrase").isNull()).isTrue();
        assertThat(plugin.get("unsetToken").isNull()).isTrue();
    }

    @Value
    static class AlphaCodeSettings implements FixSessionsPluginSettings<FixSessionsPlugin<?>> {
        String instanceId = "code";
        Random random = new Random();
        Supplier<Object> lambda = Object::new;
        Supplier<Object> unset = null;
        Map<String, Random> byName = Map.of("alpha", new Random());
        List<Random> list = List.of(new Random());
        List<Random> emptyList = List.of();

        public Random getComputed() {
            throw new IllegalStateException("not a setting");
        }
    }

    @Value
    static class AlphaPlacesSettings implements FixSessionsPluginSettings<FixSessionsPlugin<?>> {
        String instanceId = "places";
        File directory = new File("sessions");
        Path stateDirectory = Path.of("state");
        Map<String, InetSocketAddress> peers = Map.of("beta", InetSocketAddress.createUnresolved("beta-host", 9000));
        TimeZone timeZone = TimeZone.getTimeZone("Europe/Paris");
    }

    @Value
    static class AlphaSecretsSettings implements FixSessionsPluginSettings<FixSessionsPlugin<?>> {
        String instanceId = "secrets";
        @Secret
        String passphrase = "alpha-passphrase";
        @Secret
        String unsetPassphrase = null;
        String unsetToken = null;
        @Secret
        Map<String, String> requestHeaders = Map.of("X-Scope", "alpha-scope");
    }

    @Value
    static class AlphaOtlpLoggerSettings implements FixMessagesLoggerSettings {
        String instanceId;
        String otlpEndpointUrl;
        Duration flushDelay = Duration.ofSeconds(1);
        ScheduledExecutorService flushingExecutor = Executors.newSingleThreadScheduledExecutor();

        @Override
        public List<ObjectRef<LogObfuscator>> getLogObfuscators() {
            return List.of();
        }

        @Override
        public ObjectRef<LoggedMessageFilter> getMessageFilter() {
            return null;
        }
    }

    @Value
    static class AlphaAsyncLoggerSettings implements FixMessagesLoggerSettings {
        String instanceId;
        FixMessagesLoggerSettings wrappedLoggerSettings;

        @Override
        public List<ObjectRef<LogObfuscator>> getLogObfuscators() {
            return List.of(ObjectRef.of("passwords", LogObfuscator.class));
        }

        @Override
        public ObjectRef<LoggedMessageFilter> getMessageFilter() {
            return ObjectRef.of("heartbeats", LoggedMessageFilter.class);
        }
    }

    @Value
    static class AlphaMonitoringSettings implements FixSessionMonitoringManagerSettings {
        String instanceId = "metrics";
        TimeUnit baseTimeUnit = TimeUnit.MICROSECONDS;
        boolean decodingLatencyEnabled = true;
        Map<String, String> headers = Map.of("Authorization", "Bearer alpha");
        String apiToken = "alpha-token";
        Supplier<Object> registrySupplier = Object::new;
    }

    @Value
    static class AlphaThrottlingSettings implements FixSessionsPluginSettings<FixSessionsPlugin<?>> {
        String instanceId = "throttling";
    }

    @Value
    static class AlphaWrapperSettings implements FixSessionsPluginSettings<FixSessionsPlugin<?>> {
        String instanceId = "async-metrics";
        FixSessionsPluginSettings<?> delegateSettings;

        @Override
        public Set<Class<? extends FixSessionsPlugin<?>>> getPluginTypes() {
            Set<Class<? extends FixSessionsPlugin<?>>> types = new LinkedHashSet<>(FixSessionsPluginSettings.super.getPluginTypes());
            types.addAll(delegateSettings.getPluginTypes());
            return types;
        }
    }
}
