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

## [0.9.2] - WIP

### Added

- **The JDBC session settings store accepts `${...}` placeholders**, as the file store does: resolved when a row is read,
  with `configValueResolvers` (in Spring Boot, `config-value-resolver-beans`). The row keeps the expression and never
  the value it resolved to, and changing a value backed by a placeholder through the store is refused.
- **High availability.** Two engines run the same sessions: one leads and runs them, the other is a follower that
  receives every write to their stores and takes them over when the leader fails. Each session chooses, with
  `highAvailability.replicationMode`, `NONE`, `ASYNC` (nothing waits, unless the follower falls a whole replication
  log behind), `SYNC_APPLIED` (a message reaches the counterparty only once the follower has written it to its store)
  or `SYNC_RECEIVED` (only once the follower holds it in memory: faster with a durable follower store, and lost only if
  both engines fail before the follower writes it). A follower that cannot keep up makes the writes wait at most `logFullTimeout` (1 s), is then dropped, and is let back to catch up after
  `slowFollowerHoldOff` (1 s, doubling up to a minute). `replicationLanes` splits the sessions over several
  connections to the follower, so a slow one or a session being caught up holds back only the sessions of its lane,
  and the follower applies them in parallel. A follower catching up that still holds part of a session, after a
  restart with a store that keeps its messages, a drop, or a failover it followed, is sent only the messages it
  misses. An engine may have several followers: `syncFollowers` names those a `SYNC` send waits for, such as a local
  standby rather than a disaster-recovery copy far away, and `highAvailability.replicationQuorum` lets a session wait
  only for the first of them to acknowledge. The leader is elected by primos with a witness, or by an election of your
  own.
  A planned switchover logs the sessions out and hands leadership to the sync follower with the least left to store,
  or to the follower you name, a disaster-recovery copy included, which carries on at the same sequence numbers; a leader stopping cleanly hands it to that
  sync follower too; after a failure the new leader moves its sequence numbers ahead and answers the gap with a gap fill. A leader cut off from
  the others drops its sessions a fencing margin (50 ms by default) before the other engine can be elected. Two
  engines sharing one database or directory are detected and not replicated into, and `clusterName` keeps an engine
  from following one of another environment, such as a test engine given a production address. Modules `staffix-ha-impl`,
  `staffix-ha-primos`, `staffix-ha-spring-boot` and `staffix-ha-primos-spring-boot`; see [High availability](docs/high-availability.md),
  including what it does not do. The replication itself is [replicos](https://github.com/lolaf-org/replicos), a
  library of its own that `staffix-ha-impl` depends on.
- **Session settings reach both nodes of a high availability pair.** A session added, changed or removed on the leader
  reaches the follower, with a store per node or one both share, and `${...}` placeholders stay expressions. It is on by
  default: `sessionSettingsReplicated` turns it off and `replicatedSettingsStores` restricts it. Changes through the
  admin API are refused on a follower, and settings that differ are shown in the status and raise a warning. A custom
  session settings store takes part by implementing `getStorageIdentity`; otherwise it is only compared. The JDBC
  store's `engineIdOverride` lets the two nodes read the same rows.
- **The replication between the two high availability nodes can be encrypted**, with a secret they share:
  `ReplicationHaSettings.encryption`, or `staffix.ha-replication.encryption.*` in Spring Boot. The messages, the
  sessions' identities and their settings are encrypted, every exchange between the nodes is authenticated (an
  acknowledgement cannot be forged to release a `SYNC` send), and a wrong secret refuses the connection rather than
  fall back to clear. `REQUIRED` refuses a node that does not encrypt; `PREFERRED` accepts it in clear, with
  an error and the `ha-encryption` warning, so a running pair moves to encryption one node at a time. AES-CTR with
  HMAC-SHA256 by default, which allocates nothing per message; AES-GCM, ChaCha20 and another JCE provider can be
  chosen. A session can leave some message types unencrypted, its quotes for instance, with
  `highAvailability.unencryptedMessageTypes`. The status names the cipher of each replication lane. See
  [Encrypting the replication](docs/high-availability.md#encrypting-the-replication).
- **The high availability can be watched and driven** through the admin API, HTTP and JMX: its status, a
  switchover, maintenance mode and a re-sync of the follower, its status telling how long each follower took to catch
  up; it publishes `ha.*` meters, among them how long writes waited on a full replication log and the connections
  closed by reason,
  and alerts when the follower is missing, out of sync, behind, or dropped for being too slow. With several followers,
  the status tells the sync followers apart, lists one that is down, shows how far one is behind another and, with the
  leader down, the last write each holds, to choose which to promote. The alerts tell them apart too: major when no
  sync follower is connected, a warning when a disaster-recovery copy is down or behind, a session alerting when fewer
  sync followers are in sync than its quorum, and a follower saying when the leader refuses it because another node
  is connected under its node id.
- **The engine's own components have meters and probes**, beside the sessions': a monitoring manager that supports
  it (Micrometer's does) publishes engine meters, listed by the HTTP admin API's `GET engine/meters`, and their probes
  are listed and cleared under `engine/{component}/probes`, or through JMX.
- **Applications can publish counters**, with `FixSessionsMonitoringContext.getCounter`.
- **A counter, timer or gauge can raise its own alerts**: add an `AlertingCounter`, `AlertingTimer` or `AlertingGauge`
  with `Probes.watch`, and what the application records is both published and alerted on. A timer alerts
  on a latency percentile, so a short spike does not alert; a gauge alerts above or below thresholds.
- **The file messages logger has a choice of line format**, set with `lineFormat`. The plain format, the default,
  writes the same lines as before. The new logfmt format (`LogfmtFileLogLineFormat`) starts each line with the time,
  the engine, instance and session, the direction and the message type as logfmt pairs, then the message: a log
  shipper such as the OpenTelemetry Collector can then send the file's records to Loki and the admin UI with the
  same attributes as the OTLP messages logger. With Spring Boot, `line-format=logfmt`. A format of your own
  implements `FileLogLineFormat`, set in Java or named by `line-format-bean`.
- **An evaluator can forget what it measured when its session logs back in**, by overriding
  `ProbeEvaluator.reset()`. The evaluators and alerting meters staffix provides already do.
- **The admin API, HTTP and JMX, shows whether a probe runs only while logged in** (`onlyWhileActive`), and
  whether it is currently waiting for a logon (`suspended`).
- **A message store that writes in batches can store a batch and the sequence numbers in one call**, with
  `BatchingFixSessionMessagesStore.storeSentFixMessagesAndSeqNums`. The JDBC store does it in one transaction, so a
  follower on a database commits once per read from the leader instead of up to three times, and acknowledges `SYNC`
  messages sooner. The async store writes its batches the same way, so over the JDBC store each batch commits once.
  A store of your own needs no change: by default the method makes the separate calls.

- **Messages larger than 8 KB are received**, up to 1 MB by default. Raise the limit with
  `IOSettings.maxReadBufferSize` on the acceptor or initiator builder, or `io-settings.max-read-buffer-size` with
  Spring Boot. A message past it disconnects the session with a session event and a warning naming the limit.
- **Lost messages are now counted and alerted on.** A message a store gives up on, which a resend then gap fills, counts
  in `getLostWrites()` and in `lostWrites` in `GET v1/ha/sessions`, and raises the `messages-lost` alert, which stays
  until an operator clears it, which also takes them out of the count. A follower's store failing a write while its storage is up no longer stops replication
  for the other sessions.
- **The async store and logger keep page faults off the session thread.** A thread of their own prepares the memory
  of each queue ahead of where the next messages go, so the slowest calls to store or log a message are an order of
  magnitude faster: on tmpfs at the p99, on disk at the p99.9. It is on by default and follows each session's write
  rate. `AsyncStoreSettings.pretouchAheadTime` sets how far ahead it works (40 ms of writes) and
  `pretouchMinAheadBytes` the least it prepares (1 MB); `pretouchInterval(Duration.ZERO)` turns it off. A queue on a
  tmpfs mounted with huge pages is faster still. A queue on tmpfs whose huge pages do not match the setting, none
  while preparing ahead or some while not, logs a warning at startup. See
  [Tuning the async queue](docs/async-queue-tuning.md).
- **A session tells when an update of its settings is waiting for its next connection**:
  `FixSession.hasPendingSettingsUpdate()`, `pendingSettingsUpdate` in the HTTP admin API's `GET status`, and the
  `PendingSettingsUpdate` attribute of the session's JMX bean. The session's log records when an update is held,
  and when the session restarts on it.

### Changed

- **Custom session settings stores extending `AbstractFixSessionSettingsStore` manage only their storage.** The base
  class now holds the sessions: remove `getSettings()` and `find()`, rename `load()` to `onLoad()`, make `onAdd` and
  `onUpdate` return the settings to manage, and call `hold(settings)` at start for what the store finds.
- **A placeholder in `default.yaml` stays a placeholder when a session is written back**, where the session's file used
  to receive the value it resolved to. Refusing to change a value backed by a placeholder no longer names the value in
  the error.
- **In a JDBC session settings row, a value that looks like `${...}` is now a placeholder**, and fails the load if
  nothing resolves it.
- **`IdleStrategySelectStrategy` now takes a `Supplier<IdleStrategy>`**, from betty 0.9.4, so that each IO thread
  gets its own idle strategy. Replace `new IdleStrategySelectStrategy(new BackoffIdleStrategy())` with
  `new IdleStrategySelectStrategy(BackoffIdleStrategy::new)`, and `BusySpinIdleStrategy.getInstance()` with
  `BusySpinIdleStrategy::getInstance`.
- **The file messages store has a new file format**, the same on every machine (the old one depended on the CPU's
  cache line size, so a file could not move between x86 and Apple Silicon) and versioned for later changes. A store
  refuses to start on a file written by 0.9.1 or older, naming it: delete it, which resets the session's sequence
  numbers. `blockSize` must now be a multiple of 8.
- **An encoder that is not reusable now refuses a second message**: `begin()` throws `IllegalStateException` once its
  first message was sent. Before, reusing it silently worked with the default heap buffers, and crashed the JVM with
  direct buffers. To send several messages with one encoder, take it from a pool or call `asReusable()`.
- **Probes an application adds are now evaluated only while their session is logged in.** At logout their
  ongoing alerts are cleared, and at logon they start afresh, so a probe on the order flow no longer alerts all
  night, or the moment the session is back. An application that removed its probes on logout and added them again
  on logon can add them once. For a probe that must keep running while logged out, such as one watching a disk or a
  queue, build it with `onlyWhileActive(false)`. The built-in probes are unchanged.
- **`ProbeState.getLastEvaluation()` returns an `Optional<Instant>`**, empty for a probe whose session logged out
  before it was ever evaluated: such a probe now shows as suspended in the admin API instead of not at all. In the
  HTTP and JMX admin APIs, `lastEvaluation` is absent in that case.
- **The file messages logger's line prefixes belong to the plain line format**: `logInPrefix`, `logOutPrefix` and
  `logEventPrefix` moved from `FileMessagesLoggerSettings` to `PlainFileLogLineFormat`, and their Spring Boot
  properties under `plain.`, for example `staffix.messages-loggers-file.instances.<id>.plain.log-in-prefix`.
- **The file messages store finds messages without reading its whole file**: a resend, or a follower catching up,
  reads only the messages it asks for, and stops as soon as it has what it needs. Finds over a large file were
  proportional to the file's size, whatever they returned. The store keeps a small index in memory, rebuilt from the
  file when it starts.
- **The OTLP messages logger gives a message whose type the dictionary does not declare**, such as a user defined
  one, its `fix.mt` attribute, which it used to leave out.
- **`MessageType` has a new method, `codeHash()`**, which must return `Hashing.hash(code())`. The generated message
  types have it; a `MessageType` of your own must add it.

- **FIX 4.3 treats BusinessMessageReject as an application message**, as every other FIX version does. A business
  reject the session sends now goes through `onMessageEncoding` rather than `onAdminMessageEncoding`.
- **Generated FIX packages no longer contain a `BusinessMessageRejectEncoder`**: send a business reject with
  `FixSession.sendBusinessMessageReject`.
- **A dictionary cut from Orchestra keeps BusinessMessageReject** whatever `includeMessagesFile` lists, since the
  session layer needs it.
- **Stopping the engine no longer closes the `MeterRegistry` the application gives Micrometer monitoring** (with
  Spring Boot, its `MeterRegistry` bean): the application closes what it creates. To close it when the engine stops,
  with a last publish, pass `MeterRegistry::close` as `stoppingMeterRegistryConsumer`. The OTLP variant still closes
  the registry it builds.

- **Probes and alerts belong to a scope**, a session or one of the engine's components, so the alerting API no longer
  assumes a session. `FixSessionProbes` is now `Probes` and `SessionProbeState` is `ScopedProbeState`; the
  `AdminApi` probe methods take a `ProbeScope` (`FixSessionProbeScope.of(sessionId)` for a session) or a `ProbeId`;
  `AlertEvent` gives `getSource()` and `getProbeId()` instead of `getEngineId()`, `getFixSessionId()` and
  `getProbeName()`. An alerts publisher of your own implements `AlertsPublisher`.
- **The Alertmanager label `engine` is now `source`**, still the engine's instance id: update the routes and
  silences that match on it. A session's alerts keep `fixSessionGroup` and `fixSessionName`; a component's carry
  `component` instead.
- **The HTTP admin API's `GET meters` is now `GET sessions/meters`**, beside the new `GET engine/meters`.

- **The JDBC messages store prunes large tables more cheaply**: it no longer counts a session's rows on every check,
  and deletes the old ones 10 000 at a time, so the first prune of a big table is no longer one long transaction
  holding locks on every row it removes. What `maxMessagesPerSession` keeps is unchanged.
- **Updating a connected session's settings no longer restarts it unless you ask.** It keeps running on its old
  settings and takes the new ones when it next connects: a reconnection, its session time window reopening, or a
  logout and logon. To apply them at once, pass `true` to the new argument of `AdminApi.updateFixSessionSettings` or
  `reloadFixSessionsSettingsStore` (and of the JMX reload). Over HTTP, `PUT sessions/{group}/{name}/settings` and
  `POST session-settings-stores/{id}/reload` now require `restart=true` or `restart=false`. A disconnected session
  still takes new settings at once, and changing an acceptor session's CompIDs, FIX version or name requires a
  restart. Calling `update` on a session settings store directly never restarts a session.
- **Removing a session's settings always stops the session**, logging it out if it is connected. For an initiator this
  stops its session only, and adding the settings back starts it again, where the whole initiator used to stop and
  stay stopped.

### Removed

- **`FixSessionId.invert()`**.
- **The session settings `restartLiveSessionOnUpdate` and `disconnectOnRemove`**, in Java, in settings files and in
  Spring Boot properties: the admin call making a change now decides whether it restarts the session. A settings file
  that still sets either of them fails to load; delete those lines.

### Fixed

- **A session's message store is no longer closed while its connection is still handling a message.** When IO
  threads are shared with other connections (an initiator given an `ioWorkersGroup`, or a session removed from a
  running acceptor), stopping a session whose IO thread was busy, for instance in your application's callback, closed
  its store and logger under that callback: the writes that followed failed and were lost. The stop now waits, within
  its deadline, for the connection to be fully closed before closing the store. A callback still running when the
  deadline has passed finds the store closed, as before, and the stop logs a warning.
- **Settings updated while an initiator session is disconnected now take effect**: the next logon used to keep the
  old ones until the initiator was restarted.
- **A session logged out from the admin API stays logged out when its settings are updated**, and one logged on stays
  logged on, unless the update changes `desiredSessionState` itself. An acceptor used to accept the next logon.
- **Updating a session whose id exists as both an acceptor and an initiator no longer drops the other one** from the
  session settings store.
- A message larger than 8 KB stalled the session without any error, and over TLS one larger than about 16 KB ended it
  with an `IllegalStateException`.
- An initiator could log on with its SenderCompID and TargetCompID swapped, and be refused as an unknown session,
  when an acceptor in the same JVM had created the opposite session first, as a loopback test does.
- A session whose dictionary lacks BusinessMessageReject, or any session message, failed to start with a
  `NullPointerException`; it is now refused with an error naming the missing message and the dictionary.
- A project depending only on `staffix-spring-boot-starter` failed to start with "Unable to find any SPI instance" for
  `FixEngineBuilder`: the starter now brings the engine, as the Spring Boot guide says.
- An async messages store or logger configured in Java without a queue directory, or without what it wraps, failed with
  a `NullPointerException`; it is now refused with an error saying what is missing.
- A JDBC messages store behind the async store, with `maxMessagesPerSession` set, failed every session's start with
  a `NullPointerException`; and an OTLP messages logger behind the async logger kept its publishing thread after the
  engine stopped. The async store and logger now start and stop what they wrap.
- The JVM warmup failed to start its sessions when the engine builder it copies registers its alerts publisher under
  another id than `default`; its sessions now use that publisher.
- The session settings JSON Schema accepted `P`, `PT` and `P1DT` as durations, which then failed when the file was
  loaded; an editor using the schema now flags them.
- A session loaded from a YAML file that did not set `messageEncodersDirectByteBuffers` or
  `pooledMessageEncodersDirectByteBuffers` encoded into heap buffers, where the default is direct buffers; and
  `advertiseMsgTypeGrpOnLogon`, `advertiseEngineOnLogon`, `advertiseApplicationOnLogon` and those two set in a
  `default.yaml` were ignored for a session file that left them out. A setting left out of a session file now takes
  the `default.yaml` value, then the default.
- The memory messages store could resend a message with another message's content when a resend ran while the session
  kept sending, and with direct memory, the default, could read memory it had already freed. A message overwritten
  during a resend is now gap filled instead.
- The file messages store could resend a torn message when a resend ran while the session kept sending, or log the
  session out with "Unable to fetch FIX messages to resend". A message overwritten during a resend is now gap filled
  instead.
- The file messages store's `syncWrites`, on by default, did not make writes durable: they could be lost in an OS
  crash or a power loss. Each store call now forces its writes to disk, which costs latency; turn `syncWrites` off for
  the previous behavior, durable across a process crash only.
- The async messages store failed a resend, logging the session out with "Unable to fetch FIX messages to resend",
  when the session kept sending: it waited for its queue to empty. It now waits only for the messages sent before the
  resend.
- The JDBC messages store read a whole resend range into memory before sending its first message on PostgreSQL, and
  read it 10 rows per round trip on Oracle. It now streams the range, `findFetchSize` rows at a time (500 by default).
- **Async store: writes could be lost when an engine stopped or crashed during a storage outage, or crashed during a
  write.** The first messages that failed to store were kept in memory, so a stop or crash before the storage came back
  lost them, with nothing in the log. They now stay in the queue on disk and are stored once it is back. After a crash,
  what was being written is written again, which the store ignores if it already holds it. A message the store keeps
  refusing while its storage is up now costs that message alone, not its whole batch.
- **A settings update that did not restart a connected session now takes effect when the session next connects.** The
  session used to keep its old settings across reconnections, its session time window reopening, and an operator's
  logout and logon, until it was restarted some other way.
- The HTTP admin API's OpenAPI document described each session in `GET status` with `loggedIn`, `connected` and
  `withinSessionTime`, which are not sent, and without its `status`.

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

[0.9.1]: https://github.com/lolaf-org/staffix/releases/tag/v0.9.1
[0.9.0]: https://github.com/lolaf-org/staffix/releases/tag/v0.9.0
