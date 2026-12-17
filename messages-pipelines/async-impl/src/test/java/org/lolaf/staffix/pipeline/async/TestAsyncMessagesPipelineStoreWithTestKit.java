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

import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.lolaf.staffix.impl.pipeline.SessionPipeline;
import org.lolaf.staffix.stores.messages.testkit.AbstractFixSessionMessagesStoreTest;
import org.lolaf.staffix.tests.TestingFixSessionMessagesStore;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BiPredicate;

/**
 * The session's view of its store, through the pipeline, keeps the promises of a store.
 */
class TestAsyncMessagesPipelineStoreWithTestKit
        extends AbstractFixSessionMessagesStoreTest<TestAsyncMessagesPipelineStoreWithTestKit.PipelineStore> {

    private PipelineFixture fixture;
    private Map<FixSessionId, TestingFixSessionMessagesStore> stores;

    @Override
    protected void beforeSetUp() {
        stores = new HashMap<>();
        fixture = new PipelineFixture();
        // a find waits for the whole backlog the test's unthrottled writer builds, longer on a slow machine
        fixture.create(fixture.settings().storeReader(StoreReaderSettings.builder()
                .findWaitForEmptyQueueTimeout(Duration.ofSeconds(30)).build()).build());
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
    protected PipelineStore createSessionStore(FixSessionId sessionId, BiPredicate<MessageType, ByteBuffer> messagesFilter) {
        fixture.context.setFixSessionId(sessionId);
        fixture.context.setStore(stores.computeIfAbsent(sessionId, id -> new TestingFixSessionMessagesStore(messagesFilter)));
        SessionPipeline session = fixture.pipelines.newPipeline(fixture.context).getSession();
        return new PipelineStore(fixture.context.getGuarded(), session);
    }

    /**
     * Starts and stops with the queue it needs.
     */
    static class PipelineStore implements FixSessionMessagesStore {

        private final FixSessionMessagesStore store;
        private final SessionPipeline session;

        PipelineStore(FixSessionMessagesStore store, SessionPipeline session) {
            this.store = store;
            this.session = session;
        }

        @Override
        public FixSessionMessagesStore start() {
            session.start();
            return this;
        }

        @Override
        public FixSessionMessagesStore stop(Deadline stopDeadline) {
            session.stop(stopDeadline);
            return this;
        }

        @Override
        public boolean isStarted() {
            return session.isStarted();
        }

        @Override
        public boolean filter(MessageType messageType, ByteBuffer message) {
            return store.filter(messageType, message);
        }

        @Override
        public void resetSequenceNumbers() {
            store.resetSequenceNumbers();
        }

        @Override
        public long getIncomingSeqNum() {
            return store.getIncomingSeqNum();
        }

        @Override
        public long getOutgoingSeqNum() {
            return store.getOutgoingSeqNum();
        }

        @Override
        public long getNextOutgoingSeqNum() {
            return store.getNextOutgoingSeqNum();
        }

        @Override
        public void storeNextIncomingSeqNum(long nextIncomingSeqNum) {
            store.storeNextIncomingSeqNum(nextIncomingSeqNum);
        }

        @Override
        public void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) {
            store.storeNextOutgoingSeqNum(nextOutgoingSeqNum);
        }

        @Override
        public void storeMessageSent(long outgoingSeqNum, ByteBuffer message) {
            store.storeMessageSent(outgoingSeqNum, message);
        }

        @Override
        public void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) {
            store.find(startSequenceNumber, stopSequenceNumber, consumer);
        }
    }
}
