# Tuning for latency

[Performance](performance.md) quotes a round trip of 19.5 µs at stock settings and 11.2 µs busy-spinning. This guide
is what turns the first number into the second, and what each step costs you.

Work down it in order. The first two items are worth more than everything below them combined.

## 1. JVM flags

Without these, the concurrent structures do not get their cache-line padding, the zero-allocation serdes fall back
to allocating, and short idle parks are rounded up. Each one missing costs a warning at startup and a slower path,
not a failure:

```
--enable-native-access=ALL-UNNAMED
-XX:-RestrictContended
-XX:ContendedPaddingWidth=64
--add-opens java.base/jdk.internal.misc=ALL-UNNAMED
-XX:AutoBoxCacheMax=65536
```

| flag | what it is for |
|------|----------------|
| `-XX:-RestrictContended`, `-XX:ContendedPaddingWidth=64` | `@Contended` pads the ring buffers and the other concurrent structures to a cache line each; without them it is silently ignored |
| `--enable-native-access=ALL-UNNAMED` | the threads of the [async messages pipeline](stores-and-loggers.md#taking-io-off-the-session-thread) and of the [async monitoring wrapper](monitoring.md#async-move-the-work-to-other-threads) idle by default on a strategy that narrows their Linux timer slack through the C library, so a park of a few microseconds is not rounded up to 50. From JDK 24 that call warns at startup without the flag, and where native access is denied it does nothing |
| `--add-opens java.base/jdk.internal.misc` | the thread-local serdes reuse one object per field; without it they allocate a fresh one and say so once. The [thread-local UUIDs](efficient-identifiers-usage.md#the-rules-for-thread-local-values) throw instead |
| `-XX:AutoBoxCacheMax=65536` | the JDK's epoll selector looks each ready socket up by its file descriptor boxed as an `Integer`, which allocates once descriptors pass 127. Set it to the process's descriptor limit (`ulimit -n`); the cache costs about 1 MB of heap at 65536 |

**JDK 16 and older refuse `--enable-native-access`** and do not start: leave it out there.

The [async messages pipeline](stores-and-loggers.md#taking-io-off-the-session-thread) runs on Chronicle Queue, which
**fails to start** without these:

```
--add-opens java.base/jdk.internal.ref=ALL-UNNAMED
--add-exports java.base/jdk.internal.ref=ALL-UNNAMED
--add-opens java.base/java.lang=ALL-UNNAMED
--add-opens java.base/java.lang.reflect=ALL-UNNAMED
--add-opens java.base/sun.nio.ch=ALL-UNNAMED
--add-opens java.base/java.nio=ALL-UNNAMED
--add-opens java.base/java.nio.channels.spi=ALL-UNNAMED
```

To profile, add `-XX:+UnlockDiagnosticVMOptions -XX:+DebugNonSafepoints`, so a sampling profiler attributes samples
to the frames that really ran rather than to the nearest safepoint. The examples' `*.sh` launchers pass these, the
engine flags and most of Chronicle's.

## 2. Choose where the CPU goes

This one setting is the difference between the two tables in [Performance](performance.md#measured).

A **select strategy** decides how the I/O threads wait for the socket:

```java
IOWorkersGroupSettings.builder()
        .ioThreadGroup(IOWorkersGroupSettings.IOThreadGroup.builder()
                .selectStrategy(new IdleStrategySelectStrategy(BusySpinIdleStrategy.getInstance()))
                .build())
        .build().newInstance()
```

and give the group to the acceptor or initiator (see [I/O threads](acceptors-and-initiators.md#io-threads)).

| strategy | behaviour | when |
|----------|-----------|------|
| `WakeupSelectStrategy` | blocking selector, woken on work | default; costs no CPU while idle |
| `IdleStrategySelectStrategy` + `BusySpinIdleStrategy` | never sleeps | lowest latency, burns a core per I/O thread |
| `BusyPollSelectStrategy` | polls the network card instead of waiting for its interrupt | lowest latency between hosts, with `NapIdLoadBalancer`; a core per I/O thread under traffic; [needs Linux 6.9](https://betty.lolaf.org/select-strategies/#busypollselectstrategy) |
| `IdleStrategySelectStrategy` + `BackoffIdleStrategy` | spins, then yields, then parks | a middle position when you cannot dedicate cores |

An **idle strategy** does the same job for the message executor threads
(`MessageExecutorSettings.idleStrategy`, default `WaitNotifyIdleStrategy`): `BusySpinIdleStrategy`,
`YieldingIdleStrategy`, `BackoffIdleStrategy`, `TimerSlackAwareBackoffIdleStrategy`, `WaitNotifyIdleStrategy`,
`TimedWaitNotifyIdleStrategy`.

**Busy-spinning is not free.** It buys latency by occupying a core continuously. On a machine with fewer cores than
spinning threads it makes things worse, not better.

If you go this route, pin the spinning threads to cores. Both the I/O thread group and `MessageExecutorSettings`
take a `ThreadFactory` (default `FastThreadLocalThread::new`), which is the hook for it; the examples do this with
a small affinity-setting subclass of their own in
[`FixExamplesBase`](../examples/examples-core/src/main/java/org/lolaf/staffix/examples/FixExamplesBase.java);
there is no affinity thread factory in the library itself.

## 3. Do not turn on validation you do not need

Staffix ships almost every validation **off**, the opposite of most engines: each check you enable is paid on every
message. `detectGarbledMessages` is the most expensive, checking the position of every header field. Turn on what your
counterparty requires and no more; the list is in [Configuring a session](configuring-sessions.md#validation).

## 4. Ship a dictionary that holds only what you use

A dictionary is not just documentation the generator reads and forgets. **Its size follows the engine into every
running session**, because the parsing machinery is indexed by it.

Each field in a dictionary is assigned a **dense index starting at zero**, and that index (not the FIX tag) is what
addresses the collections the parser works with: received-field and required-field tracking, group member ordering,
the per-message field metadata. Those structures are sized by the dictionary's index space. The field registry itself
is an `Int2ObjectHashMap` sized to the field count and deliberately kept sparse (load factor 0.1) so lookups stay
fast, which means its memory is roughly ten slots per field you defined.

The consequence is direct: **a dictionary carrying 6,000 fields you never send makes every one of those structures
larger than it needs to be**: more memory, more cache lines touched, less of the hot set resident. FIX Latest defines
over 6,000 fields; a real counterparty relationship uses a small fraction of them.

### Cutting it down

Two cuts, in this order, both covered in [FIX versions and dictionaries](fix-versions-and-dictionaries.md):

1. **Generate only the messages you use.** With an Orchestra cut, a message list does this; `fix-latest` ships 93
   messages out of the whole standard for exactly this reason. See
   [FIX Latest](fix-versions-and-dictionaries.md#fix-latest).
2. **Sanitize what is left.** The [sanitizer](fix-versions-and-dictionaries.md#sanitizing-a-dictionary) plugin removes
   components and fields nothing references, and reports what it removed.

## 5. Map only the fields you use

A decoder parses what you map and skips the rest. A field nobody maps is never converted, never allocated and never
stored. This is not an optimisation to apply later; it is the default behaviour, and the way to lose it is to map
fields "just in case".

## 6. Choose an object strategy per field

A field that must become an object allocates one per message by default. `CACHED` allocates once per distinct value,
for symbols and other values that repeat, and `THREAD_LOCAL` never, for a value read and dropped within the message.
Both have constraints: see [What a decoded object costs](decoding-messages.md#what-a-decoded-object-costs).

## 7. Reuse encoders

A new encoder per message allocates. On the session's I/O thread, keep one `asReusable()` encoder per message type;
from other threads, borrow from a pool. See [Which encoder to use](sending-messages.md#which-encoder-to-use).

## 8. Keep persistence and logging off the message path

A store or logger that does I/O inline puts that I/O inside your round trip. Send the session through the async messages
pipeline, which hands each message to a Chronicle Queue and returns. See [Stores and loggers](stores-and-loggers.md),
and [Tuning the async queue](async-queue-tuning.md) for where to put that queue and how to keep its appends fast.

The benchmark numbers in [Performance](performance.md) were produced with an in-memory store and logging off, so
they measure the protocol path alone. Turning on a real store is what the async pipeline exists to keep out of the
round trip.

Metrics cost far less, under 1% of a round trip at stock settings. What to weigh there is the garbage and the processor
time of each way to publish them: see [What it costs](monitoring.md#what-it-costs).

## 9. Warm up before you measure

The first thousand messages through a cold JIT are not representative of anything. Warm the path before you trust a
number, and before real traffic: see [JVM warmup](jvm-warmup.md).

## Measuring your own changes

The benchmarks are in [`benchmarks`](../benchmarks), including the round-trip harness that produced the
[Performance](performance.md) figures:

```bash
./mvnw package -DskipTests -pl benchmarks -am
java -jar benchmarks/target/benchmarks.jar
```

Two habits worth keeping. Measure allocation as well as time: JMH's GC profiler is what shows a change that saves a
microsecond by allocating on every message. And measure the tail, not only the mean: Staffix's busy-spin mode halves
the mean round trip, and more than halves the p99.9 (15 µs against 33), which is what a latency-sensitive system
feels.
