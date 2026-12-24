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
package org.lolaf.staffix.spring.boot.spi;

import lombok.experimental.UtilityClass;
import org.lolaf.staffix.api.ObjectRef;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.context.ApplicationContext;

import java.util.Optional;
import javax.net.ssl.SSLContext;

/**
 * Helper for resolving an optional Spring bean reference declared as a {@code *Bean} property name
 * on a configuration-properties class. Used by SPI contributors to inject programmatic types
 * (Consumer/Supplier/Function/ExecutorService/...) that cannot bind from YAML directly.
 */
@UtilityClass
public final class BeanRef {

    /**
     * Prefixes the name of an SSL bundle, as {@code ssl-bundle:partner}, where a bean's name is expected.
     */
    public static final String SSL_BUNDLE_PREFIX = "ssl-bundle:";

    /**
     * Names a bean in a component's settings. The engine looks it up as it starts, and reports it when it is missing.
     *
     * @param beanName the bean's name, null or blank when the property is not set
     * @param type     what the setting needs the bean to be
     * @return empty when the property is not set
     */
    public static <T> Optional<ObjectRef<T>> optional(String beanName, Class<T> type) {
        return beanName == null || beanName.isBlank() ? Optional.empty() : Optional.of(ObjectRef.of(beanName, type));
    }

    /**
     * Names the TLS context of an SSL bundle in a component's settings.
     *
     * @param bundleName a bundle of {@code spring.ssl.bundle}, null or blank when the property is not set
     * @return empty when the property is not set
     */
    public static Optional<ObjectRef<SSLContext>> sslBundle(String bundleName) {
        return bundleName == null || bundleName.isBlank() ? Optional.empty()
                : Optional.of(ObjectRef.of(SSL_BUNDLE_PREFIX + bundleName, SSLContext.class));
    }

    /**
     * Names the bean of a type, when the settings do not say which one: the only one, or the primary one.
     *
     * @param ctx  where to look
     * @param type what the setting needs the bean to be
     * @return empty when there is none
     * @throws NoUniqueBeanDefinitionException if there are several and none is primary
     */
    public static <T> Optional<ObjectRef<T>> ofType(ApplicationContext ctx, Class<T> type) {
        try {
            return Optional.of(ObjectRef.of(ctx.getAutowireCapableBeanFactory().resolveNamedBean(type).getBeanName(), type));
        } catch (NoUniqueBeanDefinitionException e) {
            throw e;
        } catch (NoSuchBeanDefinitionException e) {
            return Optional.empty();
        }
    }

    /**
     * Resolve {@code beanName} to a bean of {@code type}, or {@link Optional#empty()} if {@code beanName} is null/blank.
     * Throws {@link IllegalArgumentException} with {@code propPath} in the message if the bean cannot
     * be resolved or is of the wrong type.
     *
     * <p>The bean type parameter is {@code Class<?>} (rather than {@code Class<T>}) so that callers
     * resolving generic types (e.g. {@code Consumer<X>} via {@code Consumer.class}) can receive a
     * properly parameterized {@code Optional<T>} without an additional unchecked cast at the call site.
     */
    @SuppressWarnings("unchecked")
    public static <T> Optional<T> resolveOptional(ApplicationContext ctx, String beanName, Class<?> type, String propPath) {
        if (beanName == null || beanName.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of((T) ctx.getBean(beanName, type));
        } catch (BeansException e) {
            throw new IllegalArgumentException(propPath + "='" + beanName
                    + "' does not resolve to a bean of type " + type.getName(), e);
        }
    }
}
