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

import com.fasterxml.jackson.core.JsonLocation;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.JacksonYAMLParseException;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import lombok.Getter;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.components.document.ComponentDocuments;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Keeps each component in a YAML file of a directory. The files are read in the order of their names, which are free: a
 * component is known by what its file holds, and saved to the file it was read from.
 */
@Slf4j
public class FileComponentsStore implements ComponentsStore {

    private static final String FILE_EXTENSION = ".yaml";
    private static final String IGNORED_FILE_EXTENSION = ".yml";
    private static final Pattern ID_IN_A_FILE_NAME = Pattern.compile("[A-Za-z0-9._-]+");

    @Getter
    private final String instanceId;
    @Getter
    private final List<ConfigValueResolver> configValueResolvers;
    private final Path directory;
    private final ObjectMapper mapper;
    private final ComponentDocuments documents;
    private final List<ComponentFile> components;

    protected FileComponentsStore(FileComponentsStoreSettings settings) {
        this.instanceId = settings.getInstanceId();
        this.configValueResolvers = settings.getConfigValueResolvers();
        if (settings.getDirectory() == null) {
            throw new IllegalArgumentException("The components store '" + instanceId + "' needs a directory");
        }
        this.directory = settings.getDirectory().toPath();
        this.mapper = new ObjectMapper(new YAMLFactory())
                .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.documents = new ComponentDocuments(configValueResolvers);
        this.components = new ArrayList<>();
    }

    @Override
    public synchronized List<ComponentDefinition> load() {
        configValueResolvers.forEach(ConfigValueResolver::refresh);
        components.clear();
        for (Path file : componentFiles()) {
            ComponentFile component = read(file);
            find(component).ifPresent(other -> {
                throw new IllegalArgumentException(file + " and " + other.getFile() + " define the same component: "
                        + describe(component));
            });
            components.add(component);
            log.info("Loaded {} from {}", describe(component), file);
        }
        return List.copyOf(components);
    }

    private List<Path> componentFiles() {
        if (Files.notExists(directory)) {
            log.warn("No component loaded: there is no directory {}", directory);
            return List.of();
        }
        if (!Files.isDirectory(directory)) {
            throw new IllegalArgumentException(directory + " is not a directory");
        }
        try (Stream<Path> files = Files.list(directory)) {
            List<Path> sorted = files.filter(Files::isRegularFile).sorted().collect(Collectors.toList());
            sorted.stream().filter(file -> file.toString().endsWith(IGNORED_FILE_EXTENSION))
                    .forEach(file -> log.warn("Ignored {}: the file of a component ends in {}", file, FILE_EXTENSION));
            return sorted.stream().filter(file -> file.toString().endsWith(FILE_EXTENSION)).collect(Collectors.toList());
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to list the components of " + directory, e);
        }
    }

    private ComponentFile read(Path file) {
        String document;
        try {
            document = Files.readString(file);
        } catch (IOException e) {
            throw new IllegalArgumentException("Unable to read " + file, e);
        }
        JsonNode parsed = parse(document, file);
        try {
            return new ComponentFile(documents.toSettings(parsed, file.toString()), document, ComponentDocuments.getPlaceholders(parsed), file);
        } catch (IllegalStateException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /**
     * The parser's own message quotes the file, secrets included, so neither it nor the exception goes any further.
     */
    private JsonNode parse(String document, Path file) {
        try {
            return mapper.readTree(document);
        } catch (JacksonYAMLParseException e) {
            throw new IllegalArgumentException(file + " is not valid YAML" + position(e));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(file + ": " + e.getOriginalMessage() + position(e));
        }
    }

    private static String position(JsonProcessingException e) {
        JsonLocation location = e.getLocation();
        return location == null ? "" : ", at line " + location.getLineNr() + ", column " + location.getColumnNr();
    }

    @Override
    public synchronized ComponentDefinition save(ComponentDefinition component) {
        Optional<ComponentFile> replaced = find(component);
        Path file = replaced.map(ComponentFile::getFile).orElseGet(() -> newFile(component.getSettings()));
        String document;
        try {
            document = documentToSave(component, replaced, file);
            Files.createDirectories(directory);
            write(file, document);
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to save " + describe(component) + " to " + file, e);
        }
        ComponentFile saved = new ComponentFile(component.getSettings(), document, ComponentDocuments.getPlaceholders(parse(document, file)), file);
        replaced.ifPresentOrElse(other -> components.set(components.indexOf(other), saved), () -> components.add(saved));
        return saved;
    }

    /**
     * The document as sent, comments included, unless a placeholder is put back.
     */
    private String documentToSave(ComponentDefinition component, Optional<ComponentFile> replaced, Path file) throws JsonProcessingException {
        InstanceProvider<?> settings = component.getSettings();
        JsonNode sent = component.getDocument().isPresent() ? parse(component.getDocument().get(), file) : documents.toDocument(settings);
        JsonNode kept = replaced.isEmpty() ? sent
                : documents.keepPlaceholders(sent, settings, parse(replaced.get().getContent(), file), replaced.get().getSettings(), file.toString());
        return component.getDocument().isPresent() && kept.equals(sent) ? component.getDocument().get() : mapper.writeValueAsString(kept);
    }

    private Path newFile(InstanceProvider<?> settings) {
        String id = settings.getInstanceId();
        if (!ID_IN_A_FILE_NAME.matcher(id).matches()) {
            throw new IllegalArgumentException("The instance id '" + id + "' cannot name a file: only letters, digits, '.',"
                    + " '_' and '-' can");
        }
        String type = settings instanceof FixSessionsPluginSettings ? "." + settings.getClass().getSimpleName() : "";
        Path file = directory.resolve(ComponentDocuments.getKind(settings) + type + "." + id + FILE_EXTENSION);
        if (Files.exists(file)) {
            throw new IllegalStateException(file + " exists already and is not the file of this component");
        }
        return file;
    }

    /**
     * Never leaves half a file, which would stop the next start. A new file is only readable by its owner, as it may hold
     * a secret.
     */
    private void write(Path file, String document) throws IOException {
        Path written = Files.createTempFile(directory, file.getFileName().toString(), ".tmp");
        try {
            Files.write(written, document.getBytes(StandardCharsets.UTF_8));
            if (Files.exists(file) && Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
                Files.setPosixFilePermissions(written, Files.getPosixFilePermissions(file));
            }
            Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(written);
        }
    }

    @Override
    public synchronized void remove(ComponentDefinition component) {
        find(component).ifPresent(stored -> {
            try {
                Files.deleteIfExists(stored.getFile());
            } catch (IOException e) {
                throw new UncheckedIOException("Unable to delete " + stored.getFile(), e);
            }
            components.remove(stored);
        });
    }

    private Optional<ComponentFile> find(ComponentDefinition component) {
        return components.stream().filter(component::isSameComponent).findFirst();
    }

    private static String describe(ComponentDefinition component) {
        InstanceProvider<?> settings = component.getSettings();
        return ComponentDocuments.getKind(settings) + " '" + settings.getInstanceId() + "' ("
                + settings.getClass().getSimpleName() + ")";
    }

    @Override
    public boolean isPersistent() {
        return true;
    }

    @Value
    private static class ComponentFile implements ComponentDefinition {

        InstanceProvider<?> settings;
        String content;
        Map<String, String> placeholders;
        Path file;

        @Override
        public Optional<String> getDocument() {
            return Optional.of(content);
        }
    }

    public static class FileComponentsStoreFactory implements ComponentsStoreSettings.ComponentsStoreFactory<FileComponentsStoreSettings> {

        @Override
        public ComponentsStore newInstance(FileComponentsStoreSettings settings, ObjectRegistry objects) {
            return new FileComponentsStore(settings);
        }

        @Override
        public Class<FileComponentsStoreSettings> getSettingsClass() {
            return FileComponentsStoreSettings.class;
        }
    }
}
