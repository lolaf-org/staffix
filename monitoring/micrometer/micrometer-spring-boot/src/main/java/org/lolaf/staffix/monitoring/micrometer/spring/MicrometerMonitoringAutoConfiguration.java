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
package org.lolaf.staffix.monitoring.micrometer.spring;

import io.micrometer.core.instrument.MeterRegistry;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.monitoring.micrometer.MicrometerMonitoringManagerSettings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationPropertiesBinding;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.convert.converter.Converter;

/**
 * Spring Boot auto-configuration for the Micrometer monitoring plugin, active when this module is on the classpath.
 */
@AutoConfiguration
@ConditionalOnClass({MicrometerMonitoringManagerSettings.class, MeterRegistry.class})
@ConditionalOnProperty(prefix = "staffix", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(MicrometerMonitoringProps.class)
public class MicrometerMonitoringAutoConfiguration {

    /**
     * Binds the MsgType(35) keys of {@code built-in-timer-settings}, for the OTLP monitoring's properties too.
     */
    @Bean
    @ConfigurationPropertiesBinding
    public static Converter<String, MessageType> staffixMessageTypeConverter() {
        return new MessageTypeConverter();
    }

    @Bean
    public MicrometerMonitoringContributor staffixMicrometerMonitoringContributor(MicrometerMonitoringProps props,
                                                                                  ApplicationContext ctx,
                                                                                  ObjectProvider<MeterRegistry> meterRegistries) {
        return new MicrometerMonitoringContributor(props, ctx, meterRegistries);
    }

    /**
     * A message type matched by its code only, as the monitoring settings look it up: never the dictionary's own.
     */
    static final class MessageTypeConverter implements Converter<String, MessageType> {

        @Override
        public MessageType convert(String code) {
            return MessageType.of(code, false);
        }
    }
}
