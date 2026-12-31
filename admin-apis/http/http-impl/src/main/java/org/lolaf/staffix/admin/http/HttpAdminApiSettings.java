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
package org.lolaf.staffix.admin.http;

import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;
import lombok.experimental.SuperBuilder;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.admin.AdminApiExporterSettings;
import org.lolaf.staffix.api.metadata.Max;
import org.lolaf.staffix.api.metadata.NotBlank;
import org.lolaf.staffix.api.metadata.Pattern;
import org.lolaf.staffix.api.metadata.Positive;
import org.lolaf.staffix.api.metadata.PositiveOrZero;
import org.lolaf.staffix.api.metadata.Secret;

import javax.net.ssl.SSLContext;
import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Where the engine serves its admin API, and the staffix admin console it announces itself to.
 */
@NullMarked
@Getter
@SuperBuilder(toBuilder = true)
public class HttpAdminApiSettings extends AdminApiExporterSettings {

    @NotBlank
    @Builder.Default
    private final String bindAddress = "0.0.0.0";

    /**
     * The port to listen on; 0 picks a free one.
     */
    @PositiveOrZero
    @Max(65535)
    @Builder.Default
    private final int port = 8686;

    /**
     * Serves HTTPS when set, plain HTTP otherwise.
     */
    @Nullable
    private final SSLContext sslContext;

    /**
     * The bearer token every API request must carry; null generates a random one at export, known only to the
     * console it is announced to.
     */
    @Nullable
    @Secret
    private final String apiToken;

    /**
     * A second bearer token that may only read ({@code GET}), for monitoring tools that must not operate sessions;
     * null serves none.
     */
    @Nullable
    @Secret
    private final String readOnlyApiToken;

    /**
     * The staffix admin console to announce the engine to; null serves the API without announcing it.
     */
    @Nullable
    private final AnnouncementSettings announcement;

    @Getter
    @Builder(toBuilder = true)
    public static class AnnouncementSettings {

        /**
         * The console's base URL.
         */
        @NonNull
        @Pattern(regexp = "https?://[^\\s/]\\S*")
        private final String url;

        /**
         * The URL the console reaches this engine at; null derives it from the host name and the bound port, which
         * is wrong behind a proxy or a NAT.
         */
        @Nullable
        @Pattern(regexp = "https?://[^\\s/]\\S*")
        private final String advertisedUrl;

        /**
         * An admin console user with the ENGINE role, used only to announce the engine; it grants nothing on this API.
         */
        @Nullable
        private final String username;

        @Nullable
        @Secret
        private final String password;

        /**
         * Trusts an HTTPS console whose certificate the JVM's default truststore does not, such as one from a private
         * CA; null uses the JVM's default.
         */
        @Nullable
        private final SSLContext sslContext;

        /**
         * How often the engine announces itself again, so a restarted console finds it; keep it well under the
         * console's heartbeat timeout.
         */
        @Positive
        @Builder.Default
        private final Duration interval = Duration.ofSeconds(30);

        /**
         * Runs the announcements; null creates one daemon thread per engine. A given scheduler is never shut down by
         * the engine.
         */
        @Nullable
        private final ScheduledExecutorService scheduler;
    }
}
