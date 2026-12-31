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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.file.FileComponentsStoreSettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.file.FileSessionsSettingsStoreSettings;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ComponentsEndpointsTest {

    private static final String TOKEN = "token";
    private static final String HELD_PROPERTY = "staffix.test.admin.component.held";
    private static final String TYPED_PROPERTY = "staffix.test.admin.component.typed";
    private static final String HELD = "${sysprop:" + HELD_PROPERTY + "}";
    private static final String TYPED = "${sysprop:" + TYPED_PROPERTY + "}";
    private static final String PUBLISHER = "components/alerts-publisher/publisher";
    private static final String STORE_IN_CODE = "components/messages-store/default";
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    private Path directory;
    private Path publisherFile;
    private FixEngine engine;
    private AdminApi adminApi;
    private HttpAdminApi exporter;
    private TestingAdminClient client;

    @BeforeEach
    void startAnEngineWithAComponentInAFile() throws IOException {
        System.setProperty(HELD_PROPERTY, "held-value");
        System.setProperty(TYPED_PROPERTY, "typed-value");
        Path components = Files.createDirectory(directory.resolve("components"));
        publisherFile = components.resolve("publisher.yaml");
        Files.writeString(publisherFile, "schemaVersion: 1\n"
                + "type: TestingAlertsPublisherSettings\n"
                + "instanceId: publisher\n"
                + "url: http://alerts\n"
                + "signature: " + HELD + "\n"
                + "proxyPassword: hunter1\n"
                + "headers: { Tenant: hunter2 }\n"
                + "options: { room: ops, apiKey: hunter3 }\n");
        FixApplication application = mock(FixApplication.class);
        when(application.getDictionaryId()).thenReturn(FixDictionaryId.of(FixRegularVersion.VERSION_44));
        engine = FixEngineBuilder.builder()
                .instanceId("engine")
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .instanceId("code")
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().build())
                        .build())
                .componentsStore(FileComponentsStoreSettings.builder().instanceId("files").directory(components.toFile()).build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder()
                        .application(ComponentSettings.DEFAULT_INSTANCE_ID, application)
                        .build())
                .fixSessionsSettingsStore(FileSessionsSettingsStoreSettings.builder()
                        .fixSessionSettingsDirectory(Files.createDirectory(directory.resolve("sessions")).toFile())
                        .build())
                .build()
                .instance();
        engine.start();
        exporter = new HttpAdminApi(HttpAdminApiSettings.builder().bindAddress("127.0.0.1").port(0).apiToken(TOKEN).build());
        adminApi = mock(AdminApi.class, delegatesTo(engine));
        exporter.export(adminApi);
        client = new TestingAdminClient(exporter, "/engines/engine/v1/", TOKEN);
    }

    @AfterEach
    void stopTheEngine() {
        exporter.shutdown(Deadline.of(Duration.ofSeconds(1)));
        engine.stop(Deadline.unlimited());
        System.clearProperty(HELD_PROPERTY);
        System.clearProperty(TYPED_PROPERTY);
    }

    private ObjectNode read(String component) throws Exception {
        HttpResponse<String> response = client.call("GET", component, null);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return (ObjectNode) JSON.readTree(response.body());
    }

    private HttpResponse<String> replace(String component, ObjectNode document) throws Exception {
        return client.call("PUT", component + "?restart=false", document.toString());
    }

    private HttpResponse<String> add(String store, String document) throws Exception {
        return client.call("POST", "components-stores/" + store + "/components", document);
    }

    private HttpResponse<String> testNew(String store, String document) throws Exception {
        return client.call("POST", "components-stores/" + store + "/components/test", document);
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
    }

    private TestingAlertsPublisherSettings running(String instanceId) {
        return ((AdminApi) engine).getComponentsSettings().stream()
                .filter(TestingAlertsPublisherSettings.class::isInstance)
                .map(TestingAlertsPublisherSettings.class::cast)
                .filter(settings -> settings.getInstanceId().equals(instanceId))
                .findFirst().orElseThrow();
    }

    private String saved() throws IOException {
        return Files.readString(publisherFile);
    }

    @Test
    void aComponentIsReadAsItsDocumentWithoutItsSecrets() throws Exception {
        ObjectNode publisher = read(PUBLISHER);

        assertThat(publisher).isEqualTo(JSON.readTree("{\"schemaVersion\":1,\"type\":\"TestingAlertsPublisherSettings\","
                + "\"instanceId\":\"publisher\",\"url\":\"http://alerts\",\"signature\":\"" + HELD + "\",\"proxyPassword\":\"******\","
                + "\"headers\":{\"Tenant\":\"******\"},\"options\":{\"room\":\"ops\",\"apiKey\":\"******\"}}"));
    }

    @Test
    void aComponentDeclaredInCodeHasADocumentToo() throws Exception {
        assertThat(read(STORE_IN_CODE)).isEqualTo(JSON.readTree("{\"schemaVersion\":1,\"type\":\"MemoryMessageStoreSettings\"}"));

        assertStatus(replace(STORE_IN_CODE, read(STORE_IN_CODE).put("maxEntriesInMemory", 7)), 204);

        assertThat(read(STORE_IN_CODE).path("maxEntriesInMemory").intValue()).isEqualTo(7);
    }

    @Test
    void aChangeKeepsTheSecretsAndThePlaceholdersSentBack() throws Exception {
        System.setProperty(HELD_PROPERTY, "changed-since");

        assertStatus(replace(PUBLISHER, read(PUBLISHER).put("timeout", "PT9S")), 204);

        TestingAlertsPublisherSettings publisher = running("publisher");
        assertThat(publisher.getTimeout()).isEqualTo(Duration.ofSeconds(9));
        assertThat(publisher.getSignature()).isEqualTo("held-value");
        assertThat(publisher.getProxyPassword()).isEqualTo("hunter1");
        assertThat(publisher.getHeaders()).containsEntry("Tenant", "hunter2");
        assertThat(publisher.getOptions()).containsEntry("apiKey", "hunter3");
        assertThat(saved()).contains(HELD, "PT9S", "hunter1", "hunter2", "hunter3").doesNotContain("held-value", "changed-since", "******");
        assertThat(saved()).as("a YAML document, as the store's others").doesNotStartWith("{");
    }

    @Test
    void aTypedPlaceholderIsResolvedAndSavedAsTyped() throws Exception {
        System.setProperty(TYPED_PROPERTY, "PT7S");

        assertStatus(replace(PUBLISHER, read(PUBLISHER).put("timeout", TYPED)), 204);

        assertThat(running("publisher").getTimeout()).isEqualTo(Duration.ofSeconds(7));
        assertThat(saved()).contains(TYPED).doesNotContain("PT7S");
        assertThat(read(PUBLISHER).path("timeout").textValue()).isEqualTo(TYPED);
    }

    @Test
    void aPlainValueOrTheDefaultReplacesThePlaceholderOfASettingThatIsNoSecret() throws Exception {
        System.setProperty(TYPED_PROPERTY, "PT7S");
        assertStatus(replace(PUBLISHER, read(PUBLISHER).put("timeout", TYPED)), 204);
        ObjectNode withoutTimeout = read(PUBLISHER);
        withoutTimeout.remove("timeout");

        assertStatus(replace(PUBLISHER, read(PUBLISHER).put("timeout", "PT8S")), 204);
        assertThat(running("publisher").getTimeout()).isEqualTo(Duration.ofSeconds(8));
        assertThat(saved()).contains("PT8S", HELD).doesNotContain(TYPED);

        assertStatus(replace(PUBLISHER, read(PUBLISHER).put("timeout", TYPED)), 204);
        assertStatus(replace(PUBLISHER, withoutTimeout), 204);
        assertThat(running("publisher").getTimeout()).isEqualTo(TestingAlertsPublisherSettings.builder().build().getTimeout());
        assertThat(saved()).contains(HELD).doesNotContain(TYPED);
    }

    @Test
    void thePlaceholderOfASecretIsReplacedByAnotherButNotByAPlainValue() throws Exception {
        String before = saved();
        assertStatus(replace(PUBLISHER, read(PUBLISHER).put("signature", "plain")), 409);
        assertThat(running("publisher").getSignature()).isEqualTo("held-value");
        assertThat(saved()).isEqualTo(before);

        assertStatus(replace(PUBLISHER, read(PUBLISHER).put("signature", TYPED)), 204);
        assertThat(running("publisher").getSignature()).isEqualTo("typed-value");
        assertThat(saved()).contains(TYPED).doesNotContain(HELD, "typed-value");
    }

    @Test
    void thePlaceholderRulesHoldInAMemoryStoreToo() throws Exception {
        assertStatus(add("code", "{\"schemaVersion\":1,\"type\":\"TestingAlertsPublisherSettings\",\"instanceId\":\"kept\",\"signature\":\""
                + TYPED + "\"}"), 201);
        ObjectNode kept = read("components/alerts-publisher/kept");

        assertStatus(replace("components/alerts-publisher/kept", kept.deepCopy().put("signature", "plain")), 409);
        assertStatus(replace("components/alerts-publisher/kept", kept.put("url", "http://other")), 204);

        assertThat(running("kept").getSignature()).isEqualTo("typed-value");
        assertThat(read("components/alerts-publisher/kept").path("signature").textValue()).isEqualTo(TYPED);
    }

    @Test
    void theRefusalOfAPlainValueDoesNotTellTheSecretInAPlaceholder() throws Exception {
        for (String telling : List.of("${sysprop:" + TYPED_PROPERTY + ":hunter9}", "hunter9" + TYPED)) {
            assertStatus(replace(PUBLISHER, read(PUBLISHER).put("signature", telling)), 204);

            HttpResponse<String> response = replace(PUBLISHER, read(PUBLISHER).put("signature", "plain"));

            assertStatus(response, 409);
            assertThat(response.body()).contains("signature is configured as a placeholder").doesNotContain("hunter9");
        }
    }

    @Test
    void aValueRefusedByTheEngineIsNamedByItsPlaceholder() throws Exception {
        System.setProperty(TYPED_PROPERTY, "PT-7S");
        ObjectNode invalid = read(PUBLISHER).put("timeout", TYPED);

        for (HttpResponse<String> response : List.of(replace(PUBLISHER, invalid),
                add("files", "{\"schemaVersion\":1,\"type\":\"TestingAlertsPublisherSettings\",\"instanceId\":\"second\",\"timeout\":\"" + TYPED + "\"}"))) {
            assertStatus(response, 400);
            assertThat(response.body()).contains("timeout must be positive, got the value of " + TYPED + ", not shown as it may be a secret").doesNotContain("PT-7S");
        }
    }

    @Test
    void aValueThatLooksLikeAPlaceholderIsNotResolvedAgain() throws Exception {
        for (String value : List.of("ab${cd", "a${" + HELD_PROPERTY + "}b")) {
            System.setProperty(TYPED_PROPERTY, value);
            assertStatus(replace(PUBLISHER, read(PUBLISHER).put("signature", HELD)), 204);
            assertStatus(replace(PUBLISHER, read(PUBLISHER).put("signature", TYPED)), 204);

            assertStatus(replace(PUBLISHER, read(PUBLISHER).put("url", "http://other")), 204);

            assertThat(running("publisher").getSignature()).isEqualTo(value);
            assertThat(saved()).contains(TYPED).doesNotContain(value);
        }
    }

    @ParameterizedTest
    @CsvSource({"restart=true,true,false", "restart=false&acceptMessagesLoss=true,false,true", "restart=true&acceptMessagesLoss=false,true,false"})
    void whatAReplacementAsksForReachesTheEngine(String query, boolean restart, boolean acceptMessagesLoss) throws Exception {
        assertStatus(client.call("PUT", PUBLISHER + "?" + query, read(PUBLISHER).toString()), 204);

        verify(adminApi).replaceComponent(any(), eq(restart), eq(acceptMessagesLoss));
    }

    @Test
    void theStoreOfASessionIsReplacedByOneWithoutItsMessagesOnlyWhenTheLossIsAccepted() throws Exception {
        adminApi.addFixSessionSettings(ComponentSettings.DEFAULT_INSTANCE_ID, FixSessionSettings.builder()
                .fixSessionId(FixSessionId.of("alpha", FixRegularVersion.VERSION_44, "SENDER", "ALPHA"))
                .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
                .fixAlertsPublisherInstanceId("publisher")
                .build());
        String changed = read(STORE_IN_CODE).put("maxEntriesInMemory", 7).toString();

        HttpResponse<String> refused = client.call("PUT", STORE_IN_CODE + "?restart=false", changed);

        assertStatus(refused, 409);
        assertThat(refused.body()).contains("may lose the stored messages", "default.alpha");
        assertThat(read(STORE_IN_CODE).has("maxEntriesInMemory")).isFalse();
        assertStatus(client.call("PUT", STORE_IN_CODE + "?restart=false&acceptMessagesLoss=true", changed), 204);
        assertThat(read(STORE_IN_CODE).path("maxEntriesInMemory").intValue()).isEqualTo(7);
    }

    @Test
    void theSessionsThatFailedToRestartAreTold() throws Exception {
        doThrow(new IllegalStateException("these sessions failed to restart on it: [default.alpha]"))
                .when(adminApi).replaceComponent(any(), anyBoolean(), anyBoolean());

        HttpResponse<String> response = client.call("PUT", PUBLISHER + "?restart=true", read(PUBLISHER).toString());

        assertStatus(response, 409);
        assertThat(response.body()).contains("these sessions failed to restart on it: [default.alpha]");
    }

    @Test
    void anInvalidDocumentIsABadRequestThatChangesNothing() throws Exception {
        String before = saved();
        System.clearProperty(TYPED_PROPERTY);

        for (ObjectNode invalid : List.of(
                read(PUBLISHER).put("timeout", "soon"),
                read(PUBLISHER).put("unknown", 1),
                read(PUBLISHER).put("url", TYPED),
                read(PUBLISHER).put("instanceId", "renamed"),
                read(PUBLISHER).put("type", "MemoryMessageStoreSettings"),
                JSON.createObjectNode())) {
            assertStatus(replace(PUBLISHER, invalid), 400);
        }
        for (String invalid : List.of("", "null", "[]", "{", "{\"schemaVersion\":1}")) {
            assertStatus(client.call("PUT", PUBLISHER + "?restart=false", invalid), 400);
            assertStatus(add("files", invalid), 400);
        }
        assertStatus(client.call("PUT", PUBLISHER + "?restart=true&acceptMessagesLoss=maybe", read(PUBLISHER).toString()), 400);
        assertStatus(client.call("PUT", PUBLISHER, read(PUBLISHER).toString()), 400);
        assertThat(saved()).isEqualTo(before);
    }

    @Test
    void theDocumentOfAnotherTypeIsABadRequest() throws Exception {
        ObjectNode anotherType = read(PUBLISHER).removeAll().put("schemaVersion", 1).put("type", "MemoryMessageStoreSettings");

        HttpResponse<String> response = replace(PUBLISHER, anotherType);

        assertStatus(response, 400);
        assertThat(response.body()).contains("which cannot replace the TestingAlertsPublisherSettings");
    }

    @Test
    void anAddedComponentIsSavedAndFoundAtItsLocation() throws Exception {
        HttpResponse<String> added = add("files", "{\"schemaVersion\":1,\"type\":\"TestingAlertsPublisherSettings\",\"instanceId\":\"second\",\"url\":\"" + TYPED + "\"}");

        assertStatus(added, 201);
        assertThat(added.headers().firstValue("Location")).hasValue("/engines/engine/v1/components/alerts-publisher/second");
        assertThat(running("second").getUrl()).isEqualTo("typed-value");
        assertThat(read("components/alerts-publisher/second").path("url").textValue()).isEqualTo(TYPED);
        assertThat(publisherFile.resolveSibling("alerts-publisher.second.yaml")).content().contains(TYPED).doesNotContain("typed-value");
    }

    @Test
    void whatCannotBeAddedIsRefused() throws Exception {
        assertStatus(add("files", read(PUBLISHER).toString()), 400);
        assertStatus(add("files", "{\"schemaVersion\":1,\"type\":\"TestingAlertsPublisherSettings\",\"instanceId\":\"publisher\"}"), 409);
        assertStatus(add("unknown", "{\"schemaVersion\":1,\"type\":\"TestingAlertsPublisherSettings\"}"), 404);
    }

    @Test
    void aNewComponentIsTriedWithoutBeingAdded() throws Exception {
        String components = client.call("GET", "components", null).body();
        String second = "{\"schemaVersion\":1,\"type\":\"TestingAlertsPublisherSettings\",\"instanceId\":\"second\"";

        HttpResponse<String> reached = testNew("files", second + ",\"url\":\"" + TYPED + "\"}");
        assertStatus(reached, 200);
        assertThat(reached.body()).isEqualTo("{\"tried\":\"typed-value answers\"}");

        HttpResponse<String> nothingToTry = testNew("files", second + "}");
        assertStatus(nothingToTry, 200);
        assertThat(nothingToTry.body()).isEqualTo("{}");

        HttpResponse<String> failed = testNew("files", second + ",\"url\":\"" + TestingAlertsPublisherSettings.UNREACHABLE_URL + "\"}");
        assertStatus(failed, 409);
        assertThat(failed.body()).contains("The test of ", "ConnectException: refused");

        assertThat(client.call("GET", "components", null).body()).isEqualTo(components);
        assertThat(publisherFile.resolveSibling("alerts-publisher.second.yaml")).doesNotExist();
    }

    @Test
    void aReplacementIsTriedWithTheSecretsTheComponentHasWithoutReplacingIt() throws Exception {
        String before = saved();
        ArgumentCaptor<ComponentDefinition<?>> tried = ArgumentCaptor.captor();

        HttpResponse<String> response = client.call("POST", PUBLISHER + "/test", read(PUBLISHER).put("url", "http://other").toString());

        assertStatus(response, 200);
        assertThat(response.body()).isEqualTo("{\"tried\":\"http://other answers\"}");
        verify(adminApi).testComponent(tried.capture(), any());
        TestingAlertsPublisherSettings settings = (TestingAlertsPublisherSettings) tried.getValue().getSettings();
        assertThat(settings.getSignature()).isEqualTo("held-value");
        assertThat(settings.getProxyPassword()).isEqualTo("hunter1");
        assertThat(settings.getHeaders()).containsEntry("Tenant", "hunter2");
        assertThat(running("publisher").getUrl()).isEqualTo("http://alerts");
        assertThat(saved()).isEqualTo(before);
    }

    @Test
    void whatCannotBeTriedIsRefusedAsWhenItIsSaved() throws Exception {
        String invalid = read(PUBLISHER).put("timeout", "PT-7S").toString();

        assertStatus(client.call("POST", PUBLISHER + "/test", invalid), 400);
        assertStatus(testNew("files", read(PUBLISHER).toString()), 400);
        assertStatus(testNew("files", "{\"schemaVersion\":1,\"type\":\"TestingAlertsPublisherSettings\",\"timeout\":\"PT-7S\"}"), 400);
        assertStatus(testNew("unknown", "{\"schemaVersion\":1,\"type\":\"TestingAlertsPublisherSettings\"}"), 404);
        assertStatus(client.call("POST", "components/alerts-publisher/unknown/test", read(PUBLISHER).toString()), 404);
        assertStatus(client.call("GET", PUBLISHER + "/test", null), 405);
    }

    @Test
    void aRemovedComponentIsGoneFromTheEngineAndItsStore() throws Exception {
        assertStatus(client.call("DELETE", PUBLISHER, null), 204);

        assertThat(publisherFile).doesNotExist();
        assertStatus(client.call("GET", PUBLISHER, null), 404);
        assertStatus(client.call("DELETE", PUBLISHER, null), 404);
        assertStatus(client.call("DELETE", STORE_IN_CODE, null), 409);
    }
}
