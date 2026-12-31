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
package org.lolaf.staffix.buildtools.metadata.fixture.constraints;

import lombok.Data;
import org.lolaf.staffix.api.metadata.ConfiguresComponent;
import org.lolaf.staffix.api.metadata.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

@ConfiguresComponent(BoundedSettings.class)
@Data
@ConfigurationProperties(prefix = "staffix.bounded")
public class BoundedProps {

    private Integer queueSize;

    private String tablePrefix;

    private Duration rollInterval;

    private Integer threads;

    private String port;

    private Integer blockSize;

    private TimeUnit unit;

    private String precision;

    @Positive
    private Duration announceInterval;
}
