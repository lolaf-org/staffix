# JVM warmup

Java starts interpreted and compiles a method only once it has run enough times: C1 first, then C2 with the profile C1
collected. The first few thousand messages through a freshly started engine therefore run one to two orders of
magnitude slower than the same code a minute later. A process deployed ahead of its first traffic would serve that
traffic interpreted.

`JvmWarmup` moves that cost to startup. It runs a full loopback FIX session through the real engine, from the socket
read to the parser, decoders, application callbacks, encoders, sequencing, store, logger and socket write, so that C2
has compiled the message path before the first real message arrives.

## Adding it

```xml
<dependency>
    <groupId>org.lolaf.staffix</groupId>
    <artifactId>staffix-jvm-warmup</artifactId>
</dependency>
```

## Running it

Run it at startup, before the real acceptor and initiators, and wait for it:

```java
JvmWarmupResult result = JvmWarmup.run(JvmWarmupOptions.builder()
                .warmupDuration(Duration.ofMinutes(10))
                .fixEngineBuilder(engineBuilder)
                .build())
        .join();
```

`run` returns at once and works on a daemon thread. Its future completes once the warmup has stopped its engine and
released its loopback port, so the real sessions can start as soon as `join()` returns. The result holds
`messagesSent`, `messagesReceived` and `actualDuration`. To be told without blocking:

```java
JvmWarmup.run(options)
        .thenAccept(r -> log.info("warmup done: sent={}, duration={}", r.getMessagesSent(), r.getActualDuration()))
        .exceptionally(cause -> { log.error("warmup failed", cause); return null; });
```

**`cancel` stops the warmup early, it does not abandon it.** The run winds down as usual and the future completes
normally, with `isCancelled()` true on the result and the counts reached so far. `cancel` itself returns `false`, and
`join()` returns that result rather than throwing `CancellationException`.

For a standalone run or a smoke test, `org.lolaf.staffix.jvmwarmup.Main` takes an ISO-8601 duration (default `PT60S`):

```bash
java -cp … org.lolaf.staffix.jvmwarmup.Main PT2M
```

## Options

Every option of [`JvmWarmupOptions`](../jvm-warmup/src/main/java/org/lolaf/staffix/jvmwarmup/JvmWarmupOptions.java) has
a default.

| option | default | what it is for |
|--------|---------|----------------|
| `fixEngineBuilder` | none | your engine builder, so your store, logger, messages pipelines and plugins are warmed too; see below |
| `warmupDuration` | 5 minutes | how long messages flow |
| `throttling` | 10 ms | the interval between messages, about 100 a second. `Duration.ZERO` sends as fast as the session writes |
| `lowLatency` | `false` | `false` idles with wait/notify, so the warmup does not hold a core; `true` warms the busy-spin path |
| `fixt` | `false` | runs the sessions over FIXT 1.1 instead of FIX 4.4, to warm the FIXT codec path |
| `port` | 7099 | the loopback port; pick a free one if your own sessions use it |
| `sender`, `target` | `JVM-WARMUP-INITIATOR`, `JVM-WARMUP-ACCEPTOR` | CompIDs, seen in logs |
| `acceptorInstanceId`, `initiatorInstanceId` | `jvm-warmup-acceptor`, `jvm-warmup-initiator` | instance ids, seen in logs and JMX names |

**Pass your own `fixEngineBuilder`.** Without it the warmup uses an in-memory store that keeps nothing and a logger
that logs nothing: it warms the engine, not the store and logger your sessions write to. With it, the warmup builds a
separate engine from a copy of your builder, with its own applications and sessions and no admin API, and runs as many
session pairs as you have stores, loggers or plugins, whichever is most. Each store and logger carries a pair, and
every plugin sees every pair. These pairs go through the [messages
pipeline](stores-and-loggers.md#taking-io-off-the-session-thread) registered under `default`, if any. One under another
id gets a pair of its own, whose store and logger drop everything.

**Set `lowLatency` as your engine runs.** If production idles by busy spinning, set `lowLatency(true)`: otherwise the
warmup compiles a path production does not take.

**Duration.** C2 compiles after a number of invocations, not after a time. At the default 100 messages a second, 10
minutes is about 60,000 round trips, well past the JIT's default thresholds. `throttling(Duration.ZERO)` gets there
sooner and keeps a core busy meanwhile.

## What it exercises

The message, `JVMWarmup` (MsgType `Z0`, unassigned in FIX 4.4), is defined in
[`JVMWarmup-dictionary.xml`](../jvm-warmup/src/main/resources/JVMWarmup-dictionary.xml). It carries one field of every
`FieldType` the codec knows and a repeating group, so one round trip takes every branch of the parser and every
encoder method. Its decoder maps some fields to setters and others by field name, the group's by name only, so both
mapping styles are compiled. Field values change with every message.

It does **not**:

- **warm your `FixApplication`.** The warmup runs its own applications: your decoders and the code behind them are
  not compiled by it.
- **outlive the process.** Compiled code is lost on restart; the warmup runs on every start.
- **replace the JVM flags.** See [Tuning for latency](tuning-for-latency.md#1-jvm-flags): no warmup makes
  `@Contended` pad without `-XX:-RestrictContended`.

## Seeing it work

The [`advanced-monitoring`](../examples/advanced-monitoring) example takes `-jw`, which runs a two-minute warmup
before it starts. Run it with and without `-jw` and compare the first minute of the latency heatmaps on its dashboard.
