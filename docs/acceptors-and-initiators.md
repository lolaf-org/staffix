# Acceptors and initiators

A session's settings say how it behaves; an acceptor or an initiator gives it a connection. An acceptor listens and
holds every session of the settings stores it targets; an initiator dials one session at a time. Both are built by the
engine, `engine.newAcceptor(...)` and `engine.newInitiator(...)`, as [Getting started](getting-started.md#the-engine)
shows. This page covers the rest of their builders.

## The initiator

```java
FixInitiator initiator = engine.newInitiator(FixInitiatorBuilder.builder()
        .instanceId("initiator")
        .mainTarget(FixInitiatorTarget.builder()
                .fixSessionId(sessionId)
                .connectAddress(new InetSocketAddress("primary-host", 7101))
                .connectAddress(new InetSocketAddress("secondary-host", 7101))
                .build())
        .backupTarget(FixInitiatorTarget.builder()
                .fixSessionId(drSessionId)
                .connectAddress(new InetSocketAddress("dr-host", 7101))
                .build())
        .connectionRetry(Duration.ofSeconds(5))
        .build()).start();
```

- **`mainTarget`** is the session the initiator runs when it starts. Its settings must be in one of the engine's
  [session settings stores](session-settings-stores.md), with the initiator type.
- **Several `connectAddress`** are the same session's endpoints, tried in turn until one accepts. The initiator
  redials on its own after a drop, `connectionRetry` apart (5 seconds by default), between attempts and between one
  address and the next.
- **A `backupTarget`** is another FIX session id for the same counterparty, run on the main target's settings, with its
  own sequence numbers and no settings of its own in a store. The initiator never moves to it on its own:
  `initiator.switchTo(drSessionId)` does, or the
  [Admin API](runtime-administration.md#switching-an-initiator-to-a-backup).

A process talking to several counterparties builds an initiator for each.

## The acceptor

```java
FixAcceptor acceptor = engine.newAcceptor(FixAcceptorBuilder.builder()
        .instanceId("acceptor")
        .bindAddress(new InetSocketAddress(7101))
        .targetFixSessionsSettingsStoreInstancesId("acceptor")
        .fixSessionEventsListener(new FixAcceptor.FixSessionEventsListener() {
            @Override
            public void onFixSessionRejected(FixSessionId fixSession, Exception rejectionException) {
                log.warn("Refused {}", fixSession, rejectionException);
            }
        })
        .build()).start();
```

- **`targetFixSessionsSettingsStoreInstancesId`** names the settings stores whose acceptor sessions it holds; none
  means the store with instance id `default`. A session added to one of them later is picked up while running (see
  [Changing settings on a running engine](session-settings-stores.md#changing-settings-on-a-running-engine)).
- **`logonTimeout`** (10 seconds) closes a connection that has not sent its Logon by then, so a client that connects
  and says nothing cannot hold a socket. Zero turns it off.
- **`fixSessionEventsListener`** is told when a connection is accepted as a session or refused, and when a TLS
  handshake fails: the only place a connection that never became a session can be seen.

## TLS

Give the initiator an `SSLSettings` and the acceptor a `ServerSSLSettings`, each with a `javax.net.ssl.SSLContext`
built from your keystore and truststore. Without one, the connection is in clear.

```java
SSLSettings clientTls = SSLSettings.builder()
        .sslContext(clientSslContext)
        .engineSetupForSecureSession(sslEngine -> {
            SSLParameters parameters = sslEngine.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            sslEngine.setSSLParameters(parameters);
        })
        .build();

ServerSSLSettings serverTls = ServerSSLSettings.builder()
        .sslContext(serverSslContext)
        .needClientAuth(true)
        .build();
```

The initiator takes `sslSettings(clientTls)`, the acceptor `serverSSLSettings(serverTls)`.

- **The server's host name is not checked by default**: the initiator only requires a certificate its truststore
  trusts. `engineSetupForSecureSession` is the hook to set it on, as above, or any other `SSLEngine` parameter.
- **`needClientAuth`** refuses a client without a certificate; `wantClientAuth` asks for one and accepts without.
- **`handshakeTimeout`** (10 seconds) closes a connection whose handshake has not completed.
- **The handshake runs on the I/O thread that accepted the connection.** Give the acceptor an
  `acceptorIoWorkerGroup` of its own, so a handshake never delays the messages of running sessions.

In Spring Boot, `ssl.key-store-path`, `ssl.key-store-password`, `ssl.trust-store-path`, `ssl.trust-store-password` and
`ssl.protocol` (TLSv1.3 by default) under an acceptor or initiator build the context, or `ssl.ssl-context-bean` names
one; `ssl.need-client-auth` and `ssl.want-client-auth` are the acceptor's.

## I/O threads

Each acceptor and initiator without an `ioWorkersGroup` creates its own one-thread group, so the threads add up: the
quickstart, with an acceptor and an initiator, runs two. Build a group once and hand it to several to share its
threads; it stops with the last of them:

```java
IOWorkersGroup ioWorkers = IOWorkersGroupSettings.builder()
        .ioThreadGroup(IOWorkersGroupSettings.IOThreadGroup.builder()
                .ioThreadCount(2)
                .build())
        .build().newInstance();

FixAcceptor acceptor = engine.newAcceptor(FixAcceptorBuilder.builder()
        .ioWorkersGroup(ioWorkers)
        // the rest of the acceptor
        .build()).start();

FixInitiator initiator = engine.newInitiator(FixInitiatorBuilder.builder()
        .ioWorkersGroup(ioWorkers)
        // the rest of the initiator
        .build()).start();
```

[Threading model](threading-model.md) says what runs on these threads, and
[Tuning for latency](tuning-for-latency.md#2-choose-where-the-cpu-goes) how they wait. `messageExecutorSettings`, set
here too, configures the threads that take work off them (see
[Getting work off the I/O thread](threading-model.md#getting-work-off-the-io-thread-messageexecutor)), and
`scheduledExecutorService` replaces the one-thread scheduler that runs heartbeats and timeouts.

## Socket settings

`ioSettings` applies to every connection of the acceptor or initiator:

| `IOSettings`                              | default          |                                                                                                              |
|-------------------------------------------|------------------|--------------------------------------------------------------------------------------------------------------|
| `readBufferSize`, `maxReadBufferSize`     | 8 KB, 1 MB       | the largest message received; see [Message size limits](configuring-sessions.md#message-size-limits)         |
| `tasksRingBufferSize`                     | 32               | sends queued from other threads; see [Sending a message](sending-messages.md)                                |
| `writeHighWatermark`, `writeLowWatermark` | 32 MiB, 8 KiB    | see [When the peer reads slower than you send](sending-messages.md#when-the-peer-reads-slower-than-you-send) |
| `socketOptions`                           | `TCP_NODELAY` on | `StandardSocketOptions` set on every socket                                                                  |

**Setting `socketOptions` replaces the default**: a map without `TCP_NODELAY` leaves Nagle's algorithm on, and a
small message can wait for the peer to acknowledge the previous one. Include it:

```java
IOSettings ioSettings = IOSettings.builder()
        .socketOptions(Map.of(
                StandardSocketOptions.TCP_NODELAY, true,
                StandardSocketOptions.SO_SNDBUF, 1 << 20))
        .build();
```

## Stopping

```java
initiator.stop();
acceptor.stop();
engine.stop(Deadline.of(Duration.ofSeconds(5)));
```

`stop()` logs each session out, waiting at most `shutdownMaxDelay` (20 seconds by default), then closes its
connection. The application sees `onSessionPreDestroy`, the logout, then `onSessionDestroyed` (see
[A session from start to end](fix-application.md#a-session-from-start-to-end)). `engine.stop` stops every acceptor and
initiator still running, then the stores, loggers and plugins, all within its deadline; stopping the connectors first,
as above, gives each its own `shutdownMaxDelay`.

The engine installs no shutdown hook: a plain Java application calls `stop` from its own. Under Spring Boot, the
engine stops with the application context.
