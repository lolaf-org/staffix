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
package org.lolaf.staffix.spring.boot;

import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.spring.boot.spi.BeanRef;
import org.lolaf.staffix.spring.boot.spi.ForComponents;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.boot.ssl.NoSuchSslBundleException;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Description;

import javax.net.ssl.SSLContext;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Lets components' settings name the application's beans, by bean name, and its SSL bundles, as
 * {@code ssl-bundle:<name>}.
 */
@RequiredArgsConstructor
class SpringObjectRegistry implements ObjectRegistry {

    private final ApplicationContext context;
    private final @Nullable SslBundles sslBundles;

    @Override
    public Optional<Object> find(String name) {
        if (name.startsWith(BeanRef.SSL_BUNDLE_PREFIX)) {
            return sslContext(name.substring(BeanRef.SSL_BUNDLE_PREFIX.length()));
        }
        if (!context.containsBean(name)) {
            return Optional.empty();
        }
        Object bean = context.getBean(name);
        closeAfterTheEngine(name);
        return Optional.of(bean);
    }

    private void closeAfterTheEngine(String beanName) {
        if (context.containsLocalBean(beanName) && context.getAutowireCapableBeanFactory() instanceof ConfigurableBeanFactory beans) {
            beans.registerDependentBean(beanName, StaffixEngineConfiguration.MANAGED_FIX_ENGINE_BEAN);
        }
    }

    private Optional<Object> sslContext(String bundle) {
        if (sslBundles == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(sslBundles.getBundle(bundle).createSslContext());
        } catch (NoSuchSslBundleException e) {
            return Optional.empty();
        }
    }

    /**
     * Without creating a bean only to learn its type, as the engine may ask while the context is starting.
     */
    @Override
    public Set<String> getNames(Class<?> type) {
        Set<String> names = new TreeSet<>(List.of(BeanFactoryUtils.beanNamesForTypeIncludingAncestors(context, type, true, false)));
        if (type == SSLContext.class && sslBundles != null) {
            sslBundles.getBundleNames().forEach(bundle -> names.add(BeanRef.SSL_BUNDLE_PREFIX + bundle));
        }
        return names;
    }

    @Override
    public <T> ObjectRef<T> describe(ObjectRef<T> ref) {
        String name = ref.getName();
        if (name.startsWith(BeanRef.SSL_BUNDLE_PREFIX) || !context.containsBean(name)) {
            return ref;
        }
        ListableBeanFactory beans = factoryOf(name);
        Description description = beans.findAnnotationOnBean(name, Description.class);
        ForComponents components = beans.findAnnotationOnBean(name, ForComponents.class);
        ObjectRef<T> described = description == null ? ref : ref.describedAs(description.value());
        return components == null ? described : described.forComponents(components.value());
    }

    private ListableBeanFactory factoryOf(String beanName) {
        ApplicationContext owner = context;
        while (!owner.containsLocalBean(beanName) && owner.getParent() != null) {
            owner = owner.getParent();
        }
        return owner;
    }
}
