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
package org.lolaf.staffix.sessions.settings.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.victools.jsonschema.generator.*;
import com.github.victools.jsonschema.module.jackson.JacksonModule;
import com.github.victools.jsonschema.module.jackson.JacksonOption;
import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.buildtools.schema.ConstraintKeywords;
import org.lolaf.staffix.buildtools.schema.SettingsJavadoc;
import org.lolaf.staffix.buildtools.schema.ValueSchemas;
import org.lolaf.staffix.settings.placeholders.DocumentUpgrader;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Generates a JSON Schema (Draft 2020-12) describing a session settings document, derived from
 * {@link FixSessionSettingsDocument} together with its annotations and the limits {@link FixSessionSettings} declares.
 * <p>
 * Because the schema is generated from the model rather than maintained by hand, it cannot drift from what the loader
 * actually accepts. The file store copies it next to its {@code *.yaml} session files so editors (IntelliJ, or
 * VS Code with the Red Hat YAML extension) can offer autocomplete, inline documentation and validation when a file
 * declares {@code # yaml-language-server: $schema=<file>}.
 * <p>
 * This class runs at <em>build</em> time only: {@link #main(String[])} is invoked by the {@code exec-maven-plugin}
 * during {@code process-classes}, writing the schema into {@code target/classes} so it is packaged in this module's
 * jar. At runtime the schema is read back from that jar by {@link FixSessionSettingsJsonSchema#openPackagedSchema()}.
 * <p>
 * <strong>Nothing on the runtime path may reference this class.</strong> The {@code com.github.victools} dependencies
 * are declared {@code optional} and so are absent from a consuming application, and merely invoking a method here is
 * enough to make the JVM link the class and fail with {@link NoClassDefFoundError} — verifying {@link #generate(List)}
 * resolves {@code com.github.victools.jsonschema.generator.Module}, whether or not that method is ever called. That is
 * why the runtime-facing constant and accessor live in the dependency-free
 * {@link FixSessionSettingsJsonSchema} instead, and a test asserts this class stays out of its constant pool.
 */
@UtilityClass
public class FixSessionSettingsJsonSchemaGenerator {

    private static final ObjectMapper VALUES = new ObjectMapper();
    private static final Set<String> SCALAR_TYPES = new HashSet<>(Arrays.asList("string", "integer", "number", "boolean"));

    private static final String PLACEHOLDER_PATTERN = ".*\\$\\{[^}]+}.*";

    /**
     * Where each described class's source sits under a source root: the API's, whose javadoc is the description, and
     * this module's, for the fields only a document has.
     */
    private static final List<String> DESCRIBED_SOURCES = List.of(
            "org/lolaf/staffix/api/session/FixSessionSettings.java",
            "org/lolaf/staffix/api/session/FixSessionId.java",
            "org/lolaf/staffix/sessions/settings/document/FixSessionSettingsDocument.java");

    /**
     * @param sourceRoots the API's and this module's {@code src/main/java}, where the descriptions are read from
     */
    public static String generate(List<Path> sourceRoots) throws IOException {
        return generate(sourceRoots, true);
    }

    /**
     * As {@link #generate(List)}, without the {@code ${...}} placeholder a file may write in place of a value.
     */
    public static String generateResolved(List<Path> sourceRoots) throws IOException {
        return generate(sourceRoots, false);
    }

    private static String generate(List<Path> sourceRoots, boolean placeholders) throws IOException {
        JacksonModule jacksonModule = new JacksonModule(
                JacksonOption.RESPECT_JSONPROPERTY_ORDER,
                JacksonOption.FLATTENED_ENUMS_FROM_JSONVALUE);

        SchemaGeneratorConfigBuilder configBuilder =
                new SchemaGeneratorConfigBuilder(SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON)
                        .with(jacksonModule);
        configBuilder.forTypesInGeneral().withCustomDefinitionProvider(FixSessionSettingsJsonSchemaGenerator::valueDefinition);

        SchemaGeneratorConfig config = configBuilder.build();
        ObjectNode schema = new SchemaGenerator(config).generateSchema(FixSessionSettingsDocument.class);
        constrain(schema, FixSessionSettingsDocument.class);
        enumerateFixVersions(schema);
        pinSchemaVersion(schema);
        if (placeholders) {
            widenScalarsForPlaceholders(schema);
        }
        describe(schema, FixSessionSettingsDocument.class, readJavadoc(sourceRoots), defaults());
        return schema.toPrettyString();
    }

    /**
     * Lets any non-enum scalar also be written as a {@code ${...}} placeholder, which is a string whatever
     * the field's declared type.
     *
     * <p>Applied to the generated schema rather than through a custom definition provider, which would
     * have to reproduce each declared type to wrap it. Enums keep their exact declaration so an editor
     * still completes them and says which constants are allowed on a typo - and an enum is not the kind of
     * value that varies by environment.
     */
    private static void widenScalarsForPlaceholders(ObjectNode schema) {
        for (String container : new String[]{"properties", "$defs", "definitions"}) {
            JsonNode nested = schema.get(container);
            if (nested instanceof ObjectNode) {
                ObjectNode object = (ObjectNode) nested;
                List<String> names = new ArrayList<>();
                object.fieldNames().forEachRemaining(names::add);
                names.forEach(name -> widenMember(object, name));
            }
        }
        JsonNode items = schema.get("items");
        if (items instanceof ObjectNode) {
            widenMember(schema, "items");
        }
    }

    private static void widenMember(ObjectNode parent, String name) {
        JsonNode member = parent.get(name);
        if (!(member instanceof ObjectNode)) {
            return;
        }
        ObjectNode node = (ObjectNode) member;
        if (isWidenableScalar(node)) {
            ObjectNode widened = node.objectNode();
            widened.putArray("anyOf").add(node.deepCopy()).add(placeholderSchema(node));
            parent.set(name, widened);
        } else {
            widenScalarsForPlaceholders(node);
        }
    }

    private static boolean isWidenableScalar(ObjectNode node) {
        JsonNode type = node.get("type");
        return type != null && type.isTextual() && !node.has("enum") && !node.has("const")
                && SCALAR_TYPES.contains(type.textValue());
    }

    private static ObjectNode placeholderSchema(ObjectNode sibling) {
        ObjectNode placeholder = sibling.objectNode();
        placeholder.put("type", "string");
        placeholder.put("pattern", PLACEHOLDER_PATTERN);
        placeholder.put("description", "A ${...} placeholder, resolved when the file is loaded");
        return placeholder;
    }

    /**
     * Only the versions {@link FixRegularVersion#fromString(String)} reads back are valid, so the schema lists them.
     */
    private static void enumerateFixVersions(ObjectNode schema) {
        ObjectNode fixVersion = (ObjectNode) schema.path("properties").path("fixSessionId").path("properties").path("fixVersion");
        fixVersion.remove(List.of("minLength", "pattern"));
        ArrayNode versions = fixVersion.putArray("enum");
        Arrays.stream(FixRegularVersion.values()).map(FixRegularVersion::toString).forEach(versions::add);
    }

    private static void pinSchemaVersion(ObjectNode schema) {
        ((ObjectNode) schema.path("properties").path(DocumentUpgrader.SCHEMA_VERSION))
                .put("const", FixSessionSettingsDocument.CURRENT_SCHEMA_VERSION);
    }

    private static SettingsJavadoc readJavadoc(List<Path> sourceRoots) throws IOException {
        SettingsJavadoc javadoc = new SettingsJavadoc();
        for (String source : DESCRIBED_SOURCES) {
            Path file = sourceRoots.stream().map(root -> root.resolve(source)).filter(Files::isRegularFile).findFirst()
                    .orElseThrow(() -> new IOException(source + " is in none of " + sourceRoots));
            javadoc.read(file);
        }
        return javadoc;
    }

    /**
     * The values of settings built with nothing set, as a file would write them. The identity is a stand-in, and the
     * time zone is the build machine's, so neither is a default.
     */
    private static JsonNode defaults() {
        FixSessionSettings unset = FixSessionSettings.builder()
                .fixSessionId(FixSessionId.of("default", FixRegularVersion.VERSION_44, "sender", "target"))
                .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
                .build();
        ObjectNode defaults = FixSessionSettingsDocumentMapper.configure(new ObjectMapper())
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .valueToTree(ToFixSessionSettingsDocumentTransformer.toDocument(unset));
        defaults.remove(List.of(DocumentUpgrader.SCHEMA_VERSION, "fixSessionId", "fixSessionType"));
        defaults.with("sessionScheduleSettings").remove("timeZone");
        return defaults;
    }

    private static void describe(JsonNode objectSchema, Class<?> type, SettingsJavadoc javadoc, JsonNode defaults) {
        JsonNode properties = objectSchema.path("properties");
        for (Field field : type.getDeclaredFields()) {
            JsonNode property = properties.get(field.getName());
            if (Modifier.isStatic(field.getModifiers()) || !(property instanceof ObjectNode)) {
                continue;
            }
            String description = description(javadoc, type, field.getName());
            if (description != null) {
                ((ObjectNode) property).put("description", description);
            }
            Class<?> nested = nestedModelType(field);
            JsonNode fieldDefault = defaults.path(field.getName());
            if (nested == null) {
                if (isDefault(fieldDefault)) {
                    ((ObjectNode) property).set("default", fieldDefault);
                } else if (field.getType().isPrimitive()) {
                    // never unset, yet with no default a reader would take it for a setting whose null means something
                    ((ObjectNode) property).set("default", VALUES.valueToTree(Array.get(Array.newInstance(field.getType(), 1), 0)));
                }
            } else if (List.class.isAssignableFrom(field.getType())) {
                describe(property.path("items"), nested, javadoc, MissingNode.getInstance());
            } else {
                describe(property, nested, javadoc, fieldDefault);
            }
        }
    }

    /**
     * What is required comes from the document alone: a setting has a default for what a document leaves out.
     */
    private static void constrain(ObjectNode objectSchema, Class<?> type) {
        Set<String> required = new TreeSet<>();
        for (Field field : type.getDeclaredFields()) {
            JsonNode property = objectSchema.path("properties").path(field.getName());
            if (Modifier.isStatic(field.getModifiers()) || !(property instanceof ObjectNode)) {
                continue;
            }
            if (field.isAnnotationPresent(NotNull.class) || field.isAnnotationPresent(NotBlank.class)) {
                required.add(field.getName());
            }
            ConstraintKeywords.put((ObjectNode) property, field);
            settingsField(type, field.getName()).ifPresent(setting -> ConstraintKeywords.put((ObjectNode) property, setting));
            Class<?> nested = nestedModelType(field);
            if (nested != null) {
                constrain((ObjectNode) (List.class.isAssignableFrom(field.getType()) ? property.path("items") : property), nested);
            }
        }
        if (!required.isEmpty()) {
            required.forEach(objectSchema.putArray("required")::add);
        }
    }

    private static Optional<Field> settingsField(Class<?> documentType, String name) {
        try {
            return Optional.of(Class.forName(documentType.getName()
                    .replace(FixSessionSettingsDocument.class.getName(), FixSessionSettings.class.getName())).getDeclaredField(name));
        } catch (ReflectiveOperationException onlyInTheDocument) {
            return Optional.empty();
        }
    }

    /**
     * The API class's javadoc for the same field, else this module's for a field only a document has.
     */
    private static String description(SettingsJavadoc javadoc, Class<?> type, String field) {
        String className = type.getName().replace('$', '.');
        String apiClassName = type == FixSessionSettingsDocument.FixSessionId.class
                ? FixSessionId.class.getName()
                : className.replaceFirst("^" + Pattern.quote(FixSessionSettingsDocument.class.getName()),
                        FixSessionSettings.class.getName());
        String description = javadoc.describe(apiClassName, field);
        return description != null ? description : javadoc.describe(className, field);
    }

    private static Class<?> nestedModelType(Field field) {
        Type type = List.class.isAssignableFrom(field.getType()) && field.getGenericType() instanceof ParameterizedType
                ? ((ParameterizedType) field.getGenericType()).getActualTypeArguments()[0]
                : field.getType();
        return type instanceof Class && ((Class<?>) type).getName().startsWith(FixSessionSettingsDocument.class.getName() + "$")
                ? (Class<?>) type : null;
    }

    private static boolean isDefault(JsonNode value) {
        return !value.isMissingNode() && !value.isNull() && (value.isValueNode() || !value.isEmpty());
    }

    private static CustomDefinition valueDefinition(com.fasterxml.classmate.ResolvedType type, SchemaGenerationContext context) {
        return ValueSchemas.of(type.getErasedType(), ValueSchemas.Syntax.SETTINGS)
                .map(schema -> new CustomDefinition(schema, CustomDefinition.DefinitionType.INLINE,
                        CustomDefinition.AttributeInclusion.NO))
                .orElse(null);
    }

    /**
     * Writes the generated schema to the given file, and the resolved one next to it.
     */
    public static void writeTo(File file, List<Path> sourceRoots) throws IOException {
        Files.write(file.toPath(), generate(sourceRoots).getBytes(StandardCharsets.UTF_8));
        Files.write(new File(file.getParentFile(), FixSessionSettingsJsonSchema.RESOLVED_SCHEMA_FILE_NAME).toPath(),
                generateResolved(sourceRoots).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Build-time entry point, invoked by {@code exec-maven-plugin} during {@code process-classes}.
     * <p>
     * The destination is passed in rather than derived, because the pom needs that same path a second time to attach
     * the schema as a standalone build artifact. To stop the two from drifting apart, the path is validated here: it
     * must be named {@link FixSessionSettingsJsonSchema#SCHEMA_FILE_NAME} and sit in this class's package, which is where
     * {@link FixSessionSettingsJsonSchema#openPackagedSchema()} looks for it. Renaming the
     * constant without updating the pom (or the reverse) fails the build with the message below, instead of quietly
     * producing a jar whose schema cannot be found.
     *
     * @param args the file to write, i.e. the pom's {@code fix-session-settings-schema-file}, then the source roots the
     *             descriptions are read from
     */
    public static void main(String[] args) throws IOException {
        if (args.length < 2) {
            throw new IllegalArgumentException("Expected the schema file to write, then the source roots");
        }
        File file = new File(args[0]);
        String expectedPackagePath =
                FixSessionSettingsJsonSchemaGenerator.class.getPackage().getName().replace('.', File.separatorChar);
        if (!FixSessionSettingsJsonSchema.SCHEMA_FILE_NAME.equals(file.getName())
                || file.getParentFile() == null
                || !file.getParentFile().getPath().endsWith(expectedPackagePath)) {
            throw new IllegalArgumentException("Schema output path " + file + " is out of sync with the code: expected a"
                    + " file named " + FixSessionSettingsJsonSchema.SCHEMA_FILE_NAME + " under " + expectedPackagePath
                    + ". Update the pom's fix-session-settings-schema-file property or FixSessionSettingsJsonSchema.SCHEMA_FILE_NAME so they agree.");
        }
        File directory = file.getParentFile();
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IOException("Unable to create schema output directory " + directory);
        }
        writeTo(file, Arrays.stream(args, 1, args.length).map(Path::of).collect(Collectors.toList()));
        System.out.println("Generated FIX session settings JSON schema: " + file);
    }
}
