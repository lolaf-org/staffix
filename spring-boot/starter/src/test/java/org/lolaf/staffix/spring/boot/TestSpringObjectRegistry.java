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
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.net.ssl.SSLContext;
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

    @Configuration(proxyBeanMethods = false)
    static class Beans {

        @Bean
        ExecutorService orders() {
            return mock(ExecutorService.class);
        }
    }
}
