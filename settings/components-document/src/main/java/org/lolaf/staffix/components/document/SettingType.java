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

import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.ObjectRef;

import java.io.File;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * What a document writes for a setting of a Java type, by the rules the component metadata is generated with. A type that
 * is neither a scalar, a reference, settings nor a collection of those is code, which a document cannot hold.
 */
@UtilityClass
public class SettingType {

    private static final Set<Class<?>> SCALARS = Set.of(String.class, Character.class, char.class, Boolean.class,
            boolean.class, Integer.class, int.class, Long.class, long.class, Short.class, short.class, Byte.class,
            byte.class, Double.class, double.class, Float.class, float.class, URI.class, URL.class, File.class, Path.class,
            Duration.class, LocalTime.class);

    /**
     * @return whether a document writes a value of the type as a single one, such as a text or a number
     */
    public static boolean isScalar(Class<?> type) {
        return SCALARS.contains(type) || type.isEnum() || InetAddress.class.isAssignableFrom(type)
                || TimeZone.class.isAssignableFrom(type) || ZoneId.class.isAssignableFrom(type);
    }

    static boolean isReference(Class<?> type) {
        return type == ObjectRef.class;
    }

    static boolean isCollection(Type type) {
        return isParameterized(type, List.class, Set.class, Collection.class) && isData(argument(type, 0));
    }

    static boolean isMap(Type type) {
        return isParameterized(type, Map.class) && (argument(type, 0) == String.class || raw(argument(type, 0)).isEnum())
                && isData(argument(type, 1));
    }

    static boolean isNestedSettings(Class<?> type) {
        if (type.isInterface() || type.getName().startsWith("java")) {
            return false;
        }
        try {
            return Modifier.isStatic(type.getMethod("builder").getModifiers());
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    static Class<?> raw(Type type) {
        if (type instanceof Class) {
            return (Class<?>) type;
        }
        return type instanceof ParameterizedType ? raw(((ParameterizedType) type).getRawType()) : Object.class;
    }

    static Type argument(Type type, int index) {
        return ((ParameterizedType) type).getActualTypeArguments()[index];
    }

    private static boolean isData(Type type) {
        Class<?> raw = raw(type);
        return isScalar(raw) || isReference(raw) || isCollection(type) || isMap(type)
                || isNestedSettings(raw) || ComponentTypes.kindOf(raw).isPresent();
    }

    private static boolean isParameterized(Type type, Class<?>... raws) {
        return type instanceof ParameterizedType && List.of(raws).contains(raw(type));
    }
}
