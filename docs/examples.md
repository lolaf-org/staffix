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
| [`staffix-api-examples`](../examples/staffix-api-examples) → `SessionLifecycleExample` | every `FixApplication` callback of a session's life, driven by a schedule; walked through in [Writing a FixApplication](fix-application.md#a-session-from-start-to-end) | [`SessionLifecycleExample.sh`](../examples/staffix-api-examples/SessionLifecycleExample.sh) |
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
