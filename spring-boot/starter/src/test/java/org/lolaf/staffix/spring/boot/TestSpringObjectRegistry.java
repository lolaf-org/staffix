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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.spring.boot.spi.ForComponents;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Description;

import javax.net.ssl.SSLContext;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestSpringObjectRegistry {

    private AnnotationConfigApplicationContext context;
    private SSLContext sslContext;
    private SpringObjectRegistry objects;

    @BeforeEach
    void setUp() {
        this.context = new AnnotationConfigApplicationContext(Beans.class);
        this.sslContext = mock(SSLContext.class);
        SslBundle bundle = mock(SslBundle.class);
        when(bundle.createSslContext()).thenReturn(sslContext);
        this.objects = new SpringObjectRegistry(context, new DefaultSslBundleRegistry("partner", bundle));
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void aBeanIsNamedByItsBeanName() {
        assertThat(objects.get(ObjectRef.of("orders", ExecutorService.class))).isSameAs(context.getBean("orders"));
        assertThat(objects.getNames(Executor.class)).containsExactly("orders");
    }

    @Test
    void anUnknownBeanIsReportedWithThoseOfItsType() {
        ObjectRef<ExecutorService> unknown = ObjectRef.of("trades", ExecutorService.class);

        assertThatThrownBy(() -> objects.get(unknown)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No object is registered as 'trades', the ExecutorService ones are [orders]");
    }

    @Test
    void anSslBundleIsNamedWithItsPrefix() {
        assertThat(objects.get(ObjectRef.of("ssl-bundle:partner", SSLContext.class))).isSameAs(sslContext);
        assertThat(objects.getNames(SSLContext.class)).containsExactly("ssl-bundle:partner");
        assertThat(objects.find("ssl-bundle:other")).isEmpty();
    }

    @Test
    void anApplicationWithoutSslBundlesHasNone() {
        SpringObjectRegistry withoutBundles = new SpringObjectRegistry(context, null);

        assertThat(withoutBundles.find("ssl-bundle:partner")).isEmpty();
        assertThat(withoutBundles.getNames(SSLContext.class)).isEmpty();
    }

    @Test
    void aBeanIsDescribedByItsAnnotations() {
        ObjectRef<ExecutorService> orders = objects.describe(ObjectRef.of("orders", ExecutorService.class));

        assertThat(orders.getDescription()).isEqualTo("Runs the orders");
        assertThat(orders.getComponents()).containsExactlyInAnyOrder(FixMessagesStoreSettings.class, FixMessagesLoggerSettings.class);
        assertThat(objects.getRefs(ExecutorService.class, FixAlertsPublisherSettings.class)).isEmpty();
    }

    @Test
    void aBeanOfAParentContextIsDescribedToo() {
        try (AnnotationConfigApplicationContext child = new AnnotationConfigApplicationContext()) {
            child.setParent(context);
            child.refresh();

            assertThat(new SpringObjectRegistry(child, null).describe(ObjectRef.of("orders", ExecutorService.class)).getDescription())
                    .isEqualTo("Runs the orders");
        }
    }

    @Test
    void theBeansOfAParentContextAreListedUnlessTheirNameNamesAnotherBean() {
        try (AnnotationConfigApplicationContext child = new AnnotationConfigApplicationContext()) {
            child.setParent(context);
            child.registerBean("deliveries", ExecutorService.class, () -> mock(ExecutorService.class));
            child.refresh();
            assertThat(new SpringObjectRegistry(child, null).getNames(Executor.class)).containsExactly("deliveries", "orders");
        }
        try (AnnotationConfigApplicationContext child = new AnnotationConfigApplicationContext()) {
            child.setParent(context);
            child.registerBean("orders", String.class, () -> "not an executor");
            child.refresh();
            assertThat(new SpringObjectRegistry(child, null).getNames(Executor.class)).isEmpty();
        }
    }

    @Test
    void aBeanNamedWhileTheEngineRunsIsClosedAfterIt() {
        List<String> closed = new ArrayList<>();
        AnnotationConfigApplicationContext application = new AnnotationConfigApplicationContext();
        application.registerBean(StaffixEngineConfiguration.MANAGED_FIX_ENGINE_BEAN, AutoCloseable.class, () -> () -> closed.add("engine"));
        application.registerBean("database", AutoCloseable.class, () -> () -> closed.add("database"));
        application.refresh();

        new SpringObjectRegistry(application, null).get(ObjectRef.of("database", AutoCloseable.class));
        application.close();

        assertThat(closed).containsExactly("engine", "database");
    }

    @Test
    void whatIsNotAnAnnotatedBeanHasNoDescriptionAndIsForAllComponents() {
        assertThat(List.of("plain", "missing", "ssl-bundle:partner")).allSatisfy(name -> {
            ObjectRef<Object> ref = objects.describe(ObjectRef.of(name, Object.class));
            assertThat(ref.getDescription()).isNull();
            assertThat(ref.getComponents()).isEmpty();
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class Beans {

        @Bean
        Object plain() {
            return new Object();
        }

        @Bean
        @Description("Runs the orders")
        @ForComponents({FixMessagesStoreSettings.class, FixMessagesLoggerSettings.class})
        ExecutorService orders() {
            return mock(ExecutorService.class);
        }
    }
}
