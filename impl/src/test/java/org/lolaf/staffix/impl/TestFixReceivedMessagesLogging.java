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
package org.lolaf.staffix.impl;

import org.junit.jupiter.api.Test;
import org.lolaf.staffix.fix44.encoders.EmailEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * An admin message is logged before it is handled and an application message after, by two different calls.
 */
class TestFixReceivedMessagesLogging extends AbstractFixTests {

    private static final String LOGON = "A";
    private static final String EMAIL = "C";
    private static final String LOGOUT = "5";

    @Test
    void aReceivedMessageIsLoggedOnceWhetherAdminOrApplication() {
        logonClient();
        EmailEncoder encoder = fixInitiatorSession.newEncoder(EmailEncoder.class);
        encoder.begin().setSubject("logged-once");
        fixInitiatorSession.send(encoder, null);

        fixInitiatorSession.logoutPermanently("ending the session, whose Logout is logged after everything before it");

        await().untilAsserted(() -> assertThat(receivedByAcceptor(LOGOUT)).isPositive());
        assertThat(receivedByAcceptor(LOGON)).as("Logon").isEqualTo(1);
        assertThat(receivedByAcceptor(EMAIL)).as("Email").isEqualTo(1);
    }

    private long receivedByAcceptor(String messageType) {
        return acceptorLogger.getIncomingMessages().stream()
                .filter(message -> message.contains("\u000135=" + messageType + "\u0001"))
                .count();
    }
}
