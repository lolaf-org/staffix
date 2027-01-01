# Changelog

All notable changes to this project are recorded here, in the format of
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). This project adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

Each released version needs its own `## [x.y.z] - YYYY-MM-DD` heading here **before** the release is
cut: the release workflow refuses to run without one, and the GitHub Release for the tag is created
with that section as its body. Write it in the commit that precedes the release, together with the
matching `[x.y.z]:` link definition at the foot of the file.

There is deliberately no `[Unreleased]` section, which is where Keep a Changelog would collect notes
between releases. A section is written when the version it belongs to is being cut, so its heading
carries the right number and date the first time and the workflow's check has exactly one heading it
could mean.

## [0.9.3] - 2027-01-01

**In short:** message stores, loggers and plugins can be added, replaced and removed while the engine runs, and kept in
YAML files or a database. One async messages pipeline replaces the async store and the async logger. Settings are
checked before the engine starts, and many fixes make logons, sequence resets and settings reloads more reliable.

**Before upgrading from 0.9.2**, read the entries marked **Breaking**, empty the queues of the async store and logger,
and plan to update all the nodes of a high availability cluster together.

### Added

- **Components change while the engine runs**, without a restart, through `AdminApi`, the HTTP admin API or the staffix
  admin console: message stores, message loggers, messages pipelines, alerts publishers and session plugins. They can be
  tried first. See [Changing components while the engine
  runs](docs/components-stores.md#changing-components-while-the-engine-runs).
- **Components kept in YAML files or in a database**, with `staffix-components-store-file-impl` and
  `staffix-components-store-jdbc-impl`, each with its Spring Boot module. Changes made while the engine runs are saved
  there. See [Components stores](docs/components-stores.md).
- **The async messages pipeline, `staffix-messages-pipeline-async-impl`**, takes storing and logging off the session's
  thread: the session writes each message once to a queue on local disk, and a slow or failing store or logger holds
  back neither the session nor the other. See [Taking I/O off the session
  thread](docs/stores-and-loggers.md#taking-io-off-the-session-thread).
- **A BOM, `staffix-bom`**, to declare staffix modules without a version. See [Getting
  started](docs/getting-started.md#add-staffix-to-a-project).
- **Your own components can describe and check their settings**, with the annotations of
  `org.lolaf.staffix.api.metadata`, such as `@Positive` and `@Secret`, and `ComponentSettings.validate()`.
  `staffix-component-metadata-maven-plugin`, now published, lets the admin console make a form of them. See [The
  settings](docs/writing-components.md#the-settings).
- **An object given to the engine can say which components it is for**, with `ObjectRef.forComponents` or
  `@ForComponents` on a Spring bean, so the database of one store is not given to another by mistake. See [Objects of
  your application](docs/getting-started.md#objects-of-your-application).
- **Busy polling of the network card**, for the lowest latency between two hosts, on Linux 6.9 or later. See [Tuning for
  latency](docs/tuning-for-latency.md#2-choose-where-the-cpu-goes).
- **High availability: `asyncBatchDelay` and `asyncAckInterval`** trade replication delay for less CPU on `ASYNC`
  sessions. See [High availability settings](docs/high-availability-settings.md).
- **High availability: a warning when a leader stops with no follower in sync** to take over.
- **Spring Boot properties for the round trip time and clock offset metrics**, which were only available in Java. See
  [The line's meters](docs/monitoring.md#the-lines-meters).
- **`FixSessionPlugin.isUsing`** lets a plugin tell which callbacks it needs, so the session does no work for the
  others. See [Not making the session pay](docs/session-plugins.md#not-making-the-session-pay).
- **`getShortName` on a store or logger**, such as `JDBC`, names it in the logs and alerts.
- **Test kits for stores of your own that save settings**, checking that they keep `${...}` placeholders, in the `tests`
  jars of `staffix-sessions-settings-store-test-kit` and `staffix-components-store-test-kit`.
- **The settings schemas give the format of times, time zones and addresses**, so an editor can check them or offer a
  picker, and the default of `fixTSession`.
- **An engine too old for its admin console stops announcing itself** and logs the version the console needs. `POST
  v1/announce` makes it try again.

### Changed

- **Breaking: components are declared in a components store, no longer on `FixEngineBuilder`.** Add
  `staffix-components-store-memory-impl` and move `fixMessagesStore`, `fixMessagesLogger`, `fixAlertsPublisher` and
  `fixSessionsPlugin` to `MemoryComponentsStoreSettings`, passed to `componentsStore`. Nothing to change in Spring Boot.
  See [The engine](docs/getting-started.md#the-engine).
- **Breaking: in Java, the settings of components and session settings stores name your objects instead of holding
  them.** Register a `DataSource`, an `SSLContext`, an executor or a filter with `FixEngineBuilder.registerObject`, and
  give the setting its `ObjectRef`. See [Objects of your
  application](docs/getting-started.md#objects-of-your-application). With it:
    - functions have interfaces of their own, such as `StoredMessageFilter`, `LoggedMessageFilter` or
      `HttpSenderFactory`, also for the classes named by the system properties
      `org.lolaf.staffix.otlp.httpSenderFactory` and `grpcSenderFactory`;
    - `meterRegistrySupplier` is now `meterRegistry`, `otleSamplerSupplier` is `sampler`, and
      `consumerIdleStrategySupplier` and `producerIdleStrategySupplier` lose their `Supplier`;
    - the file logger's `lineFormat` is `PLAIN` or `LOGFMT`, or your own with `customLineFormat`; the demux logger takes
      the settings of the loggers it wraps.
- **Breaking: three Spring Boot properties are renamed**, and the old names are ignored without an error:
  `otle-sampler-supplier-bean` is now `sampler-bean`, `consumer-idle-strategy-supplier-bean` is
  `consumer-idle-strategy-bean` and `producer-idle-strategy-supplier-bean` is `producer-idle-strategy-bean`. The beans
  named by properties must be of the new interfaces.
- **Breaking: wrong settings stop the engine from starting**, with one error naming them all, where they failed later or
  were accepted: values out of their limits, an OTLP or Alertmanager URL that is not `http` or `https`, a directory that
  cannot be written to, metrics without a `meterRegistry`, a malformed admin console URL or `jmxDomain`.
- **Breaking: a list in a session file replaces the one of `default.yaml`**, where the two were joined; the same goes
  for the `defaults` of the Spring Boot memory store. **Check the files that hold `allowedAddresses: []`**, which
  staffix writes when it saves a session without any: the session now accepts connections from anywhere, even when
  `default.yaml` lists addresses. Remove the line to take these. See [Sharing settings with
  `default.yaml`](docs/session-settings-stores.md#sharing-settings-with-defaultyaml).
- **Breaking: an application packaged as a single jar must merge its `META-INF/services` files**, or the engine does not
  start. Nothing to change for a Spring Boot executable jar. See [Packaging as a single
  jar](docs/getting-started.md#packaging-as-a-single-jar).
- **Breaking: `clockOffsetCorrection` replaces `sendingTimeToWireDelay`**, which was applied in the wrong direction. A
  settings file with the old name no longer loads, the Spring Boot property is now `clock-offset-correction`, and the
  old value does not carry over: measure it again. See [Calibrating
  `clockOffsetCorrection`](docs/network-monitoring.md#calibrating-clockoffsetcorrection).
- **Breaking: an initiator stays started when its session fails to start** after a `switchTo` or a change of settings,
  and runs again once one works. Code calling `start()` to retry must call `stop()` first.
- **Breaking for your own components: every factory implements `ComponentFactory`** and is named in
  `META-INF/services/org.lolaf.staffix.api.components.ComponentFactory`. Its `newInstance` also takes an
  `ObjectRegistry`, `ComponentSettings` replaces `InstanceProvider`, and an `AdminApiExporter`, a `FixEngineHa` or a
  `LeaderElection` must implement `getInstanceId`. The factories of staffix's own components are all named `Factory`.
  See [Writing your own components](docs/writing-components.md).
- **Breaking for your own session plugins: four callbacks take one more argument, `endTimeInNanos`**:
  `onMessageDecodingFinished`, `onMessageReceived`, `onMessageEncodingFinished` and `onMessageSent`. Without
  `@Override`, a method with the old arguments still compiles but is never called. See [The
  callbacks](docs/session-plugins.md#the-callbacks).
- **Breaking for your own session settings store, if it does not extend `AbstractFixSessionSettingsStore`:** implement
  `forget`. For one that does, a reload now calls `onAdopt` and `onForget` instead of `onAdd`, `onUpdate` and
  `onRemove`.
- **Breaking for your own high availability implementation:** `FixEngineHa.newReplication`, which returns a
  `SessionReplication`, replaces `replicatingStore`, and `requireSettingsStoreWritable` and `onComponentAdded` must be
  implemented.
- **Breaking for code calling these methods:** `AdminApi.getComponentsSettings` replaces `getFixMessagesLoggersSettings`
  and `getFixSessionsPluginsSettings`; `FixMessageParser` takes a `FixMessageParserEventsListener` in place of a logger,
  whose `onMessageDecoded`, `onMessageDecodingFailed` and `onMessageRejects` have other arguments;
  `builtInTimerSettings` is keyed by the MsgType(35), such as `"D"`; `FixSessionSettingsProps` has `getX()` in place of
  `isX()` for the `advertise...OnLogon` options and for cancel on disconnect's `enabled`.
- **Close your `MeterRegistry` yourself, once the engine has stopped**, rather than with
  `stoppingMeterRegistryConsumer`: a metrics component replaced while the engine runs publishes to the same registry.
  See [Monitoring](docs/monitoring.md).
- **High availability: update all the nodes of a cluster together.** A leader on 0.9.2 can take a follower on 0.9.3 for
  a hung one, and drop it.
- **High availability: replicating `ASYNC` sessions uses less CPU**, and a message a `SYNC` session sends while it has
  no connection no longer waits for the follower. See [Replication modes](docs/high-availability.md#replication-modes).
- **Session metrics cost less on the session's thread.**
- **The HTTP admin API shows a `${...}` placeholder rather than its value**, in the settings of sessions and components.
- **A received message that completes a resend or is rejected is logged before what it triggers**, and a message that
  fails to be sent is logged as an event even when outgoing messages are not logged.

### Removed

- **Breaking: the async store and the async logger**, with their Spring Boot modules and `staffix-messages-core-async`.
  Name the store or logger they wrapped, and declare an async messages pipeline under `default`, which takes both off
  the session's thread. See [Taking I/O off the session
  thread](docs/stores-and-loggers.md#taking-io-off-the-session-thread).
    - **The pipeline does not read the old queues**: what is left in them is never stored or logged. Before upgrading,
      stop the engine with a deadline long enough to empty them, and check that each queue's stop log line reports no
      unprocessed elements.
    - Settings renamed: `asyncQueueDirectory` is `queue.directory`, `rollCycleProvider` is `queue.rollCycle`,
      `builderConfigurer` is `queue.queueCustomizer`, `queueSizeThresholdsSettings` is `queueSizeThresholds`,
      `findWaitForEmptyQueueTimeout` is `findWaitTimeout`, `readerThreadMaxEventsProcessingPerStore` is
      `readerThreadMaxEventsPerSession`, `logByteBufferSize` is `messageByteBufferSize`, and
      `underlyingStoreResourceWatchTaskCheckDelay` and its logger equivalent are `resourceCheckInterval`.
    - In your dashboards, `async.queue.pretouch.missed.pages` replaces the `async.store` and `async.logger` counters.
- **`FixMessagesLogger.LogEventType.getCode` and `from`.**
- **The Jakarta Validation and Hibernate Validator dependencies** of the file and JDBC session settings stores.

### Fixed

Logons and sequence numbers:

- Messages received while `validateLogon` was still checking a logon were lost. They now reach your application after
  `onLogon`. See [Checking a logon](docs/fix-application.md#checking-a-logon).
- A peer that logged out while its logon was being checked could still be logged on.
- A refused logon could reset the sequence numbers, or hold back the messages of the next logon for up to the resend
  timeout.
- Resetting the sequence numbers of a connected session could lose messages and log the session out.
- `LOGOUT_LOGON_RESET_NUM_FLAG` did nothing on a session that was logged out. A reset that cannot be done is now refused
  with the reason.
- An initiator could start on old settings, when they had changed while it was stopped.
- An acceptor that failed to start, as on a port in use, could not be started again.
- A misspelled `timeZone` was read as GMT; it is now refused.

Stores and loggers:

- The JDBC message store and the JDBC session settings store lost what they saved on a data source with auto-commit off.
- A resend from a full in-memory message store could fail and log the session out.
- Changing `blocksCount` or `blockSize` of a file message store that has messages could stop a session from starting, or
  skip messages in a resend. Start a file written by 0.9.2 once on 0.9.3 before changing them. See [On
  file](docs/stores-and-loggers.md#on-file).
- A store's `messageFilter` could not read the content of the message.
- Only the first logger behind the demux logger got the whole message, and the demux logger's own filter and obfuscators
  had no effect.
- The OTLP messages logger stopped logging for good after a stop and a start.
- An OTLP `logsFlushDelay` or a JDBC `pruningCheckInterval` under a millisecond stopped sessions from starting.
- The Jetty gRPC sender ignored its `authenticator`.

Session settings:

- A session that failed to start on settings given through the admin API disappeared, or could not be added again. What
  was there is now put back.
- A reload could stop halfway on a session that could not start, or refuse the new value of a placeholder.
- Changing a session's id in its file or table row, then reloading, deleted the file or row.
- Changing a session's id through the HTTP admin API saved its secrets in clear, and errors could show secrets or the
  values of placeholders.
- A `${...}` placeholder sent through the HTTP admin API was taken as the value itself, and one could not be replaced by
  a plain value. See [Values from system properties and environment
  variables](docs/session-settings-stores.md#values-from-system-properties-and-environment-variables).
- An address removed from a session through the admin API was allowed again at the next start when `default.yaml` had
  it, and a blank allowed address was read as the loopback one.
- A session file could not set a time zone when `default.yaml` did, nor only some of `cancelOnDisconnectSettings`.
- A crash while a session file was saved could leave half of it. A new file is now only readable by its owner.
- Spring Boot: the `defaults` of the memory store replaced what a session set. See [The memory
  store](docs/session-settings-stores.md#the-memory-store).
- Spring Boot: a session removed at runtime came back at the next start, with Actuator or a
  `FixSessionSettingsPostProcessor` bean.

High availability:

- A follower catching up could miss a message sent meanwhile, and be reported in sync without it. A `SYNC` session now
  stores a message before sending it: a store forcing its writes to disk adds that time to each send, unless it is
  behind the async messages pipeline. See [Replication modes](docs/high-availability.md#replication-modes).
- A switchover could pick a follower in maintenance and interrupt the sessions for nothing. When no follower can take
  over, it now answers `ELECTION_REFUSES_SUCCESSOR` and logs no session out.
- A leader stopping while its follower was still catching up could wait for the whole `handOverTimeout`, 5 seconds by
  default.
- Stopping a node could leave its replication connection open, and log "CRITICAL: uncaught exception in IO Thread".

Monitoring, tracing and alerting:

- The round trip time and clock offset were wrong on a session whose store or logger writes synchronously, and a delayed
  answer moved the clock offset. See [What the numbers are and are
  not](docs/network-monitoring.md#what-the-numbers-are-and-are-not).
- Latency timers behind the async wrapper included the time spent in its queue: expect lower values on your dashboards.
- Spring Boot: any `built-in-timer-settings` property stopped the application from starting. Write the message type in
  brackets, as in `built-in-timer-settings.[D].max-expected-value`. See [Shaping the
  timers](docs/monitoring.md#shaping-the-timers).
- With W3C trace propagation on, a malformed trace context, or a message without a span, could break the decoding of the
  message. See [Tracing](docs/tracing.md#across-organisations-w3c-trace-context).
- Tracing did not start with its export retries turned off.
- `session.logon.status` was wrong after a metrics plugin was stopped and started, and a session behind the async
  wrapper could lose its metrics when its settings changed.
- The alert of a store that is down went back to `WARNING` too early and could outlast the outage, and a cleared alert
  could be reported once more.

HTTP admin API:

- It did not answer during a switchover or a change to a session, or while a client left its request unfinished. A
  request now has 30 seconds to arrive, a limit that applies to every JDK HTTP server of the JVM.
- `GET status` answered 409 on an engine with initiators that had stopped leading.
- Application settings whose name contains `apiKey` or `authorization` were shown in clear.
- It closed the connection without an answer when the engine failed on a Java error, such as a missing class; it now
  answers 500.

Starting and stopping components:

- A stop during a start could fail and leave a thread running; it now waits for the start to end.
- A component whose start failed on a missing class could not be started again, and a metrics or tracing plugin that
  failed to start left its exporter or registry open.
- A session was gone until the engine restarted when its store or logger failed to close after a change to its settings.
- A session naming a missing plugin could fail with "Duplicate key" rather than an error saying so.

Dictionaries:

- Generating a dictionary from FIX Orchestra could take more than a minute of each build; it now takes seconds.

## [0.9.2] - 2026-12-01

### Added

- **High availability.** Two or more engines run the same sessions: the leader runs them and replicates every store
  write to its followers, one of which takes over if the leader fails. A follower can be a local standby or a
  disaster-recovery copy far away. Each session chooses how far a send waits for the followers, from not at all to
  until its sync followers have stored the message. A planned switchover hands the sessions to the follower of your
  choice, and the
  leader is elected by primos or by an election of your own. Modules `staffix-ha-impl`, `staffix-ha-primos` and their
  Spring Boot modules; see [High availability](docs/high-availability.md), including what it does not do.
    - **Session settings reach the followers**: a session added, changed or removed on the leader is applied on the
      followers too. On by default; `sessionSettingsReplicated` turns it off.
    - **The replication can be encrypted**, with a secret the engines share, and a running cluster can move to
      encryption one engine at a time. See
      [Encrypting the replication](docs/high-availability.md#encrypting-the-replication).
    - **It can be watched and driven** through the admin API, HTTP and JMX: status, switchover, maintenance mode and
      re-sync of a follower, `ha.*` meters, and alerts when a follower is missing, behind or dropped.
- **Messages larger than 8 KB are received**, up to 1 MB by default: `IOSettings.maxReadBufferSize`.
- **The JDBC session settings store accepts `${...}` placeholders**, as the file store does.
- **The async store and logger keep page faults off the session thread**, which makes their slowest calls much
  faster. On by default; see [Tuning the async queue](docs/async-queue-tuning.md).
- **Lost messages are counted and alerted on**: a message a store gives up on counts in `getLostWrites()` and raises
  the `messages-lost` alert.
- **The engine's own components have meters and probes**, beside the sessions': `GET engine/meters` and
  `engine/{component}/probes` in the HTTP admin API, and JMX.
- **Applications can publish counters** with `FixSessionsMonitoringContext.getCounter`, and alert on their own
  counters, timers and gauges with `AlertingCounter`, `AlertingTimer` and `AlertingGauge`.
- **The file messages logger can write logfmt lines** (`lineFormat`, or `line-format=logfmt` in Spring Boot), which a
  log shipper can send to Loki with the same attributes as the OTLP messages logger.
- **`ProbeEvaluator.reset()`** lets an evaluator forget what it measured when its session logs back in.
- **The admin API shows whether a probe runs only while logged in** (`onlyWhileActive`) and whether it is waiting for
  a logon (`suspended`).
- **A session tells when a settings update is waiting for its next connection**:
  `FixSession.hasPendingSettingsUpdate()`, also in the HTTP and JMX admin APIs.
- **A batching message store can store a batch and the sequence numbers in one call**, with
  `BatchingFixSessionMessagesStore.storeSentFixMessagesAndSeqNums`; the JDBC store does it in one transaction. A store
  of your own needs no change.

### Changed

- **Updating a connected session's settings no longer restarts it** unless you ask: it takes them when it next
  connects. `AdminApi.updateFixSessionSettings` and `reloadFixSessionsSettingsStore` take a new `restart` argument,
  and the HTTP calls require `restart=true` or `restart=false`.
- **Removing a session's settings always stops the session.** For an initiator only that session stops, where the
  whole initiator used to.
- **Probes an application adds run only while their session is logged in.** Build one with `onlyWhileActive(false)`
  to keep it running while logged out.
- **Probes and alerts belong to a scope**, a session or an engine component: `FixSessionProbes` is now `Probes`,
  `SessionProbeState` is `ScopedProbeState`, the `AdminApi` probe methods take a `ProbeScope` or a `ProbeId`, and
  `AlertEvent` gives `getSource()` and `getProbeId()`.
- **The Alertmanager label `engine` is now `source`**: update the routes and silences that match on it.
- **The HTTP admin API's `GET meters` is now `GET sessions/meters`.**
- **`ProbeState.getLastEvaluation()` returns an `Optional<Instant>`.**
- **The file messages store has a new file format**, the same on every machine. It refuses a file written by 0.9.1 or
  older: delete it, which resets the session's sequence numbers. `blockSize` must now be a multiple of 8.
- **The file messages store no longer reads its whole file to find messages**, so a resend from a large file is faster.
- **The file messages logger's line prefixes moved** from `FileMessagesLoggerSettings` to `PlainFileLogLineFormat`,
  and their Spring Boot properties under `plain.`.
- **`IdleStrategySelectStrategy` takes a `Supplier<IdleStrategy>`** (betty 0.9.4): write
  `new IdleStrategySelectStrategy(BackoffIdleStrategy::new)`.
- **An encoder that is not reusable refuses a second message** with an `IllegalStateException`: take it from a pool
  or call `asReusable()`.
- **`MessageType` has a new method, `codeHash()`**, which must return `Hashing.hash(code())`.
- **A custom session settings store extending `AbstractFixSessionSettingsStore` manages only its storage**: remove
  `getSettings()` and `find()`, rename `load()` to `onLoad()`, return the settings from `onAdd` and `onUpdate`, and
  call `hold(settings)` at start.
- **Placeholders stay placeholders** when a session is written back to a file, and a `${...}` value in a JDBC
  settings row is now resolved, failing the load if nothing resolves it.
- **FIX 4.3 treats BusinessMessageReject as an application message**, as other versions do. Generated packages no
  longer contain a `BusinessMessageRejectEncoder`: use `FixSession.sendBusinessMessageReject`.
- **Stopping the engine no longer closes the application's `MeterRegistry`**: pass `MeterRegistry::close` as
  `stoppingMeterRegistryConsumer` to close it.
- **The JDBC messages store prunes large tables in small batches**, rather than in one long transaction.
- **The OTLP messages logger sets `fix.mt` on a message type the dictionary does not declare.**

### Removed

- **`FixSessionId.invert()`**.
- **The session settings `restartLiveSessionOnUpdate` and `disconnectOnRemove`**: the admin call now decides whether a
  session restarts. A settings file that still sets them fails to load; delete those lines.

### Fixed

- A session's message store could be closed while its IO thread was still handling a message, losing the writes that
  followed.
- Settings updated while an initiator was disconnected, or without restarting a connected session, were ignored until
  the session was restarted.
- A session logged out or logged on from the admin API lost that state when its settings were updated.
- Updating a session whose id exists as both an acceptor and an initiator dropped the other one.
- A message larger than 8 KB stalled the session, and over TLS one larger than about 16 KB ended it.
- An initiator could log on with its CompIDs swapped when an acceptor in the same JVM had created the opposite
  session first.
- A dictionary missing a session message, or an async store or logger configured in Java without a queue directory or
  what it wraps, failed with a `NullPointerException` instead of an error saying what is missing.
- A project depending only on `staffix-spring-boot-starter` failed to start with "Unable to find any SPI instance".
- A JDBC messages store behind the async store, with `maxMessagesPerSession` set, failed every session's start; an
  OTLP messages logger behind the async logger kept its thread after the engine stopped.
- The JVM warmup failed when the alerts publisher was not registered as `default`.
- The session settings JSON Schema accepted invalid durations such as `P` and `PT`.
- A YAML session file ignored some `default.yaml` values, and encoded into heap buffers where the default is direct.
- The memory and file messages stores could resend a wrong or torn message when the session kept sending during the
  resend; such a message is now gap filled.
- The file messages store's `syncWrites` did not make writes durable against an OS crash or a power loss. It now does,
  at a latency cost.
- The async messages store could fail a resend, logging the session out, when the session kept sending.
- The JDBC messages store read a whole resend range into memory on PostgreSQL, and 10 rows per round trip on Oracle.
  It now streams it, `findFetchSize` rows at a time.
- The async messages store could lose writes when the engine stopped or crashed during a storage outage.
- The HTTP admin API's OpenAPI document described the sessions of `GET status` with the wrong fields.

## [0.9.1] - 2026-10-14

### Added

- **An HTTP admin API** (`staffix-admin-api-http-impl`, `staffix-admin-api-http-spring-boot`) serves every session's
  state, settings, meters and operations as JSON, behind a bearer token, for the
  [staffix admin console](https://github.com/lolaf-org/staffix-admin).
- **Sessions can be added, edited and removed at runtime**, through `AdminApi` or the HTTP admin API.
- **`AdminApi` lists an acceptor's sessions, the components a session can use and each session's meters**, and
  `sendFixMessages` sends several messages in order.
- **`FixSession.getStatus()`** says whether a session is logged in, or logged out by an operator, outside session time
  or inside it.
- **Secret session settings**, declared with `FixApplicationSessionSettingDescriptor.secret`, are never shown by the
  HTTP admin API.
- **An application can publish gauges** through `FixSessionsMonitoringContext.getGauge`.
- **Metrics, logs and traces carry the engine's id** (`fix.eid`), so same-named sessions in different engines can be
  told apart.
- **A generated FIX package ships its dictionary**, so the admin console can decode a session's messages.
- **Alerting.** Each session's probes are checked every second and their alerts sent to an alerts publisher. An
  application adds its own probes and raises its own alerts, by hand or on a rate of events; a probe can wait before
  raising, hold an alert through flapping, and carry labels and a runbook URL. See [Alerting](docs/alerting.md).
- **Built-in alerts** when a messages store or logger fails, when an async queue grows too deep, and when a session
  stays down inside its session time. A store or logger found down is skipped until it comes back, rather than
  blocking the session. See [When a store or logger fails](docs/stores-and-loggers.md#when-a-store-or-logger-fails).
- **An operator can clear an alert by hand**, over HTTP or JMX.
- **SLF4J and Prometheus Alertmanager alerts publishers**, each with a Spring Boot module.
- **Admin tools can see probes and alerts**, through `AdminApi`, the HTTP admin API and JMX.
- **A JDBC session settings store** (`staffix-sessions-settings-store-jdbc-impl`,
  `staffix-sessions-settings-store-jdbc-spring-boot`) keeps sessions in a database table that several engines can
  share. See [The JDBC store](docs/session-settings-stores.md#the-jdbc-store).

### Changed

- **A session is identified by its group and its name**, so two counterparties can each have a `trading` session.
  `FixSessionId.getId()` is now `getName()`, settings say `name` instead of `id`, and the group appears wherever a
  session is named: files, metrics, actuator paths, JMX.
- **A `FixApplication` declares its dictionary** with `getDictionaryId()`; a session whose FIX version does not match
  is refused when configured.
- **An initiator held logged out no longer connects**; it waits for `logon()`.
- **The desired state is `FixSessionDesiredState`, `LOGGED_IN` or `LOGGED_OUT`.** `CONNECTED` and `DISCONNECTED` are
  gone, and an acceptor held logged out answers a Logon with a Logout.
- **`FixSessionState` is no longer public**: use `isLoggedIn()`, `isConnected()` and `getStatus()`.
- **The `session.logon.state` gauge is now `session.logon.status`**, and the actuator reports `logonStatus`.
- **Message attributes are shorter and the same on metrics and logs**: `fix.mt` and `fix.md` (`i` or `o`).
- **Custom extensions have new methods to implement**: the engine's id and the session's probes are passed to
  messages stores, loggers and session plugins; settings stores implement `isPersistent()` and `bind(engineId)` (done
  for you by `AbstractFixSessionSettingsStore`); and messages stores must keep their sequence numbers in memory, never
  failing to return them.
- **The async store's queue thresholds are one depth per alert level** (`QueueSizeThresholdsSettings.thresholds`).
- **`FixInitiatorTargets` names the main target and the backups.**
- **Session settings files say `withinSessionTimeCheckInterval`**, like the Java and Spring Boot settings.
- **Session settings files must declare `schemaVersion: 1`**: add it to each YAML file, `default.yaml` included.
- **The session settings JSON schema documents every field and its default**, and ships in
  `staffix-sessions-settings-document` (classifier `schema`).
- **The HTTP admin API's `POST .../messages` takes a list.**
- **The DDL generator plugin is now `staffix-jdbc-ddl-generator-maven-plugin`**, and its required `schema` parameter
  picks the store: `MESSAGES` or `SESSIONS_SETTINGS`.
- **The OTLP messages logger needs protobuf-java 4.36.2 or later.** Spring Boot 4.1.1 downgrades it: set
  `protobuf-java.version` to 4.36.2.

### Removed

- **The `dictionaryId` session setting**: a session speaks its application's dictionary.
- **`FixSession.disconnect(String)`**: use `logoutPermanently(String)`.
- **`AdminApi.ResetFixSessionMode.LOGOUT_LOGON_REST_NUM_FLAG`**: use `LOGOUT_LOGON_RESET_NUM_FLAG`.
- **The async store's queue and resource listeners**: the same conditions are now alerts.

### Fixed

- The DDL generator plugin ignored `tablePrefix`.
- Two sessions with the same name in different groups overwrote each other's state, logs and metrics.
- Listing an acceptor's sessions during a settings reload could fail or return a partial list.
- A settings update the file store refused could leave the store out of step with the file.
- A session could fail to start with "Fix session application settings ... is missing" although it was configured.
- The Spring application factory could miss an application's `destroy()` call when sessions were created
  concurrently.
- The error for an unknown message store listed the settings stores.
- A disconnected session's status and health were wrong until it reconnected.
- An acceptor kept a connection that never sent a Logon open forever; it now closes it after
  `FixAcceptorBuilder.logonTimeout`.
- An acceptor refused a Logon split across several TCP segments.
- A Logon validated after its connection closed could log on the session's next connection.
- When the engine stopped, a push metrics registry could keep the session's last status instead of logged out.
- The OTLP messages logger could mislabel a session event as a message, or repeat a message's attributes.
- When an async store's or logger's database went down, every other session sharing its reader thread stopped
  persisting for a second.
- The async store and logger could lose messages around a database outage: a write failing just as the database came
  back, or a replay failing while it was still unstable, was dropped instead of retried.
- Stopping the engine while an async store's database was down could leak a thread.

## [0.9.0] - 2026-09-30

First public release. Staffix is a FIX engine for Java that treats latency as a correctness property: a full session
layer and type-safe encoders for every FIX version from 4.2 to FIX Latest, as an ordinary library in your process
rather than an infrastructure component to deploy. It runs on Java 11 or later, is compiled to Java 11 bytecode, and
rests on [ringos](https://github.com/lolaf-org/ringos) and [betty](https://github.com/lolaf-org/betty).

Measured against QuickFIX/J 3.0.1 on the same harness and settings: a round trip in half the time, a 99th percentile
faster than QuickFIX/J's median, and under one byte allocated per message against its sixteen kilobytes.

### Added

- **The engine.** `staffix-api` carries the abstractions — `FixInitiator`, `FixAcceptor`, `FixSession`,
  `FixApplication`, `FixMessageEncoder`, `DecodedFixMessage` — and `staffix-impl` is the session state machine:
  sequence numbers, resend handling, logon and logout, heartbeats, test requests and gap fill. Every validation
  switch is off by default and documents its own latency cost in its javadoc, so nothing optional is paid for
  unless it is asked for.
- **Generated FIX packages**, `staffix-fix-42` through `staffix-fix-50sp2`, `staffix-fixt-11` and
  `staffix-fix-latest` — type-safe encoders, field classes and message-type registries, generated from the FIX
  Trading Community's Orchestra repository cut at an exact version **and extension pack**, with the extension pack
  stated on the root element rather than left to be inferred. Deprecations the standard has declared are carried
  into `@Deprecated` on the generated fields, setters, groups and enum constants, so the compiler warns when you use
  something FIX has retired. `staffix-fix-latest` holds every application message of FIX.4.4 as FIX Latest describes
  it today; the whole standard builds under a profile flag.
- **A codec built to a budget.** `staffix-codec` parses without allocating on the happy path — comparing hashes
  rather than materialising strings, decoding fields lazily, and building strings and exceptions only on the reject
  branch — and optional behaviour is a strategy chosen once at construction rather than a branch tested per field,
  so a disabled feature is absent from the parsing loop rather than cheap in it.
- **A serde per wire type, both directions**, in `staffix-codec` (package `org.lolaf.staffix.codec.serde`): `int` and
  `long` with length-specialised and signed and unsigned paths, `double`, `boolean`, `char`, byte arrays,
  `DecimalFloat` and `BigDecimal`, `String`, `UUID`, and the six FIX temporal types. Object-valued serdes come in
  plain, cached and thread-local forms chosen per field, so the cost of every value is stated rather than assumed;
  encoding writes into a buffer you already own.
- **Message stores** — `memory`, `file`, `jdbc`, and an `async` decorator that hands the write to a Chronicle Queue
  and returns, so a slow database costs queue depth rather than round-trip time. `staffix-messages-store-test-kit`
  is published, so a store written outside this repository is held to the contract the shipped ones are.
- **Message loggers** — SLF4J, file, demux and OTLP, behind the same async decorator.
- **Session settings** in memory or in YAML, with a JSON schema generated from the model at build time and shipped
  inside the jar, so an editor completes and validates the file.
- **Administration.** `AdminApi` is the whole operational surface — log a session on or off, reset sequence state,
  read and set either side's sequence numbers, reload a settings store without a restart — and is deliberately
  independent of how it reaches the engine. `AdminApiExporter` is the SPI; JMX is the exporter that ships.
- **Backup targets for an initiator**, for a counterparty whose backup site uses another session id, another host,
  or both. An initiator is given a main target, a session id with the addresses to dial for it, and any number of
  backup targets of the same shape. It never moves to a backup on its own: you switch it with `FixInitiator.switchTo`,
  `AdminApi.switchInitiatorSession` or the JMX `FixAdmin` bean. A switch logs the current session out cleanly
  before dialling the other one, and each session keeps its own sequence numbers. In Spring Boot they are
  `staffix.initiators.<name>.main-target` and `backup-targets`.
- **Monitoring.** Micrometer metrics with configurable latency timers, and OpenTelemetry tracing with W3C trace
  propagation, both exportable over OTLP, with provisioned Grafana dashboards. Both are session plugins rather than
  engine internals, and either can be wrapped to run its callbacks on their own threads or to sample them.
- **Session plugins**, which attach to every message of a session from the outside — measure it, audit it, or stamp
  a field on the way out — without the application knowing.
- **Identifier generators** — UUID v7 and v4 and Snowflake, with an allocation-free path from generation to the
  encoder for v7 and Snowflake, and the serdes to read them back off the wire the same way.
- **JVM warmup**, which runs a full loopback session against a synthetic message carrying one field of every type
  the codec knows, so the whole message path is compiled before the first real order arrives.
- **Integration** — a plain application factory, and a Spring Boot starter that declares the engine in
  `application.properties` with completion and descriptions in the IDE.

### Notes

- Java 11 or later, compiled to Java 11 bytecode, tested on JDK 11 through 25.
- Required dependencies are ringos, betty and SLF4J. Everything else is optional and arrives with the
  implementation that needs it: Chronicle Queue with the async store and logger, Hibernate and HikariCP with the
  JDBC store, Micrometer and the OpenTelemetry protobufs with the monitoring plugins.
- 22 of the official FIX Session conformance test cases from `FIX_Session_Testcases_June_2020` run as executable
  tests on every build, alongside interoperability tests that drive a real QuickFIX/J engine against Staffix
  in-process.
- All artifacts are signed, carry sources and javadoc, and are built reproducibly — the jars from a given tag are
  byte-identical to the published ones.

[0.9.3]: https://github.com/lolaf-org/staffix/releases/tag/v0.9.3
[0.9.2]: https://github.com/lolaf-org/staffix/releases/tag/v0.9.2
[0.9.1]: https://github.com/lolaf-org/staffix/releases/tag/v0.9.1
[0.9.0]: https://github.com/lolaf-org/staffix/releases/tag/v0.9.0
