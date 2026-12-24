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
package org.lolaf.staffix.examples.plugins;

import lombok.Builder;
import lombok.Getter;
import org.lolaf.staffix.api.InstanceProvider;
import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;


/**
 * How the {@link StampingFixSessionsPlugin} is configured, and — through the factory at the bottom — how the engine
 * gets from these settings to an instance of it.
 *
 * <p>Every pluggable part of Staffix is registered this way: a settings object handed to
 * {@code FixEngineBuilder.fixSessionsPlugin(…)}, and an implementation the engine finds through the
 * {@code ServiceLoader}. The declaration lives in
 * {@code src/main/resources/META-INF/services/org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings$FixSessionsPluginFactory}
 * — without that file the engine throws {@code Unable to find any SPI instance for target settings class} at startup.
 */
@Getter
@Builder(toBuilder = true)
public class StampingFixSessionsPluginSettings implements FixSessionsPluginSettings<StampingFixSessionsPlugin> {

    /**
     * The id a session names in {@code fixSessionPluginsInstanceId(StampingFixSessionsPlugin.class, …)}.
     */
    @Builder.Default
    private final String instanceId = InstanceProvider.DEFAULT_INSTANCE_ID;

    /**
     * The code of the message type to stamp, such as {@code C} for an Email. Sessions that do not encode it are declined outright, so they never pay for a
     * plugin they have no use for.
     */
    private final String stampedMessageType;

    /**
     * The tag the stamp is written under. Must be in the user defined range 5000..39999, see
     * {@link org.lolaf.staffix.api.fields.FixField#isUserDefined(int)} — a tag the standard owns is refused by the
     * fields registry rather than registered.
     */
    private final int stampFieldCode;

    /**
     * Names the {@link StampSource} giving the value to stamp, which the application registers on the engine.
     */
    private final ObjectRef<StampSource> stampSource;

    /**
     * The SPI factory the {@code ServiceLoader} finds. {@code getSettingsClass} is how the engine matches a settings
     * instance to the factory that can build its plugin.
     */
    public static class StampingFixSessionsPluginFactory
            implements FixSessionsPluginFactory<StampingFixSessionsPluginSettings> {

        @Override
        public Class<StampingFixSessionsPluginSettings> getSettingsClass() {
            return StampingFixSessionsPluginSettings.class;
        }

        @Override
        public FixSessionsPlugin<?> newInstance(StampingFixSessionsPluginSettings settings, ObjectRegistry objects) {
            return new StampingFixSessionsPlugin(settings, objects);
        }
    }
}
