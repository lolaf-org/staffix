# Stores and loggers

A FIX session has to remember what it sent, so it can resend it. It usually also has to record what it saw, for
operations and compliance. Both are I/O, and both sit between receiving a message and answering it, so Staffix makes
them pluggable, and gives you a way to take them off the session thread entirely.

## The two things, and why they are different

**A message store is protocol machinery.** Resend requests are answered from it. Lose it and the session cannot
recover a gap. It holds outgoing messages and the session's sequence state.

**A message logger is a record.** Nothing in the protocol depends on it. It exists for you, not for the peer.

They are configured the same way, and the session reaches both through the same
[pipeline](#taking-io-off-the-session-thread), but that difference decides how much durability each one needs.

## Message stores

All are declared in [a components store](getting-started.md#the-engine) of the engine and selected per session by
`fixMessageStoreInstanceId`. Every implementation passes one shared contract test suite, which
[your own store](writing-components.md#testing-it) can run too.

| store | settings | module |
|---|---|---|
| in memory | `MemoryMessageStoreSettings` | `staffix-messages-store-memory-impl` |
| on file | `FileMessageStoreSettings` | `staffix-messages-store-file-impl` |
| over JDBC | `JdbcMessageStoreSettings` | `staffix-messages-store-jdbc-impl` |

Each has a `-spring-boot` module of the same name for [Spring Boot](spring-boot.md).

### In memory

```java
MemoryMessageStoreSettings.builder()
        .instanceId("acceptor")
        .maxEntriesInMemory(1024)
        .build()
```

| setting              | default          |
|----------------------|------------------|
| `maxEntriesInMemory` | `1024`           |
| `useDirectMemory`    | `true`           |
| `messageFilter`      | keeps everything |

Fast and lossy: nothing survives a restart. `maxEntriesInMemory(0)` keeps nothing at all, which is what the
benchmarks use to measure the protocol path alone. Right for development, tests and sessions that reset sequence
numbers on every logon.

### On file

```java
FileMessageStoreSettings.builder()
        .instanceId("acceptor")
        .storageDirectoryPath("/var/lib/staffix/acceptor")
        .build()
```

| setting                     | default                 |
|-----------------------------|-------------------------|
| `storageDirectoryPath`      | *required*              |
| `blocksCount` / `blockSize` | 163,840 blocks of 64 bytes: 10,000 messages of 1 KiB |
| `syncWrites`                | `true`                  |

`syncWrites(true)` is the durable setting and the reason a file store costs more than a memory one: it forces the
write to disk before the session continues, so it survives an OS crash or a power loss. Off, a write survives the
process crashing but not the machine. Rather than turn it off for latency, keep it on and store through the
[async pipeline](#taking-io-off-the-session-thread).

`blocksCount` and `blockSize` can change on a store that has messages. Each session's file is rewritten when the session
next starts, and keeps its sequence numbers and its messages, or the most recent ones if they no longer all fit.

### Over JDBC

```java
JdbcMessageStoreSettings.builder()
        .instanceId("acceptor")
        .dataSource(ObjectRef.of("orders-db", DataSource.class))
        .maxMessagesPerSession(1_000_000)
        .build()
```

| setting                    | default            |
|----------------------------|--------------------|
| `dataSource`               | *required*, [the name of a `DataSource` registered on the engine](getting-started.md#objects-of-your-application) |
| `tablePrefix`              | `""`               |
| `maxMessagesPerSession`    | `0` (unlimited)    |
| `pruningCheckInterval`     | 5 minutes          |
| `findFetchSize`            | 500                |
| `scheduledExecutorService` | supplied if absent; named the same way |

Create the tables with the [DDL generator plugin](../jdbc-ddl-generator-maven-plugin/README.md),
`<schema>MESSAGES</schema>`, which writes the script for your database; its `tablePrefix` must match the store's.
`maxMessagesPerSession` with `pruningCheckInterval` keeps the table bounded: each check deletes a session's rows past
its newest `maxMessagesPerSession`, 10,000 rows per transaction.

`findFetchSize` is how many rows a resend, or a high availability snapshot, reads per round trip. It is what lets a
wide read stream: without it PostgreSQL reads the whole range into memory first. MySQL streams only with
`useCursorFetch=true` in its JDBC URL.

**Keep the pool's connection timeout short.** While the database is down, the first failed call and every sequence
number update wait for it on the session thread; see [When a store or logger fails](#when-a-store-or-logger-fails).

**A database is on the other side of a network.** Used directly it puts a network round trip inside your FIX round
trip. Store through the [async pipeline](#taking-io-off-the-session-thread) instead.

### Filtering what is stored

Every store takes a `messageFilter`, [the name](getting-started.md#objects-of-your-application) of a `StoredMessageFilter` that decides what
*not* to keep. The default keeps everything. Dropping high-volume message types you will never resend is the cheapest way to make
persistence affordable.

## Message loggers

Registered the same way, selected per session by `fixMessageLoggerInstanceId`.

| logger | module | use |
|---|---|---|
| `Slf4jMessagesLoggerSettings` | `staffix-messages-logger-slf4j-impl` | into your existing logging stack. `logIncoming` / `logOutgoing` toggle each direction |
| `FileMessagesLoggerSettings` | `staffix-messages-logger-file-impl` | straight to file, without going through a logging framework |
| `OtlpMessagesLoggerSettings` | `staffix-messages-logger-otlp-impl` | exports over OTLP, so messages land beside your metrics and traces; see [Choosing an HTTP client](http-clients.md) |
| `DemuxMessagesLoggerSettings` | `staffix-messages-logger-demux` | fans out to several of the above |

All but the demux logger have a `-spring-boot` module of the same name.

The quickstart uses the SLF4J logger with both directions on, which is why you can watch the session come up.

### The file logger's line format

`lineFormat` decides what each line of the file logger holds:

| format   | line                                                                                     |
|----------|------------------------------------------------------------------------------------------|
| `PLAIN`  | the default: the time, a prefix for the direction or the event, then the message as is   |
| `LOGFMT` | logfmt pairs a log shipper reads, then the message, for an ingester feeding the admin UI |

```
20261016-10:15:30.123456 <-: 8=FIX.4.4^A9=148^A35=D^A...
time=2026-10-16T10:15:30.123456Z fix.eid=E1 fix.iid=acceptor fix.sg=GRP fix.sn=CLIENT1 fix.md=i fix.mt=D - 8=FIX.4.4|9=148|35=D|...
```

The logfmt pairs are the attributes metrics, OTLP logs and traces carry: engine, instance, session group and name,
direction and message type. A session event has no direction nor type. **Only the part before the first ` - ` is
logfmt**: split each line there, then parse the head, since the message holds spaces of its own. A value with a space,
`=` or `"` in it is quoted, so a ` - ` inside a session name never ends the head.

The logfmt format replaces the SOH between fields with `fixMessageFieldsDelimiter`, `|` by default, which costs a
byte by byte copy of each message. `null` writes the message as is. Through the
[async pipeline](#taking-io-off-the-session-thread), the copy is made off the session thread.

```java
FileMessagesLoggerSettings.builder()
        .logDirectory(logs)
        .lineFormat(LineFormat.LOGFMT)
        .build();
```

The settings of each format are under `logfmt` and `plain`, such as the plain format's prefixes. With Spring Boot,
`line-format=logfmt`, with `logfmt.fix-message-fields-delimiter` (empty keeps the SOH). A format of your own implements
`FileLogLineFormat`, [named](getting-started.md#objects-of-your-application) by `customLineFormat`, or by `line-format-bean` in Spring Boot.

## When a store or logger fails

A store or logger failure never reaches the session, which keeps running. The engine logs it and raises the session's
`messages-store` or `messages-logger` [alert](alerting.md#built-in-probes), then checks, off the session thread,
whether the store's or logger's resource is available. If it is down, until a check every `resourceCheckInterval` finds
it back:

- **a store does not store the messages sent**, so nothing waits on it, and a resend request logs the session out,
  since it cannot be answered. Sequence number updates still reach the store, and each waits for it: the session
  relies on them.
- **a logger skips every call.**

A sent message that was not stored is gap filled if the peer later asks for it again: the peer stays in sequence but
never receives that message a second time. The store counts them, as `getLostWrites()`, until its next sequence number
reset or an operator clears the `messages-lost` alert, which stays raised until then. To lose nothing through an
outage, use the [async pipeline](#taking-io-off-the-session-thread), which queues to local disk, replays once the
resource is back, and reports the outage with alerts of its own.

| setting                 | default    | what it is for                                                                     |
|-------------------------|------------|------------------------------------------------------------------------------------|
| `resourceCheckInterval` | 5 seconds  | how often a resource found down is checked; zero turns it off and every call waits |
| `alertClearDelay`       | 30 seconds | how long a store or logger must work again before its alert clears                 |

Both are on every store but the memory one, which cannot fail, and on every logger, with the Spring Boot properties
`resource-check-interval` and `alert-clear-delay`. They apply through the async pipeline too, but for a zero
`resourceCheckInterval`, which takes the 5 second default there: the pipeline keeps queueing while the resource is down,
so it always watches for its return.

The SLF4J logger is the exception: its backend (logback, log4j2) reports a failing appender through its own status
messages and never to the caller, so staffix cannot see it and raises no alert.

A store you write keeps its sequence numbers in memory so the session has them while the resource is down; see
[the session's store](writing-components.md#the-sessions-store).

## Taking I/O off the session thread

A session stores and logs through a **messages pipeline**, which it names by `fixMessagesPipelineInstanceId`. A session
naming none while none is registered under `default` does both on its own thread. The async pipeline, in
`staffix-messages-pipeline-async-impl`, writes each message once to a Chronicle Queue on local disk and returns; threads
of its own then hand it to the session's store and logger, whatever they are. Each reads the queue at its own pace, so a
slow or failing one holds back neither the session nor the other.

```java
ObjectRef<DataSource> ordersDb = ObjectRef.of("orders-db", DataSource.class);

FixEngineBuilder.builder()
        .registerObject(ordersDb, dataSource)
        .componentsStore(MemoryComponentsStoreSettings.builder()
                .fixMessagesStore(JdbcMessageStoreSettings.builder()
                        .instanceId("acceptor")
                        .dataSource(ordersDb)
                        .build())
                .messagesPipeline(AsyncMessagesPipelineSettings.builder()
                        .queue(AsyncQueueSettings.builder()
                                .directory("/var/lib/my-app/queues")
                                .build())
                        .build())
                .build())
```

The pipeline takes both the store and the logger: a session cannot queue its logs and still store on its own thread.

Registered under `default`, as here, the pipeline takes every session that names none. Under another instance id, it
takes only the sessions naming it. The sessions still choose their store and logger by `fixMessageStoreInstanceId` and
`fixMessageLoggerInstanceId`. In [Spring Boot](spring-boot.md), `staffix-messages-pipeline-async-spring-boot` declares
it under `staffix.messages-pipelines-async.instances.<id>`.

Chronicle's queue is off-heap and memory-mapped, so the handover allocates nothing, and queued messages survive a
process crash. Stopping drains the queue within the stop deadline, and what is left is written at the next start. A
session waits for its store's part up to `storeReader.flushPendingMessagesOnStartupDelay`, and fails to start past it
rather than run on stale sequence numbers. It waits for its logs up to `loggerReader.flushPendingMessagesOnStartupDelay`,
then starts, and they are logged before its own. Where to put the queue, batching, the reader threads and pretouching
are in [Tuning the async queue](async-queue-tuning.md).

| setting                                           | default     | what it is for                                                           |
|---------------------------------------------------|-------------|--------------------------------------------------------------------------|
| `messageByteBufferSize`                           | `2048`      | the buffers messages are read back into; one grows for a larger message |
| `useDirectByteBuffer`                             | `true`      | off-heap buffers                                                         |
| `storeReader.flushPendingMessagesOnStartupDelay`  | 120 seconds | how long a start waits for writes left by a previous run before failing  |
| `loggerReader.flushPendingMessagesOnStartupDelay` | 60 seconds  | how long a start waits for logs left by a previous run before going on   |
| `storeReader.findWaitTimeout`                     | 5 seconds   | how long a resend waits for pending writes before failing                |

**The guarantee to understand:** through the async pipeline, a slow database costs you queue depth, not round-trip
time. While the store or the logger is down, the pipeline keeps queueing and replays once it is back, instead of
pushing the failure back onto the session. Probes on the session raise an alert while either is down and when its part
of the queue grows too deep; see [Alerting](alerting.md#built-in-probes).

**And the cost:** a store answers resend requests, so a message still in the queue is a message not yet in the
database. A resend first waits, up to `findWaitTimeout`, for every pending write to land. If they have not
landed by then, or the database is down, the read fails and the session logs out instead of answering: a resend from
an incomplete store would gap fill the missing messages, and the peer would never see them. It asks again on its next
logon. If a message must be in the database before it goes on the wire, the async pipeline is not what you want: a
queue that survives a crash is not the same guarantee as a committed transaction.

## Choosing

| situation                                 | store                            |
|-------------------------------------------|----------------------------------|
| development, tests, benchmarks            | memory                           |
| single process, sequence recovery matters | file, `syncWrites(true)`         |
| shared or queryable persistence           | JDBC, through the async pipeline |
| any of the above, latency-sensitive       | through the async pipeline       |

For logging, start with SLF4J, add the async pipeline the moment storing or logging appears in a latency profile, and
use demux when one destination is not enough.
