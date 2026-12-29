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
import org.lolaf.staffix.buildtools.metadata.fixture.generate.StoreSettings;

/**
 * A component holding settings of the same simple class name, its own included.
 */
@Getter
@Builder
public class TwinSettings implements StoreSettings {

    private final Twins.Kafka.Settings kafka;
    private final Twins.Tls.Settings tls;
    private final Twins.Tls.TwinSettings twin;
}
