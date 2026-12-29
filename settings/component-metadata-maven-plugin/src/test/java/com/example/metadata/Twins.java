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

import lombok.Builder;
import lombok.Getter;

/**
 * Settings that share their simple class name with others.
 */
public class Twins {

    public static class Kafka {

        @Getter
        @Builder
        public static class Settings {
            private final String topic;
        }
    }

    public static class Tls {

        @Getter
        @Builder
        public static class Settings {
            private final String certificate;
        }

        @Getter
        @Builder
        public static class TwinSettings {
            private final String backup;
        }
    }
}
