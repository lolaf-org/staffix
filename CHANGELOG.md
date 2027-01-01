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

## [0.9.3] - 2026-12-27

### Added

- **Components change while the engine runs.** Message stores, message loggers, messages pipelines, alerts publishers
  and session plugins can be added, replaced and removed without a restart, from your code with `AdminApi`, through the
  HTTP admin API, or from the staffix admin console. A connected session moves to a replaced component when it next
  connects, or at once if you ask for its restart. What a session still uses cannot be removed, and a message store that
  would lose its sessions' messages is only replaced if you accept the loss. See [Changing components while the engine
  runs](docs/components-stores.md#changing-components-while-the-engine-runs).
- **A component can be tried before it is added or replaced**, with `AdminApi.testComponent` or the HTTP admin API's `test`
  requests, which change nothing. The engine connects to the database and reads the store's tables, sends an empty export to
  the OTLP collector or an empty list of alerts to the Alertmanager, and tells what does not work. Your own components can do the same by overriding `Component.test`. See [Trying it before it is
  used](docs/writing-components.md#trying-it-before-it-is-used).
- **Components in YAML files, `staffix-components-store-file-impl`.** One file per component, with `${...}` placeholders
  for what depends on the environment; what is changed while the engine runs is saved to the files. In Spring Boot, add
  `staffix-components-store-file-spring-boot` and set `staffix.components-store-file.directory`. See [Components
  stores](docs/components-stores.md).
- **Components in a database, `staffix-components-store-jdbc-impl`.** One row per component, for engines whose components
  are managed from a database or whose changes must outlive the host's disk. Several engines can share the table, which
  `staffix-jdbc-ddl-generator-maven-plugin` creates with `<schema>COMPONENTS</schema>`. In Spring Boot, add
  `staffix-components-store-jdbc-spring-boot` and set `staffix.components-store-jdbc.data-source-bean`. See [The JDBC
  store](docs/components-stores.md#the-jdbc-store).
- **The HTTP admin API reads and changes components**, under `v1/components` and `v1/components-stores`, and gives the
  JSON Schema of each type under `v1/schemas/components`, for a tool to build a form from. See [Runtime
  administration](docs/runtime-administration.md#http-for-the-staffix-admin-console).
- **An object given to the engine can say what it is and which components it is for**, with `ObjectRef.describedAs` and
  `forComponents`, or `@Description` and `@ForComponents` on a Spring bean. The engine refuses it to any other component, so
  the database of one store is not given to another by mistake. See [Objects of your
  application](docs/getting-started.md#objects-of-your-application).
- **Your own components can describe their settings.** `staffix-component-metadata-maven-plugin` is now published: it puts
  the type, limits, default and javadoc of each setting in your jar, and the staffix admin console makes a form of it. See
  [Describing it for tools](docs/writing-components.md#describing-it-for-tools).
- **Annotations for the settings of your own components**, in `org.lolaf.staffix.api.metadata`. `@Positive`, `@NotBlank`,
  `@Pattern` and others declare what a setting accepts, for the engine to check; `@Secret` marks a password or a token, for
  the admin API to mask. What an annotation cannot say, such as a setting that needs another one, goes in
  `ComponentSettings.validate()`. See [The settings](docs/writing-components.md#the-settings).
- **Tests for a store of your own that saves settings**, checking that it keeps `${...}` placeholders:
  `AbstractPersistentSettingsStorePlaceholdersTest` in `staffix-sessions-settings-store-test-kit`, and
  `AbstractPersistentComponentsStorePlaceholdersTest` in `staffix-components-store-test-kit`, in their `tests` jars.
- **A BOM, `staffix-bom`.** Import it in `<dependencyManagement>` and declare staffix modules without a version, so
  they all stay on one release. See [Getting started](docs/getting-started.md#add-staffix-to-a-project).
- **Formats in the settings schemas.** Times of day, such as a session's start, end and sequence reset times, carry
  `"format": "local-time"` and time zones `"format": "time-zone"`, so an editor can offer a picker; what they accept is
  unchanged. Addresses, such as a session's allowed addresses, must now be a host name or an IPv4 or IPv6 address for
  an editor that checks formats.
- **`FixSessionPlugin.isUsing`, for a session plugin whose settings turn some of its work off.** It tells which
  callbacks the plugin uses, by default those its class overrides. The session does not read the clock for a callback
  no plugin uses, and the async wrapper does not queue it. See
  [Not making the session pay](docs/session-plugins.md#not-making-the-session-pay).
- **A warning when a leader stops with no follower to take over.** An engine stopping as leader while no sync follower
  is in sync left the choice of the next leader to the election without a word; it now logs it.
- **The async messages pipeline, `staffix-messages-pipeline-async-impl`, stores and logs off the session's thread.** The
  session writes each message once to a Chronicle Queue on local disk and goes on; threads of their own hand it to the
  session's store and logger, whatever they are, each at its own pace, so a slow or failing one holds back neither the
  session nor the other. Declare it in a components store: under `default` it takes every session
  that names none, under another instance id the sessions naming it in their new setting
  `fixMessagesPipelineInstanceId`; without one, sessions store and log on their own thread as before. In Spring Boot,
  `staffix-messages-pipeline-async-spring-boot` declares it under `staffix.messages-pipelines-async.instances.<id>`. It
  raises the `async-store-queue`, `async-logger-queue`, `async-store-resource` and `async-logger-resource` alerts, and
  `async-queue` for a message it could not queue, and counts `async.queue.pretouch.missed.pages`. See [Taking I/O off
  the session thread](docs/stores-and-loggers.md#taking-io-off-the-session-thread) and [Tuning the async
  queue](docs/async-queue-tuning.md).
- **The async pipeline under high availability.** With `SYNC_RECEIVED` or `SYNC_APPLIED`, a message is logged before it
  goes out, so its log time is earlier than its departure by the wait for the follower. A follower writes its copy of
  a session through the session's queue on its node, so a `SYNC_APPLIED` send waits for the follower to have queued the
  message, not stored it. The messages that node had left to log when it last led the session are then dropped, with a
  warning.
- **High availability: two settings to spend less CPU on replicating `ASYNC` sessions.** `asyncBatchDelay` lets the
  leader hold their writes for that long, to send more of them at once; none are held by default, since a failover may
  lose up to the delay more of them. `asyncAckInterval`, 1 ms by default, is how often a follower acknowledges them. See
  [High availability settings](docs/high-availability-settings.md).
- **Busy polling of the network card**, for the lowest latency between two hosts: `BusyPollSelectStrategy`, or in Spring Boot
  `BUSY_POLL` as the `select-strategy` of an I/O thread group and `busy-poll` as that of the high availability replication. It
  needs Linux 6.9 and a JVM flag. See [Tuning for latency](docs/tuning-for-latency.md#2-choose-where-the-cpu-goes).
- **Spring Boot: the round trip time and clock offset metrics have properties**, `rtt-latency-enabled`, `rtt-timer` and
  `clock-offset-enabled`, on an instance of `staffix.monitoring` or `staffix.monitoring.otlp`. They were only available in
  Java. See [The line's meters](docs/monitoring.md#the-lines-meters).
- **The admin API lists the messages pipelines a session can name**, as `messagesPipelines` in `v1/session-components`.
- **An engine too old for its staffix admin console stops announcing itself.** It logs once which version the console
  needs, where it would retry for ever. `POST v1/announce` on the HTTP admin API, with the API's token, makes it announce
  itself again without a restart, for instance once the console is back to an earlier version.
- **A store or logger has a short name, `getShortName`**, such as `JDBC` or `OTLP`. The logs of a failed call use it,
  where they gave every logger the same class name whatever its type, and so does the description of the
  `messages-store` and `messages-logger` alerts, such as `JDBC messages store`. Your own store or logger is named after
  its class unless it overrides the method.

### Changed

- **Components are declared in a components store, no longer on `FixEngineBuilder`.** `fixMessagesStore`,
  `fixMessagesLogger`, `fixAlertsPublisher` and `fixSessionsPlugin` move from the engine's builder to that of
  `MemoryComponentsStoreSettings`, passed to `FixEngineBuilder.componentsStore`; an engine without a components store does not
  start. **Breaking**: add the dependency `staffix-components-store-memory-impl` and move these calls. Nothing to change in
  Spring Boot, whose properties stay where they were. See [The engine](docs/getting-started.md#the-engine).
- **Settings name the objects of your application instead of holding them.** A `DataSource`, an `SSLContext`, an executor, a
  filter or any other code is registered with `FixEngineBuilder.registerObject` under a name, and the setting takes that
  name, an `ObjectRef`. A name nothing is registered under is refused when the engine is built. **Breaking** for components
  and session settings stores configured in Java; those of application factories, high availability and the admin API still
  take the objects themselves. See [Objects of your application](docs/getting-started.md#objects-of-your-application). What
  else changes with it:
  - a function is of an interface of its own, such as `StoredMessageFilter`, `LoggedMessageFilter`, `HttpSenderFactory` or
    `IdleStrategyFactory`, where it was a `BiPredicate`, a `Function` or a `Supplier`;
  - `meterRegistrySupplier` is `meterRegistry`, `otleSamplerSupplier` is `sampler`, and `consumerIdleStrategySupplier` and
    `producerIdleStrategySupplier` are `consumerIdleStrategy` and `producerIdleStrategy`;
  - the file logger's `lineFormat` is `PLAIN` or `LOGFMT`, set up by `plain` and `logfmt`; a format of your own is named by
    `customLineFormat`;
  - the demux logger takes the settings of the loggers it wraps, not the loggers;
  - a class named by the system properties `org.lolaf.staffix.otlp.httpSenderFactory` and
    `org.lolaf.staffix.otlp.grpcSenderFactory`, which choose the client that exports the traces, must implement
    `HttpSenderFactory` or `GrpcSenderFactory`, where it was a `Function`.
- **Spring Boot: three properties are renamed**, and a bean named by a property must be of the new interface where it was a
  `java.util.function` one. `otle-sampler-supplier-bean` is `sampler-bean`, `consumer-idle-strategy-supplier-bean` is
  `consumer-idle-strategy-bean` and `producer-idle-strategy-supplier-bean` is `producer-idle-strategy-bean`. **Breaking**:
  Spring Boot ignores the old names without an error.
- **Components of your own are all registered the same way.** Whatever its kind, a component's factory now implements
  `ComponentFactory` and is named in one file, `META-INF/services/org.lolaf.staffix.api.components.ComponentFactory`, where
  each kind had its own factory interface and file. **Breaking** for your own stores, loggers, plugins, alerts publishers,
  application factories and other components:
  - implement `ComponentFactory` in place of `FixMessagesStoreFactory`, `FixSessionsPluginFactory` and the like, and rename
    the services file;
  - `newInstance` takes an `ObjectRegistry` as a last argument, which gives the objects the settings name, and the message
    filter of a store or logger is an `ObjectRef`;
  - `InstanceProvider` is replaced by `ComponentSettings`, and `InstanceProvider.emptyConsumer` is gone;
  - an `AdminApiExporter`, a `FixEngineHa` and a `LeaderElection` must implement `getInstanceId`, with the id of their
    settings.

  See [Writing your own components](docs/writing-components.md).
- **The factory nested in each component of staffix is now named `Factory`**, as in `HttpAdminApi.Factory`, where it was
  `HttpAdminApiFactoryImpl`. **Breaking** only for code creating one itself.
- **An application packaged as a single jar must merge its `META-INF/services` files**, now that all components are named
  in the same one. Without it the engine does not start. **Breaking** if your build does not do it yet; nothing to change
  for a Spring Boot executable jar. See [Packaging as a single
  jar](docs/getting-started.md#packaging-as-a-single-jar).
- **Wrong settings are refused when the engine is built**, with one error naming all of them. They used to fail when a session
  started or logged, or were accepted. **Breaking** if yours has any, as the engine then no longer starts. Among them:
  - a value out of its limits, such as a negative delay or a queue size that is not a power of two; in session settings, a
    negative `maxOutOfSequenceMessagesQueued`, `maxOutgoingMessagesHeldDuringRecovery` or `maxMessagesResentPerRequest`;
  - an OTLP or Alertmanager URL that is not an `http` or `https` one, such as `collector:4318`;
  - a directory that cannot be created or written to;
  - a file message store's `blockSize` that is not a multiple of 8;
  - a file logger's time unit it cannot use: `compressFileTimeUnit` goes from `MILLISECONDS` to `DAYS`, and `logTimePrecision`
    from `NANOSECONDS` to `SECONDS`;
  - Micrometer metrics without a `meterRegistry`, or with wrong timer settings: a `minExpectedValue` above `maxExpectedValue`, a
    percentile outside 0 to 1, such as 95 for 0.95, a service level objective that is not positive, or a
    `distributionStatisticExpiry` too short for its `distributionStatisticBufferLength`;
  - a `w3cTraceFieldCode` outside 5000 to 39999.
- **An engine with a malformed admin console URL or JMX domain no longer starts.** It logged an error and ran without
  announcing itself, or without its MBeans. The console's URL and the advertised one must start with `http://` or `https://`, and
  `jmxDomain` cannot contain `:`, `*` or `?`. **Breaking** if one of yours is malformed: correct it before upgrading.
- **The admin API lists the settings of every component.** `AdminApi.getComponentsSettings` replaces
  `getFixMessagesLoggersSettings` and `getFixSessionsPluginsSettings`, and `GET components` gives all kinds, with the sessions
  using each. **Breaking** for code calling the two methods.
- **The HTTP admin API shows a `${...}` placeholder rather than the value it resolves to**, in a session's settings and in the
  components. A secret's is only shown when it cannot tell the secret.
- **A session settings store of your own is no longer asked to save what a reload has just read.** `onAdd` and `onUpdate` are
  not called for it any more; override `onAdopt` if your store has something to do then. Nor is it asked to delete a session a
  reload no longer finds: `onForget` is called in place of `onRemove`. **Breaking** only for a store that does not extend
  `AbstractFixSessionSettingsStore`, which must implement `forget`.
- **A list in a session file replaces the one of `default.yaml`**, where the two were joined, and so do the lists of a session in
  the Spring Boot memory store over those of its `defaults`. **Breaking**: repeat in the session the entries it shares with the
  defaults. **Check the files that hold `allowedAddresses: []`**, which staffix writes when it saves a session without any: an
  empty list now means that the session accepts connections from anywhere, even when `default.yaml` lists addresses. Remove the
  line to take these. See [Sharing settings with `default.yaml`](docs/session-settings-stores.md#sharing-settings-with-defaultyaml).
- **`FixSessionSettingsProps`, of the Spring Boot memory store, has `getX()` in place of `isX()`** for the three
  `advertise...OnLogon` options and for cancel on disconnect's `enabled`. **Breaking** only for code calling them.
- **`sendingTimeToWireDelay` is replaced by `clockOffsetCorrection`.** The old setting was applied in the wrong
  direction, and only to some samples. The new one is added to every clock offset sample, can be negative, and
  defaults to zero: set it to minus the offset measured against a peer whose clock is known to agree with yours.
  **Breaking**: a settings file that carries the old key no longer loads, and the Spring property is now
  `clock-offset-correction`. A value set under the old name does not carry over; measure it again. See
  [Calibrating `clockOffsetCorrection`](docs/network-monitoring.md#calibrating-clockoffsetcorrection).

- **Session plugins are given the end of what they measure.** `onMessageDecodingFinished`, `onMessageReceived`,
  `onMessageEncodingFinished` and `onMessageSent` take one more argument, `endTimeInNanos`: the time the session
  called back, right even when the async wrapper replays the callback later. **Breaking**: add it to your plugins that
  override these callbacks. A method without `@Override` still compiles with the old arguments, but is never called
  again. See [The callbacks](docs/session-plugins.md#the-callbacks).
- **Close your `MeterRegistry` yourself, once the engine has stopped.** Do not pass `MeterRegistry::close` as
  `stoppingMeterRegistryConsumer` any more: a metrics component can now be replaced while the engine runs, and the new one
  publishes to the same registry. See [Monitoring](docs/monitoring.md).
- **Session metrics cost less on the session's thread.** The clock is no longer read for a latency timer that is off,
  as the decoding and encoding ones are by default, and the async wrapper no longer queues anything for it.
- **A received message that completes a resend or is rejected is logged before what it triggers.** It was logged after
  the messages and events it led to, such as the reject; an admin message was already logged first.
- **High availability: update all the nodes of a cluster together.** While its `ASYNC` sessions send without a pause, a
  leader still on 0.9.2 takes a follower on 0.9.3 for a hung one, and drops it.
- **High availability: replicating `ASYNC` sessions uses less CPU**, about 19 % less in our benchmark, leader and follower
  together. The follower no longer acknowledges every write of theirs, but when the leader asks, once per
  `asyncAckInterval`. The follower lag and acknowledgement latency metrics have fewer samples.
- **High availability: a message a `SYNC` session sends while it has no connection no longer waits for the follower.**
  A leader failing before the follower received it loses it, though the counterparty never had it, and the next Logon
  waits for everything sent before it. See [Replication modes](docs/high-availability.md#replication-modes).
- **A message that fails to be sent is logged as an event even when outgoing messages are not logged.** The event then
  leaves the message's content out. Nothing was logged before in that case.
- **A custom high availability implementation replicates through `FixEngineHa.SessionReplication`.**
  `FixEngineHa.newReplication` returns one, where `replicatingStore` returned a `ReplicatingStore`. What the engine writes
  through its `getStore()` is replicated by that store; what it stores itself, it then passes to `messageStored`,
  `nextIncomingSeqNumStored` or `nextOutgoingSeqNumStored`. It must also implement `requireSettingsStoreWritable`, and
  `onComponentAdded`, called when a component is added while the engine runs. **Breaking** for an implementation of
  `FixEngineHa` other than staffix's own.
- **`FixMessageParser` takes a `FixMessageParserEventsListener` in place of a messages logger.** The listener gets each
  received message in `onMessageReceived`, and each field that failed to process in `onFieldProcessingFailed`, to log
  them or not. `onMessageDecoded` and `onMessageDecodingFailed` are also given the message, as a last argument, and
  `onMessageRejects` is no longer given the decoder. **Breaking** for code building a parser itself: a listener's method
  without `@Override` still compiles with the old arguments, but is never called again.
- **An initiator stays started when its session fails to start after a switch or a change of its settings.** It was stopped,
  so only your application could bring it back, with `start()`. It now runs again once you switch to another target or save
  settings that work, from the admin console too. **Breaking** if your code calls `start()` to retry after a failed `switchTo`:
  call `stop()` first, as `start()` does nothing on a started initiator.

### Removed

- **The async store and the async logger, replaced by the async messages pipeline.**
  `staffix-messages-store-async-impl`, `staffix-messages-logger-async-impl`, their Spring Boot modules with the
  `staffix.messages-stores-async` and `staffix.messages-loggers-async` properties, and `staffix-messages-core-async` are
  gone. A session that named an async store or logger now names the store or logger it wrapped, and an async messages
  pipeline registered under `default` takes both off the session's thread; the queue size thresholds are set on its
  readers, with `QueueSizeThresholdsSettings`. If only your logger was async, your store now goes through the queue too.
  Seven settings are renamed: `rollCycleProvider` is `queue.rollCycle`, one for all sessions, `builderConfigurer` is
  `queue.queueCustomizer`, which can still set one per session, `asyncQueueDirectory` is `queue.directory`, `queueSizeThresholdsSettings` is
  `queueSizeThresholds`, `findWaitForEmptyQueueTimeout` is `findWaitTimeout` (`null`, which answered a resend without the
  messages still queued, is refused), `readerThreadMaxEventsProcessingPerStore` is `readerThreadMaxEventsPerSession` and the logger's `logByteBufferSize` is `messageByteBufferSize`. The delay between two
  checks of a store or logger that is down is now its own `resourceCheckInterval`, 5 seconds by default, in place of
  `underlyingStoreResourceWatchTaskCheckDelay` and `underlyingLoggerResourceWatchTaskCheckDelay`. The counter
  `async.queue.pretouch.missed.pages` replaces `async.store.pretouch.missed.pages` and
  `async.logger.pretouch.missed.pages`: update the dashboards using them. **Breaking**: the pipeline does not read the old
  queues, so what is left in them is never stored or logged. Before upgrading, stop the engine with a deadline long
  enough to empty them, and check that each queue's stop log line reports no unprocessed elements. See
  [Taking I/O off the session thread](docs/stores-and-loggers.md#taking-io-off-the-session-thread).
- **`FixMessagesLogger.LogEventType` no longer has codes**, `getCode` and `from`, which nothing uses any more.
- **The Jakarta Validation and Hibernate Validator dependencies** of the session settings documents, which the file and JDBC
  session settings stores brought into your application.

### Fixed

- **The JDBC message store and the JDBC session settings store keep what they save on a data source with auto-commit off.** Sent
  messages and sequence numbers could be lost at the next start of the engine, as were the sessions added, updated or
  removed while it ran, without any error. Old messages were not pruned either.
- **A session that could not be added or changed at runtime no longer blocks its name or disappears.** When a session failed to
  start on the settings given through the admin API, such as without a setting its application declares, the store kept them:
  adding it again was refused as already there, and a changed session was gone. A missing application setting is now refused
  before anything changes, and any other failure to start puts back what was there. This includes a connected session
  restarted on settings it cannot start on: it was left down, and now runs again on its old settings.
- **A reload of a session settings store is refused before it changes anything when a session could not start.** One naming a
  store or logger the engine does not have, or lacking a setting its application declares, was only refused once other
  sessions had already been changed or removed.
- **A session that fails to start during a reload no longer holds back the others.** The reload stopped there, leaving the sessions
  that came after it on their old settings. It now applies every change, then names the sessions that did not start.
- **Resetting the sequence numbers of a session that is logged out.** `LOGOUT_LOGON_RESET_NUM_FLAG` did nothing then, without an
  error, so an initiator whose peer answers "MsgSeqNum too low" could not be reset this way; its next Logon now carries
  the reset. `RESET_SEQUENCE_IN_SESSION` on a session that is not logged in, and `LOGOUT_LOGON_RESET_NUM_FLAG` on an
  acceptor's, are now refused with the reason, a 409 over HTTP.
- **Restarting the sequence numbers of a connected session no longer loses messages.** This is the reset of a session's schedule and
  of `RESET_SEQUENCE_IN_SESSION`. A message the peer had sent just before it learned of the reset was taken for a gap: it could
  later replace a new message, which your application then never got, and the session logged out with "MsgSeqNum too low". Such
  messages are now processed as usual.
- **A resend from a full in-memory message store no longer fails now and then.** When the session overwrote the oldest message just
  as it was read for the resend, the read could fail, and the session logged out with "Unable to fetch FIX messages to
  resend, try again later".
- **A refused logon no longer changes the sequence numbers.** A session refusing a Logon with ResetSeqNumFlag(141)=Y, because it does
  not accept resets or because your application refused the logon, still went on as if its numbers had been reset, and could
  then accept a peer whose numbers did not match.
- **Messages no longer wait after a refused logon.** When the peer refused a logon while its messages were ahead of what the
  session expected, the application's messages could be held back after the next successful logon, until the resend
  timeout (30 seconds by default).
- **Messages received while a logon is being checked are no longer lost.** When `validateLogon` answered later, or refused the
  logon, the messages the peer had already sent were rejected with "Only admin messages are allowed at this session current
  state" and never sent again, and the session could hang or log out soon after. They now reach your application after
  `onLogon`, or are sent again after the next logon if this one is refused. This mostly concerned initiators, whose peer may
  send as soon as it has answered the Logon. See [Checking a logon](docs/fix-application.md#checking-a-logon).
- **A peer that logs out while its logon is being checked is no longer logged on** when the check then accepts it.
- **Spring Boot: a session's own settings win over the `defaults` of its memory store.** The defaults replaced what the session
  set, and declaring any turned off its `advertise-...-on-logon` options. Groups such as `validation` are now merged property
  by property, and `defaults.fix-session-id.group` is no longer ignored. See [The memory
  store](docs/session-settings-stores.md#the-memory-store).
- **A session file can set a time zone when `default.yaml` does too.** The session settings store failed to load.
- **Changing a session's id through the HTTP admin API no longer writes its secrets in clear.** The session was saved with the
  values its `${...}` placeholders resolved to, passwords included.
- **A `${...}` placeholder sent through the HTTP admin API is resolved.** It was taken as the value itself. The session now runs
  on what it resolves to, and the store saves the placeholder.
- **A plain value, or the default, can replace a `${...}` placeholder** when a session's settings are changed, which was refused.
  The setting then no longer follows the environment variable or property. A secret's placeholder is still only replaced by
  another, so that no secret is saved in clear. See [Values from system properties and environment
  variables](docs/session-settings-stores.md#values-from-system-properties-and-environment-variables).
- **Changing a session's id in its file or table row, then reloading, no longer deletes the file or row.** The session ran on its
  new id until the engine restarted, then was gone. The old session is now also stopped before the new one starts. See
  [Reloading settings](docs/runtime-administration.md#reloading-settings).
- **Spring Boot: a session removed at runtime no longer comes back at the next start, with Actuator or a
  `FixSessionSettingsPostProcessor` bean.** Its file or table row was kept. A reload also rewrote the files of the sessions edited or
  added, and failed on a table row that was edited; it now leaves both as they are. A session added at runtime is saved without what
  the post processors add to it.
- **An address removed from a session through the admin API is no longer allowed again at the next start** when `default.yaml` has it
  too. Each save of a session also repeated the lists of `default.yaml` in its file, and could write one of their `${...}`
  placeholders over another entry, and its value in clear.
- **A session file may set only some of `cancelOnDisconnectSettings`.** Unless it said `enabled: true`, cancel on disconnect was off
  even when `default.yaml` turned it on, and the tags it left out were 0 rather than those of `default.yaml` or 35002 and 35003.
  `fixTSession` is now also taken from `default.yaml`.
- **A reload takes a placeholder's new value.** The file session settings store refused the reload once the environment variable
  or property behind a placeholder had changed.
- **An error in a session settings document no longer quotes it.** The error of a file or database row that could not be read
  could show a password; it now only says where the problem is.
- **An interval under a millisecond is taken as one millisecond** by the OTLP logger's `logsFlushDelay` and the JDBC message
  store's `pruningCheckInterval`. Sessions failed to start with one.
- **A crash while a session file is saved no longer leaves half of it**, and a new file is only readable by its owner.
- **A blank allowed address is refused.** It was read as the loopback address, in session files as in Spring Boot properties.
- **Every logger behind the demux logger gets the whole message.** Only the first one could, and the demux logger's own filter,
  obfuscators, `logIncoming` and `logOutgoing` had no effect.
- **The OTLP messages logger logs again after a stop and a start**, which stopped its publishing thread for good.
- **The Jetty gRPC sender uses its `authenticator`**, which it ignored.
- **The file message store's `blocksCount` and `blockSize` can change on a store that has messages.** With fewer blocks a session
  could fail to start, and with another block size a resend skipped stored messages. The session's file is now rewritten, keeping
  its sequence numbers and the most recent messages that fit. A file written by 0.9.2 does not say which blocks it uses: start
  it once on 0.9.3 before changing them. See [On file](docs/stores-and-loggers.md#on-file).
- **A session whose store or logger fails to close is not lost.** After a change to its settings, the session was gone until the
  engine restarted. The failure is now logged and the session runs on its new settings.
- **An acceptor that fails to start leaves nothing behind.** When its port was taken, for instance, its sessions stayed open, and
  starting it again failed until the engine restarted. It now releases them and can start again.
- **Session settings refused by the HTTP admin API no longer show what a `${...}` placeholder resolves to**, when it names a
  component the engine does not have or a certificate that cannot be read. The error names the placeholder or the setting.
- **The HTTP admin API gives an added session a valid `Location` whatever the engine's instance id**, such as one with a space
  or a `/`.
- **The HTTP admin API answers 500 when the engine fails on a missing class or another Java error**, where it closed the
  connection without an answer.
- **`session.logon.status` is right after a metrics plugin is stopped and started on the same registry.** It stayed at logged out by
  operator for each session, logged on or not.
- **A session behind the async wrapper keeps its metrics when it is rebuilt**, after a change to its settings for instance. When
  the wrapper was late, the rebuilt session could run without any.
- **A tracing or metrics plugin that fails to start leaves nothing running.** Its exporter or registry stayed open, and the
  tracing one could then say it was started.
- **A session naming a plugin that is missing is told so.** The error was "Duplicate key" when two plugins of the engine had the
  same id, as plugins of different types may.
- **An initiator starts on its session's current settings.** Settings changed after the initiator was created but before
  its start, or while it was stopped, were ignored, and it connected on the old ones. A session removed meanwhile still
  connected; the initiator now starts without it, logs a warning, and connects once the session is added back.
- **High availability: a follower catching up no longer misses a message sent meanwhile.** A follower connecting or
  reconnecting while a session was sending could be reported in sync without one of the messages sent, in any
  replication mode, most likely in the `SYNC` ones. After a failover that message was gap filled instead of sent again.
  A `SYNC` session now writes a message to its own store before sending it, as it replicates it, where it did after: a
  store forcing its writes to disk, used without the async messages pipeline, adds that write to each send. See
  [Replication modes](docs/high-availability.md#replication-modes).
- **A store's `messageFilter` reading the message sees it again.** It was given the message already read to its end,
  so a filter looking at its content saw nothing, except in the `SYNC` replication modes.
- **A component's stop no longer runs while its start is still running.** `Startable.SimpleStartable` ran `stopMe`
  alongside a `startMe` still running, so the stop could fail, as with a `NullPointerException` from a store's
  resource check, and leave a thread running. A stop during a start now waits for it to end, past its deadline if need
  be.
- **A component whose start failed on an `Error`, such as a missing class, can be started again.** It was left as starting
  for good.
- **Storing and logging asynchronously no longer keeps processors busy when there is nothing to write.** Each thread of the
  async store and the async logger used a whole core unless it wrote in batches. Those of the async messages pipeline
  sleep once their queues are empty, for up to 5 ms, so the first message after a quiet spell is stored and logged that
  much later. See [Tuning the async queue](docs/async-queue-tuning.md).
- **A stopped store or logger no longer checks its resource once more.** A store or logger stopped just as it found its
  resource down could still check it once after the stop, as a database query on a stopped JDBC store.
- **An alert is no longer reported again after it was cleared.** An alert raised by the application or the engine just as
  its probe was evaluated could be reported once more after its clear, delaying the end of the alert by one evaluation.
- **The alert of a store that is down stays `MAJOR` until it is back, and ends then.** The `messages-store` alert fell
  back to `WARNING` at the next sequence number update that failed, though the store was still down. It and the
  `messages-logger` alert also ended only at the session's next successful call, so stayed raised on a session that had
  nothing more to store or log.
- **Latency timers behind the async wrapper no longer count its queue.** `messages.read.latency`,
  `messages.write.latency`, `messages.decoding.latency` and `messages.encoding.latency` ended when the wrapper's
  consumer thread replayed the callback, so they included the time it waited in the queue, and rose with the
  consumer's load as if the engine had slowed down. They now end when the session made the callback, wrapped or not,
  and through the throttling wrapper too: expect lower values on dashboards after upgrading.
- **Tracing starts when a customizer turns the export retries off.** `setRetryPolicy(null)` on the exporter's builder, which
  OpenTelemetry documents for this, stopped the tracing plugin from starting with a `NullPointerException`.
- **A received trace context can no longer break the decoding of a message.** With W3C trace propagation on, a
  message whose span was not started, because the throttling wrapper held it back, threw while its trace field was
  decoded, or linked the previous message's span instead; a value that is not a valid `traceparent` threw as well.
  The field of a message without a span is now ignored, and a malformed one adds no link and logs a warning. See
  [Tracing](docs/tracing.md#across-organisations-w3c-trace-context).
- **Per message type timer settings work under Spring Boot.** Any `built-in-timer-settings` property, under
  `staffix.monitoring` or `staffix.monitoring.otlp`, stopped the application at startup with a binding error. Write
  the MsgType(35) in brackets, as in `built-in-timer-settings.[D].max-expected-value=1ms`: without them Spring Boot
  lower-cases it, and `d` is another message type. In Java, `builtInTimerSettings` is now keyed by the MsgType(35) itself,
  such as `"D"`: a setting keyed by the `MessageType` of another FIX version, or by one made with `MessageType.of`, was silently
  ignored. **Breaking** for code setting it. See [Shaping the timers](docs/monitoring.md#shaping-the-timers).

- **Round trip time and clock offset on a session whose store or logger writes synchronously.** A probe's send time
  was taken after the probe had been stored and logged. A session on the JDBC store therefore reported a round trip
  of a few microseconds, and a clock offset wrong by the length of the store write: about a millisecond behind with
  a local database. A TestRequest, probe or not, is now stored and logged before it is written, and its send time
  taken right before the write, so neither number contains those writes. Two things follow: its SendingTime(52) is
  older than its departure by the length of those writes, and one whose write fails is in the message log, followed
  by the event that reports the failure. See
  [What the numbers are and are not](docs/network-monitoring.md#what-the-numbers-are-and-are-not).
- **A delayed answer no longer moves the clock offset.** The offset now comes from the least delayed of the recent
  probes, so one whose answer waited, behind a busy session thread or a pause, is left out. The round trip time
  still counts every probe.
- **A misspelled time zone is refused.** A session's `timeZone` the JVM does not know, such as `Europe/Pariss`, was
  read as GMT without a warning, so the session's schedule ran in GMT. The settings now fail to load, naming the value.
  Valid zone ids are read as before.
- **The session settings schema gives `fixSessionId.fixTSession` its default, `false`.** It had none, like the
  settings whose unset value means something of its own (`resetSeqNumOnLogon`, a non-stop day's `initiatesReset`), so
  an editor could not tell it from them.
- **A switchover no longer picks a follower in maintenance.** With several followers and none named, a switchover
  could pick a sync follower in maintenance: the leader logged its sessions out, the election refused, and the
  sessions came back on the same leader after a short outage. It now goes to another sync follower in sync, and a
  clean stop hands leadership over the same way. When the election would refuse every candidate, or the follower
  named, the switchover answers the new outcome `ELECTION_REFUSES_SUCCESSOR` and logs no session out. Needs primos
  0.9.1.
- **The admin console shows an engine with initiators after it stopped leading.** With high availability, `GET status` on
  the HTTP admin API answered 409 from then until the engine led again. An engine that does not lead now answers with no
  session, as `AdminApi.getManagedFixSessions()` does.
- **A client that never finishes its request no longer blocks the HTTP admin API until it disconnects.** Any connection
  could, even without a token. A request now has 30 seconds to arrive, a limit that applies to every JDK HTTP server of
  the JVM. See [Runtime administration](docs/runtime-administration.md#http-for-the-staffix-admin-console).
- **The HTTP admin API answers during a switchover or a change to a session.** It answered nothing else until the switchover
  ended, up to its timeout, so the admin console showed the leader as not answering. The same went for taking a leader out
  of elections, which switches over first, and for changing, adding, removing or activating a session, which can wait for a
  logout.
- **The HTTP admin API masks application settings whose name contains `apiKey` or `authorization`.** They were shown in
  clear, to the read-only token too, unless the application had declared them secret.
- **The HTTP admin API no longer keeps the FIX dictionaries it serves in memory**, several hundred kilobytes for a full one.
- **Generating a dictionary from FIX Orchestra is many times faster.** `staffix-fix-orchestra-dictionary-generator-maven-plugin`
  could take more than a minute of each build; the dictionaries it writes are the same.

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
