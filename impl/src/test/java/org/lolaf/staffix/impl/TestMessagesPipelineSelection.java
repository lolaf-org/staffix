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

import lombok.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.FixAcceptorBuilder;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.FixEngine;
import org.lolaf.staffix.api.FixEngineBuilder;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.admin.AdminApi;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.components.ComponentFactory;
import org.lolaf.staffix.api.components.ComponentSettings;
import org.lolaf.staffix.api.ha.FixEngineHa;
import org.lolaf.staffix.api.pipeline.MessagesPipeline;
import org.lolaf.staffix.api.pipeline.MessagesPipelineContext;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelines;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.version.FixApiVersion;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.application.factories.simple.SimpleApplicationFactorySettings;
import org.lolaf.staffix.impl.pipeline.DirectMessagesPipelines;
import org.lolaf.staffix.stores.components.memory.MemoryComponentsStoreSettings;
import org.lolaf.staffix.stores.sessions.memory.MemorySessionsSettingsStoreSettings;
import org.lolaf.staffix.tests.TestingFixMessagesStoreSettings;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;
import org.lolaf.staffix.tests.TestingHaSettings;

import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Which pipeline a session gets from the id it names and the ones the engine was given.
 */
class TestMessagesPipelineSelection {

    private static final String DEFAULT = ComponentSettings.DEFAULT_INSTANCE_ID;

    private List<String> calls;
    private AtomicReference<FixEngineHa.EngineAccess> haEngine;
    private FixEngineHa ha;
    private FixEngine fixEngine;

    @BeforeEach
    void setup() {
        calls = new CopyOnWriteArrayList<>();
        haEngine = new AtomicReference<>();
    }

    @AfterEach
    void stopEngine() {
        if (fixEngine != null) {
            fixEngine.stop(Deadline.unlimited());
        }
    }

    private void startEngine(String sessionPipelineId, String... pipelineIds) {
        FixApplication application = mock(FixApplication.class);
        when(application.getFixApiVersion()).thenReturn(FixApiVersion.of(FixRegularVersion.VERSION_44));
        when(application.getDictionaryId()).thenReturn(FixDictionaryId.of(FixRegularVersion.VERSION_44));
        FixSessionSettings.FixSessionSettingsBuilder<?, ?> session = FixSessionSettings.builder()
                .fixSessionId(FixSessionId.of("test", FixRegularVersion.VERSION_44, "SENDER", "TARGET"))
                .fixSessionType(FixSession.FixSessionType.ACCEPTOR);
        if (sessionPipelineId != null) {
            session.fixMessagesPipelineInstanceId(sessionPipelineId);
        }
        MemoryComponentsStoreSettings.MemoryComponentsStoreSettingsBuilder components = MemoryComponentsStoreSettings.builder()
                .fixMessagesStore(TestingFixMessagesStoreSettings.builder()
                        .testingFixSessionMessagesStore(new TestingFixSessionMessagesStore())
                        .build());
        Arrays.stream(pipelineIds).forEach(id -> components.messagesPipeline(new RecordingPipelinesSettings(id, calls)));
        FixEngineBuilder.FixEngineBuilderBuilder<?, ?> builder = FixEngineBuilder.builder()
                .componentsStore(components.build())
                .fixApplicationFactory(SimpleApplicationFactorySettings.builder().application(DEFAULT, application).build())
                .fixSessionsSettingsStore(MemorySessionsSettingsStoreSettings.builder().fixSessionSetting(session.build()).build());
        if (ha != null) {
            builder.highAvailability(TestingHaSettings.builder().mock(ha).build());
        }
        fixEngine = builder.build().instance();
        fixEngine.start();
        fixEngine.newAcceptor(FixAcceptorBuilder.builder().bindAddress(new InetSocketAddress("localhost", 0)).build()).start();
    }

    @Test
    void aSessionNamingNoneIsDirectWithoutOneUnderTheDefaultId() {
        startEngine(null, "other");

        assertThat(calls).containsExactly("other started");
    }

    @Test
    void aSessionNamingNoneTakesTheOneUnderTheDefaultId() {
        startEngine(null, "other", DEFAULT);

        assertThat(calls).containsExactly("other started", "default started", "default used by SENDER");
    }

    @Test
    void aSessionTakesTheOneItNames() {
        startEngine("other", "other", DEFAULT);

        assertThat(calls).containsExactly("other started", "default started", "other used by SENDER");
    }

    @Test
    void aSessionNamingAnUnknownOneIsRefused() {
        assertThatThrownBy(() -> startEngine("missing", "other")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The engine has no messages-pipeline 'missing' within: 'other,default'");
    }

    @Test
    void theDefaultIdIsListedOnceWhetherOneIsRegisteredUnderItOrNot() {
        startEngine(null, "other");
        assertThat(((AdminApi) fixEngine).getFixSessionComponents().getMessagesPipelines()).containsExactly("other", DEFAULT);
        fixEngine.stop(Deadline.unlimited());

        startEngine(null, DEFAULT, "other");
        assertThat(((AdminApi) fixEngine).getFixSessionComponents().getMessagesPipelines()).containsExactly(DEFAULT, "other");
    }

    @Test
    void twoUnderTheSameIdAreRefused() {
        assertThatThrownBy(() -> startEngine(null, "same", "same")).isInstanceOf(IllegalStateException.class)
                .hasMessage("Two components are messages-pipeline 'same', held by the components stores [default]");
    }

    @Test
    void aFollowersStoreIsOpenedThroughTheSessionsPipeline() {
        ha = mock(FixEngineHa.class);
        doAnswer(bound -> {
            haEngine.set(bound.getArgument(0));
            return null;
        }).when(ha).bind(any());
        startEngine("other", "other", DEFAULT);
        calls.clear();

        FixEngineHa.EngineAccess engine = haEngine.get();
        engine.openStore(engine.getFixSessionsSettings().get(0));

        assertThat(calls).containsExactly("other opened the store of SENDER");
    }

    @Test
    void theyStopWithTheEngine() {
        startEngine(null, DEFAULT);

        fixEngine.stop(Deadline.unlimited());
        fixEngine = null;

        assertThat(calls).containsExactly("default started", "default used by SENDER", "default stopped");
    }

    @Value
    private static class RecordingPipelinesSettings implements MessagesPipelineSettings {
        String instanceId;
        List<String> calls;
    }

    private static final class RecordingPipelines extends Startable.SimpleStartable<MessagesPipelines> implements MessagesPipelines {

        private final RecordingPipelinesSettings settings;
        private final MessagesPipelines direct;

        private RecordingPipelines(RecordingPipelinesSettings settings) {
            this.settings = settings;
            this.direct = new DirectMessagesPipelines();
        }

        @Override
        public String getInstanceId() {
            return settings.getInstanceId();
        }

        @Override
        public MessagesPipeline newPipeline(MessagesPipelineContext context) {
            settings.getCalls().add(getInstanceId() + " used by " + context.getFixSessionId().getSenderCompID().getValue());
            return direct.newPipeline(context);
        }

        @Override
        public FixSessionMessagesStore newStore(FixSessionId fixSessionId, FixSessionMessagesStore store,
                                                FixMessagesStoreSettings storeSettings, Probes probes) {
            settings.getCalls().add(getInstanceId() + " opened the store of " + fixSessionId.getSenderCompID().getValue());
            return store;
        }

        @Override
        protected void startMe() {
            settings.getCalls().add(getInstanceId() + " started");
        }

        @Override
        protected void stopMe(Deadline stopDeadline) {
            settings.getCalls().add(getInstanceId() + " stopped");
        }
    }

    public static final class RecordingPipelinesFactory implements ComponentFactory<MessagesPipelines, RecordingPipelinesSettings> {

        @Override
        public MessagesPipelines newInstance(RecordingPipelinesSettings settings, ObjectRegistry objects) {
            return new RecordingPipelines(settings);
        }

        @Override
        public Class<RecordingPipelinesSettings> getSettingsClass() {
            return RecordingPipelinesSettings.class;
        }
    }
}
