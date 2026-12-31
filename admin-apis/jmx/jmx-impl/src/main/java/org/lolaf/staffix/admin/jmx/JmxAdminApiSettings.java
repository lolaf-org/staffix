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
package org.lolaf.staffix.admin.jmx;

import lombok.Builder;
import lombok.Getter;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.lolaf.staffix.api.admin.AdminApiExporterSettings;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.Pattern;

import javax.management.MBeanServer;
import java.lang.management.ManagementFactory;

/**
 * The domain the MBeans are registered under, and which operations are exposed.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public class JmxAdminApiSettings extends AdminApiExporterSettings {

    /**
     * The JMX domain the MBeans are registered under.
     */
    @NotBlank
    @Pattern(regexp = "[^:*?\\n]+")
    @Builder.Default
    private final String jmxDomain = "org.lolaf.staffix";

    /**
     * The server to register with; null uses the platform's.
     */
    @Builder.Default
    private MBeanServer mBeanServer = ManagementFactory.getPlatformMBeanServer();
}
