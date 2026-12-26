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

import org.lolaf.staffix.api.ObjectRegistry;
import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.msg.MessageTypeRegistry;
import org.lolaf.staffix.api.session.FixSessionId;

/**
 * A message logger that accumulates and writes in batches.
 *
 * <p>A write per message would put a syscall on the message path, so the trade is a bounded delay before a
 * message reaches the log against not paying for it inline.
 */
public abstract class MessagesCoreBatchingLogger extends MessagesCoreLogger {

    protected MessagesCoreBatchingLogger(FixMessagesLoggerSettings settings, ObjectRegistry objects) {
        super(settings, objects);
    }

    @Override
    public abstract BatchingLogger instanciateLogger(String fixEngineId, String fixInstanceId, FixSessionId fixSessionId, MessageTypeRegistry messageTypeRegistry);
}
