# Threading model

Almost everything your code sees happens on **the session's I/O thread**: always the same thread for a session, and
shared with the other sessions of its worker. Most rules below follow from it, and most bugs come from forgetting it.

## The threads in a running engine

| thread | how many | what runs on it |
|--------|----------|-----------------|
| **I/O worker** | per thread group, `ioThreadCount` (default 1) | the selector loop; reading, parsing, your decoders, your `FixApplication` callbacks, encoding, writing |
| **message executor** | `executorsThreadsCount` (default 1) | only work you explicitly hand to a `MessageExecutor` |
| **scheduler** | one `ScheduledExecutorService` | heartbeats, timeouts, session schedules, cancel-on-disconnect timers |
| **disconnected sessions** | one per engine | the work of the sessions that have no connection, and so no I/O thread of their own |
| **async pipeline readers** | per async pipeline, `storeReader.readerThreadsCount` and `loggerReader.readerThreadsCount` (1 each by default), plus a pretouch thread | the stores' and loggers' actual I/O |
| **async plugin consumer** | `consumerThreadPoolSize` (default 1) | replayed monitoring callbacks |

A session is bound to exactly one I/O worker for its lifetime, so *its* callbacks are single-threaded even when the
group has several threads. Sessions are assigned to workers by an `IOWorkerLoadBalancer`
(`MinRegisteredSessionLoadBalancer` by default), and `ioWorkersRebalanceInterval` can migrate them later.

```java
IOWorkersGroupSettings.builder()
        .ioThreadGroup(IOWorkersGroupSettings.IOThreadGroup.builder()
                .name("default")
                .ioThreadCount(4)
                .selectStrategy(new WakeupSelectStrategy(10))
                .build())
        .build().newInstance()
```

The group goes to an acceptor's or initiator's `ioWorkersGroup`; one without gets a one-thread group of its own. See
[Acceptors and initiators](acceptors-and-initiators.md#io-threads).

## What runs on the session's I/O thread

Everything on the message path:

- `FixMessageDecoder.mapFieldsForDecoding` and **`onDecoded`**
- `FixApplication.onLogon`, `onLogout`, `onSessionCreated`, and the rest of the callbacks
- encoding, and the write to the socket
- `MessageSendOperationCallback`
- session plugin callbacks, unless wrapped in the async plugin

Which gives one rule with two faces:

**Never block on this thread.** No database calls, no locks another thread can hold, no network I/O of your own, no
unbounded loops. A blocked callback does not slow one session: it stops every session of that worker.

**But you may reuse state freely.** Because it is the same thread every time, a decoder's fields, a reusable encoder
and any per-session scratch space need no synchronisation at all. That is why `asReusable()` is safe inside
`onDecoded`, and it is most of where the engine's speed comes from.

## Sending

`send` is safe from any thread, but **an encoder is free again at a different moment**: on the session's I/O thread
as soon as `send` returns, from any other thread only once the message is written. A reusable encoder therefore
belongs to the I/O thread, and other threads take one per message from a pool. Off the I/O thread, `send` also
**blocks** when the session's write queue is full. [Sending messages](sending-messages.md#which-encoder-to-use) has the
details, and what happens with no connection.

A session with no connection has no I/O thread: one engine thread serves every disconnected session, that work being
rare and small. `FixEngineBuilder.disconnectedSessionsExecutor` takes one of your own to pool it with the rest of the
application's threads; it **must be single threaded**, since it stands in for the one I/O thread that owns a
connected session.

### Getting onto the I/O thread deliberately

```java
session.processTask(() -> { /* runs on this session's I/O thread */ });
```

Use it when you need to touch per-session state that the I/O thread owns, rather than reaching into it from outside.

## Getting work off the I/O thread: `MessageExecutor`

Work too slow for the I/O thread goes to a `MessageExecutor`, **without losing order**. Its routing key is a
**namespace plus an index**: every task of one key runs on one thread, in order, so per-symbol or per-account order
holds while other keys run in parallel. The namespace lets one index mean different things in different parts of your
code.

The index must start at zero and increment by one per distinct value, and you do not have to compute it yourself:
`indexer` assigns a dense index to a field's values as they are decoded:

```java
public void mapFieldsForDecoding(FixFieldsDecoderMapper mapper, FieldsRegistry fieldsRegistry) {
    mapper // …
           .indexer(Symbol.get(), this::setSymbolIndex);
}

public void onDecoded(FixSession session, boolean possDupFlag, boolean possResend) {
    MessageExecutor<Quote, FixSessionId, Void, Void> exec =
            session.getMessageExecutor(Quote.class, symbolIndex);
    boolean enqueued = exec.execute(this::process, quote, session.getFixSessionId(), null, null);
    if (!enqueued) {
        // queue full: fall back to the blocking overload
        exec.execute(this::process, quote, session.getFixSessionId(), null, null, idleStrategy);
    }
}
```

Handing a task over allocates nothing, which is what makes this usable on the message path at all.

Two `execute` overloads, and the difference matters under load:

| overload | when the queue is full |
|----------|------------------------|
| `execute(processor, m, p1, p2, p3)` → `boolean` | **rejects**, returns `false`, and the decision is yours |
| `execute(processor, m, p1, p2, p3, queueFullIdleStrategy)` | **blocks**, applying the idle strategy between attempts |

Try the non-blocking one first and fall back, as above, so a full queue costs a branch rather than stalling the I/O
thread.

Call `release()` when a routing key is finished with, or you leak executors; `execute` on a released instance throws
`IllegalStateException`.

A complete worked version is in
[`MarketDataStreamerExample`](../examples/staffix-api-examples/src/main/java/org/lolaf/staffix/examples/MarketDataStreamerExample.java),
which routes market data per symbol.

```java
MessageExecutorSettings.builder()
        .executorsThreadsCount(4)
        .queueSizePerThread(64)
        .idleStrategy(BusySpinIdleStrategy::getInstance)
        .build()
```

Defaults: one thread, 64 tasks per thread, `WaitNotifyIdleStrategy`.

## Plugins

A `FixSessionsPlugin` **returns a dedicated instance for each session**. Its callbacks are then single-threaded, and
it can hold mutable state without locks.

The async wrapper moves the callbacks to a consumer pool thread. One consumer drains each session's queue, so
per-session order and state stay safe; cross-session state does not.

Two encoding callbacks, `getMessageEncodingToken` and `onMessageEncodingStarted`, run on the **sending** thread, may
run concurrently, and must be thread-safe. See [Session plugins](session-plugins.md#which-thread-you-are-on).

## Stores and loggers

By default a store or logger runs **on the session's I/O thread**, which is why a synchronous JDBC store puts a
network round trip inside your FIX round trip. The async messages pipeline moves that work to threads of its own;
see [Stores and loggers](stores-and-loggers.md#taking-io-off-the-session-thread).

## Choosing thread counts

**I/O threads.** One thread can serve many sessions; the question is how much CPU each session's parsing and
application code needs. Start at 1 and add threads when a worker is saturated, not before. If you busy-spin, every
I/O thread costs a full core; see [Tuning for latency](tuning-for-latency.md#2-choose-where-the-cpu-goes).

**Thread groups** exist so different sessions can get different treatment: a busy-spinning group for the sessions
that matter, a blocking one for the rest, on the same engine.

**Message executor threads.** Only useful if you actually route work to them. One is plenty otherwise.

## The rules, in one place

1. Never block the I/O thread.
2. On the I/O thread, reuse everything; off it, share nothing.
3. A reusable encoder belongs to the I/O thread; other threads borrow from a pool.
4. `send` off the I/O thread can block when the write queue is full.
5. Use `processTask` to get onto the session's thread; use `MessageExecutor` to get off it while keeping order.
6. Per-session plugin state is safe. Cross-session state never is.
