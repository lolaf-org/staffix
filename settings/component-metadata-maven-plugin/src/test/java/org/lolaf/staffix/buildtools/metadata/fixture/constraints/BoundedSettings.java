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

import lombok.Builder;
import lombok.Getter;
import lombok.Singular;
import org.lolaf.staffix.api.metadata.HttpUrl;
import org.lolaf.staffix.api.metadata.Max;
import org.lolaf.staffix.api.metadata.Min;
import org.lolaf.staffix.api.metadata.MultipleOf;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.NotEmpty;
import org.lolaf.staffix.api.metadata.OneOf;
import org.lolaf.staffix.api.metadata.Pattern;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.api.metadata.PowerOfTwo;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Getter
@Builder
public class BoundedSettings {

    @Positive
    private final int threads;

    @PositiveOrZero
    @Max(65535)
    private final int port;

    @Min(2)
    @PowerOfTwo
    private final int queueSize;

    @MultipleOf(8)
    private final int blockSize;

    @OneOf({"MILLISECONDS", "SECONDS"})
    private final TimeUnit unit;

    @OneOf({"MILLISECONDS", "SECONDS"})
    private final TimeUnit precision;

    @Positive
    private final Duration interval;

    @PositiveOrZero
    private final Duration delay;

    @NotBlank
    private final String directory;

    @Pattern(regexp = "\\w*")
    private final String tablePrefix;

    @HttpUrl
    private final String endpoint;

    @NotEmpty
    @HttpUrl
    @Singular
    private final List<String> urls;

    @NotEmpty
    @Singular
    private final Map<String, String> peers;

    private final int unbounded;

    private final QueueSettings queue;

    @Getter
    @Builder
    public static class QueueSettings {

        @Positive
        private final Duration rollInterval;

        @PositiveOrZero
        private final int threads;
    }
}
