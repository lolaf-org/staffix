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
package org.lolaf.staffix.tests;

import lombok.experimental.UtilityClass;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;

/**
 * The {@link SSLContext}s the tests negotiate TLS with, built from the self-signed key pair and truststore shipped
 * beside this class. The client and the server each trust the other's certificate and nothing else, so a connection
 * standing up is evidence the two ends really authenticated one another.
 */
@UtilityClass
public class SSLUtils {

    public static final String STORE_PASSWORD = "password";

    public static SSLContext getClientSSLContext() {
        return createSSLContext("clientkeystore.p12", "clienttruststore.jks");
    }

    public static SSLContext getServerSSLContext() {
        return createSSLContext("serverkeystore.p12", "servertruststore.jks");
    }

    /**
     * Trusts the server, so that only the server can refuse the handshake.
     */
    public static SSLContext getClientSSLContextWithoutCertificate() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLSv1.3");
            ctx.init(null, trustManagers("clienttruststore.jks"), new SecureRandom());
            return ctx;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static SSLContext createSSLContext(String keyStoreName, String trustStoreName) {
        try {
            SSLContext ctx = SSLContext.getInstance("TLSv1.3");
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(loadKeyStore("PKCS12", keyStoreName), STORE_PASSWORD.toCharArray());
            ctx.init(kmf.getKeyManagers(), trustManagers(trustStoreName), new SecureRandom());
            return ctx;
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static TrustManager[] trustManagers(String trustStoreName) throws GeneralSecurityException, IOException {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(loadKeyStore("JKS", trustStoreName));
        return tmf.getTrustManagers();
    }

    private static KeyStore loadKeyStore(String type, String name) throws GeneralSecurityException, IOException {
        try (InputStream in = SSLUtils.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("Cannot find " + name);
            }
            KeyStore keyStore = KeyStore.getInstance(type);
            keyStore.load(in, STORE_PASSWORD.toCharArray());
            return keyStore;
        }
    }
}