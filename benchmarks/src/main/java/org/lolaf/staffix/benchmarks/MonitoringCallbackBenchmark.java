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
package org.lolaf.staffix.benchmarks;

import org.lolaf.ringos.Deadline;
import org.lolaf.staffix.api.Startable;
import org.lolaf.staffix.api.msg.MessageType;
import org.lolaf.staffix.api.session.FixSession;
import org.lolaf.staffix.api.session.FixSessionId;
import org.lolaf.staffix.api.session.FixSessionStatus;
import org.lolaf.staffix.api.session.plugins.FixSessionPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPlugin;
import org.lolaf.staffix.api.session.plugins.FixSessionsPluginSettings;
import org.lolaf.staffix.api.session.plugins.PluginCallback;
import org.lolaf.staffix.api.time.UTCTime;
import org.lolaf.staffix.api.version.FixRegularVersion;
import org.lolaf.staffix.benchmarks.fix44.msg.MessageTypes;
import org.lolaf.staffix.benchmarks.impl.CallPacer;
import org.lolaf.staffix.benchmarks.impl.MonitoringKind;
import org.lolaf.staffix.benchmarks.impl.RunningMonitoring;
import org.lolaf.staffix.benchmarks.impl.TimerKind;
import org.lolaf.staffix.impl.session.FailSafeFixSessionPlugin;
import org.openjdk.jmh.annotations.*;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * What monitoring costs the session's thread for one message received and one sent: the callbacks the engine makes for
 * them, in its order, and nothing else of the engine. {@code NO_MONITORING} is the cost of the measurement itself, to
 * subtract from the others.
 *
 * <p>The messages are paced, so that the async wrapper's queue never fills: dropping a callback costs less than queuing
 * it. A run that loses more than a few recordings fails. Do not compare {@code gc.alloc.rate.norm} here: most of it is
 * the exports, and how many fall within an iteration varies.
 */
@Warmup(iterations = 2, time = 5)
@Measurement(iterations = 3, time = 10)
@Fork(value = 3, jvmArgsPrepend = {
        "--enable-native-access=ALL-UNNAMED",
        "-XX:-RestrictContended", "-XX:ContendedPaddingWidth=64",
        "--add-opens", "java.base/jdk.internal.ref=ALL-UNNAMED",
        "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
        "-Xmx2g", "-Xms2g"})
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Benchmark)
public class MonitoringCallbackBenchmark {

    private static final String INSTANCE = "benchmark";
    private static final FixSessionId SESSION_ID =
            FixSessionId.of(INSTANCE, FixRegularVersion.VERSION_44, "SENDER", "TARGET");
    private static final MessageType RECEIVED = MessageTypes.QuoteRequest;
    private static final MessageType SENT = MessageTypes.Quote;
    private static final int MESSAGE_SIZE = 150;
    private static final int LATENCIES = 1024;

    @Param
    MonitoringKind monitoring;
    @Param
    TimerKind timers;
    /**
     * Messages received, each answered by one sent.
     */
    @Param({"20000"})
    int messagesPerSecond;

    private final UTCTime time;
    private final ByteBuffer body;
    private final long[] latencies;
    private RunningMonitoring runningMonitoring;
    private Optional<FixSessionsPlugin<?>> sessionsPlugin;
    private FixSessionPlugin<?, ?>[] plugins;
    private boolean decodingFinishedUsed;
    private boolean encodingFinishedUsed;
    private CallPacer pacer;
    private long messages;
    private long startTime;

    public MonitoringCallbackBenchmark() {
        this.time = new UTCTime.TimeImpl();
        this.body = ByteBuffer.allocate(MESSAGE_SIZE);
        this.latencies = new Random(42).longs(LATENCIES, 2_000, 50_000).toArray();
    }

    @Setup(Level.Trial)
    public void startMonitoring() throws IOException {
        runningMonitoring = monitoring.start(timers);
        sessionsPlugin = runningMonitoring.getPluginSettings().map(FixSessionsPluginSettings::instance);
        sessionsPlugin.ifPresent(plugin -> ((Startable<?>) plugin).start());
        plugins = sessionsPlugin.stream()
                .flatMap(plugin -> plugin.onSessionCreated(INSTANCE, INSTANCE, loggedInSession(), Set.of(RECEIVED), Set.of(SENT)).stream())
                .map(FailSafeFixSessionPlugin::new)
                .toArray(FixSessionPlugin[]::new);
        decodingFinishedUsed = isUsed(PluginCallback.MESSAGE_DECODING_FINISHED);
        encodingFinishedUsed = isUsed(PluginCallback.MESSAGE_ENCODING_FINISHED);
    }

    private boolean isUsed(PluginCallback callback) {
        return Arrays.stream(plugins).anyMatch(plugin -> plugin.isUsing(callback));
    }

    @Setup(Level.Iteration)
    public void startPacing() {
        pacer = new CallPacer(messagesPerSecond);
    }

    @Setup(Level.Invocation)
    public void awaitMessage() {
        pacer.awaitCallDue();
        startTime = System.nanoTime() - latencies[(int) (messages++ % LATENCIES)];
    }

    @Benchmark
    public void receiveAndSend() {
        for (FixSessionPlugin<?, ?> plugin : plugins) {
            receive(plugin);
            send(plugin);
        }
    }

    private void receive(FixSessionPlugin<?, ?> plugin) {
        plugin.onMessageDecodingStarted(RECEIVED, startTime, time);
        if (decodingFinishedUsed) {
            plugin.onMessageDecodingFinished(RECEIVED, startTime, time, System.nanoTime());
        }
        plugin.onMessageReceived(RECEIVED, MESSAGE_SIZE, startTime, time, System.nanoTime());
    }

    private <T> void send(FixSessionPlugin<?, T> plugin) {
        T token = plugin.getMessageEncodingToken(SENT, startTime);
        plugin.onMessageEncodingStarted(SENT, startTime, token);
        plugin.onMessageEncodedBody(SENT, body, null, startTime, token);
        if (encodingFinishedUsed) {
            plugin.onMessageEncodingFinished(SENT, startTime, token, System.nanoTime());
        }
        plugin.onMessageSent(SENT, MESSAGE_SIZE, startTime, time, System.nanoTime());
    }

    @TearDown(Level.Iteration)
    public void requireRecordings() {
        runningMonitoring.requireRecordings(RECEIVED, messages);
        runningMonitoring.requireRecordings(SENT, messages);
    }

    @TearDown(Level.Trial)
    public void stopMonitoring() {
        for (FixSessionPlugin<?, ?> plugin : plugins) {
            plugin.onSessionDestroyed(INSTANCE, SESSION_ID);
        }
        sessionsPlugin.ifPresent(plugin -> ((Startable<?>) plugin).stop(Deadline.of(Duration.ofSeconds(5))));
        runningMonitoring.close();
    }

    /**
     * Only what the metrics plugins ask of a session: its id, and its status at each export.
     */
    private static FixSession loggedInSession() {
        return (FixSession) Proxy.newProxyInstance(FixSession.class.getClassLoader(), new Class<?>[]{FixSession.class},
                (proxy, method, arguments) -> {
                    switch (method.getName()) {
                        case "getFixSessionId":
                            return SESSION_ID;
                        case "getStatus":
                            return FixSessionStatus.LOGGED_IN;
                        default:
                            throw new UnsupportedOperationException(method.toString());
                    }
                });
    }
}
