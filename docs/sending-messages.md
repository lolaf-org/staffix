# Sending messages

Each message type of your dictionary gets a generated encoder (see
[FIX versions and dictionaries](fix-versions-and-dictionaries.md#generating-the-encoders)). Get one from the session,
fill it, and pass it to `send`:

```java
QuoteRequestEncoder quoteRequest = session.newEncoder(QuoteRequestEncoder.class);
session.send(quoteRequest.begin()
        .setQuoteReqID("quickstart-1")
        .addNoRelatedSym(1)
        .setSymbol("EUR/USD"), null);
```

The second argument is SendingTime(52): `null` takes the session clock's time.

## Filling an encoder

- **`begin()` comes first**, every time: it starts a new message on the encoder.
- **Fields are written in the order you call the setters**, and that is their order on the wire. Nothing reorders or
  checks them: follow the dictionary's order if your counterparty validates it.
- **A repeating group** starts with `addNoXxx(count)`, which returns the group's encoder. Then write `count` entries,
  each starting with the group's first field.
- **A field the encoder has no setter for**, a user-defined one for instance, goes through the `addXxx` methods with a
  `FixField`: `addString(FixField.of(5001, FieldType.STRING, FieldLocation.BODY), value)`. `addUUID` and `addLong`
  write identifiers without allocating; see [Using identifiers efficiently](efficient-identifiers-usage.md).
- **The engine writes the standard header and trailer**: BeginString, BodyLength, MsgType, the CompIDs, MsgSeqNum,
  SendingTime and CheckSum. Other header fields are added in `FixApplication.onMessageEncoding` (see
  [Writing a FixApplication](fix-application.md#the-other-callbacks)).

## Which encoder to use

| how you get it | what happens after `send` | use it |
|---|---|---|
| `session.newEncoder(X.class)` | discarded: `begin()` on it again throws | outside the message path, where one allocation per message does not matter |
| `session.newEncoder(X.class).asReusable()` | kept, to `begin()` again once it is free | on the session's I/O thread: in a decoder's `onDecoded`, in a `processTask` |
| `session.newEncodersPool(id, multiThreadedBorrows, X.class)`, then `borrow()` | returns to the pool once written | from any other thread |

**When an encoder is free again depends on the calling thread.** On the session's I/O thread it is free as soon as
`send` returns, even when the message has to wait (behind a write the socket has not taken, during a recovery, with no
connection): the session moves the message out of it. From any other thread it is free only once the message is
written, later, on the I/O thread. Do not `begin()` it again before then: check `isAvailable()`, or take one encoder
per message from a pool. [Decoding a message](decoding-messages.md#writing-one)
shows a reusable encoder answering from `onDecoded`.

**A pool** holds as many encoders as the session's write queue (`getWriteTasksQueueCapacity()`), unless given a size.
`borrow()` returns `null` when all are in flight, and `borrowBlocking(idleStrategy, maxWait)` waits for one. Set
`multiThreadedBorrows` to `true` only if more than one thread borrows: a single-borrower pool is cheaper. The same id
returns the same pool, which lives as long as the session.

## Sending from another thread

`send` is safe from any thread. Off the I/O thread it enqueues a write task, and the I/O thread numbers, encodes and
writes the message. The queue holds `getWriteTasksQueueCapacity()` tasks (the acceptor's or initiator's
`ioSettings.tasksRingBufferSize`, 32 by default); when it is full **the sending thread blocks** until the I/O thread
drains it.

With no connection the send is handed to the engine's disconnected-sessions thread. The message still takes its
MsgSeqNum(34) and reaches the store, so the peer gets it if it asks for it at its next logon (never, with
`resetSeqNumOnLogon`), but this happens just after `send` returns rather than within it.

While the session recovers messages it is missing (see
[Sequence numbers and recovery](configuring-sessions.md#sequence-numbers-and-recovery)), application messages wait
and go out once the recovery ends.

[Threading model](threading-model.md) covers `processTask`, to run code on the session's I/O thread, and
`MessageExecutor`, to move work off it in order.

## Several messages at once

`bufferize` queues a message and `flush` writes everything queued in one go, which makes better use of the TCP window
than `send` in a loop, at the cost of a little latency for the first messages. The queue flushes by itself when it is
full. Each encoder stays in use until its message is written, after the `flush`, whatever the calling thread.

```java
for (Quote quote : quotes) {
    session.bufferize(pool.borrowBlocking(idleStrategy).begin().setQuoteID(quote.id()).setBidPx(quote.bid()), null);
}
session.flush();
```

## Knowing a message went out

`send` and `bufferize` take a `MessageSendOperationCallback` and two parameters passed through to it. A callback held
in a constant, with what it needs given as parameters, costs no allocation per message:

```java
private static final MessageSendOperationCallback<Order, Void> ON_SENT = (error, order, unused) -> order.sent(error);

session.send(encoder, null, ON_SENT, order, null);
```

It runs on the I/O thread, so it must be quick and never block. The error tells what happened:

| `error` | the message |
|---|---|
| `null` | was written to the socket |
| `IOException` "No connected session" | was numbered and stored, not written: there was no connection |
| another exception, once numbered | was numbered and stored, but the write failed. `FixApplication.onMessageSendingFailure` is called too |
| another exception, before numbering | was never numbered nor stored: the encoder failed, or the store was stopped |

## When the peer reads slower than you send

A send is never refused: bytes the socket has not taken wait in the session's write buffers. To know when to slow
down, implement `FixApplication.onNetworkWatermarkEvent(session, highWatermarkReached, bytesLeftToWrite)`. It is called
with `true` when the bytes waiting rise above `writeHighWatermark`, then with `false` once they fall below
`writeLowWatermark`. Both are set in the acceptor's or initiator's `ioSettings`; zero for both turns the events off.

| `IOSettings` | default |
|---|---|
| `writeHighWatermark` | 32 MiB |
| `writeLowWatermark` | 8 KiB |

## One message to several sessions

`copy(other)` appends another encoder's body to this one. Build the shared part once, then for each session `begin()`
a pooled encoder, set what differs, and `copy` the rest: [`MarketDataStreamerExample`](../examples/staffix-api-examples/src/main/java/org/lolaf/staffix/examples/MarketDataStreamerExample.java)
streams one snapshot to every subscribed session this way.
