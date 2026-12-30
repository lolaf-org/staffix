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
package org.lolaf.staffix.impl.session;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.lolaf.staffix.api.codec.*;
import org.lolaf.staffix.api.msg.CoreMessageType;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.pipeline.IncomingMessagesPipeline;
import org.lolaf.staffix.api.pipeline.SessionPipeline;
import org.lolaf.staffix.api.time.Clock;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.codec.decoders.FixMessageParser;
import org.lolaf.staffix.codec.decoders.FixMessageParserEventsListener;
import org.lolaf.staffix.codec.decoders.MessageReject;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.function.Supplier;

/**
 * What a peer sends between its Logon(35=A) and the session being logged on, held uncounted: the application cannot be
 * given it yet, and what is counted is never sent again. Once logged on it is decoded as if it had just been read; a
 * refused logon leaves it to be recovered by the next one.
 *
 * <p>It is the parser's listener until what it held is decoded, then {@link IncomingMessagesComponent} is, so that a
 * logged on session never asks whether it is one.
 */
@Slf4j
public class HeldIncomingMessagesComponent implements FixSessionLayerComponent, FixMessageParserEventsListener {

    private final FixSessionImpl fixSession;
    private final FixSessionLayerComponents fixSessionLayerComponents;
    private final FixSessionStateComponent fixSessionStateComponent;
    private final SessionPipeline sessionPipeline;
    private final IncomingMessagesPipeline incomingPipeline;
    private final Clock clock;
    private final FixMessageParser fixMessageParser;
    private final Supplier<FixMessageParser> heldMessagesParserFactory;
    private final IncomingMessagesComponent incomingMessages;
    private final int maxHeldMessages;
    /**
     * In arrival order, not by MsgSeqNum(34): the logon may still restart the numbering.
     */
    private final Queue<byte[]> heldMessages;
    private CodecsComponent codecs;
    private PluginsComponent plugins;
    @Getter
    private boolean holding;
    private boolean loggedOn;
    private boolean releasing;
    private boolean disconnectOnceReleased;

    /**
     * @param heldMessagesParserFactory builds the parser decoding what was held, only called if something was: the
     *                                  session's own may be in the middle of a read
     */
    HeldIncomingMessagesComponent(FixSessionImpl fixSession, FixSessionLayerComponents fixSessionLayerComponents,
                                  FixSessionStateComponent fixSessionStateComponent, SessionPipeline sessionPipeline,
                                  IncomingMessagesPipeline incomingPipeline, Clock clock, FixMessageParser fixMessageParser,
                                  Supplier<FixMessageParser> heldMessagesParserFactory, IncomingMessagesComponent incomingMessages) {
        this.fixSession = fixSession;
        this.fixSessionLayerComponents = fixSessionLayerComponents;
        this.fixSessionStateComponent = fixSessionStateComponent;
        this.sessionPipeline = sessionPipeline;
        this.incomingPipeline = incomingPipeline;
        this.clock = clock;
        this.fixMessageParser = fixMessageParser;
        this.heldMessagesParserFactory = heldMessagesParserFactory;
        this.incomingMessages = incomingMessages;
        this.maxHeldMessages = fixSession.getFixSessionSettings().getMaxOutOfSequenceMessagesQueued();
        this.heldMessages = new ArrayDeque<>();
    }

    @Override
    public void onSessionStarted(FixSessionLayerComponents components) {
        codecs = components.get(CodecsComponent.class);
        plugins = components.get(PluginsComponent.class);
    }

    @Override
    public void onConnected() {
        heldMessages.clear();
        loggedOn = false;
        holding = true;
        fixMessageParser.setEventsListener(this);
    }

    @Override
    public void onLogonCompleted(LogonCompleted logon) {
        loggedOn = true;
    }

    /**
     * For a logon accepted outside of the decoding of its Logon(35=A). With a message in progress, what is held waits
     * for the end of it: they share their decoders.
     */
    public void releaseIfLoggedOn() {
        if (loggedOn && !fixMessageParser.isMessageInProgress()) {
            release();
        }
    }

    private void release() {
        holding = false;
        fixMessageParser.setEventsListener(incomingMessages);
        if (heldMessages.isEmpty()) {
            return;
        }
        fixSession.logEvent("Logged on, processing the %s messages held", heldMessages.size());
        releasing = true;
        try {
            decodeHeldMessages(heldMessagesParserFactory.get());
        } finally {
            releasing = false;
        }
        if (disconnectOnceReleased) {
            disconnectOnceReleased = false;
            fixSession.disconnect();
        }
    }

    private void decodeHeldMessages(FixMessageParser heldMessagesParser) {
        byte[] heldMessage;
        while ((heldMessage = heldMessages.poll()) != null) {
            decode(heldMessagesParser, heldMessage);
        }
    }

    private void decode(FixMessageParser heldMessagesParser, byte[] heldMessage) {
        try {
            heldMessagesParser.parseMessages(ByteBuffer.wrap(heldMessage), codecs::getTargetDecoder, sessionPipeline::getIncomingSeqNum,
                    clock.nanoTime());
        } catch (Exception ex) {
            log.warn("Failed to process a message held until session {} was logged on", fixSession.getFixSessionId(), ex);
            fixSession.logEvent("Failed to process a message held until the session was logged on: %s", ex.getMessage());
            fixSession.disconnect();
        }
    }

    /**
     * Drops what is still held. A disconnection asked for by a message being released waits for the end of that message:
     * outside of a read the connection would be closed at once, and the message counted after the session is gone.
     *
     * @return whether the disconnection is left to the end of the release
     */
    boolean deferDisconnection() {
        heldMessages.clear();
        disconnectOnceReleased = releasing;
        return releasing;
    }

    @Override
    public void onDisconnected() {
        heldMessages.clear();
    }

    @Override
    public void onMessageReceived(MessageType messageType, UTCTime localReceiveTime, ByteBuffer message) {
        incomingMessages.onMessageReceived(messageType, localReceiveTime, message);
    }

    @Override
    public void onFieldProcessingFailed(MessageType messageType, int fieldTag, Exception failure) {
        incomingMessages.onFieldProcessingFailed(messageType, fieldTag, failure);
    }

    @Override
    public void onMessageDecodingStart(MessageType messageType, long localReceiveTimeInNanos, UTCTime localReceiveTime) {
        incomingMessages.onMessageDecodingStart(messageType, localReceiveTimeInNanos, localReceiveTime);
    }

    @Override
    public void onMessageDecodingEnd(MessageType messageType, int payloadSize, long localReceiveTimeInNanos, UTCTime localReceiveTime) {
        incomingMessages.onMessageDecodingEnd(messageType, payloadSize, localReceiveTimeInNanos, localReceiveTime);
        if (loggedOn) {
            release();
        }
    }

    @Override
    public void onMessageRejects(MessageType messageType, long incomingSeqNum, List<MessageReject> rejects) {
        if (!isHeld(messageType)) {
            incomingMessages.onMessageRejects(messageType, incomingSeqNum, rejects);
        }
    }

    @Override
    public void onMessageDecoded(MessageType messageType, FixMessageDecoder fixMessageDecoder, long incomingSeqNum,
                                 boolean possibleDuplicate, boolean possResend, long localReceiveTimeInNanos, UTCTime localReceiveTime,
                                 ByteBuffer message) {
        if (isHeld(messageType)) {
            hold(messageType, fixMessageDecoder, incomingSeqNum, localReceiveTimeInNanos, localReceiveTime, message);
        } else {
            incomingMessages.onMessageDecoded(messageType, fixMessageDecoder, incomingSeqNum, possibleDuplicate, possResend,
                    localReceiveTimeInNanos, localReceiveTime, message);
        }
    }

    @Override
    public void onMessageDecodingFailed(MessageType messageType, FixMessageDecoder fixMessageDecoder, long incomingSeqNum,
                                        DecodingException decodingFailureCause, long localReceiveTimeInNanos, UTCTime localReceiveTime,
                                        @Nullable ByteBuffer message) {
        if (isHeld(messageType) && isReadable(decodingFailureCause)) {
            hold(messageType, fixMessageDecoder, incomingSeqNum, localReceiveTimeInNanos, localReceiveTime, message);
        } else if (CoreMessageType.LOGOUT.matches(messageType) && isMsgSeqNumTooHigh(decodingFailureCause)) {
            endSession(messageType, fixMessageDecoder, localReceiveTimeInNanos, localReceiveTime);
        } else {
            incomingMessages.onMessageDecodingFailed(messageType, fixMessageDecoder, incomingSeqNum, decodingFailureCause,
                    localReceiveTimeInNanos, localReceiveTime, message);
        }
    }

    /**
     * Before any Logon(35=A) a ResendRequest(35=2) may come first, and is answered on arrival. A Logout(35=5) ends the
     * session whether or not the logon is accepted. Once logged on, whatever was in progress comes after what is held.
     */
    private boolean isHeld(MessageType messageType) {
        if (loggedOn || !messageType.isAdmin()) {
            return true;
        }
        return fixSessionStateComponent.isLogonReceived()
                && !CoreMessageType.LOGON.matches(messageType)
                && !CoreMessageType.LOGOUT.matches(messageType);
    }

    private static boolean isMsgSeqNumTooHigh(DecodingException decodingFailureCause) {
        if (!(decodingFailureCause instanceof WrongSeqNumException)) {
            return false;
        }
        WrongSeqNumException wrongSeqNum = (WrongSeqNumException) decodingFailureCause;
        return wrongSeqNum.getMsgSeqNum() > wrongSeqNum.getExpectedMsgSeqNum();
    }

    private static boolean isReadable(DecodingException decodingFailureCause) {
        return !(decodingFailureCause instanceof GarbledMessageException || decodingFailureCause instanceof NotEnoughDataException);
    }

    /**
     * Without asking for what is missing ahead of the Logout(35=5), nor counting it: the next logon recovers both.
     */
    private void endSession(MessageType logout, FixMessageDecoder logoutDecoder, long localReceiveTimeInNanos, UTCTime localReceiveTime) {
        fixSessionLayerComponents.onMessageReceived(localReceiveTime);
        logoutDecoder.onDecoded(fixSession, false, false);
        plugins.onMessageDecodingFinished(logout, localReceiveTimeInNanos, localReceiveTime);
    }

    /**
     * @param message null when it could not be read whole, which ends the connection: it is then only left uncounted
     */
    private void hold(MessageType messageType, FixMessageDecoder fixMessageDecoder, long incomingSeqNum,
                      long localReceiveTimeInNanos, UTCTime localReceiveTime, @Nullable ByteBuffer message) {
        fixSessionLayerComponents.onMessageReceived(localReceiveTime);
        if (message != null) {
            if (!messageType.isAdmin()) {
                incomingPipeline.log(messageType, localReceiveTime, message);
            }
            holdWithinLimit(messageType, incomingSeqNum, message);
        }
        // not the original failure, if any: an admin decoder would act on it
        fixMessageDecoder.onDecodingFailed(fixSession, new RejectedMessageException("Received before the session is logged on"));
        plugins.onMessageDecodingFinished(messageType, localReceiveTimeInNanos, localReceiveTime);
    }

    private void holdWithinLimit(MessageType messageType, long incomingSeqNum, ByteBuffer message) {
        if (maxHeldMessages > 0 && heldMessages.size() >= maxHeldMessages) {
            // left uncounted, so the gap it leaves is asked for once logged on
            fixSession.logEvent("Ignoring %s with MsgSeqNum %s, already holding %s messages until the session is logged on",
                    messageType, incomingSeqNum, heldMessages.size());
            return;
        }
        fixSession.logEvent("Holding %s with MsgSeqNum %s until the session is logged on", messageType, incomingSeqNum);
        byte[] rawMessage = new byte[message.remaining()];
        message.duplicate().get(rawMessage);
        heldMessages.add(rawMessage);
    }
}
