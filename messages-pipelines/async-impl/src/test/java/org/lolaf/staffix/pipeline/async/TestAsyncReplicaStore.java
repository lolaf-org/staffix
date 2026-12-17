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

import com.github.valfirst.slf4jtest.TestLogger;
import com.github.valfirst.slf4jtest.TestLoggerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.stores.FixMessagesStore.FixSessionMessagesStore;
import org.slf4j.event.Level;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.ORDER;
import static org.lolaf.staffix.pipeline.async.PipelineFixture.message;

class TestAsyncReplicaStore {


    private final TestLogger replicaLog = TestLoggerFactory.getTestLogger(QueuedReplicaStore.class);
    private PipelineFixture fixture;
    private FixSessionMessagesStore replica;

    @BeforeEach
    void setup() {
        replicaLog.clearAll();
        fixture = new PipelineFixture();
    }

    @AfterEach
    void shutdown() {
        if (replica != null) {
            replica.stop(Deadline.of(Duration.ofSeconds(5)));
        }
        fixture.close();
    }

    private FixSessionMessagesStore openReplica() {
        fixture.probes.clear();
        replica = fixture.pipelines.replicaStore(fixture.context.getFixSessionId(), fixture.store, fixture.context.getStoreSettings(),
                fixture.context.getProbes());
        return replica;
    }

    @Test
    void theCopyReachesTheStoreThroughTheQueueAndIsReadBack() {
        fixture.create(fixture.settings().build());
        FixSessionMessagesStore store = openReplica().start();

        store.storeMessageSent(1, message("order"));
        store.storeNextIncomingSeqNum(5);
        store.storeNextOutgoingSeqNum(3);
        List<String> found = new ArrayList<>();
        store.find(1, 1, (seqNum, message) -> found.add(seqNum + ":" + RecordingStore.text(message)));

        assertThat(found).containsExactly("1:order");
        fixture.assertStored("1:order", "in=5", "out=3");
        assertThat(store.getIncomingSeqNum()).isEqualTo(5);
        assertThat(store.getOutgoingSeqNum()).isEqualTo(3);
        assertThat(fixture.probes).containsOnlyKeys("async-queue", "async-store-queue", "async-store-resource");
        assertThat(replicaLog.getAllLoggingEvents()).isEmpty();
    }

    @Test
    void whatTheLeaderLeftIsStoredBeforeTheCopyAndItsLogsAreDropped() {
        fixture.start();
        fixture.store.resource.available = false;
        fixture.logger.resource.available = false;
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("leader"));
        fixture.pipeline.getSession().logEvent(fixture.context.getClock().now(), "leader event");
        fixture.stop(Deadline.immediate());
        fixture.store.resource.available = true;
        fixture.logger.resource.available = true;

        FixSessionMessagesStore store = openReplica().start();
        store.storeMessageSent(2, message("copy"));

        fixture.assertStored("1:leader", "2:copy");
        assertThat(replicaLog.getAllLoggingEvents()).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).startsWith("2 log records of FIX session");
        });
        assertThat(fixture.logger.resource.writes).isEmpty();
    }

    @Test
    void theLogsTheLeaderLeftAreDroppedAsWellWhenTheLoggerBatches() {
        TestLogger targetLog = TestLoggerFactory.getTestLogger(QueueTarget.class);
        targetLog.clearAll();
        fixture.start(PipelineFixture.batching(fixture.settings(), 10).build());
        fixture.logger.resource.available = false;
        fixture.pipeline.getOutgoing().afterWrite(ORDER, 1, message("leader"));
        fixture.pipeline.getSession().logEvent(fixture.context.getClock().now(), "leader event");
        fixture.stop(Deadline.immediate());
        fixture.logger.resource.available = true;

        openReplica().start().storeMessageSent(2, message("copy"));

        await().untilAsserted(() -> assertThat(fixture.store.resource.writes).contains("1:leader", "2:copy"));
        assertThat(replicaLog.getAllLoggingEvents()).singleElement().satisfies(event ->
                assertThat(event.getFormattedMessage()).startsWith("2 log records of FIX session"));
        assertThat(targetLog.getAllLoggingEvents()).noneMatch(event -> event.getLevel() == Level.WARN || event.getLevel() == Level.ERROR);
        assertThat(fixture.logger.resource.writes).isEmpty();
    }
}
