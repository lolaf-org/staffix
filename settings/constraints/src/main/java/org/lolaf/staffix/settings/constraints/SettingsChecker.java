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
package org.lolaf.staffix.settings.constraints;

import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.components.ComponentsStoreSettings;
import org.lolaf.staffix.api.metadata.HttpUrl;
import org.lolaf.staffix.api.metadata.Max;
import org.lolaf.staffix.api.metadata.Min;
import org.lolaf.staffix.api.metadata.MultipleOf;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.NotEmpty;
import org.lolaf.staffix.api.metadata.NotNull;
import org.lolaf.staffix.api.metadata.OneOf;
import org.lolaf.staffix.api.metadata.Pattern;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.api.metadata.PowerOfTwo;
import org.lolaf.staffix.api.metadata.Secret;
import org.lolaf.staffix.api.metadata.WritableDirectory;
import org.lolaf.staffix.api.session.ConfigValueResolverChain;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Reads settings, and the settings nested in them, field by field: which break the constraints of
 * {@code org.lolaf.staffix.api.metadata} they declare, which a component's own {@link ComponentSettings#validate()} refuses,
 * and which name an object they cannot use.
 */
@UtilityClass
public class SettingsChecker {

    /**
     * @param settings an object with a builder, of a component or of a session
     * @return what breaks a constraint or a component refuses, each message naming the setting by its path; empty when
     * nothing does
     */
    public static List<String> violations(Object settings) {
        return violations(settings, Map.of());
    }

    /**
     * As {@link #violations(Object)}, for settings read from a document.
     *
     * @param placeholders each expression by the JSON pointer of its setting, named instead of what it resolved to
     */
    public static List<String> violations(Object settings, Map<String, String> placeholders) {
        ViolationsCollector collector = new ViolationsCollector(byComparablePath(placeholders));
        visitFields(settings, settings.getClass(), "", newVisited(), collector);
        return collector.getViolations();
    }

    /**
     * Checks the objects settings name, so that one a component cannot use is reported before anything is created.
     *
     * @param settings     an object with a builder, of a component or of a session
     * @param placeholders as for {@link #violations(Object, Map)}
     * @param objects      what the settings may name
     * @return the objects that are not registered, are of another type or are for other components, one message per setting
     * naming it by its path; empty when all can be used
     */
    public static List<String> unusableObjects(Object settings, Map<String, String> placeholders, ObjectRegistry objects) {
        Map<String, String> expressions = byComparablePath(placeholders);
        List<String> unusable = new ArrayList<>();
        visitFields(settings, settings.getClass(), "", newVisited(), (component, field, name, value) ->
                elements(value, name).forEach((elementName, element) -> {
                    if (element instanceof ObjectRef) {
                        try {
                            requireUsable((ObjectRef<?>) element, component, objects);
                        } catch (IllegalArgumentException e) {
                            String expression = expressions.get(comparable(elementName));
                            unusable.add(elementName + ": " + (expression == null ? e.getMessage()
                                    : resolvedFrom(expression) + " is not an object it can name, which are "
                                    + namesUsableBy(component, ((ObjectRef<?>) element).getType(), objects)));
                        }
                    }
                }));
        return unusable;
    }

    private static void requireUsable(ObjectRef<?> named, Class<?> component, ObjectRegistry objects) {
        objects.get(named);
        ObjectRef<?> ref = objects.describe(named);
        if (!ref.isFor(component)) {
            throw new IllegalArgumentException("'" + ref.getName() + "' is registered for "
                    + ref.getComponents().stream().map(Class::getSimpleName).sorted().collect(Collectors.joining(", "))
                    + ", not for " + component.getSimpleName() + ", which can name "
                    + namesUsableBy(component, ref.getType(), objects));
        }
    }

    private static List<String> namesUsableBy(Class<?> component, Class<?> type, ObjectRegistry objects) {
        return objects.getRefs(type, component).stream().map(ObjectRef::getName).collect(Collectors.toList());
    }

    private static String resolvedFrom(String expression) {
        return "the value of " + ConfigValueResolverChain.describe(expression);
    }

    private static Map<String, String> byComparablePath(Map<String, String> placeholders) {
        return placeholders.entrySet().stream().collect(Collectors.toMap(entry -> comparable(entry.getKey().substring(1)
                .replace('/', '.').replace("~1", "/").replace("~0", "~")), Map.Entry::getValue, (first, second) -> first));
    }

    /**
     * A JSON pointer writes a list's index as it does a name.
     */
    private static String comparable(String path) {
        return path.replace('[', '.').replace("]", "");
    }

    private static Set<Object> newVisited() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }

    private static void visitFields(Object settings, Class<?> component, String path, Set<Object> visited, SettingsVisitor visitor) {
        if (!visited.add(settings)) {
            return;
        }
        for (Class<?> type = settings.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !field.trySetAccessible()) {
                    continue;
                }
                Object value = read(field, settings);
                String name = path + field.getName();
                visitor.visit(component, field, name, value);
                elements(value, name).forEach((elementName, element) -> {
                    if (isSettings(element) && !isDeclaredIn(settings, element)) {
                        visitFields(element, element instanceof ComponentSettings ? element.getClass() : component, elementName + ".", visited, visitor);
                    }
                });
            }
        }
        visitor.leave(settings, path);
    }

    private static Object read(Field field, Object settings) {
        try {
            return field.get(settings);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Unable to read " + field, e);
        }
    }

    /**
     * @return the value itself, or each element of a collection or map, by its path
     */
    private static Map<String, Object> elements(Object value, String name) {
        Map<String, Object> elements = new LinkedHashMap<>();
        if (value instanceof Collection) {
            int index = 0;
            for (Object element : (Collection<?>) value) {
                elements.put(name + "[" + index++ + "]", element);
            }
        } else if (value instanceof Map) {
            ((Map<?, ?>) value).forEach((key, element) -> elements.put(name + "." + key, element));
        } else {
            elements.put(name, value);
        }
        return elements;
    }

    /**
     * What a component is given that is not settings, such as a data source, is never looked into.
     */
    private static boolean isSettings(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof ComponentSettings) {
            return true;
        }
        try {
            return Modifier.isStatic(value.getClass().getMethod("builder").getModifiers());
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /**
     * The components a store declares are checked as the definitions it gives, which name them and not the store.
     */
    private static boolean isDeclaredIn(Object settings, Object element) {
        return settings instanceof ComponentsStoreSettings && element instanceof ComponentSettings;
    }

    private static String brokenConstraint(Field field, Object value) {
        if (field.isAnnotationPresent(NotNull.class) && value == null) {
            return "be set";
        }
        if (field.isAnnotationPresent(NotBlank.class) && (value == null || value.toString().isBlank())) {
            return "be set";
        }
        if (field.isAnnotationPresent(NotEmpty.class) && isEmpty(value)) {
            return "hold at least one element";
        }
        if (value == null) {
            return null;
        }
        if (field.isAnnotationPresent(Positive.class) && sign(field, value) <= 0) {
            return "be positive";
        }
        if (field.isAnnotationPresent(PositiveOrZero.class) && sign(field, value) < 0) {
            return "not be negative";
        }
        Min min = field.getAnnotation(Min.class);
        if (min != null && integer(field, value) < min.value()) {
            return "be at least " + min.value();
        }
        Max max = field.getAnnotation(Max.class);
        if (max != null && integer(field, value) > max.value()) {
            return "be at most " + max.value();
        }
        if (field.isAnnotationPresent(PowerOfTwo.class)
                && (integer(field, value) < 1 || Long.bitCount(integer(field, value)) != 1)) {
            return "be a power of two";
        }
        MultipleOf multipleOf = field.getAnnotation(MultipleOf.class);
        if (multipleOf != null && integer(field, value) % multipleOf.value() != 0) {
            return "be a multiple of " + multipleOf.value();
        }
        OneOf oneOf = field.getAnnotation(OneOf.class);
        if (oneOf != null && !List.of(oneOf.value()).contains(constantName(field, value))) {
            return "be one of " + String.join(", ", oneOf.value());
        }
        Pattern pattern = field.getAnnotation(Pattern.class);
        if (pattern != null && !value.toString().matches(pattern.regexp())) {
            return "match " + pattern.regexp();
        }
        if (field.isAnnotationPresent(WritableDirectory.class) && !isWritableDirectory(new File(value.toString()).getAbsoluteFile())) {
            return "be a directory that can be written to or created";
        }
        return null;
    }

    private static boolean isWritableDirectory(File directory) {
        File existing = directory;
        while (existing != null && !existing.exists()) {
            existing = existing.getParentFile();
        }
        return existing != null && existing.isDirectory() && Files.isWritable(existing.toPath()) && Files.isExecutable(existing.toPath());
    }

    private static boolean isHttpUrl(Object value) {
        try {
            URI url = new URI(value.toString());
            return url.getRawAuthority() != null && ("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()));
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private static boolean isEmpty(Object value) {
        return value == null || (value instanceof Map ? ((Map<?, ?>) value).isEmpty() : ((Collection<?>) value).isEmpty());
    }

    private static int sign(Field field, Object value) {
        if (value instanceof Duration) {
            Duration duration = (Duration) value;
            return duration.isZero() ? 0 : duration.isNegative() ? -1 : 1;
        }
        if (value instanceof Double || value instanceof Float) {
            return (int) Math.signum(((Number) value).doubleValue());
        }
        return Long.signum(integer(field, value));
    }

    private static long integer(Field field, Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        throw new IllegalStateException("A numeric constraint is declared on " + field + ", which is not a number");
    }

    private static String constantName(Field field, Object value) {
        if (value instanceof Enum) {
            return ((Enum<?>) value).name();
        }
        throw new IllegalStateException("@OneOf is declared on " + field + ", which is not an enum");
    }

    private static String describe(Object value) {
        return value instanceof String ? "'" + value + "'" : String.valueOf(value);
    }

    @FunctionalInterface
    private interface SettingsVisitor {

        void visit(Class<?> component, Field field, String name, Object value);

        /**
         * Called once the fields of settings, and those of the settings nested in them, are visited.
         */
        default void leave(Object settings, String path) {
        }
    }

    private static final class ViolationsCollector implements SettingsVisitor {

        private final Map<String, String> expressions;
        private final List<String> brokenConstraints;
        private final List<String> refusedByComponents;

        private ViolationsCollector(Map<String, String> expressions) {
            this.expressions = expressions;
            this.brokenConstraints = new ArrayList<>();
            this.refusedByComponents = new ArrayList<>();
        }

        @Override
        public void visit(Class<?> component, Field field, String name, Object value) {
            String broken = brokenConstraint(field, value);
            if (broken != null) {
                addBroken(field, name, value, broken);
            } else if (field.isAnnotationPresent(HttpUrl.class)) {
                elements(value, name).forEach((elementName, element) -> {
                    if (element != null && !isHttpUrl(element)) {
                        addBroken(field, elementName, element, "be an http or https URL");
                    }
                });
            }
        }

        private void addBroken(Field field, String name, Object value, String constraint) {
            String expression = expressions.get(comparable(name));
            brokenConstraints.add(name + " must " + constraint + (value == null || field.isAnnotationPresent(Secret.class) ? ""
                    : ", got " + (expression == null ? describe(value) : resolvedFrom(expression) + ", not shown as it may be a secret")));
        }

        @Override
        public void leave(Object settings, String path) {
            if (settings instanceof ComponentSettings && brokenConstraints.stream().noneMatch(broken -> broken.startsWith(path))) {
                ((ComponentSettings<?>) settings).validate().forEach(problem -> refusedByComponents.add(path + problem));
            }
        }

        private List<String> getViolations() {
            List<String> violations = new ArrayList<>(brokenConstraints);
            violations.addAll(refusedByComponents);
            return violations;
        }
    }
}
