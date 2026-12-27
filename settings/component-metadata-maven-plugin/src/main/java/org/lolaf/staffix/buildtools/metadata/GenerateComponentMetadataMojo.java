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

import org.apache.maven.artifact.DependencyResolutionRequiredException;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.plugins.annotations.ResolutionScope;
import org.apache.maven.project.MavenProject;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Describes each component of the module in {@code META-INF/staffix/components/}, packaged in its jar: a JSON Schema of
 * its settings, holding the {@code <settings class>.guide.yaml} written beside the class, which the jar then leaves out.
 * A Spring Boot module gets {@code META-INF/staffix/spring/} instead, from its properties classes. Fails the build when
 * the module breaks a rule of {@link MetadataChecks}, or a setting refuses its own default.
 *
 * <p>With it, a component of your own can be set up from the admin UI as those of staffix are.
 */
@Mojo(name = "generate-component-metadata", defaultPhase = LifecyclePhase.PROCESS_CLASSES,
        requiresDependencyResolution = ResolutionScope.COMPILE, threadSafe = true)
public class GenerateComponentMetadataMojo extends AbstractMojo {

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final String COMPONENTS = ComponentsCatalogue.ROOT + ComponentsCatalogue.COMPONENTS;
    private static final String SPRING = ComponentsCatalogue.ROOT + ComponentsCatalogue.SPRING;

    @Parameter(defaultValue = "${project}", readonly = true, required = true)
    private MavenProject project;

    @Parameter(defaultValue = "${project.build.outputDirectory}", readonly = true, required = true)
    private File classesDirectory;

    /**
     * Where the javadoc of classes from other modules is looked for, under every {@code src/main/java}.
     */
    @Parameter(defaultValue = "${maven.multiModuleProjectDirectory}", required = true)
    private File buildRoot;

    /**
     * Whether to fail on what only leaves the metadata poorer: a component without a guide, a staffix class whose source is
     * not found, a {@code @ConfigurationProperties} class linked to no component. For staffix's own build.
     */
    @Parameter(defaultValue = "false")
    private boolean strict;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        try (URLClassLoader loader = new URLClassLoader(compileClasspath(), ClassLoader.getPlatformClassLoader())) {
            List<Component> components = ComponentScanner.scan(classesDirectory.toPath(), loader);
            List<Class<?>> classes = ComponentScanner.publicConcreteClasses(classesDirectory.toPath(), loader);
            List<String> problems = MetadataChecks.problems(classesDirectory.toPath(), components, classes, strict);
            if (!problems.isEmpty()) {
                throw new MojoFailureException("The staffix component metadata of " + project.getArtifactId()
                        + " is incomplete:\n- " + String.join("\n- ", problems));
            }
            List<Class<?>> springProperties = classes.stream()
                    .filter(type -> SpringComponentGenerator.configuredComponent(type) != null)
                    .collect(Collectors.toList());
            if (components.isEmpty() && springProperties.isEmpty()) {
                getLog().info("No staffix component in " + classesDirectory);
                return;
            }
            List<Path> moduleSourceRoots = project.getCompileSourceRoots().stream().map(Path::of)
                    .collect(Collectors.toList());
            SourceIndex sources = SourceIndex.of(moduleSourceRoots, buildRoot.toPath(), strict);
            ComponentSchemaGenerator generator = new ComponentSchemaGenerator(sources);
            for (Component component : components) {
                writeComponent(generator, component);
            }
            SpringComponentGenerator springGenerator = new SpringComponentGenerator(sources);
            for (Class<?> properties : springProperties) {
                writeSpringComponent(springGenerator, properties, loader);
            }
        } catch (IOException | RuntimeException e) {
            throw new MojoExecutionException("Unable to describe the components of " + classesDirectory, e);
        }
    }

    private void writeComponent(ComponentSchemaGenerator generator, Component component)
            throws IOException, MojoFailureException {
        Class<?> type = component.getSettingsClass();
        ObjectNode description = generator.generate(component, project.getGroupId(), project.getArtifactId());
        requireValidDefaults(type, description);
        requireOnlyData(component, description);
        ComponentGuide.readBeside(type, classesDirectory.toPath())
                .ifPresent(guide -> ((ObjectNode) description.get("x-staffix")).set("guide", guide));
        write(COMPONENTS + type.getName() + ComponentsCatalogue.SCHEMA_SUFFIX, description);
        getLog().info("Described " + component.getKind() + " " + type.getName());
    }

    private void writeSpringComponent(SpringComponentGenerator generator, Class<?> properties, ClassLoader loader)
            throws IOException, MojoFailureException {
        Class<?> settings = SpringComponentGenerator.configuredComponent(properties);
        String componentSchema = COMPONENTS + settings.getName() + ComponentsCatalogue.SCHEMA_SUFFIX;
        URL schema = loader.getResource(componentSchema);
        if (schema == null) {
            throw new IllegalStateException(properties.getName() + " configures " + settings.getName()
                    + ", whose jar has no " + componentSchema + ": build its module with this plugin");
        }
        ObjectNode description = generator.generate(properties, (ObjectNode) JSON.readTree(schema),
                project.getGroupId(), project.getArtifactId());
        requireValidDefaults(properties, (ObjectNode) description.get("properties"));
        ComponentGuide.readBeside(properties, classesDirectory.toPath()).ifPresent(guide -> description.set("guide", guide));
        write(SPRING + settings.getName() + ComponentsCatalogue.SPRING_SUFFIX, description);
        getLog().info("Described the Spring Boot properties of " + settings.getName());
    }

    private static void requireValidDefaults(Class<?> type, ObjectNode schema) throws MojoFailureException {
        List<String> problems = DefaultsCheck.problems(schema);
        if (!problems.isEmpty()) {
            throw new MojoFailureException(type.getName() + " has invalid defaults:\n- " + String.join("\n- ", problems));
        }
    }

    private static void requireOnlyData(Component component, ObjectNode schema) throws MojoFailureException {
        List<String> problems = MetadataChecks.settingsNoDocumentHolds(component, schema);
        if (!problems.isEmpty()) {
            throw new MojoFailureException("A document cannot hold these settings:\n- " + String.join("\n- ", problems));
        }
    }

    private void write(String resource, ObjectNode content) throws IOException {
        Path file = classesDirectory.toPath().resolve(resource);
        Files.createDirectories(file.getParent());
        Files.write(file, (JSON.writeValueAsString(content) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private URL[] compileClasspath() throws MojoExecutionException {
        try {
            List<String> elements = project.getCompileClasspathElements();
            URL[] urls = new URL[elements.size()];
            for (int i = 0; i < urls.length; i++) {
                urls[i] = new File(elements.get(i)).toURI().toURL();
            }
            return urls;
        } catch (DependencyResolutionRequiredException | MalformedURLException e) {
            throw new MojoExecutionException("Unable to resolve the compile classpath", e);
        }
    }
}
