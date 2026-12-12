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
package org.lolaf.staffix.benchmarks.impl;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.HdrHistogram.Histogram;
import org.lolaf.ringos.idling.BusySpinIdleStrategy;
import org.lolaf.staffix.api.FixDictionaryId;
import org.lolaf.staffix.api.application.FixApplication;
import org.lolaf.staffix.api.codec.FixMessageDecoder;
import org.lolaf.staffix.api.codec.FixMessageEncodersPool;
import org.lolaf.staffix.api.msg.DecodedFixMessage;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionSettings;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.benchmarks.fix44.encoders.QuoteRequestEncoder;
import org.lolaf.staffix.benchmarks.fix44.msg.MessageTypes;

import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * One counterparty session: the generator sends on it, and its IO thread takes each Quote's latency from the due
 * time of the request it answers, the oldest unanswered one, a session answering in order.
 */
@Slf4j
final class LoadSession implements FixApplication {

    private static final int IN_FLIGHT = 1 << 16;
    private static final int MASK = IN_FLIGHT - 1;
    private static final long HIGHEST_LATENCY_NANOS = TimeUnit.SECONDS.toNanos(60);

    private final long[] dueNanos;
    @Getter
    private final Histogram latency;
    private volatile long published;
    private volatile long answered;
    @Getter
    private volatile boolean connected;
    private FixSession fixSession;
    private FixMessageEncodersPool<QuoteRequestEncoder> encoders;

    LoadSession() {
        this.dueNanos = new long[IN_FLIGHT];
        this.latency = newLatencyHistogram();
    }

    static Histogram newLatencyHistogram() {
        return new Histogram(HIGHEST_LATENCY_NANOS, 3);
    }

    long getUnanswered() {
        return published - answered;
    }

    void send(long due) {
        long sent = published;
        while (sent - answered >= IN_FLIGHT) {
            Thread.onSpinWait();
        }
        dueNanos[(int) (sent & MASK)] = due;
        published = sent + 1;
        QuoteRequestEncoder encoder = encoders.borrowBlocking(BusySpinIdleStrategy.getInstance());
        encoder.begin()
                .setQuoteReqID("load")
                .addNoRelatedSym(1).setSymbol("FOO/BAR");
        fixSession.send(encoder, null);
    }

    private void onQuote() {
        long next = answered;
        if (next >= published) {
            log.warn("A Quote on {} answering no request", fixSession.getFixSessionId());
            return;
        }
        latency.recordValue(Math.min(System.nanoTime() - dueNanos[(int) (next & MASK)], HIGHEST_LATENCY_NANOS));
        answered = next + 1;
    }

    @Override
    public void onLogon(FixSession fixSession, DecodedFixMessage logonMessage) {
        this.fixSession = fixSession;
        encoders = fixSession.newEncodersPool("load", false, QuoteRequestEncoder.class);
        connected = true;
    }

    @Override
    public void onLogout(FixSession fixSession, String message, DecodedFixMessage logoutMessage) {
        connected = false;
    }

    @Override
    public FixDictionaryId getDictionaryId() {
        return FixDictionaryId.of("benchmarks", FixRegularVersion.VERSION_44);
    }

    @Override
    public List<FixMessageDecoder> setup(FixSessionSettings fixSessionSettings, FixSession fixSession, Set<MessageType> encodedMessagesTypes) {
        return List.of(new FixMessageDecoder() {
            @Override
            public MessageType getMessageType() {
                return MessageTypes.Quote;
            }

            @Override
            public void onDecoded(FixSession session, boolean possDupFlag, boolean possResend) {
                onQuote();
            }
        });
    }
}
