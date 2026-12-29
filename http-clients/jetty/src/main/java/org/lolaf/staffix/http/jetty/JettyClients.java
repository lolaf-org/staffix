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
import org.eclipse.jetty.client.HttpClientTransport;
import org.eclipse.jetty.client.HttpProxy;
import org.eclipse.jetty.io.ClientConnector;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import javax.net.ssl.SSLContext;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

/**
 * Builds the Jetty clients of the HTTP and gRPC senders, which bind the same TLS, proxy and authentication settings.
 */
@Slf4j
@UtilityClass
class JettyClients {

    static ClientConnector newConnector(Optional<SSLContext> sslContext) {
        ClientConnector connector = new ClientConnector();
        sslContext.ifPresent(context -> {
            SslContextFactory.Client sslContextFactory = new SslContextFactory.Client();
            sslContextFactory.setSslContext(context);
            connector.setSslContextFactory(sslContextFactory);
        });
        return connector;
    }

    /**
     * @throws IllegalStateException if the client cannot be started
     */
    static HttpClient start(HttpClientTransport transport, URI endpoint, Duration connectTimeout, Optional<ProxySelector> proxySelector,
                            Optional<Authenticator> authenticator) {
        HttpClient client = new HttpClient(transport);
        client.setConnectTimeout(connectTimeout.toMillis());
        proxySelector.flatMap(selector -> proxyFor(endpoint, selector))
                .ifPresent(proxy -> client.getProxyConfiguration().getProxies().add(proxy));
        authenticator.ifPresent(credentials -> addBasicAuthentication(client, endpoint, credentials));
        try {
            client.start();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to start the Jetty client for " + endpoint, e);
        }
        return client;
    }

    private static Optional<HttpProxy> proxyFor(URI endpoint, ProxySelector proxySelector) {
        for (Proxy proxy : proxySelector.select(endpoint)) {
            if (proxy.type() == Proxy.Type.DIRECT) {
                return Optional.empty();
            }
            if (proxy.type() == Proxy.Type.HTTP && proxy.address() instanceof InetSocketAddress) {
                InetSocketAddress address = (InetSocketAddress) proxy.address();
                return Optional.of(new HttpProxy(address.getHostString(), address.getPort()));
            }
            log.warn("Ignoring the {} proxy selected for {}: this sender only supports an HTTP proxy.",
                    proxy.type(), endpoint);
        }
        return Optional.empty();
    }

    /**
     * Asks the authenticator for the endpoint's credentials now, because Jetty's authentication store is
     * populated up front rather than consulted on a challenge.
     */
    private static void addBasicAuthentication(HttpClient client, URI endpoint, Authenticator authenticator) {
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
