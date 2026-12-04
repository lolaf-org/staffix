# Monitoring

Staffix exports metrics through Micrometer and traces through OpenTelemetry, both as **session plugins**: components
registered on the engine and attached to sessions by instance id, exactly like stores and loggers.

The design constraint is the same one that governs everything else: **observability must not land on the message
path.** The plugin wrappers in this guide are how that is arranged.

## The pieces

| module | what it does |
|--------|--------------|
| `staffix-monitoring-micrometer-impl` | Micrometer metrics for sessions |
| `staffix-monitoring-micrometer-otlp-impl` | the above, exported over OTLP |
| `staffix-monitoring-tracing-otlp-impl` | OpenTelemetry tracing, with W3C trace propagation |
| `staffix-monitoring-tracing-otlp-sender` | sends the spans over OTLP/HTTP; tracing needs it, or the gRPC one |
| `staffix-monitoring-tracing-otlp-sender-grpc` | sends the spans over OTLP/gRPC |
| `staffix-monitoring-async-plugin-impl` | wraps a plugin so its callbacks run on their own threads |
| `staffix-monitoring-throttling-plugin-impl` | wraps a plugin so its per-message callbacks are sampled |

None of them is privileged. Micrometer and OpenTelemetry are *implementations of an API in `staffix-api`*, and if
neither suits you, the same API is open to you; see [Writing your own](#writing-your-own).

## Metrics

Register the manager on the engine, then name it from the session:

```java
FixEngineBuilder.builder()
        .fixSessionsPlugin(OtlpMicrometerMonitoringManagerSettings.builder()
                .instanceId("monitoring-acceptor")
                .otlpEndpointUrl("http://localhost:4318/v1/metrics")
                .step(Duration.ofSeconds(1))
                .baseTimeUnit(TimeUnit.MICROSECONDS)
                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_NAME, "my-service")
                .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_INSTANCE_ID, "acceptor")
                .clockOffsetEnabled(true)
                .rttLatencyEnabled(true)
                .build())
        // …
```

```java
FixSessionSettings.builder()
        .fixSessionId(sessionId)
        .fixSessionType(FixSession.FixSessionType.ACCEPTOR)
        .fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "monitoring-acceptor")
        .build();
```

`baseTimeUnit(MICROSECONDS)` is worth setting deliberately: the default unit will quantise away most of what is
interesting about a FIX engine measured in microseconds.

To publish to a registry of your own, a Prometheus one scraped over HTTP for instance, use
`MicrometerMonitoringManagerSettings` from `staffix-monitoring-micrometer-impl` instead, with
`.meterRegistrySupplier(() -> registry)`. Staffix never closes that registry; pass
`.stoppingMeterRegistryConsumer(MeterRegistry::close)` if it should close at stop. Under Spring Boot,
`staffix-monitoring-micrometer-spring-boot` uses the application's `MeterRegistry` bean, or the one
`staffix.monitoring.meter-registry-bean` names.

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
both managers.
Histograms are shaped by `defaultTimersSettings` (`TimerSettings`: percentiles, published histogram, service level
objectives, expected range), `builtInTimerSettings` per message type, and `timerSettings` by name for your
application's timers. Each timer is registered for every message type the session sends or decodes.

Every session also publishes the `session.logon.status` gauge, its `FixSession.getStatus()` as a code: 1 logged in,
0 logged out inside session time (the one to alert on), 2 logged out outside session time, 3 logged out by an operator.
A stopped session reads 3 until the engine stops, so a push registry's final publish reports it logged out. A pull
registry such as Prometheus gets no final value: alert on the target being down instead.

`clockOffsetEnabled` and `rttLatencyEnabled` publish the `session.rtt` timer and the `session.clock.offset` gauge
from the session's own continuous line measurement; see [Network monitoring](network-monitoring.md). They need
`rttMeasurementSettings.probeInterval` set on the session to have anything to report.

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

The same id and tags return the same meter, so asking again is cheap. A counter only goes up, and the backend turns
it into a rate; a gauge is set or added to, or registered with a supplier read at each export. Without monitoring,
the void context returns meters that do nothing. To alert on one of them, see
[Alerting on a metric](alerting.md#alerting-on-a-metric).

`startedMeterRegistryConsumer` hands you the registry once it is up, which is where to bind JVM metrics so they land
in the same place as the FIX ones:

```java
.startedMeterRegistryConsumer(registry -> {
    new JvmMemoryMetrics().bindTo(registry);
    new JvmThreadMetrics().bindTo(registry);
    new ProcessorMetrics().bindTo(registry);
})
```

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

### The async store and logger's meters

A session behind an [async store or logger](async-queue-tuning.md) gets a counter in its own meters, read at export:

| meter | what it says |
|---|---|
| `async.store.pretouch.missed.pages`, `async.logger.pretouch.missed.pages` | pages of the queue the session thread reached before the pretouch thread, each a page fault it paid for; rising steadily means `pretouchAheadTime` is too short |

## Tracing

```java
.fixSessionsPlugin(OtelTracingSettings.builder()
        .instanceId("tracing-acceptor")
        .w3cTracePropagationEnabled(true)
        .otlpEndpointUrl("http://localhost:4318/v1/traces")
        .resourceAttribute(FixMonitoringConstants.OTLP_SERVICE_NAME, "my-service")
        .build())
```

and on the session, `fixSessionPluginsInstanceId(OtelTracing.class, "tracing-acceptor")`.

**Add a sender beside the tracing module**: `staffix-monitoring-tracing-otlp-sender` for OTLP/HTTP, the default, or
`staffix-monitoring-tracing-otlp-sender-grpc`. Without one, the engine fails at start with "No HttpSenderProvider
found". Metrics and traces publish through the JDK HTTP client unless told otherwise: see
[Choosing an HTTP client](http-clients.md).

**W3C trace propagation carries the trace context in a user-defined FIX field**, so a trace can follow a message
across organisations. That has a configuration consequence: the session must be willing to accept fields outside the
dictionary. Set `allowUserDefinedFields(true)` in the [validation settings](configuring-sessions.md#validation), or
the incoming context field is rejected.

## Keeping monitoring off the message path

A plugin's per-message callbacks run where the message runs. Two wrappers change that, and both work by wrapping
another plugin's instance id.

Both wrappers are registered **instead of** the plugin they wrap, taking its settings as `delegateSettings`. They are
transparent: the wrapper reports the delegate's `instanceId` and matches the delegate's plugin class, so
`fixSessionPluginsInstanceId(…)` references in your sessions keep working unchanged. Wrapping is an engine-side
decision that session configuration never sees.

### Async: move the work to other threads

```java
.fixSessionsPlugin(AsyncFixSessionsPluginSettings.builder()
        .delegateSettings(OtlpMicrometerMonitoringManagerSettings.builder()
                .instanceId("monitoring-acceptor")
                // …
                .build())
        .queueSize(2048)
        .consumerThreadPoolSize(1)
        .backpressurePolicy(BackpressurePolicy.DROP)
        .build())
```

Fire-and-forget callbacks go onto a per-session ring buffer and are replayed on a shared consumer pool.

| setting | default |
|---------|---------|
| `delegateSettings` | *required* |
| `consumerThreadPoolSize` | `1`, threads draining the queues, assigned round-robin |
| `queueSize` | `1024` per session; **must be a power of two** |
| `backpressurePolicy` | `DROP` |
| `consumerIdleStrategySupplier` / `producerIdleStrategySupplier` | `TimerSlackAwareBackoffIdleStrategy` |

With `DROP`, a full queue discards monitoring data rather than slow the session down (**metrics are not worth
latency**), so dashboards can lose samples under load: a gap in a chart may be just that. `BLOCK` makes the opposite
choice, applying the producer idle strategy while it waits for a slot.

If the delegate is `Startable`, the wrapper drives its lifecycle: started before the pool and stopped after it, so
buffered callbacks are fully drained into the delegate before it shuts down.

### Throttling: do the work less often

```java
.fixSessionsPlugin(ThrottlingFixSessionsPluginSettings.builder()
        .delegateSettings(OtlpMicrometerMonitoringManagerSettings.builder()
                .instanceId("monitoring-acceptor")
                .build())
        .maxReceivedMessages(1_000)
        .maxSentMessages(1_000)
        .build())
```

Forwards at most that many messages' callbacks to the delegate per `window`, so it is not overwhelmed at peak
throughput. Use it when you want *representative* numbers rather than *complete* ones.

| setting | default |
|---------|---------|
| `maxReceivedMessages` | `0`, unthrottled |
| `maxSentMessages` | `0`, unthrottled; counted apart for the encoding callbacks and for `onMessageSent` |
| `window` | 1 second, rolling |

The two compose: throttle to reduce the volume, then wrap that in async to get what remains off the message path.

## Writing your own

Both shipped backends are ordinary session plugins, so replacing one is writing a plugin: the mechanics (settings
class, SPI factory, threading, callbacks) are in [Session plugins](session-plugins.md). What follows is specific to
these two.

### Your own metrics backend

`FixSessionsMonitoringManager`, in `staffix-api` rather than in a monitoring module, is the metrics contract:

```java
public interface FixSessionsMonitoringManager
        extends FixSessionsPlugin<FixSessionsMonitoringContext>, Startable<FixSessionsMonitoringManager> {
}
```

A session plugin that can be started and stopped. Implement it, register it with `fixSessionsPlugin(…)`, and sessions
select it exactly as they select the shipped one, because `matchesPluginClass` answers for the interface:

```java
.fixSessionPluginsInstanceId(FixSessionsMonitoringManager.class, "my-metrics")
```

Swapping backends is then a configuration change, not a change to the sessions.

### Your own tracing

**There is no tracing interface in `staffix-api`**: `OtelTracing` lives in the OTLP module. Write a `FixSessionsPlugin`
and use its own class as the selector key, the way `OtelTracing.class` is used. `onDecoderSetup` is where a
trace-context field gets mapped without the application knowing.

Either way, your plugin composes with the [async and throttling wrappers](#keeping-monitoring-off-the-message-path)
for free.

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
collector and correlate. See [Stores and loggers](stores-and-loggers.md#message-loggers).
