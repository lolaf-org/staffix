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
package org.lolaf.staffix.stores.loggers.core;

import lombok.Getter;
import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.alerting.Probes;
import org.lolaf.staffix.api.logging.FixMessagesLogger;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The base every message logger extends: obfuscation and filtering applied before a subclass writes anything.
 */
public abstract class MessagesCoreLogger extends Startable.SimpleStartable<FixMessagesLogger> implements FixMessagesLogger {

    @Getter
    private final String instanceId;
    private final SessionLoggerWrapper wrapper;
    private final Map<FixSessionId, Logger> loggers;

    protected MessagesCoreLogger(FixMessagesLoggerSettings settings, ObjectRegistry objects) {
        this.instanceId = settings.getInstanceId();
        this.wrapper = new SessionLoggerWrapper(settings, objects);
        this.loggers = new ConcurrentHashMap<>();
    }

    public static byte[] toByteArray(ByteBuffer message) {
        byte[] messageContent = new byte[message.remaining()];
        message.get(messageContent);
        return messageContent;
    }

    @Override
    public Logger getLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry,
                            Probes probes) {
        return loggers.computeIfAbsent(fixSessionId, sid -> wrapper.wrap(sid,
                instanciateLogger(fixEngineId, fixInstanceId, sid, messageTypeRegistry), loggers::remove));
    }

    public abstract Logger instanciateLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry);
}
