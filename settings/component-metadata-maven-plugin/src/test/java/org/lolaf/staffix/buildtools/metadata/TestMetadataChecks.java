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
package org.lolaf.staffix.buildtools.metadata;

import com.example.metadata.UserStoreSettings;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.Builder;
import lombok.Getter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.buildtools.metadata.fixture.generate.ReferencingSettings;
import org.lolaf.staffix.buildtools.metadata.fixture.generate.StoreSettings;
import org.lolaf.staffix.buildtools.metadata.fixture.generate.WrapperSettings;
import org.lolaf.staffix.buildtools.metadata.fixture.spring.FixtureStoreProps;
import org.lolaf.staffix.buildtools.metadata.fixture.spring.UnlinkedProps;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

class TestMetadataChecks {

    private static final Component WRAPPER = new Component(WrapperSettings.class, "messages-store");

    @TempDir
    Path classesDirectory;

    @Test
    void aModuleWithEveryGuideAndLinkKeepsTheRules() throws IOException {
        writeGuideBeside(WrapperSettings.class);
        writeGuideBeside(FixtureStoreProps.class);

        assertThat(MetadataChecks.problems(classesDirectory, List.of(WRAPPER),
                List.of(WrapperSettings.class, FixtureStoreProps.class), true)).isEmpty();
    }

    @Test
    void reportsAMissingGuideAnUnlinkedPropertiesClassAndAnOrphanedGuide() throws IOException {
        writeGuideBeside(StoreSettings.class);

        assertThat(MetadataChecks.problems(classesDirectory, List.of(WRAPPER),
                List.of(WrapperSettings.class, StoreSettings.class, UnlinkedProps.class), true)).containsExactly(
                "No guide for " + WrapperSettings.class.getName() + ": write WrapperSettings.guide.yaml in"
                        + " src/main/resources beside it",
                UnlinkedProps.class.getName() + " has @ConfigurationProperties but no @ConfiguresComponent",
                StoreSettings.class.getName() + ".guide.yaml belongs to no component nor @ConfiguresComponent class");
    }

    @Test
    void onlyReportsAnOrphanedGuideUnlessStrict() throws IOException {
        writeGuideBeside(StoreSettings.class);

        assertThat(MetadataChecks.problems(classesDirectory, List.of(WRAPPER),
                List.of(WrapperSettings.class, StoreSettings.class, UnlinkedProps.class), false)).containsExactly(
                StoreSettings.class.getName() + ".guide.yaml belongs to no component nor @ConfiguresComponent class");
    }

    @Test
    void aMissingDirectoryHasNoOrphanedGuide() throws IOException {
        assertThat(MetadataChecks.problems(classesDirectory.resolve("missing"), List.of(), List.of(), true)).isEmpty();
    }

    @Test
    void reportsTheCodeInTheSettingsADocumentHolds() {
        ComponentSchemaGenerator generator = new ComponentSchemaGenerator(new SourceIndex(List.of(Path.of("src/test/java")), true));
        Component references = new Component(ReferencingSettings.class, "messages-store");
        Component factory = new Component(FixedSettings.class, "fixture-fixed");

        assertThat(MetadataChecks.settingsNoDocumentHolds(WRAPPER, generator.generate(WRAPPER, "group", "artifact"))).containsExactly(
                "WrapperSettings.idleStrategy is a java.util.function.Supplier<java.lang.Object>: make it data, or name the object with an ObjectRef",
                "WrapperSettings.executor is a java.util.concurrent.ScheduledExecutorService: make it data, or name the object with an ObjectRef");
        assertThat(MetadataChecks.settingsNoDocumentHolds(references, generator.generate(references, "group", "artifact"))).isEmpty();
        assertThat(MetadataChecks.settingsNoDocumentHolds(factory, generator.generate(factory, "group", "artifact"))).isEmpty();
    }

    @Test
    void reportsTheSettingsNamedAsADocumentsOwnProperties() {
        ObjectNode schema = JsonNodeFactory.instance.objectNode();
        schema.putObject("properties").put("type", "").put("schemaVersion", "").put("name", "");

        assertThat(MetadataChecks.settingsNoDocumentHolds(WRAPPER, schema)).containsExactly(
                "WrapperSettings.type has a name that component documents use themselves: rename it",
                "WrapperSettings.schemaVersion has a name that component documents use themselves: rename it");
    }

    @Test
    void nestedSettingsOfAnyPackageAreData() {
        ComponentSchemaGenerator generator = new ComponentSchemaGenerator(new SourceIndex(List.of(Path.of("src/test/java")), true));
        Component store = new Component(UserStoreSettings.class, "fixture-store");

        assertThat(MetadataChecks.settingsNoDocumentHolds(store, generator.generate(store, "com.example", "store"))).isEmpty();
    }

    private void writeGuideBeside(Class<?> type) throws IOException {
        Path guide = ComponentGuide.besideClass(type, classesDirectory);
        Files.createDirectories(guide.getParent());
        Files.writeString(guide, "summary: A fixture.\n");
    }

    @Getter
    @Builder
    @ComponentKind("fixture-fixed")
    public static class FixedSettings {

        private final Supplier<Object> code;
    }
}
