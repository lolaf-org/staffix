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
package org.lolaf.staffix.pipeline.async;

import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.stores.messages.testkit.AbstractFixSessionMessagesStoreTest;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiPredicate;

/**
 * A store written through the queue keeps the promises of a store. Opened without its session, which starts and stops the
 * same queued store as the session's pipeline.
 */
class TestAsyncMessagesPipelineStoreWithTestKit extends AbstractFixSessionMessagesStoreTest<FixSessionMessagesStore> {

    private PipelineFixture fixture;
    private Map<FixSessionId, TestingFixSessionMessagesStore> stores;

    @Override
    protected void beforeSetUp() {
        stores = new HashMap<>();
        fixture = new PipelineFixture();
        // a find waits for the whole backlog the test's unthrottled writer builds, longer on a slow machine
        fixture.create(fixture.settings().storeReader(StoreReaderSettings.builder()
                .findWaitTimeout(Duration.ofSeconds(30)).build()).build());
        fixture.pipeline = null;
    }

    @Override
    protected void afterTearDown() {
        fixture.close();
    }

    /**
     * Bounds the backlog a find waits for: the writer offers faster than the store reader drains.
     */
    @Override
    protected int concurrentFindMaxWrites() {
        return 100_000;
    }

    @Override
    protected FixSessionMessagesStore createSessionStore(FixSessionId sessionId, BiPredicate<MessageType, ByteBuffer> messagesFilter) {
        FixSessionMessagesStore store = stores.computeIfAbsent(sessionId, id -> new TestingFixSessionMessagesStore(messagesFilter));
        return fixture.pipelines.newStore(sessionId, store, fixture.context.getStoreSettings(), fixture.context.getProbes());
    }
}
