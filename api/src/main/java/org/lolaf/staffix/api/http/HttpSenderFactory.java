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
package org.lolaf.staffix.api.http;

import org.lolaf.staffix.api.ObjectRegistry;

/**
 * Builds a {@link HttpSender}, such as {@code JdkHttpSender::new}, {@code OkHttpSender::new} or
 * {@code JettyHttpSender::new}. Settings name one
 * to choose the client that publishes.
 */
@FunctionalInterface
public interface HttpSenderFactory {

    /**
     * Builds a sender, which its caller closes.
     *
     * @param settings where to publish, and how
     * @param objects  gives the TLS context, the proxy and the authenticator the settings name
     * @return the new sender
     * @throws IllegalArgumentException if a named object is not registered
     */
    HttpSender newSender(HttpSenderSettings settings, ObjectRegistry objects);
}
