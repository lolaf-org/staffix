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
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.Factory;
import org.lolaf.staffix.api.admin.AdminApiExporter.AdminApiExporterFactory;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings.FixAlertsPublisherFactory;
import org.lolaf.staffix.api.application.FixApplicationFactorySettings.FixApplicationFactoryFactory;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.ha.FixEngineHa.FixEngineHaFactory;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings.FixMessagesLoggerFactory;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.monitoring.FixSessionMonitoringManagerSettings.FixSessionMonitoringManagerFactory;
import org.lolaf.staffix.api.pipeline.MessagesPipelines.MessagesPipelinesFactory;
import org.lolaf.staffix.api.session.FixSessionsSettingsStoreSettings.FixSessionsStoreFactory;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings.FixSessionsPluginFactory;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings.FixMessagesStoreFactory;

import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The settings classes of the components on the classpath, found through the factories they register.
 */
final class ComponentTypes {

    @SuppressWarnings("rawtypes")
    private static final List<Class<? extends Factory>> FACTORIES = List.of(FixMessagesStoreFactory.class,
            FixMessagesLoggerFactory.class, MessagesPipelinesFactory.class, FixAlertsPublisherFactory.class,
            FixSessionsPluginFactory.class, FixSessionMonitoringManagerFactory.class, FixApplicationFactoryFactory.class,
            FixSessionsStoreFactory.class, AdminApiExporterFactory.class, FixEngineHaFactory.class);

    private final Set<Class<?>> settingsClasses;

    /**
     * Those a document may describe: an engine can change them while it runs.
     */
    ComponentTypes() {
        this(true);
    }

    private ComponentTypes(boolean changeableAtRuntime) {
        this.settingsClasses = FACTORIES.stream().flatMap(ComponentTypes::settingsClassesOf)
                .filter(settings -> ComponentDefinition.kindOf(settings).filter(kind -> kind.changeableAtRuntime() == changeableAtRuntime).isPresent())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * @return those an engine only takes when it is built
     */
    static ComponentTypes fixed() {
        return new ComponentTypes(false);
    }

    @SuppressWarnings("rawtypes")
    private static Stream<Class<?>> settingsClassesOf(Class<? extends Factory> factoryClass) {
        return Stream.of(ServiceLoader.load(factoryClass), ServiceLoader.load(factoryClass, factoryClass.getClassLoader()))
                .flatMap(ServiceLoader::stream)
                .map(factory -> (Class<?>) factory.get().getSettingsClass());
    }

    boolean has(String type) {
        return settingsClasses.stream().anyMatch(settings -> isNamed(settings, type));
    }

    private static boolean isNamed(Class<?> settings, String type) {
        return settings.getSimpleName().equals(type) || settings.getName().equals(type);
    }

    /**
     * @return whether two documents are of the same component, one of which may name it by its full name
     */
    boolean isSameComponent(JsonNode document, JsonNode other) {
        JsonNode type = document.path(ComponentDocuments.TYPE);
        JsonNode otherType = other.path(ComponentDocuments.TYPE);
        return type.equals(otherType) || settingsClasses.stream()
                .anyMatch(settings -> isNamed(settings, type.asText()) && isNamed(settings, otherType.asText()));
    }

    /**
     * @param type the settings class's simple name, or its full name when two components share the simple one
     * @param kind the kind the component must be of, any when null
     * @throws IllegalArgumentException when it names no component, or several
     */
    Class<?> find(String type, @Nullable String kind) {
        List<Class<?>> found = ofKind(kind)
                .filter(settings -> isNamed(settings, type))
                .collect(Collectors.toList());
        if (found.isEmpty()) {
            throw new IllegalArgumentException("no " + (kind == null ? "component" : kind) + " of type '" + type
                    + "' on the classpath, which has " + names(kind));
        }
        if (found.size() > 1) {
            throw new IllegalArgumentException("several components are of type '" + type + "', give the full name of one: "
                    + found.stream().map(Class::getName).sorted().collect(Collectors.toList()));
        }
        return found.get(0);
    }

    /**
     * @return what a document names a component by, which {@link #find} finds it from
     * @throws IllegalArgumentException when it is not the settings class of a component documents describe
     */
    String nameOf(Class<?> settingsClass) {
        if (!settingsClasses.contains(settingsClass)) {
            throw new IllegalArgumentException(settingsClass.getName() + " is not the settings class of a component on the"
                    + " classpath, which has " + names(null));
        }
        boolean shared = settingsClasses.stream()
                .anyMatch(other -> other != settingsClass && other.getSimpleName().equals(settingsClass.getSimpleName()));
        return shared ? settingsClass.getName() : settingsClass.getSimpleName();
    }

    List<ComponentType> all() {
        return settingsClasses.stream().map(this::describe)
                .sorted(Comparator.comparing(ComponentType::getKind).thenComparing(ComponentType::getType))
                .collect(Collectors.toList());
    }

    private ComponentType describe(Class<?> settingsClass) {
        Optional<ObjectNode> schema = ComponentSchemas.ofSettings(settingsClass);
        String summary = schema.map(described -> described.at("/x-staffix/guide/summary")
                .asText(described.path("description").asText(null))).orElse(null);
        return new ComponentType(nameOf(settingsClass), kindOf(settingsClass).orElseThrow(), summary, schema.isPresent());
    }

    List<String> names(@Nullable String kind) {
        return ofKind(kind).map(this::nameOf).sorted().collect(Collectors.toList());
    }

    private Stream<Class<?>> ofKind(@Nullable String kind) {
        return settingsClasses.stream().filter(settings -> kind == null || kindOf(settings).filter(kind::equals).isPresent());
    }

    /**
     * @return the kind of component a type holds the settings of, empty when it holds none
     */
    static Optional<String> kindOf(Class<?> type) {
        return ComponentDefinition.kindOf(type).map(ComponentKind::value);
    }
}
