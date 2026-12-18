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
package org.lolaf.staffix.api.pipeline;

/**
 * The three parts of one session's pipeline. A session takes them once, when it is built, and calls each directly.
 */
public interface MessagesPipeline {

    /**
     * What the session hands the messages it sends to.
     */
    OutgoingMessagesPipeline getOutgoing();

    /**
     * What the session hands the messages it receives to.
     */
    IncomingMessagesPipeline getIncoming();

    /**
     * The session's events, sequence numbers and stored messages. Starting and stopping it starts and stops the whole
     * pipeline.
     */
    SessionPipeline getSession();
}
