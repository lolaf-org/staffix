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
package org.lolaf.staffix.spring.boot.spi;

import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;

import java.util.Map;

/**
 * SPI implemented by the messages pipeline Spring Boot modules, such as {@code staffix-messages-pipeline-async-spring-boot}.
 */
public interface MessagesPipelineSettingsContributor {

    /**
     * Adds this module's pipelines to {@code registry}, keyed by instance id, refusing one whose id is already there.
     *
     * @param registry the pipelines contributed so far, accumulating across all contributors
     */
    void contribute(Map<String, MessagesPipelineSettings> registry);
}
