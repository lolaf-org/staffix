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
package org.lolaf.staffix.jvmwarmup;

import org.lolaf.staffix.api.ObjectRef;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.stores.FixMessagesStore;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.api.stores.StoredMessageFilter;

import java.nio.ByteBuffer;

/**
 * Keeps the sequence numbers and drops the messages. It takes batches, so that any messages pipeline accepts it.
 */
final class DroppingMessagesStore extends Startable.VoidStartable<FixMessagesStore> implements FixMessagesStore {

    static final String INSTANCE_ID = "jvm-warmup-dropping";

    @Override
    public FixSessionMessagesStore getStore(FixSessionId fixSessionId, Probes probes) {
        return new DroppingSessionMessagesStore();
    }

    @Override
    public String getInstanceId() {
        return INSTANCE_ID;
    }

    static final class Settings implements FixMessagesStoreSettings {

        @Override
        public String getInstanceId() {
            return INSTANCE_ID;
        }

        @Override
        public ObjectRef<StoredMessageFilter> getMessageFilter() {
            return null;
        }

        @Override
        public FixMessagesStore instance(ObjectRegistry objects) {
            return new DroppingMessagesStore();
        }
    }

    private static final class DroppingSessionMessagesStore extends Startable.VoidStartable<FixSessionMessagesStore>
            implements BatchingFixSessionMessagesStore {

        private volatile long incomingSeqNum;
        private volatile long outgoingSeqNum;

        DroppingSessionMessagesStore() {
            this.incomingSeqNum = 1;
            this.outgoingSeqNum = 1;
        }

        @Override
        public boolean filter(MessageType messageType, ByteBuffer message) {
            return false;
        }

        @Override
        public void resetSequenceNumbers() {
            incomingSeqNum = 1;
            outgoingSeqNum = 1;
        }

        @Override
        public long getIncomingSeqNum() {
            return incomingSeqNum;
        }

        @Override
        public long getOutgoingSeqNum() {
            return outgoingSeqNum;
        }

        @Override
        public long getNextOutgoingSeqNum() {
            long next = outgoingSeqNum;
            outgoingSeqNum = next + 1;
            return next;
        }

        @Override
        public void storeNextIncomingSeqNum(long nextIncomingSeqNum) {
            incomingSeqNum = nextIncomingSeqNum;
        }

        @Override
        public void storeNextOutgoingSeqNum(long nextOutgoingSeqNum) {
            outgoingSeqNum = nextOutgoingSeqNum;
        }

        @Override
        public void storeMessageSent(long outgoingSeqNum, ByteBuffer message) {
            storeNextOutgoingSeqNum(outgoingSeqNum + 1);
        }

        @Override
        public void storeSentFixMessages(SentFixMessage[] sentFixMessages, int sentFixMessageCount) {
            // dropped
        }

        @Override
        public void find(long startSequenceNumber, long stopSequenceNumber, StoreMessagesConsumer consumer) {
            // nothing is kept
        }
    }
}
