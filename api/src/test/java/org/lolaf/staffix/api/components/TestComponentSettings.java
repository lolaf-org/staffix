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
package org.lolaf.staffix.api.components;

import lombok.Value;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.Factory;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.metadata.ComponentKind;
import org.lolaf.staffix.api.monitoring.FixSessionMonitoringManagerSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

class TestComponentSettings {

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

    @Value
    static class Greeter implements Component {

        String instanceId;
        ObjectRegistry objects;
    }

    @Test
    void buildsThroughTheFactoryOfTheSettings() {
        assertThat(ComponentSettings.getSpiInstance(new GreetingSettings(), GreetingFactory.class, ObjectRegistry.empty())).isEqualTo("Hello");
    }

    @Test
    void buildsWithoutObjectsUnlessGivenSome() {
        ComponentSettings<Greeter> settings = new ComponentSettings<>() {

            @Override
            public String getInstanceId() {
                return DEFAULT_INSTANCE_ID;
            }

            @Override
            public Greeter instance(ObjectRegistry objects) {
                return new Greeter(getInstanceId(), objects);
            }
        };

        assertThat(settings.instance().getObjects().getNames(Object.class)).isEmpty();
        assertThat(settings.instance(ObjectRegistry.of(Map.of("greeting", "Hello"))).getObjects().getNames(Object.class)).containsExactly("greeting");
    }

    /**
     * As on a thread of the JDK's HttpServer in a Spring Boot fat jar: its context class loader is the system one,
     * which holds neither the SPI nor its implementation.
     */
    @Test
    void findsTheFactoryWhenTheContextClassLoaderCannotSeeIt() throws Exception {
        String[] built = new String[1];
        Thread thread = new Thread(() -> built[0] = ComponentSettings.getSpiInstance(new GreetingSettings(), GreetingFactory.class, ObjectRegistry.empty()));
        thread.setContextClassLoader(new ClassLoader(null) {
        });
        thread.start();
        thread.join();

        assertThat(built[0]).isEqualTo("Hello");
    }

    @Test
    void failsWhenNoFactoryServesTheSettingsClassExactly() {
        assertThatThrownBy(() -> ComponentSettings.getSpiInstance(new FormalGreetingSettings(), GreetingFactory.class, ObjectRegistry.empty()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Unable to find any SPI instance for target settings class " + FormalGreetingSettings.class);
    }

    private interface FileStoreSettings extends FixMessagesStoreSettings {
    }

    private interface JdbcStoreSettings extends FixMessagesStoreSettings {
    }

    private static <S extends ComponentSettings<?>> S settings(Class<S> settingsClass, String instanceId) {
        S settings = mock(settingsClass, CALLS_REAL_METHODS);
        doReturn(instanceId).when(settings).getInstanceId();
        return settings;
    }

    @Test
    void theKindIsDeclaredByASupertype() {
        assertThat(ComponentSettings.kindOf(FileStoreSettings.class)).map(ComponentKind::value).contains("messages-store");
        assertThat(ComponentSettings.kindOf(FixSessionMonitoringManagerSettings.class)).map(ComponentKind::value).contains("session-plugin");
        assertThat(ComponentSettings.kindOf(String.class)).isEmpty();
    }

    @Test
    void aComponentIsDescribedByItsKindAndId() {
        assertThat(settings(FileStoreSettings.class, "main").kind()).isEqualTo("messages-store");
        assertThat(settings(FileStoreSettings.class, "main").describe()).isEqualTo("messages-store 'main'");
    }

    @Test
    void settingsOfNoKindCannotBeDescribed() {
        assertThatThrownBy(() -> settings(ComponentSettings.class, "main").describe())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageEndingWith("is not the settings class of a component");
    }

    @Test
    void aComponentIsReplacedByAnotherTypeOfItsKind() {
        FileStoreSettings file = settings(FileStoreSettings.class, "main");

        assertThat(file.isSameComponent(settings(JdbcStoreSettings.class, "main"))).isTrue();
        assertThat(file.isSameComponent(settings(JdbcStoreSettings.class, "backup"))).isFalse();
        assertThat(file.isSameComponent(settings(FixMessagesLoggerSettings.class, "main"))).isFalse();
    }

    @Test
    void pluginsOfDifferentTypesMayShareAnId() {
        FixSessionsPluginSettings<?> plugin = settings(FixSessionsPluginSettings.class, "main");

        assertThat(plugin.isSameComponent(settings(FixSessionsPluginSettings.class, "main"))).isTrue();
        assertThat(plugin.isSameComponent(settings(FixSessionMonitoringManagerSettings.class, "main"))).isFalse();
        assertThat(settings(FixMessagesStoreSettings.class, "main").isSameComponent(plugin)).isFalse();
    }
}
