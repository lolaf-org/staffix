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
package org.lolaf.staffix.http.jetty;

import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jetty.client.Authentication;
import org.eclipse.jetty.client.BasicAuthentication;
import org.eclipse.jetty.client.HttpClient;

import java.net.Authenticator;
import java.net.PasswordAuthentication;
import java.net.URI;

@Slf4j
@UtilityClass
class JettyBasicAuthentication {

    /**
     * Asks the authenticator for the endpoint's credentials now, because Jetty's authentication store is
     * populated up front rather than consulted on a challenge.
     */
    static void add(HttpClient client, URI endpoint, Authenticator authenticator) {
        PasswordAuthentication credentials = authenticator.requestPasswordAuthenticationInstance(
                endpoint.getHost(), null, endpoint.getPort(), endpoint.getScheme(), null, "Basic", null,
                Authenticator.RequestorType.SERVER);
        if (credentials == null) {
            log.warn("The authenticator offered no credentials for {}; requests will be sent unauthenticated.", endpoint);
            return;
        }
        client.getAuthenticationStore().addAuthentication(new BasicAuthentication(endpoint,
                Authentication.ANY_REALM, credentials.getUserName(), new String(credentials.getPassword())));
    }
}
