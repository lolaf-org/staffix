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
package org.lolaf.staffix.pipeline.async.spring;

import lombok.Data;
import org.lolaf.staffix.api.metadata.ConfiguresComponent;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Asynchronous messages pipelines, bound from {@code staffix.messages-pipelines-async.instances.<key>.*}.
 */
@ConfiguresComponent(AsyncMessagesPipelineSettings.class)
@Data
@ConfigurationProperties(prefix = "staffix.messages-pipelines-async")
public class AsyncMessagesPipelineProps {

    /**
     * The configured pipelines, keyed by the instance id a session names to select one. Under default, it also takes
     * the sessions naming none.
     */
    private Map<String, AsyncPipelineEntryProps> instances;

    public AsyncMessagesPipelineProps() {
        this.instances = new LinkedHashMap<>();
    }
}
