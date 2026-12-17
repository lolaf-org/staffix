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

import org.lolaf.staffix.api.logging.FixMessagesLoggerSettings;
import org.lolaf.staffix.api.pipeline.MessagesPipelineSettings;
import org.lolaf.staffix.api.stores.FixMessagesStoreSettings;
import org.lolaf.staffix.pipeline.async.AsyncMessagesPipelineSettings;
import org.lolaf.staffix.stores.core.async.AsyncQueueSettings;
import org.lolaf.staffix.stores.core.async.AsyncStoreSettings;
import org.lolaf.staffix.stores.loggers.async.AsyncMessagesLoggerSettings;
import org.lolaf.staffix.stores.messages.async.AsyncMessagesStoreSettings;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Setup;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * {@link StaffixEngine} storing and logging every message of both its sessions, into a store and a logger dropping
 * them. The round trips are paced: the queues' files are only deleted as they roll, every hour, and would fill the
 * tmpfs they are in.
 */
public class StoringStaffixEngine extends StaffixEngine {

    private static final Path QUEUES_DIRECTORY = Paths.get("/dev/shm", "staffix-storing-engine-benchmark");
    private static final int LOGGED_MESSAGES_PER_ROUND_TRIP = 4;

    public enum Storage {
        /**
         * The store and the logger called directly.
         */
        DIRECT,
        /**
         * The async store and the async logger, each with its queue.
         */
        ASYNC_WRAPPERS,
        /**
         * The async messages pipeline, one queue for both.
         */
        ASYNC_PIPELINE
    }

    @Param
    Storage storage;
    @Param({"5000"})
    int roundTripsPerSecond;

    private NoOpMessagesLogger droppingLogger;
    private CallPacer pacer;
    private long roundTrips;

    @Override
    FixMessagesStoreSettings messagesStoreSettings() {
        FixMessagesStoreSettings store = super.messagesStoreSettings();
        return storage != Storage.ASYNC_WRAPPERS ? store : AsyncMessagesStoreSettings.builder()
                .asyncStoreSettings(queue())
                .wrappedFixMessagesStoreSettings(store)
                .build();
    }

    @Override
    FixMessagesLoggerSettings messagesLoggerSettings() {
        droppingLogger = new NoOpMessagesLogger();
        return storage != Storage.ASYNC_WRAPPERS ? droppingLogger.settings() : AsyncMessagesLoggerSettings.builder()
                .asyncStoreSettings(queue())
                .wrappedLoggerSettings(droppingLogger.settings())
                .build();
    }

    @Override
    List<MessagesPipelineSettings> messagesPipelines() {
        return storage != Storage.ASYNC_PIPELINE ? List.of() : List.of(AsyncMessagesPipelineSettings.builder()
                .queue(AsyncQueueSettings.builder().asyncQueueDirectory(QUEUES_DIRECTORY.toString()).build())
                .build());
    }

    private static AsyncStoreSettings queue() {
        return AsyncStoreSettings.builder().asyncQueueDirectory(QUEUES_DIRECTORY.toString()).build();
    }

    @Override
    void fixEngineSetup(FixEngineSettings fixEngineSettings) {
        deleteQueues();
        super.fixEngineSetup(fixEngineSettings);
    }

    @Setup(Level.Iteration)
    public void startPacing() {
        pacer = new CallPacer(roundTripsPerSecond);
    }

    @Setup(Level.Invocation)
    public void awaitRoundTripDue() {
        pacer.awaitCallDue();
        roundTrips++;
    }

    @Override
    void shutdownEngine() throws Exception {
        super.shutdownEngine();
        deleteQueues();
        long expected = roundTrips * LOGGED_MESSAGES_PER_ROUND_TRIP;
        if (droppingLogger.getLoggedMessages() < expected) {
            throw new IllegalStateException(droppingLogger.getLoggedMessages() + " messages logged of at least " + expected);
        }
    }

    private static void deleteQueues() {
        if (Files.exists(QUEUES_DIRECTORY)) {
            try (Stream<Path> files = Files.walk(QUEUES_DIRECTORY)) {
                files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
