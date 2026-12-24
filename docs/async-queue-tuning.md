# Tuning the async queue

The async messages pipeline ([Stores and loggers](stores-and-loggers.md#taking-io-off-the-session-thread)) writes
each message once to a Chronicle Queue and returns. That append is all the session thread pays for, so it is the part
worth tuning. The queue's settings are under `queue` in `AsyncMessagesPipelineSettings`, and how it is read for the
stores and for the loggers under `storeReader` and `loggerReader`.

Each session gets its own queue, a subdirectory of `queue.directory`, written as one file per roll cycle. A
file is deleted once both the store's and the logger's threads have read past it and Chronicle has moved on to the next
one, so a logger that is down keeps the files the store has done with.

## Where to put the queue

The directory decides what survives and what an append costs.

| queue on                  | survives a process crash | survives a reboot | survives a power loss | p99.9 append, pretouching on |
|---------------------------|--------------------------|-------------------|-----------------------|------------------------------|
| disk                      | yes                      | yes               | no                    | 25 to 30×                    |
| tmpfs                     | yes                      | no                | no                    | about 60×                    |
| **tmpfs with huge pages** | yes                      | no                | no                    | **15 to 17×**                |

The last column is the slowest append in a thousand, as a multiple of the typical call of the file store without
sync, whose own p99.9 is about 3×. The full figures are under [Measured](#measured).

A queue is never synced per write, whatever the file system: Chronicle's `syncMode`, which `builderConfigurer` can
set, only syncs a piece of the file when Chronicle stops using it. So a queue on disk is as durable as the
unsynced file store, and no more.

**A queue on tmpfs is held in RAM.** The file of the current roll cycle keeps every message appended during the
cycle, and the previous one stays until it is read past, so plan for up to two cycles of messages per session. With
the default hourly cycle, 300-byte messages at 20,000 per second fill about 21 GB an hour. Size the mount for it, and
shorten the cycle with `rollCycle` (for example `RollCycles.FIVE_MINUTELY`) when the rate is high.

## Huge pages on tmpfs

A tmpfs hands out memory in 4 KB pages unless it is mounted with huge pages, 2 MB each. Huge pages mean fewer TLB
misses for the thread appending and the thread reading, which appears to be what is left of the slowest appends once
pretouching takes the page faults off the session thread. Mounting needs root:

```bash
sudo mkdir -p /var/lib/my-app/queues
sudo mount -t tmpfs -o huge=within_size,size=8g,uid=$(id -u),mode=0700 tmpfs /var/lib/my-app/queues
```

and to mount it at every boot, a line in `/etc/fstab`, with the uid of the user running the engine:

```
tmpfs  /var/lib/my-app/queues  tmpfs  huge=within_size,size=8g,uid=1000,mode=0700  0  0
```

`huge=within_size` and `huge=always` both work; `huge=advise` gives the queue nothing, since Chronicle never asks for
huge pages. `/sys/kernel/mm/transparent_hugepage/shmem_enabled` overrides every mount when it is set to `deny` (no
tmpfs gets huge pages) or `force` (every tmpfs does), so check it is neither.

**Use huge pages only with pretouching on.** Each new huge page is zeroed when it is first touched, 2 MB at once:
the pretouch thread pays for that out of sight, but without it the session thread does, and the rarest appends
become at least twice as slow as on a plain tmpfs (see [Measured](#measured)).

**Huge pages are best effort.** When memory is fragmented the kernel quietly falls back to 4 KB pages. `ShmemHugePages`
in `/proc/meminfo` shows how much tmpfs memory is in huge pages, and `ShmemPmdMapped` in `/proc/<pid>/smaps` how much of
the engine's mappings are.

Huge pages do not reach a queue on disk: ext4 maps its files in 4 KB pages.

## Pretouching

An append-only file keeps writing to memory nobody has touched yet, so without help every new page faults on the
session thread: on tmpfs about once every 4 KB, on disk less often but at the price of a block allocation. Staffix
runs one thread per async pipeline, `Staffix-async-queue-pretoucher-<instanceId>`, that touches the pages ahead
of each queue's writer so they are ready when it gets there. It is on by default.

| setting                 | default | what it is for                                                                                         |
|-------------------------|---------|--------------------------------------------------------------------------------------------------------|
| `pretouchInterval`      | 1 ms    | how often the thread goes over every queue; `Duration.ZERO` turns pretouching off and starts no thread |
| `pretouchAheadTime`     | 40 ms   | how far ahead of the writer to touch, given as time: touch what the queue will write in the next 40 ms |
| `pretouchMinAheadBytes` | 1 MB    | the least distance ahead, which covers a burst after an idle spell, before the rate is measured        |

The distance follows each queue's own rate, so an idle session keeps 1 MB ready and a busy one more. It is capped at
half the queue file's chunk size, 32 MB by default; to go further, raise `blockSize` through `builderConfigurer`.

**What it costs:** one thread waking every millisecond, and memory provided ahead of when the queue needs it. Touching
a page never changes a byte of it, so it is safe while the writer fills the same page.

**A busy disk undoes it.** When other processes write heavily to the same disk, the kernel writes the touched pages
back early and protects them again, so the session thread faults on them anyway, at times more often than without
pretouching. A queue whose latency matters belongs on tmpfs, or on a disk nothing else writes much to.

**When to raise `pretouchAheadTime`.** A session with [monitoring](monitoring.md#the-async-pipelines-meters)
counts the pages its writer reached before the pretouch thread, each a page fault on the session thread:
`async.queue.pretouch.missed.pages`. Without monitoring, each queue logs its run's count when it stops:

```
Persistent queue for FIX session ... is stopped with unprocessed elements store=0, logger=0 and 0 pages the writer reached before the pretoucher
```

A count that keeps rising means the pretouch thread falls behind. It is held up from time to time for much longer
than its interval, and `pretouchAheadTime` has to outlast those pauses: raise it.

**At very high rates.** The thread touches at most 256 KB per queue each time it wakes, so at the default interval one
queue can be kept ahead up to about 256 MB per second, 250,000 messages of 1 KB. Past that, shorten `pretouchInterval`.
One thread serves every queue of the pipeline, so several busy queues share that budget.

**Turning it off** (`pretouchInterval(Duration.ZERO)`) puts the page faults back on the session thread. Do it to save
the thread when the sessions' latency does not matter, and then keep the queue off huge pages.

### The startup warning

When a queue starts on tmpfs, Staffix reads the mount and logs one warning per directory if it is set up against the
pretouching:

- **tmpfs without huge pages while pretouching:** the appends take TLB misses huge pages would avoid. Mount it with
  `huge=within_size`, and set `shmem_enabled` to `never` if it is `deny`.
- **tmpfs with huge pages without pretouching:** each new huge page is zeroed on the session thread. Turn pretouching
  back on, or use a tmpfs without huge pages.

It only warns, since the queue works either way, and it checks nothing on disk or off Linux.

## Reading the queue

The queue is read twice, for the stores and for the loggers, each by threads of its own and with settings of its own,
under `storeReader` and `loggerReader`:

| setting                                   | default             | what it is for                                                                              |
|-------------------------------------------|---------------------|---------------------------------------------------------------------------------------------|
| `eventsBatching`                          | 0                   | above zero, the store or logger gets the queued messages that many at a time                |
| `batchingFlushInterval`                   | 100 ms              | the longest a message waits for a batch to fill                                             |
| `readerThreadsCount`                      | 1                   | threads reading the queues and calling the stores or loggers; sessions are spread over them |
| `readerThreadsIdleStrategy`               | backoff, up to 5 ms | names an `IdleStrategyFactory`: what a reader thread does when its queues are empty         |
| `readerThreadMaxEventsPerSession`         | 1024                | the most messages a thread takes from one queue before moving to the next, without batching |

The threads are named `Staffix-async-queue-reader-<instanceId>-store-<n>` and `...-logger-<n>`.

**Batching is what keeps a slow store up with the session.** One write at a time, a synced disk store drains far fewer
messages per second than a busy session sends, and the queue grows without end. With batching it keeps up.

Batching needs a store or logger that takes writes in batches: the file and JDBC stores, the file and OTLP loggers, and
the demux logger when every logger it feeds does. Any other fails the session's start with `eventsBatching` above zero.

**One reader thread is enough while the store keeps up.** Add threads when several sessions write to a slow store and
the queue depth keeps rising: the probe raises an alert at the depths set in `queueSizeThresholds`, by default
`WARNING` from 250 messages, `MAJOR` from 1,000 and `CRITICAL` from 5,000, checked every 10 seconds; see
[Alerting](alerting.md#built-in-probes). Each reader counts only what it has left to read, so a slow logger does not
raise the store's alert.

## Every setting

The other settings of `AsyncMessagesPipelineSettings`, beyond the tables above and those of
[Taking I/O off the session thread](stores-and-loggers.md#taking-io-off-the-session-thread):

| setting                     | default                      | what it is for                                                                         |
|-----------------------------|------------------------------|----------------------------------------------------------------------------------------|
| `instanceId`                | `default`                    | what sessions name it by; `default` also takes those naming none                       |
| `queue.directory`           | none, required               | where each session's queue goes; see [Where to put the queue](#where-to-put-the-queue) |
| `queue.rollCycle`           | `RollCycles.FAST_HOURLY`     | how long a queue file covers                                                           |
| `queue.builderConfigurer`   | does nothing                 | names a `QueueConfigurer`, for any other Chronicle queue setting, such as `blockSize`, or a roll cycle per session |
| `threadFactory`             | `FastThreadLocalThread::new` | names the `ThreadFactory` creating the reader and pretouch threads                     |

The directory must not be shared with another pipeline or engine. What a setting names is
[registered on the engine](getting-started.md#objects-of-your-application).

**In Spring Boot**, each pipeline takes these settings as properties, in kebab case, under
`staffix.messages-pipelines-async.instances.<instance id>`: `queue.` followed by `directory`,
`pretouch-interval`, `pretouch-ahead-time`, `pretouch-min-ahead-bytes` and `roll-cycle`, a `RollCycles` name; `store-reader.` and `logger-reader.` followed by `events-batching`, `batching-flush-interval`,
`reader-threads-count`, `reader-thread-max-events-per-session` and `flush-pending-messages-on-startup-delay`,
plus `store-reader.find-wait-timeout`; and `message-byte-buffer-size` and `use-direct-byte-buffer`.

```yaml
staffix:
  messages-pipelines-async:
    instances:
      default:
        queue:
          directory: /var/lib/my-app/queues
          roll-cycle: five-minutely
        store-reader:
          events-batching: 100
```

`builderConfigurer`, `threadFactory`, `readerThreadsIdleStrategy` and `queueSizeThresholds` are set in Java
only:

```java
AsyncMessagesPipelineSettings.builder()
        .queue(AsyncQueueSettings.builder()
                .directory("/var/lib/my-app/queues")
                .build())
        .storeReader(StoreReaderSettings.builder()
                .queueSizeThresholds(QueueSizeThresholdsSettings.builder()
                        .thresholds(Map.of(AlertLevel.WARNING, 100, AlertLevel.CRITICAL, 1000))
                        .evaluationInterval(Duration.ofSeconds(5))
                        .build())
                .build())
        .build()
```

## Measured

Each figure says how many times longer the session thread's call takes than a typical call (p50) of the file store
without sync: 3× is three times as long, so higher is slower. This is the unit of
[Message stores](performance.md#message-stores), with the benchmark harness's own cost subtracted. The pipeline is in
front of a store and a logger that drop every write, so these rows show the queue alone: one append per message, which
covers both.

| queue on              | pretouching | batching | typical call (p50) | p99       | p99.9      | p99.99       |
|-----------------------|-------------|----------|--------------------|-----------|------------|--------------|
| tmpfs with huge pages | on          | yes      | about 5×           | about 9×  | about 15×  | about 150×   |
| tmpfs with huge pages | on          | no       | about 7×           | about 12× | about 17×  | about 160×   |
| disk                  | on          | yes      | about 5×           | about 10× | about 30×  | about 210×   |
| disk                  | on          | no       | about 7×           | about 12× | about 25×  | about 180×   |
| tmpfs                 | on          | yes      | about 5×           | about 11× | about 60×  | about 190×   |
| tmpfs                 | on          | no       | about 8×           | about 14× | about 60×  | about 160×   |
| tmpfs                 | off         | yes      | about 5×           | about 70× | about 140× | about 1,300× |
| tmpfs                 | off         | no       | about 7×           | about 75× | about 140× | about 1,100× |
| tmpfs with huge pages | off         | yes      | about 5×           | about 9×  | about 17×  | about 2,800× |
| tmpfs with huge pages | off         | no       | about 7×           | about 12× | about 19×  | about 2,700× |
| disk                  | off         | yes      | about 5×           | about 12× | about 690× | about 850×   |
| disk                  | off         | no       | about 7×           | about 13× | about 690× | about 820×   |

For scale, the file store without sync is 1× at p50 by definition, about 2× at p99 and about 3× at p99.9.

What it shows:

- **Pretouching takes the page faults out of the slow calls.** Without it, tmpfs pays a page fault at the p99 (70 to
  75×, against 11 to 14× with it) and disk a block allocation at the p99.9 (about 690×, against 25 to 30×). Even with
  it, the queue's p99.9 stays above the file store's: 15 to 60×, against about 3×.
- **Huge pages are worth it only with pretouching.** With it they cut the p99.9 by three to four on tmpfs. Without it
  they fix the p99 and the p99.9, because faults become rare, but the rarest calls each zero a huge page and are at
  least twice as slow as on a plain tmpfs.
- **With pretouching, disk beats a plain tmpfs at the p99.9** and loses only to tmpfs with huge pages.
- **Batching lowers the typical call** by about a third, wherever the queue is.

<sub>JMH sample mode at 20,000 messages per second, 300-byte messages, pacing outside the timed call, pinned to six
cores, JDK 26, 3 JVMs per row; disk is ext4 on NVMe, tmpfs is `/dev/shm`, tmpfs with huge pages is a tmpfs mounted with
`huge=within_size`, on which the kernel may give the queue huge pages for only part of its memory. Pretouching at its
defaults. Ratios are rounded, the clock of that machine ticking every 10 ns, a third of the unit, and up to the p99.9
the 3 JVMs differed by less than 2×. Raw results:
[`NoOp`](../benchmarks/results/jmh-result-NoOpMessagesStoreBenchmark-2026-12-20.json),
[`File`](../benchmarks/results/jmh-result-FileMessagesStoreBenchmark-2026-12-20.json),
[`Pipeline`](../benchmarks/results/jmh-result-AsyncMessagesPipelineBenchmark-2026-12-20.json).</sub>
