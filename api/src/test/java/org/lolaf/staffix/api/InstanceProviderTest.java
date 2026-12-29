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
package org.lolaf.staffix.api;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InstanceProviderTest {

    public static class GreetingSettings {
    }

    public static class FormalGreetingSettings extends GreetingSettings {
    }

    /**
     * An SPI of this test, registered in {@code META-INF/services} of the test resources.
     */
    public interface GreetingFactory extends Factory<String, GreetingSettings> {
    }

    public static class EnglishGreetingFactory implements GreetingFactory {

        @Override
        public Class<GreetingSettings> getSettingsClass() {
            return GreetingSettings.class;
        }

        @Override
        public String newInstance(GreetingSettings settings, ObjectRegistry objects) {
            return "Hello";
        }
    }

    @Test
    void buildsThroughTheFactoryOfTheSettings() {
        assertThat(InstanceProvider.getSpiInstance(new GreetingSettings(), GreetingFactory.class, ObjectRegistry.empty())).isEqualTo("Hello");
    }

    @Test
    void buildsWithoutObjectsUnlessGivenSome() {
        InstanceProvider<ObjectRegistry> settings = new InstanceProvider<>() {

            @Override
            public String getInstanceId() {
                return DEFAULT_INSTANCE_ID;
            }

            @Override
            public ObjectRegistry instance(ObjectRegistry objects) {
                return objects;
            }
        };

        assertThat(settings.instance().getNames(Object.class)).isEmpty();
        assertThat(settings.instance(ObjectRegistry.of(Map.of("greeting", "Hello"))).getNames(Object.class)).containsExactly("greeting");
    }

    /**
     * As on a thread of the JDK's HttpServer in a Spring Boot fat jar: its context class loader is the system one,
     * which holds neither the SPI nor its implementation.
     */
    @Test
    void findsTheFactoryWhenTheContextClassLoaderCannotSeeIt() throws Exception {
        String[] built = new String[1];
        Thread thread = new Thread(() -> built[0] = InstanceProvider.getSpiInstance(new GreetingSettings(), GreetingFactory.class, ObjectRegistry.empty()));
        thread.setContextClassLoader(new ClassLoader(null) {
        });
        thread.start();
        thread.join();

        assertThat(built[0]).isEqualTo("Hello");
    }

    @Test
    void failsWhenNoFactoryServesTheSettingsClassExactly() {
        assertThatThrownBy(() -> InstanceProvider.getSpiInstance(new FormalGreetingSettings(), GreetingFactory.class, ObjectRegistry.empty()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Unable to find any SPI instance for target settings class " + FormalGreetingSettings.class);
    }
}
