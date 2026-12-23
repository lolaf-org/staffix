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
package org.lolaf.staffix.buildtools.metadata.fixture.spring;

import lombok.Data;
import org.lolaf.staffix.api.metadata.Secret;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One configured fixture store.
 */
@Data
public class FixtureStoreEntryProps {

    /**
     * Instance id of the store to wrap.
     */
    private String wraps;

    /**
     * How long start waits.
     */
    private Duration flushDelay = Duration.ofSeconds(30);

    private boolean syncWrites = true;

    private List<String> tags = new ArrayList<>();

    private FixtureQueueProps queue;

    @Secret
    private String password;

    @Secret
    private Map<String, String> headers = new LinkedHashMap<>();
}
