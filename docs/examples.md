# Examples

Runnable programs, smallest first. All but `high-availability` start both sides of a FIX session in one process, so
there is nothing to install and nothing to connect to.

## Running one

Each example has a launcher script beside it, a plain `java` with the [JVM flags](tuning-for-latency.md#1-jvm-flags)
set, on the jar its module's `package` phase builds. From the repository root:

```bash
./mvnw package -DskipTests -pl examples/staffix-api-examples -am
cd examples/staffix-api-examples
./TradingExample.sh --help
```

All but the quickstart are [picocli](https://picocli.info) commands sharing [`examples-core`](../examples/examples-core), which
handles options, several clients, optional persistence and profiling: `--help` lists the options, and anything appended
to the script reaches the example.

`spring-boot-starter-example` is the exception: the Spring Boot plugin repackages its jar at `install`, so build it with
`./mvnw install -DskipTests -pl examples/spring-boot-starter-example -am`, and it takes Spring's arguments.

Without packaging, `./mvnw compile exec:java -pl <module> -Dexec.mainClass=<class>` runs an example in Maven's own JVM:
the JVM flags then go in `MAVEN_OPTS`, and `-q` would hide the example's own log lines.

## The examples

| example | what it shows | launcher |
|---------|---------------|----------|
| [`quickstart`](../examples/quickstart) | an acceptor and an initiator, a QuoteRequest and a Quote: see [Getting started](getting-started.md) | [`QuickstartExample.sh`](../examples/quickstart/QuickstartExample.sh) |
| [`staffix-api-examples`](../examples/staffix-api-examples) → `SessionLifecycleExample` | every `FixApplication` callback of a session's life, driven by a schedule; [below](#sessionlifecycleexample) | [`SessionLifecycleExample.sh`](../examples/staffix-api-examples/SessionLifecycleExample.sh) |
| [`staffix-api-examples`](../examples/staffix-api-examples) → `QuoteRequestExample` | quote request and response streaming, user-defined fields, cached and thread-local field decoding | [`QuoteRequests.sh`](../examples/staffix-api-examples/QuoteRequests.sh) |
| [`staffix-api-examples`](../examples/staffix-api-examples) → `TradingExample` | NewOrderSingle and ExecutionReport | [`TradingExample.sh`](../examples/staffix-api-examples/TradingExample.sh) |
| [`staffix-api-examples`](../examples/staffix-api-examples) → `MarketDataStreamerExample` | MarketDataSnapshotFullRefresh streaming, routed per symbol with a `MessageExecutor` | [`MarkedDataStreamer.sh`](../examples/staffix-api-examples/MarkedDataStreamer.sh) |
| [`plugin-api`](../examples/plugin-api) | a session plugin stamping a user-defined field on every outbound Email, both applications unaware of it; walked through in [Session plugins](session-plugins.md#the-whole-thing-running) | [`PluginApiExample.sh`](../examples/plugin-api/PluginApiExample.sh) |
| [`alerting`](../examples/alerting) | an application's own probes; [below](#alerting) | [`AlertingExample.sh`](../examples/alerting/AlertingExample.sh) |
| [`file-session-settings`](../examples/file-session-settings) | sessions in YAML files: the acceptor's read from a directory, the initiators' from the classpath | [`FileSessionSettingsExample.sh`](../examples/file-session-settings/FileSessionSettingsExample.sh) |
| [`spring-boot-starter-example`](../examples/spring-boot-starter-example) | acceptor and initiator declared in `application.properties`, the application supplying only its `FixApplication` beans | [`SpringBootExample.sh`](../examples/spring-boot-starter-example/SpringBootExample.sh) |
| [`high-availability`](../examples/high-availability) | an acceptor pair elected by primos with a witness, one process per node: kill the leader, restart it, stop it cleanly | [its README](../examples/high-availability/README.md) |
| [`advanced-monitoring`](../examples/advanced-monitoring) | metrics, logs and traces exported over OTLP to the [Grafana stack](../monitoring/grafana) | [`MetricsLogsTracesExample.sh`](../examples/advanced-monitoring/MetricsLogsTracesExample.sh) |

`staffix-api-examples` has three more launchers of `TradingExample`:

- [`ToastMyCpuExample.sh`](../examples/staffix-api-examples/ToastMyCpuExample.sh): no store, no logger and busy spinning, the
  engine flat out.
- [`TradingExampleWithSyncJDBCStore.sh`](../examples/staffix-api-examples/TradingExampleWithSyncJDBCStore.sh) and
  [`TradingExampleWithAsyncJDBCStore.sh`](../examples/staffix-api-examples/TradingExampleWithAsyncJDBCStore.sh): every message
  stored in PostgreSQL, started by Testcontainers (Docker must be running), written on the session thread or behind the
  [async store](stores-and-loggers.md#taking-io-off-the-session-thread). Compare the `Received N execution reports/s`
  lines: the async store's is about twice the other's, since the session no longer waits for the database.

## `SessionLifecycleExample`

`SessionLifecycleExample` is the one to run after `quickstart`, and the only one of these that is about the session
rather than about messages: it sends no business message at all, implements every `FixApplication` callback with a
single log line, and lets a schedule drive the session through its whole life in about fifteen seconds. The trick is
that the schedule is not configured trading hours: it is **computed from the wall clock when the example starts**, a
window opening two seconds from now and closing five seconds later, then a second one after a three-second gap (`-w`,
`-g` and `-u` change those three numbers). Everything the log shows follows from it: the engine logs the
session on when the window opens, logs it out when it closes, brings it back when it reopens, and the run ends with
the engine being stopped while the session is up, so the shutdown path is in the output too.

```
12:00:17.083 [acceptor ] setup: decoders are asked for on acceptor-session-1, before anything else. This application maps none
12:00:17.085 [acceptor ] onSessionCreated: acceptor-session-1 exists and its plugins are up, nothing is connected yet
12:00:17.125 [initiator] setup: decoders are asked for on initiator-session-1, before anything else. This application maps none
12:00:17.125 [initiator] onSessionCreated: initiator-session-1 exists and its plugins are up, nothing is connected yet
12:00:19.171 [initiator] onInsideSessionTime: the schedule window is open, the session may come up
12:00:19.189 [acceptor ] onFixSessionAccepted: a connection is bound to acceptor-session-1
12:00:19.191 [acceptor ] validateLogon: the peer's Logon is in, credentials would be checked here
12:00:19.193 [acceptor ] onLogon: the session is usable, sequence numbers are settled
12:00:19.193 [initiator] onLogon: the session is usable, sequence numbers are settled
12:00:20.006 [initiator] onHeartbeat: sent by the peer at 2026-08-17T10:00:20.003679Z
        ... a heartbeat a second, each with the onAdminMessageEncoding hook that let fields be added to it ...
12:00:22.506 [acceptor ] onPreOutsideSessionTime: the window closes in 773ms
12:00:23.502 [initiator] onOutsideSessionTime: the window is closed, the session logs out and stays down until it reopens
12:00:23.503 [initiator] onPreLogout: this end is sending a Logout, a last message could go out here - 'Outside of session timeframe'
12:00:23.503 [acceptor ] onPreLogout: this end is sending a Logout, a last message could go out here - 'Outside of session timeframe'
12:00:23.506 [initiator] onLogout: logged out - 'Outside of session timeframe' (Logout received)
12:00:23.506 [initiator] onDisconnected: the connection is gone
12:00:23.508 [acceptor ] onLogout: logged out - 'Outside of session timeframe' (Logout received)
12:00:23.508 [acceptor ] onDisconnected: the connection is gone
12:00:26.522 [initiator] onInsideSessionTime: the schedule window is open, the session may come up
12:00:26.525 [acceptor ] onLogon: the session is usable, sequence numbers are settled
        ... up again, until the engine is stopped ...
12:00:31.325 [initiator] onSessionPreDestroy: the session is going away; it may still be logged in, so a last message could go out here
12:00:31.326 [initiator] onPreLogout: this end is sending a Logout, a last message could go out here - 'Fix initiator stop'
12:00:31.326 [acceptor ] onPreLogout: the peer asked to log out, this end answers next, a last message could go out here - 'Fix initiator stop'
12:00:31.327 [initiator] onLogout: logged out - 'Fix initiator stop' (Logout received)
12:00:31.327 [initiator] onDisconnected: the connection is gone
12:00:31.327 [acceptor ] onLogout: logged out - 'Fix initiator stop' (Logout received)
12:00:31.327 [acceptor ] onDisconnected: the connection is gone
12:00:31.380 [acceptor ] onSessionDestroyed: logged out and past sending anything
12:00:31.390 [acceptor ] destroy: the application itself is being discarded
```

Two things that output teaches by omission. There is no `onConnected` on `FixApplication`: the TCP connection is not
a session-layer event, an acceptor learns of it through `FixSessionEventsListener.onFixSessionAccepted` (logged above
next to the application callbacks) and an initiator only ever sees the logon that follows. And the engine says
`has no incoming FixMessageDecoder` once per session on the way up, because this application maps none, which is
expected here, where session-level messages are the whole subject, and a sign of a missing decoder anywhere else.

Unlike the others it does not wait for a keypress before starting, and ignores `-d`: its windows are computed at
startup, so a run held at a prompt would begin with its schedule already in the past.

## `alerting`

The initiator sends orders in bursts, with pauses of 1, 6 and 20 seconds between them. The acceptor's application adds
four probes when its session is created: `order-flow`, an evaluator of its own warning after 4 seconds without an
order and turning major after 10; `order-rate`, an alerting counter; `order-latency`, an alerting timer on the p95 from
an order's TransactTime to its decoding; and `large-order`, an alert raised from code on an order above 10000, with a
label and a runbook URL. The SLF4J alerts publisher logs each change, here `order-flow`'s:

```
14.648 [WARN ] Alert RAISED on session acceptor.acceptor-session-1, probe order-flow (...): WARNING no order for more than 4s
16.642 [INFO ] Alert CLEARED on session acceptor.acceptor-session-1, probe order-flow (...): WARNING no order for more than 4s
20.642 [WARN ] Alert RAISED on session acceptor.acceptor-session-1, probe order-flow (...): WARNING no order for more than 4s
25.642 [WARN ] Alert REMINDED on session acceptor.acceptor-session-1, probe order-flow (...): WARNING no order for more than 4s
26.642 [ERROR] Alert CHANGED on session acceptor.acceptor-session-1, probe order-flow (...): MAJOR no order for more than 10s
31.642 [ERROR] Alert REMINDED on session acceptor.acceptor-session-1, probe order-flow (...): MAJOR no order for more than 10s
36.642 [INFO ] Alert CLEARED on session acceptor.acceptor-session-1, probe order-flow (...): MAJOR no order for more than 10s
```

[Alerting](alerting.md) explains each kind of probe; `--help` lists the thresholds, pauses and burst sizes.
