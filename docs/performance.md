# Performance

## Measured

A QuoteRequest sent from an initiator to an acceptor over loopback TCP, and the response awaited. Same JMH harness, same
JVM, same fork settings, same machine, all three engines started by the same code:
[`FixEngineRTTBenchmark`](../benchmarks/src/main/java/org/lolaf/staffix/benchmarks/FixEngineRTTBenchmark.java).

**Every engine runs with an in-memory store and message logging switched off.** This measures the protocol path (parse,
dispatch, encode, write) and nothing else. It is not a measurement of any engine's persistence, and no engine here is
doing durable work. Turn a real store on and all three numbers move; what the async pipeline described
[below](#how-the-latency-is-achieved) exists to do is keep that movement out of the round trip.

Round-trip latency, microseconds, **stock settings**: the like-for-like comparison, since this is the only
configuration all three engines support:

| engine           | mean      | p50       | p90       | p99       | p99.9     | max     |
|------------------|-----------|-----------|-----------|-----------|-----------|---------|
| **Staffix**      | **19.48** | **19.14** | **21.76** | **25.02** | **33.22** | **243** |
| QuickFIX/J 3.0.1 | 37.13     | 36.54     | 38.78     | 48.13     | 79.62     | 1858    |
| Artio 0.181      | 40.38     | 29.70     | 47.49     | 203.01    | 315.39    | 7881    |

Staffix's 99th percentile, 25.02 µs, is faster than QuickFIX/J's median. Read the last two columns with more caution
than the rest: a p99.9 and a maximum are the few worst observations of one run, they move between runs, and what they
mostly report is what the JVM did that afternoon rather than what the engine does.

Staffix also runs a busy-spin I/O mode. QuickFIX/J has no equivalent, because the benchmark harness rejects any
non-stock setting for it, so this is not a comparison with QuickFIX/J, only a statement of what the engine reaches when
told to spend CPU on latency:

| engine                 | mean      | p50       | p90       | p99       | p99.9     | max     |
|------------------------|-----------|-----------|-----------|-----------|-----------|---------|
| **Staffix**, busy-spin | **11.19** | **10.99** | **11.57** | **13.89** | **15.46** | **231** |
| Artio, low-latency     | 29.75     | 28.67     | 32.96     | 37.12     | 110.34    | 5849    |

What CPU buys is not only the median but the shape of the distribution: busy-spinning halves the round trip and pulls
p99.9 from 33 µs to 15 µs, so the slowest thousandth of round trips lands within 5 µs of the median rather than 14 µs
above it. The maxima of the two Staffix configurations are within a few percent of each other, which is the point made
above about single observations. Artio in its own low-latency mode still reaches 5.8 ms, though it is yielding rather
than busy-spinning there, which is a different bargain with the CPU.

### Allocation

The same run, measured by JMH's GC profiler. Bytes allocated per round trip, steady state:

| engine                  | bytes / round trip | allocation rate | GC pauses during the run |
|-------------------------|--------------------|-----------------|--------------------------|
| **Staffix** (busy-spin) | **0.2 – 0.4**      | ~0              | none                     |
| **Staffix** (stock)     | **0.4 – 0.7**      | ~0              | none                     |
| Artio                   | 0.6 – 2.2          | ~0              | none                     |
| QuickFIX/J              | **16,000**         | 399 MB/s        | 2 collections, 4 ms      |

Staffix allocates **less than one byte per round trip**: not one object per message, but a handful of objects across
the whole run, amortised to under a byte. QuickFIX/J allocates sixteen kilobytes for the same work: a new object graph
per message, parsed eagerly into strings, at 399 MB of garbage per second on one session. That is roughly four orders of
magnitude, and it is the difference between a latency profile with no GC in it and one where the collector is a
participant.

Be clear about what this table does not say: **Artio allocates essentially nothing either.** On memory it and Staffix
are peers, and if allocation is what you need to get rid of, either one gets you there.

<sub>JMH 1.37, JDK 21.0.12, 1 fork, 2 warmup + 3 measurement iterations of 10 s, single thread, single session, both
ends on one host over loopback. Latency figures are sample mode; allocation figures agree across sample, average and
throughput modes. Store and logging configuration per engine: Staffix an in-memory store holding zero entries,
QuickFIX/J a `NoopStoreFactory`, Artio with inbound and outbound message logging disabled. Single-shot mode allocation
is excluded: it measures one cold invocation and is dominated by one-time setup for every engine. Raw results:
[`jmh-result-FixEngineRTTBenchmark-2026-08-13.json`](../benchmarks/results/jmh-result-FixEngineRTTBenchmark-2026-08-13.json).
This is a benchmark, not a production measurement: one message type, one session, no contention, no network. Run it
yourself: `./mvnw package -DskipTests -pl benchmarks -am && java -jar benchmarks/target/benchmarks.jar`. For numbers
that compare from one run to the next, use [`benchmarks/run.sh`](../benchmarks/run.sh), which pins each benchmark with
`taskset`: set `BENCHMARK_CPUS` and `BENCHMARK_RTT_CPUS` to the cores of one die on your machine, since its defaults
describe ours, and leave the round trip enough of them for Artio's threads.</sub>

**Every run is kept.** [`benchmarks/results/`](../benchmarks/results) holds the raw JMH JSON for each benchmark and each
date it was run (the round trips above, the id generators, the serdes, the clock), so a number quoted anywhere in this
documentation can be traced to the file it came from, and successive runs can be compared rather than taken on trust.
Drop any of those files into [jmh.morethan.io](https://jmh.morethan.io) to browse and chart it, or several at once to
diff them.

The round trip is the headline, but the serde benchmarks are the ones to read when you are choosing between the forms
a field can take, because that choice is yours to make per field and the cost of each is measured rather than argued:

| benchmark                                                                                               | what it puts side by side                                                                                                                                         |
|---------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| [`IntSerDeBenchmark`](../benchmarks/src/main/java/org/lolaf/staffix/benchmarks/IntSerDeBenchmark.java)     | serializing into a caller's buffer against allocating a fresh array, and against the per-session cache, over integer widths from one digit to `Integer.MIN_VALUE` |
| [`LongSerDeBenchmark`](../benchmarks/src/main/java/org/lolaf/staffix/benchmarks/LongSerDeBenchmark.java)   | decoding 64-bit values, signed against unsigned, up to `Long.MAX_VALUE`                                                                                           |
| [`FloatSerDeBenchmark`](../benchmarks/src/main/java/org/lolaf/staffix/benchmarks/FloatSerDeBenchmark.java) | `DecimalFloat` against `double` and against `BigDecimal`, both directions, the decimal question every FIX price field asks                                       |
| [`FixMessageParserBenchmark`](../benchmarks/src/main/java/org/lolaf/staffix/benchmarks/FixMessageParserBenchmark.java) | the parser alone on a heartbeat, a quote and sixteen quotes arriving in one read, on default validation settings: the parsing loop without the round trip around it |

What they show is the shape of the argument this documentation makes: decoding an int is a few nanoseconds and no garbage,
`DecimalFloat` costs a fraction of `BigDecimal` and allocates nothing where `BigDecimal` allocates on every value, and
writing into a buffer you already own beats handing back a new array. Numbers per value width, per direction and per
JDK are in the result files rather than quoted here, because that is exactly the kind of figure that goes stale.

### Message stores

The round trips above run on the in-memory store. A session stores every message it sends, so the store's cost is part
of every outgoing message. Four benchmarks time that call the same way for every store: one message at a time, at a
steady rate, as a session makes it. They share
[`AbstractMessagesStoreBenchmark`](../benchmarks/src/main/java/org/lolaf/staffix/benchmarks/stores/AbstractMessagesStoreBenchmark.java),
so each store differs from the others only in what it does with the message. One of them,
[`NoOpMessagesStoreBenchmark`](../benchmarks/src/main/java/org/lolaf/staffix/benchmarks/stores/NoOpMessagesStoreBenchmark.java),
times a store that does nothing. That is the cost of the measurement itself, and its typical call is subtracted
from every figure below.

Every cell uses the same unit: the typical call of the file store without sync, the cheapest store whose messages
outlive the process.

| store                                           | typical call (p50) | p99            | p99.9          |
|-------------------------------------------------|--------------------|----------------|----------------|
| in memory                                       | below 1×           | about 1×       | about 1×       |
| file, no sync, on tmpfs or on disk              | 1×                 | about 2×       | about 3×       |
| async, queue on tmpfs with huge pages, batching | about 5×           | about 9×       | about 15×      |
| async, queue on disk, batching                  | about 5×           | about 10×      | about 30×      |
| file, synced, on tmpfs                          | about 22×          | about 27×      | about 42×      |
| file, synced, on disk                           | about 80,000×      | about 150,000× | about 250,000× |

What it shows:

- **At a typical call, the async queue sits within one order of magnitude of the unsynced file store**, memory below
  both, and a synced write to disk four orders above them all. That gap is the choice that matters.
- **An unsynced file store costs the same on disk as on tmpfs**: the write lands in the page cache. The messages
  survive the process crashing, not the machine losing power.
- **A synced write to disk waits for the drive to flush**, twice per message: once for the message, once for the
  header. **Syncing on tmpfs protects nothing**, since tmpfs does not survive a reboot.
- **The async queue costs a few times the unsynced file store**, whatever store is behind it, because the session only
  pays for the queue append. That one append covers the logger too, which the other rows leave out. In front of an
  unsynced file store it is a slowdown; **in front of a synced disk store it is more than ten thousand times faster** on
  the session thread, the message reaching disk once the background write has happened. Behind a slow store it needs
  batching to keep up. Where to put its queue, and every other row:
  [Tuning the async queue](async-queue-tuning.md#measured).
- **In a round trip, the async pipeline adds too little to measure at the median**: 10.2 µs against 10.1, busy-spinning,
  with both sessions storing and logging every message through it instead of calling a store and a logger that do
  nothing. The p99 shows it: 12.7 µs against 11.2.

<sub>JMH sample mode at 20,000 messages per second, 300-byte messages, pacing outside the timed call; disk is ext4 on
NVMe, tmpfs is `/dev/shm`, tmpfs with huge pages a tmpfs mounted with `huge=within_size`. The async messages pipeline
is in front of a store and a logger that drop every write, so its rows show the queue alone, with pretouching at its
defaults. JDK 26, 3 JVMs per row, whose figures differed by less than 2×, except at the p99.9 of the synced file on tmpfs
(3.5×). Ratios are rounded, the clock of that machine
ticking every 10 ns, a third of the unit. Raw results:
[`NoOp`](../benchmarks/results/jmh-result-NoOpMessagesStoreBenchmark-2026-12-20.json),
[`Memory`](../benchmarks/results/jmh-result-MemoryMessagesStoreBenchmark-2026-12-20.json),
[`File`](../benchmarks/results/jmh-result-FileMessagesStoreBenchmark-2026-12-20.json),
[`Pipeline`](../benchmarks/results/jmh-result-AsyncMessagesPipelineBenchmark-2026-12-20.json),
and the round trip, on JDK 21,
[`StoringRoundTrip`](../benchmarks/results/jmh-result-StoringRoundTripBenchmark-2026-12-20.json).</sub>

### Monitoring

The round trips above run without monitoring. [Metrics](monitoring.md#metrics) add their own cost, in two places: on the
session thread, which records each message, and in the rest of the process, which keeps the histograms and exports them.

What the session thread pays for **one message received and one sent**, on average, with the two timers that are on by
default:

| metrics                                                                                  | publishing buckets | computing percentiles |
|------------------------------------------------------------------------------------------|--------------------|-----------------------|
| none                                                                                     | 0                  | 0                     |
| Micrometer, every meter denied                                                           | 34 ns              | 34 ns                 |
| the same, behind the [async wrapper](monitoring.md#async-move-the-work-to-other-threads) | 78 ns              | 77 ns                 |
| OTLP                                                                                     | 132 ns             | 176 ns                |
| OTLP, behind the async wrapper                                                           | 77 ns              | 77 ns                 |
| [Micrometros](monitoring.md#recording-into-shared-memory-with-micrometros)               | 73 ns              | 73 ns                 |
| Micrometros, with its cached clock                                                       | 49 ns              | 48 ns                 |

The second row is Staffix's own part: calling the plugin, reading the clock and finding the timer. The two columns are
the two settings of `publishPercentileHistogram`, see [Shaping the timers](monitoring.md#shaping-the-timers).

What the process pays at 10,000 requests a second, each answered, with 1 session then with 16. Heap is what monitoring
adds to it; background processor time is that of the threads other than the sessions', and 10 ms/s is 1% of a core:

| metrics                              | allocated       | live heap           | background processor time |
|--------------------------------------|-----------------|---------------------|---------------------------|
| none                                 | 0.5, 1.5 KiB/s  |                     | 0.1, 0.3 ms/s             |
| OTLP                                 | 22, 303 KiB/s   | +2.6, +3.8 MiB      | 0.3, 0.7 ms/s             |
| OTLP, behind the async wrapper       | 22, 304 KiB/s   | +2.9, +5.7 MiB      | 70, 77 ms/s               |
| Micrometros                          | 0.6, 1.5 KiB/s  | +0.4, +0.5 MiB      | 0.1, 0.3 ms/s             |
| Micrometros, with its cached clock   | 0.6, 1.5 KiB/s  | +0.4, +0.5 MiB      | 1.1, 1.6 ms/s             |
| *Micrometros' consumer, its own JVM* | *80, 447 KiB/s* | *12, 13 MiB in all* | *12, 12 ms/s in all*      |

What they show:

- **Monitoring does not show in a round trip.** OTLP's 132 ns are 0.7% of the 19.5 µs measured above at stock settings,
  and 1.2% of the 11.2 µs busy-spinning. Under the load of the second table, the median and the 99th percentile were the
  same with and without metrics, within the variation between runs.
- **Behind the async wrapper, the session pays one price, about 80 ns**, whatever the metrics plugin does with the
  callback. The wrapper does not make the work cheaper: its thread took 7 to 8% of a core, far more than the session
  thread saved.
- **Micrometros is the only one that leaves the engine's allocation where it was.** OTLP's garbage comes from its
  exports, and grows with the number of sessions. None of it caused a collection during these runs: it decides when the
  next one comes.
- **Micrometros moves the work, it does not remove it.** Its consumer allocates more than OTLP did in the engine, in a
  heap whose collections do not stop the engine.
- **On the session thread, Micrometros costs about what the async wrapper does, and less with its cached clock**: 34 ns of
  Staffix, then two recordings.
- **Micrometros' consumer belongs on the engine's die**, on processors that share its last level cache, as in the first
  table. On the other die of that machine, it made about half of the messages some 60 ns slower: 25 to 30 ns more on
  average.

<sub>JDK 21, 3 forks, 2 warmup + 3 measurement iterations. First table:
[`MonitoringCallbackBenchmark`](../benchmarks/src/main/java/org/lolaf/staffix/benchmarks/MonitoringCallbackBenchmark.java),
the plugin callbacks of one message received and one sent, alone, 20,000 times a second. It gives means, because the
clock of that machine ticks every 10 ns, less the 16 ns of the measurement itself. Second table:
[`MonitoringLoadBenchmark`](../benchmarks/src/main/java/org/lolaf/staffix/benchmarks/MonitoringLoadBenchmark.java),
iterations of 30 s, with a histogram published for every timer. Metrics were pushed every 10 s to a collector in another
JVM, and no recording was lost. Raw results:
[`Callback`](../benchmarks/results/jmh-result-MonitoringCallbackBenchmark-2026-12-13.json),
[`Callback` with the consumer on the other die](../benchmarks/results/jmh-result-MonitoringCallbackBenchmark-2026-12-12.json),
[`Load`](../benchmarks/results/jmh-result-MonitoringLoadBenchmark-2026-12-12.json), its consumer on the other die too. Run
them yourself with [`benchmarks/run-monitoring.sh`](../benchmarks/run-monitoring.sh): beside the two variables of
`run.sh`, set `BENCHMARK_HELPER_CPUS` to other cores of the die of `BENCHMARK_CPUS`, and `BENCHMARK_RTT_HELPER_CPUS` to
cores outside `BENCHMARK_RTT_CPUS`, for the collector and Micrometros' consumer.</sub>

## How the latency is achieved

Not by one trick, but by a set of rules applied everywhere on the message path:

- **Nothing is allocated on the happy path.** The parser compares hashes instead of building strings, decodes fields
  lazily, and builds strings, exceptions and collections only on the reject branch. Encoders are
  [pooled or reused](sending-messages.md#which-encoder-to-use).
- **Field values are decoded from the bytes, never through a `String`.** `Integer.parseInt` and
  `Double.parseDouble` need a `String`, so Staffix has a static serde per wire type, both directions, with
  length-specialised integer paths, decimals as `DecimalFloat` and timestamps decodable straight to a `long`.
- **Where a value must become an object, you choose its cost**, per field: a fresh object, a per-session cache for
  values that repeat, or a reused thread-local instance; see
  [What a decoded object costs](decoding-messages.md#what-a-decoded-object-costs).
- **The identifiers you mint are on that path too.** `UUIDsGenerator` and `SnowflakeId` write ids without allocating;
  see [Using identifiers efficiently](efficient-identifiers-usage.md).
- **Optional behaviour costs nothing when it is off.** Checksums, garbled-message detection and field processing each
  have an active and a void implementation, picked once from the session settings, so a disabled feature is absent
  from the parsing loop rather than a branch in it. Every validation flag is off by default.
- **The plumbing is lock-free.** `ringos` ring buffers, filled in place through event translators, and the `betty` NIO
  transport, with padded structures against false sharing (`-XX:-RestrictContended`, see
  [Tuning for latency](tuning-for-latency.md#1-jvm-flags)).
- **You choose where the CPU goes.** Blocking or busy spinning is one setting, the difference between the two tables
  above.
- **Ordering without a global lock.** A [`MessageExecutor`](threading-model.md) routes work by key across threads, so
  one key's messages stay in order while others run in parallel.
- **Persistence and logging come off the message path.** The async messages pipeline hands each message to an off-heap
  Chronicle Queue and returns; a slow database then costs queue depth, not round-trip time
  ([Message stores](#message-stores) measures both sides; see [Stores and loggers](stores-and-loggers.md)).
- **None of it counts until the code is compiled.** A freshly started JVM serves its first messages interpreted;
  [JVM warmup](jvm-warmup.md) compiles the message path before they arrive.
