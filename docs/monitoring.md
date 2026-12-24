# Monitoring

Staffix exports metrics through Micrometer, as a **session plugin**: a component registered on the engine and
attached to sessions by instance id, exactly like stores and loggers. Tracing is a session plugin too, and has its own
guide: [Tracing](tracing.md).

The design constraint is the same one that governs everything else: **observability must not land on the message
path.** The [plugin wrappers](#keeping-monitoring-off-the-message-path) in this guide are how that is arranged.

## The pieces

| module | what it does | Spring Boot properties |
|--------|--------------|---|
| `staffix-monitoring-micrometer-impl` | Micrometer metrics for sessions, published to a registry you supply | `staffix.monitoring` |
| `staffix-monitoring-micrometer-otlp-impl` | the above, pushed to an OpenTelemetry collector over OTLP/HTTP | `staffix.monitoring.otlp` |
| `staffix-monitoring-tracing-otlp-impl` | OpenTelemetry tracing; see [Tracing](tracing.md) | `staffix.tracing.otel` |
| `staffix-monitoring-async-plugin-impl` | wraps a plugin so its callbacks run on their own threads | `staffix.async-plugin` |
| `staffix-monitoring-throttling-plugin-impl` | wraps a plugin so its per-message callbacks are sampled | `staffix.throttling-plugin` |

Each Spring Boot namespace is read by the module of the same name with `-impl` replaced by `-spring-boot`; see
[Spring Boot](spring-boot.md).

[What it costs](#what-it-costs) compares the ways to publish metrics.

None of them is privileged. The metrics managers are *implementations of an API in `staffix-api`*, and if neither
suits you, the same API is open to you; see [Your own metrics backend](#your-own-metrics-backend).

## Metrics

### Choosing a manager

Both managers publish the same meters; they differ in where the registry comes from.

| | `OtlpMicrometerMonitoringManagerSettings` | `MicrometerMonitoringManagerSettings` |
|---|---|---|
| registry | its own, an `OtlpMeterRegistry` | the one you supply |
| transport | pushed to a collector every `step` | whatever your registry does: scraped, pushed, in memory |
| closed at stop | yes, after a last push | no, unless you ask |
| use it when | you run an OpenTelemetry collector | the application already has a registry, or you scrape with Prometheus |

Either way, declare it in [a components store](getting-started.md#the-engine) of the engine, then name it from each
session to measure:

```java
FixSessionSettings.builder()
        .fixSessionId(sessionId)
        .fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "metrics")
        .build();
```

A session that does not name it publishes nothing and pays nothing. The selector is the interface, not the class, so
switching managers is an engine-side change only. Under Spring Boot, the session property is
`fix-session-plugins-instance-ids.[org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager]=metrics`.

### Pushing over OTLP

```java
FixEngineBuilder.builder()
        .componentsStore(MemoryComponentsStoreSettings.builder()
                .fixSessionsPlugin(OtlpMicrometerMonitoringManagerSettings.builder()
                        .instanceId("metrics")
                        .otlpEndpointUrl("http://localhost:4318")
                        .step(Duration.ofSeconds(1))
                        .baseTimeUnit(TimeUnit.MICROSECONDS)
                        .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_NAME, "my-service")
                        .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_INSTANCE_ID, "acceptor")
                        .build())
                .build())
        // …
```

| setting | default | what it decides |
|---|---|---|
| `otlpEndpointUrl` | *required* | the collector; `/v1/metrics` is appended when missing |
| `step` | 10 s | how often metrics are pushed, and the window a rate or a delta covers |
| `baseTimeUnit` | milliseconds | the unit durations are reported in |
| `aggregationTemporality` | `CUMULATIVE` | cumulative or delta sums; Prometheus needs cumulative, some SaaS backends want delta |
| `histogramFlavor` | `EXPLICIT_BUCKET_HISTOGRAM` | explicit buckets, or base-2 exponential histograms for a backend that supports them |
| `headers` | none | sent with every push, an API key for instance |
| `resourceAttributes` | none | attached to every metric, such as `service.name` and `service.instance.id` |
| `httpSenderFactory`, `httpSenderSettings` | the JDK client | which HTTP client pushes, and its timeouts, TLS, proxy; see [Choosing an HTTP client](http-clients.md) |
| `otlpConfig` | built from the above | a Micrometer `OtlpConfig` of your own, replacing the settings above |

**Set `baseTimeUnit(MICROSECONDS)` deliberately.** The default unit quantises away most of what is interesting about
a FIX engine measured in microseconds.

**A short `step` is not free.** Each push serialises every meter of every session. One second suits a demo or a
latency investigation; the default suits a production collector.

At stop, the registry pushes once more before it closes, so the final values of the sessions just destroyed are
published.

### Publishing to your own registry

```java
ObjectRef<MeterRegistry> meters = ObjectRef.of("meters", MeterRegistry.class);

FixEngineBuilder.builder()
        .registerObject(meters, new PrometheusMeterRegistry(PrometheusConfig.DEFAULT))
        .componentsStore(MemoryComponentsStoreSettings.builder()
                .fixSessionsPlugin(MicrometerMonitoringManagerSettings.builder()
                        .instanceId("metrics")
                        .meterRegistry(meters)
                        .build())
                .build())
        // …
```

`meterRegistry` is required, and [names a registry you register on the engine](getting-started.md#objects-of-your-application). Staffix never closes that
registry, since it may be shared with the rest of the application; register `MeterRegistry::close` and name it with
`stoppingMeterRegistryConsumer` if it should close at stop. Under Spring Boot, `staffix-monitoring-micrometer-spring-boot` uses the application's `MeterRegistry` bean, or the one
`staffix.monitoring.meter-registry-bean` names, so the FIX meters appear wherever Actuator already exposes the rest.

`startedMeterRegistryConsumer` names a `MeterRegistryConsumer` that gets the registry once it is up, with either manager.
It is the place to bind JVM metrics, so they land beside the FIX ones:

```java
ObjectRef<MeterRegistryConsumer> jvmMetrics = ObjectRef.of("jvm-metrics", MeterRegistryConsumer.class);

engineBuilder.registerObject(jvmMetrics, registry -> {
    new JvmMemoryMetrics().bindTo(registry);
    new JvmThreadMetrics().bindTo(registry);
    new ProcessorMetrics().bindTo(registry);
});
monitoringSettings.startedMeterRegistryConsumer(jvmMetrics);
```

### Recording into shared memory with Micrometros

[Micrometros](https://github.com/lolaf-org/micrometros) is a Micrometer registry that only writes each measurement to
shared memory. A second JVM on the same machine, its consumer, keeps the histograms and exports them, to Prometheus or
over OTLP. The engine then holds no histogram and runs no export, so its metrics allocate next to nothing.

It is one more registry to name with `meterRegistry`:

```java
ObjectRef<MeterRegistry> meters = ObjectRef.of("meters", MeterRegistry.class);
ObjectRef<MeterRegistryConsumer> closeMeters = ObjectRef.of("close-meters", MeterRegistryConsumer.class);
MeterRegistry registry = new MicrometrosMeterRegistry(MicrometrosSettings.builder()
        .applicationName("my-service")
        .build());

FixEngineBuilder.builder()
        .registerObject(meters, registry)
        .registerObject(closeMeters, MeterRegistry::close)
        .componentsStore(MemoryComponentsStoreSettings.builder()
                .fixSessionsPlugin(MicrometerMonitoringManagerSettings.builder()
                        .instanceId("metrics")
                        .meterRegistry(meters)
                        .stoppingMeterRegistryConsumer(closeMeters)
                        .build())
                .build())
        // …
```

Add `org.lolaf.micrometros:micrometros-registry` to the application, and run the consumer as its
[getting started guide](https://github.com/lolaf-org/micrometros/blob/main/docs/getting-started.md) describes. Every
meter in this guide is exported.

What to know before choosing it:

- **The consumer is one more process to run** and to watch. Without it the engine runs on, and publishes nothing.
- **Run the consumer on processors that share the engine's last level cache**, with `taskset` for instance; the `L3` part
  of `lscpu --extended` tells which do. From another die of the processor, the consumer makes recording slower, as the
  memory they share then travels between the two: [by how much](performance.md#monitoring).
- **Measurements can be lost**: recording never waits, so a consumer that falls too far behind misses the oldest ones,
  and counts them.
- **Custom meters are not exported**: those your application creates with Micrometer's `Meter.builder`.
- **Only cumulative registries can export**: Prometheus's, or OTLP's with its default temporality.
- **`cachedClock(true)` makes recording faster**, for one more thread in the engine. Durations stay exact; only the time
  at which each was recorded is rounded, to 10 ms by default.

### The engine's meters

Per session and per message type, tagged `fix.eid` (engine), `fix.iid` (acceptor or initiator), `fix.sn` (session
name), `fix.sg` (session group), `fix.mt` (MsgType(35)) and `fix.md` (`i` received, `o` sent):

| timer | on by default | measures |
|---|---|---|
| `messages.read.latency` | yes | a received message, from its bytes off the socket until the engine is done with it: decoding, your handling, the logger and the store |
| `messages.write.latency` | yes | a sent message, from its handover to the network layer until it is written to the socket |
| `messages.decoding.latency` | no | a received message until your decoder returns, without the logger and the store |
| `messages.encoding.latency` | no | a sent message, from the moment you start building it until it is encoded on the I/O thread, its wait in the outgoing queue included |

`readLatencyEnabled`, `writeLatencyEnabled`, `decodingLatencyEnabled` and `encodingLatencyEnabled` switch them, on
both managers. Each enabled timer costs a clock read and a histogram update per message, so turn on the two extra ones
when you need to split a latency, not by default.

Each timer is registered when the session is created, for every message type the session decodes or encodes, so a
message type shows up with a zero count before its first message. A timer's count is the number of messages of its
type: its rate is the session's throughput for that type.

`read` minus `decoding` is the time the logger and the store took on the session thread. A gap that grows there,
and not in `decoding`, points at persistence, not at your code.

### Shaping the timers

Every timer's histogram is shaped by a `TimerSettings`:

| setting | default | what it decides |
|---|---|---|
| `publishPercentileHistogram` | `true` | publishes the buckets, so the backend computes percentiles across instances |
| `histogramsPercentiles` | 0.5, 0.9, 0.95, 0.99 | percentiles computed locally, per instance |
| `minExpectedValue` | 5 µs | the bottom of the histogram range |
| `maxExpectedValue` | 3 ms | the top of the histogram range: everything slower lands in one bucket |
| `serviceLevelObjectives` | none | boundaries to count against, for alerting on "how many exceeded 100 µs" |
| `distributionStatisticExpiry` | 10 s | how long a measurement counts towards the local percentiles and max |
| `distributionStatisticBufferLength` | 3 | how many expiry windows are kept, so the statistics do not reset at each boundary |
| `percentilePrecision` | 1 | digits of precision of the local percentiles, against the memory they take |

**Over OTLP, a timer publishes its buckets or its percentiles, not both**, and the buckets win: `histogramsPercentiles`
has no effect until `publishPercentileHistogram` is `false`.

Where each one applies:

- `defaultTimersSettings`: every timer of the engine and of your application;
- `builtInTimerSettings`, by MsgType(35) code, such as `D`: the engine's timers of that message type, to measure one more
  finely;
- `timerSettings`, by timer name: your application's timers;
- `rttTimerSettings`: `session.rtt`, which defaults to a range up to 2 s without published buckets, since a round
  trip is far slower than a message.

**Check `maxExpectedValue` against your slowest path.** A session with a synchronous database store, or a decoder
that blocks, can spend more than 3 ms on a message. Those all land in the top bucket and every percentile above them
reads 3 ms.

Under Spring Boot the same settings are `default-timer.*`, `built-in-timer-settings.[<MsgType>].*`,
`timer-settings.[<name>].*` and `rtt-timer.*`. **Keep the brackets around a MsgType:** without them Spring Boot
lower-cases the key, and `d` is another message type than `D`.

### The session status

Every session publishes the `session.logon.status` gauge, its `FixSession.getStatus()` as a code: 1 logged in,
0 logged out inside session time (the one to alert on), 2 logged out outside session time, 3 logged out by an
operator. It is read at export, so a schedule change is seen without a message to carry it.

A stopped session reads 3 until the engine stops, so a push registry's final publish reports it logged out. A pull
registry such as Prometheus gets no final value: alert on the target being down instead.

### The line's meters

`clockOffsetEnabled` and `rttLatencyEnabled` publish the `session.rtt` timer and the `session.clock.offset` gauge
from the session's own continuous line measurement; see [Network monitoring](network-monitoring.md). They need
`rttMeasurementSettings.probeInterval` set on the session to have anything to report. The offset is a gauge, not a
timer, because it is signed: positive when the counterparty's clock is ahead.

### Your application's meters

The session's `FixSessionsMonitoringContext` gives an application meters of its own, published with the session's
tags plus the ones passed:

```java
FixSessionsMonitoringContext monitoring = session.getPluginContext(FixSessionsMonitoringContext.class)
        .orElse(VoidFixSessionsMonitoringContext.getInstance());

Counter received = monitoring.getCounter("requests.received", "Requests received", Map.of("source", "desk-1"));
Timer handling = monitoring.getTimer("requests.handling", "Handling a request", Map.of());
Gauge pending = monitoring.getGauge("requests.pending", "Requests sent, not yet answered", Map.of());
```

The same id and tags return the same meter, so asking again is cheap; ask once, keep the meter, and use it on the
message path. A counter only goes up, and the backend turns it into a rate; a gauge is set or added to, or registered
with a supplier read at each export. Without monitoring, the void context returns meters that do nothing, so the code
is the same either way. To alert on one of them, see [Alerting on a metric](alerting.md#alerting-on-a-metric).

Ask for the context from `FixApplication.onSessionCreated(…)` onwards: plugins do not exist yet during `setup(…)`.

### The high availability's meters

An engine with [high availability](high-availability.md) publishes meters of its own, tagged with the engine alone,
through the monitoring manager `ReplicationHaSettings.monitoringInstanceId` names. Each reads 0 in a role it does not
apply to, and all but the timers are read at export, so they cost the session thread nothing.

| meter | what it says |
|---|---|
| `ha.role` | 2 leader, 1 follower, 0 unknown |
| `ha.epoch` | the election's epoch, -1 when unknown |
| `ha.leadership.valid` | 1 while this node leads and can prove it |
| `ha.followers.connected`, `ha.followers.in.sync` | followers streaming this leader's writes, and sync followers holding every replicated session |
| `ha.follower.unsent` | the most bytes written and not yet sent to a follower; one falling the log's capacity behind is caught up by snapshot |
| `ha.log.written` | bytes written to the replication log: its rate is the replication's throughput |
| `ha.sync.ack.latency` | how long `SYNC` sends waited for the follower, for those it acknowledged, tagged `mode` = `sync_received` or `sync_applied` |
| `ha.sync.unacknowledged` | `SYNC` sends that went out unacknowledged, tagged `reason` = `timed_out`, `no_follower`, or `not_enough_followers` (fewer sync followers in sync than the session's `replicationQuorum`) |
| `ha.follower.ack.latency` | a follower's round trip, from a batch of writes sent to its acknowledgement, tagged `follower`; covers `ASYNC` too |
| `ha.follower.lag` | how far a follower is behind: from a write to the replication log to the follower applying it, tagged `follower`, sampled once per round trip |
| `ha.follower.lag.pending` | how long, in nanoseconds, the most behind follower has not applied a write, 0 when all are caught up; unlike the timer, it keeps growing while a follower is stalled |
| `ha.follower.too.slow`, `ha.snapshots`, `ha.snapshot.messages` | followers dropped for reading the log so slowly that a write waited `logFullTimeout` for them, snapshots sent (of a session, or of the session settings once per follower connection), messages and session settings they copied |
| `ha.follower.send.waits` | times the leader had writes for a follower and could not send them, every send buffer being in flight or the connection's write limit reached; growing steadily while the network is healthy means `sendBuffers` is too small |
| `ha.follower.send.buffers.allocated` | send buffers allocated because the pool had none free; should always be 0, any other value is a bug |
| `ha.log.full.waits`, `ha.log.full.wait` | writes that found the replication log full and waited for a follower a whole log behind, and how long each waited, tagged `lane`: the session thread was held that long, up to `logFullTimeout` |
| `ha.follower.closes` | follower lane connections closed, tagged `reason`: a close reason of the [protocol](https://github.com/lolaf-org/replicos/blob/main/docs/protocol.md) in lower case, such as `too_slow` or `stalled`, or `disconnected` for a connection lost without one |
| `ha.replica.connected`, `ha.replica.in.sync` | on a follower: streaming its leader's writes, and holding every replicated session |
| `ha.replica.reconnects` | on a follower: lane connections made again to a leader after one dropped |
| `ha.replica.received`, `ha.replica.received.events` | on a follower: bytes received from leaders, and store events outside snapshots |
| `ha.replica.snapshots`, `ha.replica.snapshot.messages` | on a follower: snapshots received to catch up, and the messages and session settings they copied |
| `ha.replica.closes` | on a follower: lane connections to a leader closed, tagged `reason` as `ha.follower.closes` |
| `ha.replica.received.write.latency` | on a follower: how long it took to write a read's events to its store after acknowledging them as received, the window in which a `SYNC_RECEIVED` send is held in its memory only |

A session with `highAvailability.syncAckLatencyEnabled` also gets `ha.session.sync.ack.latency` in its own meters,
the same wait as `ha.sync.ack.latency` for that session alone.

### The async pipeline's meters

A session using the [async messages pipeline](async-queue-tuning.md) gets a counter in its own meters, read at export:

| meter | what it says |
|---|---|
| `async.queue.pretouch.missed.pages` | pages of the queue the session thread reached before the pretouch thread, each a page fault it paid for; rising steadily means `pretouchAheadTime` is too short |

### When a session goes away

A session's meters are removed from the registry when the session is destroyed, as its acceptor or initiator stops,
except `session.logon.status`, which stays until the engine stops so its last value is published. A session created
again under the same name registers fresh meters.

## What it costs

**Metrics cost a session around 0.1 µs per message received and answered**, under 1% of a round trip at stock settings.
The choice is less about that than about what the rest of the process pays:

| metrics | session thread | engine's garbage | engine's other threads | choose it when |
|---|---|---|---|---|
| OTLP, or another registry in the engine | the most | grows with the sessions | exports only | it is the simplest, and right for most applications |
| the same, behind the [async wrapper](#async-move-the-work-to-other-threads) | less | the same | a thread draining the queues, 7 to 8% of a core at 20,000 messages a second | the session thread matters more than processor time |
| [Micrometros](#recording-into-shared-memory-with-micrometros) | about the same as the wrapper; the least with its cached clock | next to none | next to nothing | the engine must not allocate, and you can run a second JVM |

- **The async wrapper has a price of its own**, the append to its queue. It saves the session time in front of a
  registry that keeps histograms; in front of a plugin that does little, it costs more than it saves.
- **Local percentiles cost the session more than published buckets**, unless the recording is behind the wrapper or goes
  to Micrometros: both cost the session the same whatever the timers keep.
- **A session that names no metrics plugin pays nothing.**

The figures, and how they were measured: [Performance](performance.md#monitoring).

## Keeping monitoring off the message path

A plugin's per-message callbacks run where the message runs: on the session's I/O thread, and for the encoding
callbacks on the thread building the message. Two wrappers change that, and both work by wrapping another plugin.

Both are registered **instead of** the plugin they wrap, taking its settings as `delegateSettings`. They are
transparent: the wrapper reports the delegate's `instanceId` and matches the delegate's plugin class, so
`fixSessionPluginsInstanceId(…)` references in your sessions keep working unchanged, and so does
`getPluginContext(…)`. Wrapping is an engine-side decision that session configuration never sees.

Neither suits [tracing](tracing.md#with-the-plugin-wrappers).

### Async: move the work to other threads

```java
.fixSessionsPlugin(AsyncFixSessionsPluginSettings.builder()
        .delegateSettings(OtlpMicrometerMonitoringManagerSettings.builder()
                .instanceId("metrics")
                // …
                .build())
        .queueSize(2048)
        .consumerThreadPoolSize(1)
        .backpressurePolicy(BackpressurePolicy.DROP)
        .build())
```

Each session gets its own ring buffer. A callback writes its arguments into the next slot, without allocating, and a
consumer thread replays it against the delegate. Sessions are spread over the consumer threads round-robin, so one
session's callbacks always replay on one thread, in the order they were made.

| setting | default |
|---------|---------|
| `delegateSettings` | *required* |
| `consumerThreadPoolSize` | `1`, threads draining the queues |
| `queueSize` | `1024` slots per session; **must be a power of two** |
| `backpressurePolicy` | `DROP` |
| `consumerIdleStrategy` / `producerIdleStrategy` | `TimerSlackAwareBackoffIdleStrategy`; [names](getting-started.md#objects-of-your-application) an `IdleStrategyFactory` |

**What is deferred, and what is not.** The message and lifecycle callbacks (logon, logout, decoding, received,
encoding, sent, round trip) are queued. Three things run inline, because they return a value or must happen before
any message: the plugin context lookup, `onDecoderSetup`, and the encoding token. A callback the delegate does not
override is never queued at all, so wrapping a plugin that only listens to `onLogon` costs a message nothing.

**What the delegate sees.** The same arguments, timestamps included, on a consumer thread. The encoded body is copied
into the slot; the encoder itself cannot cross threads, so `onMessageEncodedBody` receives `null` for it. A plugin
that writes fields into outgoing messages cannot be wrapped.

**Durations still end on the session's thread.** A latency measured at replay would include the wait in the queue.
The engine reads the clock when it calls back and passes that time as `endTimeInNanos`, which the wrapper hands over
with the replayed callback, so the timers read the same wrapped or not.

**When the queue is full.** With `DROP`, the callback is discarded rather than slow the session down (**metrics are
not worth latency**), and a warning names the delegate and the count dropped, at most every five seconds. Dashboards
can lose samples under load: a gap in a chart may be just that. `BLOCK` makes the opposite choice, applying the
producer idle strategy while it waits for a slot. A session's destruction is never dropped, whatever the policy.

**The work moves, it does not shrink.** The session pays for the append to the queue, whatever the delegate does, and
the consumer thread for the rest, plus its own waking and waiting: see [What it costs](#what-it-costs).

**One consumer thread is usually enough.** Raise `consumerThreadPoolSize` when the drop warning appears with many busy
sessions; raise `queueSize` when it appears in bursts on one session.

If the delegate is `Startable`, the wrapper drives its lifecycle: started before the pool and stopped after it, so
buffered callbacks are fully drained into the delegate before it shuts down.

Under Spring Boot, both plugins are declared and the wrapper references the one it wraps by key:

```properties
staffix.monitoring.otlp.instances.metrics.otlp-endpoint-url=http://localhost:4318
staffix.async-plugin.instances.metrics.wraps=metrics
staffix.async-plugin.instances.metrics.queue-size=2048
staffix.async-plugin.instances.metrics.backpressure-policy=DROP
```

### Throttling: do the work less often

```java
.fixSessionsPlugin(ThrottlingFixSessionsPluginSettings.builder()
        .delegateSettings(OtlpMicrometerMonitoringManagerSettings.builder()
                .instanceId("metrics")
                .build())
        .maxReceivedMessages(1_000)
        .maxSentMessages(1_000)
        .build())
```

Forwards at most that many messages' callbacks to the delegate per `window`, per session, so it is not overwhelmed at
peak throughput. Use it when you want *representative* numbers rather than *complete* ones.

| setting | default |
|---------|---------|
| `maxReceivedMessages` | `0`, unthrottled |
| `maxSentMessages` | `0`, unthrottled; counted apart for the encoding callbacks and for `onMessageSent` |
| `window` | 1 second |

**A message is kept or dropped whole.** A received message's decoding, decoded and received callbacks go to the
delegate together or not at all, and so do a sent message's encoding callbacks, so a timer never sees a start without
its end. `onMessageSent` is counted on its own, so a message's encoding and its sending may be kept in different
windows.

**Lifecycle callbacks are never throttled**: logon, logout, round trip measurements and the session's destruction
always reach the delegate.

**Counts become samples.** A timer behind the wrapper counts the messages it was shown, so its rate is no longer the
session's throughput. Gauges read at export, `session.logon.status` among them, are unaffected.

The two compose with throttling outside: give it the async settings as its delegate, so the messages it drops never
reach the queue and async takes what remains off the message path. Under Spring Boot,
`staffix.throttling-plugin.instances.<key>.wraps` names the plugin it wraps, as for async; when both wrap the same
plugin, throttling goes outside.

## Your own metrics backend

Both managers are ordinary session plugins, so replacing them is writing a plugin: the mechanics (settings class, SPI
factory, threading, callbacks) are in [Session plugins](session-plugins.md).

`FixSessionsMonitoringManager`, in `staffix-api` rather than in a monitoring module, is the metrics contract:

```java
public interface FixSessionsMonitoringManager
        extends FixSessionsPlugin<FixSessionsMonitoringContext>, Startable<FixSessionsMonitoringManager> {
}
```

A session plugin that can be started and stopped, whose per-session context is the `FixSessionsMonitoringContext`
applications ask for. Implement it, register it with `fixSessionsPlugin(…)`, and sessions select it exactly as they
select the shipped one, because `matchesPluginClass` answers for the interface:

```java
.fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "my-metrics")
```

Swapping backends is then a configuration change, not a change to the sessions or to the application's own meters. A
plugin of your own composes with the [async and throttling wrappers](#keeping-monitoring-off-the-message-path) for
free. If it measures durations, end them at the `endTimeInNanos` its callbacks are given rather than reading the clock,
so that behind the async wrapper they end when the session called back and not when the callback was replayed.

## Somewhere to send it

The repository ships a working stack (Grafana, Prometheus, Loki, Tempo and an OpenTelemetry collector) with
datasources and a FIX dashboard already provisioned:

```bash
cd monitoring/grafana
docker compose up -d
```

Grafana is on `http://localhost:3000`, open without a login, and the collector accepts OTLP on
`http://localhost:4318`. Point the settings above at it and run the
[`advanced-monitoring`](../examples/advanced-monitoring) example, which wires up metrics, logs and traces together.

Message logging can go to the same place with the OTLP message logger, so messages, metrics and traces land in one
collector, tagged with the same session attributes. See [Stores and loggers](stores-and-loggers.md#message-loggers).
