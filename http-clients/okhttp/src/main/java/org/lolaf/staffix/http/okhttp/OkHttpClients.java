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
package org.lolaf.staffix.http.okhttp;

import lombok.experimental.UtilityClass;
import okhttp3.OkHttpClient;
import org.jspecify.annotations.Nullable;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.net.Authenticator;
import java.net.ProxySelector;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Optional;

/**
 * Builds the OkHttp clients of the HTTP and gRPC senders, which bind the same TLS, proxy and authentication settings.
 */
@UtilityClass
class OkHttpClients {

    static OkHttpClient.Builder newBuilder(Duration connectTimeout, Duration requestTimeout, Optional<SSLContext> sslContext,
                                           @Nullable X509TrustManager trustManager, Optional<ProxySelector> proxySelector,
                                           Optional<Authenticator> authenticator) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(connectTimeout)
                .callTimeout(requestTimeout)
                .socketFactory(new NoDelaySocketFactory());
        sslContext.ifPresent(context -> builder.sslSocketFactory(context.getSocketFactory(),
                trustManager != null ? trustManager : platformTrustManager()));
        proxySelector.ifPresent(builder::proxySelector);
        authenticator.ifPresent(credentials -> {
            builder.proxyAuthenticator(JdkAuthenticatorBridge.forProxy(credentials));
            builder.authenticator(JdkAuthenticatorBridge.forServer(credentials));
        });
        return builder;
    }

    private static X509TrustManager platformTrustManager() {
        try {
            TrustManagerFactory factory =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init((KeyStore) null);
            for (TrustManager trustManager : factory.getTrustManagers()) {
                if (trustManager instanceof X509TrustManager) {
                    return (X509TrustManager) trustManager;
                }
            }
            throw new IllegalStateException("The platform's default trust managers hold no X509TrustManager");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to load the platform's default trust manager", e);
        }
    }
}
