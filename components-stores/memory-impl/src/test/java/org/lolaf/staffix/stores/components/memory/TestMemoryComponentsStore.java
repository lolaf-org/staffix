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
package org.lolaf.staffix.stores.components.memory;

import lombok.Value;
import org.junit.jupiter.api.Test;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.components.ComponentDefinition;
import org.lolaf.staffix.api.components.ComponentsStore;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.session.ConfigValueResolver;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.stores.StoredMessageFilter;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestMemoryComponentsStore {

    private static <S extends InstanceProvider<?>> S settings(Class<S> kind, String instanceId) {
        S settings = mock(kind);
        when(settings.getInstanceId()).thenReturn(instanceId);
        return settings;
    }

    private static List<InstanceProvider<?>> load(ComponentsStore store) {
        return store.load().stream().map(ComponentDefinition::getSettings).collect(Collectors.toList());
    }

    @Test
    void givesWhatWasDeclaredWithoutADocument() {
        FixMessagesStoreSettings store = settings(FixMessagesStoreSettings.class, "store");
        FixMessagesLoggerSettings logger = settings(FixMessagesLoggerSettings.class, "logger");
        MessagesPipelineSettings pipeline = settings(MessagesPipelineSettings.class, "pipeline");
        FixAlertsPublisherSettings publisher = settings(FixAlertsPublisherSettings.class, "publisher");
        FixSessionsPluginSettings<?> plugin = new Metrics("plugin");

        ComponentsStore components = MemoryComponentsStoreSettings.builder().instanceId("in code")
                .fixMessagesStore(store).fixMessagesLogger(logger).messagesPipeline(pipeline)
                .fixAlertsPublisher(publisher).fixSessionsPlugin(plugin)
                .build().instance();

        assertThat(components.getInstanceId()).isEqualTo("in code");
        assertThat(components.isPersistent()).isFalse();
        assertThat(components.getConfigValueResolvers()).isEmpty();
        assertThat(load(components)).containsExactly(store, logger, pipeline, publisher, plugin);
        assertThat(components.load()).allSatisfy(component -> assertThat(component.getDocument()).isEmpty());
    }

    @Test
    void givesTheResolversOfItsSettings() {
        ConfigValueResolver resolver = mock(ConfigValueResolver.class);

        assertThat(MemoryComponentsStoreSettings.builder().configValueResolver(resolver).build().instance().getConfigValueResolvers())
                .containsExactly(resolver);
    }

    @Test
    void savingReplacesTheComponentOfTheSameKindAndIdInItsPlace() {
        FixMessagesStoreSettings replaced = settings(FixMessagesStoreSettings.class, "main");
        FixMessagesStoreSettings other = settings(FixMessagesStoreSettings.class, "other");
        FixMessagesLoggerSettings logger = settings(FixMessagesLoggerSettings.class, "main");
        ComponentsStore components = MemoryComponentsStoreSettings.builder()
                .fixMessagesStore(replaced).fixMessagesStore(other).fixMessagesLogger(logger).build().instance();
        Definition replacement = new Definition(new OtherStore("main"), Optional.of("type: OtherStore"));

        components.save(replacement);

        assertThat(load(components)).containsExactly(replacement.getSettings(), other, logger);
        assertThat(components.load().get(0).getDocument()).contains("type: OtherStore");
    }

    @Test
    void pluginsOfDifferentTypesShareAnId() {
        ComponentsStore components = MemoryComponentsStoreSettings.builder().fixSessionsPlugin(new Metrics("main")).build().instance();

        components.save(new Definition(new Tracing("main"), Optional.empty()));
        assertThat(load(components)).containsExactly(new Metrics("main"), new Tracing("main"));

        components.remove(new Definition(new Metrics("main"), Optional.empty()));
        assertThat(load(components)).containsExactly(new Tracing("main"));
    }

    @Test
    void removingWhatItDoesNotHaveChangesNothing() {
        ComponentsStore components = MemoryComponentsStoreSettings.builder().fixSessionsPlugin(new Metrics("main")).build().instance();

        components.remove(new Definition(new Metrics("other"), Optional.empty()));
        components.remove(new Definition(settings(FixMessagesStoreSettings.class, "main"), Optional.empty()));

        assertThat(load(components)).containsExactly(new Metrics("main"));
    }

    @Test
    void anEngineBuiltAgainFromTheSameSettingsStartsFromWhatWasDeclared() {
        MemoryComponentsStoreSettings settings = MemoryComponentsStoreSettings.builder().fixSessionsPlugin(new Metrics("main")).build();
        settings.instance().save(new Definition(new Tracing("added"), Optional.empty()));

        assertThat(load(settings.instance())).containsExactly(new Metrics("main"));
    }

    @Value
    private static class Definition implements ComponentDefinition {
        InstanceProvider<?> settings;
        Optional<String> document;
    }

    @Value
    private static class OtherStore implements FixMessagesStoreSettings {
        String instanceId;
        ObjectRef<StoredMessageFilter> messageFilter = null;
    }

    @Value
    private static class Metrics implements FixSessionsPluginSettings<FixSessionsPlugin<?>> {
        String instanceId;
    }

    @Value
    private static class Tracing implements FixSessionsPluginSettings<FixSessionsPlugin<?>> {
        String instanceId;
    }
}
