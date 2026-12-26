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
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.stores.components.file.FileComponentsStoreSettings;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.messages.memory.MemoryMessageStoreSettings;
import org.lolaf.staffix.stores.sessions.file.FileSessionsSettingsStoreSettings;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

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
    private final HttpClient client = HttpClient.newHttpClient();
    private FixEngine engine;
    private HttpAdminApi exporter;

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
        engine = FixEngineBuilder.builder()
                .instanceId("engine")
                .componentsStore(MemoryComponentsStoreSettings.builder()
                        .instanceId("code")
                        .fixMessagesStore(MemoryMessageStoreSettings.builder().build())
                        .build())
                .componentsStore(FileComponentsStoreSettings.builder().instanceId("files").directory(components.toFile()).build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder()
                        .application(InstanceProvider.DEFAULT_INSTANCE_ID, mock(FixApplication.class))
                        .build())
                .fixSessionsSettingsStore(FileSessionsSettingsStoreSettings.builder()
                        .fixSessionSettingsDirectory(Files.createDirectory(directory.resolve("sessions")).toFile())
                        .build())
                .build()
                .instance();
        engine.start();
        exporter = new HttpAdminApi(HttpAdminApiSettings.builder().bindAddress("127.0.0.1").port(0).apiToken(TOKEN).build());
        exporter.export((AdminApi) engine);
    }

    @AfterEach
    void stopTheEngine() {
        exporter.shutdown(Deadline.of(Duration.ofSeconds(1)));
        engine.stop(Deadline.unlimited());
        System.clearProperty(HELD_PROPERTY);
        System.clearProperty(TYPED_PROPERTY);
    }

    private HttpResponse<String> call(String method, String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + exporter.getAddress().getPort() + "/engines/engine/v1/" + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + TOKEN)
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private ObjectNode read(String component) throws Exception {
        HttpResponse<String> response = call("GET", component, "");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return (ObjectNode) JSON.readTree(response.body());
    }

    private HttpResponse<String> replace(String component, ObjectNode document) throws Exception {
        return call("PUT", component + "?restart=false", document.toString());
    }

    private HttpResponse<String> add(String store, String document) throws Exception {
        return call("POST", "components-stores/" + store + "/components", document);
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
    void aPlaceholderIsReplacedByAnotherButNotByAPlainValue() throws Exception {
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
            assertThat(response.body()).contains("timeout must be positive, got what " + TYPED + " resolves to").doesNotContain("PT-7S");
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
            assertStatus(call("PUT", PUBLISHER + "?restart=false", invalid), 400);
            assertStatus(add("files", invalid), 400);
        }
        assertStatus(call("PUT", PUBLISHER, read(PUBLISHER).toString()), 400);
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
    void aRemovedComponentIsGoneFromTheEngineAndItsStore() throws Exception {
        assertStatus(call("DELETE", PUBLISHER, ""), 204);

        assertThat(publisherFile).doesNotExist();
        assertStatus(call("GET", PUBLISHER, ""), 404);
        assertStatus(call("DELETE", PUBLISHER, ""), 404);
        assertStatus(call("DELETE", STORE_IN_CODE, ""), 409);
    }
}
