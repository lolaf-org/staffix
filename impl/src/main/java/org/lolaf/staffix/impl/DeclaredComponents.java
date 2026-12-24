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
package org.lolaf.staffix.impl;

import lombok.Getter;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.alerting.FixAlertsPublisherSettings;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The settings of the engine's components stores, by kind.
 */
@Getter
final class DeclaredComponents {

    private final List<FixMessagesStoreSettings> fixMessagesStores;
    private final List<FixMessagesLoggerSettings> fixMessagesLoggers;
    private final List<MessagesPipelineSettings> messagesPipelines;
    private final List<FixAlertsPublisherSettings> fixAlertsPublishers;
    private final List<FixSessionsPluginSettings<?>> fixSessionsPlugins;

    /**
     * @throws IllegalArgumentException if one is of a kind that no components store holds
     */
    DeclaredComponents(List<InstanceProvider<?>> settings) {
        this.fixMessagesStores = ofKind(settings, FixMessagesStoreSettings.class).collect(Collectors.toList());
        this.fixMessagesLoggers = ofKind(settings, FixMessagesLoggerSettings.class).collect(Collectors.toList());
        this.messagesPipelines = ofKind(settings, MessagesPipelineSettings.class).collect(Collectors.toList());
        this.fixAlertsPublishers = ofKind(settings, FixAlertsPublisherSettings.class).collect(Collectors.toList());
        this.fixSessionsPlugins = ofKind(settings, FixSessionsPluginSettings.class)
                .<FixSessionsPluginSettings<?>>map(plugin -> plugin).collect(Collectors.toList());
        settings.stream().filter(component -> !isOfAKnownKind(component)).findFirst().ifPresent(component -> {
            throw new IllegalArgumentException("A components store cannot hold " + component.getClass().getName());
        });
    }

    private static boolean isOfAKnownKind(InstanceProvider<?> settings) {
        return Stream.of(FixMessagesStoreSettings.class, FixMessagesLoggerSettings.class, MessagesPipelineSettings.class,
                FixAlertsPublisherSettings.class, FixSessionsPluginSettings.class).anyMatch(kind -> kind.isInstance(settings));
    }

    private static <S> Stream<S> ofKind(List<InstanceProvider<?>> settings, Class<S> kind) {
        return settings.stream().filter(kind::isInstance).map(kind::cast);
    }
}
