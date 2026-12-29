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
package com.example.metadata;

import lombok.Data;
import org.lolaf.staffix.api.metadata.ConfiguresComponent;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Properties holding others of the same simple class name.
 */
@Data
@ConfiguresComponent(TwinSettings.class)
@ConfigurationProperties("twin")
public class TwinProps {

    private Kafka.Props kafka;
    private Tls.Props tls;

    public static class Kafka {

        @Data
        public static class Props {
            private String topic;
        }
    }

    public static class Tls {

        @Data
        public static class Props {
            private String certificate;
        }
    }
}
