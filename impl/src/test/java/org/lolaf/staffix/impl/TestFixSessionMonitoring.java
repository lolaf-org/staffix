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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.codec.FixMessageDecoder;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringContext;
import org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager;
import org.lolaf.staffix.api.msg.CoreMessageType;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.session.plugins.FixSessionPlugin;
import org.lolaf.staffix.api.session.plugins.PluginCallback;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.fix44.msg.MessageTypes;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMonitoringManagerSettings;
import org.mockito.Mockito;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class TestFixSessionMonitoring extends AbstractFixTests {

    FixSessionsMonitoringManager initiatorFixSessionMonitoringManager;
    FixSessionsMonitoringManager acceptorFixSessionMonitoringManager;
    FixSessionPlugin<FixSessionsMonitoringContext, Void> initiatorFixSessionEventsListener;
    FixSessionPlugin<FixSessionsMonitoringContext, Void> acceptorFixSessionEventsListener;

    @Override
    FixSessionSettings.FixSessionSettingsBuilder getAcceptorFixSessionSettings() {
        return super.getAcceptorFixSessionSettings().fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, ComponentSettings.DEFAULT_INSTANCE_ID);
    }

    @Override
    FixSessionSettings.FixSessionSettingsBuilder getInitiatorFixSessionSettings() {
        return super.getInitiatorFixSessionSettings().fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, ComponentSettings.DEFAULT_INSTANCE_ID);
    }

    @Override
    void setupMessageDecoders(ConnectorType connectorType) {
        super.setupMessageDecoders(connectorType);
        Map<MessageType, FixMessageDecoder> targetMap = connectorType.select(initiatorMessageDecoders, acceptorMessageDecoders);
        FixMessageDecoder incomingAdditionalDecoder = connectorType.select(new TestingExecutionReportDecoder(), new TestingNewOrderSingleDecoder());
        targetMap.put(incomingAdditionalDecoder.getMessageType(), incomingAdditionalDecoder);

        when(getFixApplication(connectorType).setup(any(), any(),
                Mockito.argThat(argument -> {
                    argument.add(connectorType.select(MessageTypes.NewOrderSingle, MessageTypes.ExecutionReport));
                    return true;
                }))).thenReturn(List.of(incomingAdditionalDecoder));
    }

    @BeforeEach
    @Override
    void setup() {
        super.setup();
        initiatorFixSessionMonitoringManager = mock(FixSessionsMonitoringManager.class);
        initiatorFixSessionEventsListener = mock(FixSessionPlugin.class);
        when(initiatorFixSessionEventsListener.isUsing(any())).thenReturn(true);
        when(initiatorFixSessionMonitoringManager.requiresTimeMeasurement(any(), any())).thenReturn(true);
        when(initiatorFixSessionMonitoringManager.matchesPluginClass(FixSessionsMonitoringManager.class)).thenReturn(true);
        doReturn(Optional.of(initiatorFixSessionEventsListener)).when(initiatorFixSessionMonitoringManager).onSessionCreated(anyString(), anyString(), any(), any(), any());

        acceptorFixSessionMonitoringManager = mock(FixSessionsMonitoringManager.class);
        acceptorFixSessionEventsListener = mock(FixSessionPlugin.class);
        when(acceptorFixSessionEventsListener.isUsing(any())).thenReturn(true);
        when(acceptorFixSessionMonitoringManager.requiresTimeMeasurement(any(), any())).thenReturn(true);
        when(acceptorFixSessionMonitoringManager.matchesPluginClass(FixSessionsMonitoringManager.class)).thenReturn(true);
        doReturn(Optional.of(acceptorFixSessionEventsListener)).when(acceptorFixSessionMonitoringManager).onSessionCreated(anyString(), anyString(), any(), any(), any());

        initiatorFixEngine.stop(Deadline.unlimited());
        initiatorFixEngine = initiatorFixEngineBuilder
                .toBuilder()
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId("monitoring")
                        .fixSessionsPlugin(TestingFixSessionMonitoringManagerSettings.builder()
                                .mock(initiatorFixSessionMonitoringManager)
                                .build())
                        .build())
                .build()
                .instance().start();
        fixInitiator = initiatorFixEngine.newInitiator(fixInitiatorBuilder);

        acceptorFixEngine.stop(Deadline.unlimited());
        acceptorFixEngine = acceptorFixEngineBuilder
                .toBuilder()
                .componentsStore(MemoryComponentsStoreSettings.builder().instanceId("monitoring")
                        .fixSessionsPlugin(TestingFixSessionMonitoringManagerSettings.builder()
                                .mock(acceptorFixSessionMonitoringManager)
                                .build())
                        .build())
                .build()
                .instance().start();
        fixAcceptor = acceptorFixEngine.newAcceptor(fixAcceptorBuilder);
    }

    @Test
    void testMonitoringManagerReceivedAllMessageTypesDefinedForApplication() {
        logonClient();

        await().untilAsserted(() -> {
            verify(acceptorFixSessionEventsListener).onLogon();
            verify(initiatorFixSessionEventsListener).onLogon();
        });
        verify(initiatorFixSessionMonitoringManager).onSessionCreated(anyString(), anyString(), any(),
                Mockito.assertArg((Consumer<Collection<MessageType>>) messageTypes ->
                        assertThat(messageTypes).containsExactly(MessageTypes.ExecutionReport)),
                Mockito.assertArg((Consumer<Collection<MessageType>>) messageTypes ->
                        assertThat(messageTypes).containsExactly(MessageTypes.NewOrderSingle)));

        verify(acceptorFixSessionMonitoringManager).onSessionCreated(anyString(), anyString(), any(),
                Mockito.assertArg((Consumer<Collection<MessageType>>) messageTypes ->
                        assertThat(messageTypes).containsExactly(MessageTypes.NewOrderSingle)),
                Mockito.assertArg((Consumer<Collection<MessageType>>) messageTypes ->
                        assertThat(messageTypes).containsExactly(MessageTypes.ExecutionReport)));
    }

    @Test
    void testLogonLogoutEventsAreDispatched() {
        MessageTypeRegistry mtr = MessageTypeRegistry.Registry.getInstance(FixDictionaryId.of(FixRegularVersion.VERSION_44));

        logonClient();

        await().untilAsserted(() -> {
            verify(acceptorFixSessionEventsListener).onLogon();
            verify(initiatorFixSessionEventsListener).onLogon();
            // the acceptor's onLogon fires while the Logon is decoded, before it is reported as received
            verify(acceptorFixSessionEventsListener).onMessageReceived(eq(mtr.find(CoreMessageType.LOGON.code())), anyInt(), anyLong(), any(), anyLong());
        });
        verify(initiatorFixSessionEventsListener).onMessageSent(eq(mtr.find(CoreMessageType.LOGON.code())), anyInt(), anyLong(), any(), anyLong());

        fixInitiatorSession.logoutPermanently("test");

        await().untilAsserted(() -> {
            verify(acceptorFixSessionEventsListener).onLogout();
            verify(initiatorFixSessionEventsListener).onLogout();
            verify(acceptorFixSessionEventsListener).onMessageReceived(eq(mtr.find(CoreMessageType.LOGOUT.code())), anyInt(), anyLong(), any(), anyLong());
        });

        verify(initiatorFixSessionEventsListener).onMessageSent(eq(mtr.find(CoreMessageType.LOGOUT.code())), anyInt(), anyLong(), any(), anyLong());
    }

    @Test
    void testBusinessMessagesAreTracked() {
        logonClient();

        await().untilAsserted(() -> {
            verify(acceptorFixSessionEventsListener).onLogon();
            verify(initiatorFixSessionEventsListener).onLogon();
        });

        reset(initiatorFixSessionEventsListener, acceptorFixSessionEventsListener);
        fixInitiatorSession.send(encodeTestMessage(1), null);
        await().untilAsserted(() -> {
            verify(initiatorFixSessionEventsListener).onMessageSent(eq(testMessageType), eq(219), anyLong(), any(), anyLong());
            verify(acceptorFixSessionEventsListener).onMessageReceived(eq(testMessageType), eq(219), anyLong(), any(), anyLong());
        });

        reset(initiatorFixSessionEventsListener, acceptorFixSessionEventsListener);
        fixAcceptorSession.send(encodeTestMessage(100), null);
        await().untilAsserted(() -> {
            verify(acceptorFixSessionEventsListener).onMessageSent(eq(testMessageType), eq(223), anyLong(), any(), anyLong());
            verify(initiatorFixSessionEventsListener).onMessageReceived(eq(testMessageType), eq(223), anyLong(), any(), anyLong());
        });
    }

    @Test
    void handsPluginsTheTimeTheMeasurementsEnd() {
        MessageType logon = MessageTypeRegistry.Registry.getInstance(FixDictionaryId.of(FixRegularVersion.VERSION_44))
                .find(CoreMessageType.LOGON.code());
        long beforeLogon = System.nanoTime();

        logonClient();

        await().untilAsserted(() -> {
            verify(initiatorFixSessionEventsListener).onMessageEncodingFinished(eq(logon), anyLong(), any(), timeSince(beforeLogon));
            verify(initiatorFixSessionEventsListener).onMessageSent(eq(logon), anyInt(), anyLong(), any(), timeSince(beforeLogon));
            verify(acceptorFixSessionEventsListener).onMessageDecodingFinished(eq(logon), anyLong(), any(), timeSince(beforeLogon));
            verify(acceptorFixSessionEventsListener).onMessageReceived(eq(logon), anyInt(), anyLong(), any(), timeSince(beforeLogon));
        });
    }

    private static long timeSince(long startTimeInNanos) {
        return longThat(time -> time >= startTimeInNanos && time <= System.nanoTime());
    }

    @Test
    void skipsTheTimedCallbacksNoPluginUses() {
        when(acceptorFixSessionEventsListener.isUsing(PluginCallback.MESSAGE_DECODING_FINISHED)).thenReturn(false);
        when(initiatorFixSessionEventsListener.isUsing(PluginCallback.MESSAGE_ENCODING_FINISHED)).thenReturn(false);
        logonClient();

        fixInitiatorSession.send(encodeTestMessage(1), null);

        await().untilAsserted(() -> {
            verify(initiatorFixSessionEventsListener).onMessageSent(eq(testMessageType), anyInt(), anyLong(), any(), anyLong());
            verify(acceptorFixSessionEventsListener).onMessageReceived(eq(testMessageType), anyInt(), anyLong(), any(), anyLong());
        });
        verify(initiatorFixSessionEventsListener, never()).onMessageEncodingFinished(any(), anyLong(), any(), anyLong());
        verify(acceptorFixSessionEventsListener, never()).onMessageDecodingFinished(any(), anyLong(), any(), anyLong());
    }
}
