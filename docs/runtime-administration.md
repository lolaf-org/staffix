# Runtime administration

Sessions need operating: log one on, reset a sequence number at a counterparty's request, reload settings without
a restart. Staffix separates **what those operations are** from **how they reach the engine**, so you are not
forced onto a management protocol you do not use.

## The two layers

**`AdminApi`** is the contract: transport-independent, and the whole administrative surface:

| operation | |
|-----------|---|
| `logonSession(FixSessionId)` / `logoutSession(FixSessionId)` | bring a session up or take it down |
| `resetSession(FixSessionId, ResetFixSessionMode)` | reset sequence state |
| `setIncomingSeqNum` / `setOutgoingSeqNum` | set either side's sequence number |
| `getIncomingSeqNum` / `getOutgoingSeqNum` | read them |
| `getManagedFixSessions()` | the live sessions |
| `getManagedFixSessionsSettings()` | their settings |
| `getFixSessionsSettingsStoresInstanceIds()` | which settings stores exist |
| `reloadFixSessionsSettingsStore(String, boolean)` | re-read one, picking up changes without restarting the engine; see [Reloading settings](#reloading-settings) |
| `switchInitiatorSession(FixSessionId)` | move an initiator to another of its [targets](#switching-an-initiator-to-a-backup) |
| `getInitiatorsTargets()` | each initiator's sessions, and the one it runs |
| `getAcceptorsSessions()` | each acceptor's sessions |
| `getChangeableComponents()`, `testComponent`, `addComponent`, `replaceComponent`, `removeComponent` | see, try and change the engine's components; see [Changing components while the engine runs](components-stores.md#changing-components-while-the-engine-runs) |
| `getSessionsUsing(component)`, `isUsedByHighAvailability(component)` | what uses a component |
| `registerSessionLifecycleListener` / `unregister…` | be told as sessions come and go |

**`AdminApiExporter`** is the SPI that publishes that contract over a transport. `JmxAdminApi` and `HttpAdminApi`
are two implementations of it, and nothing more privileged than that.

## JMX, the shipped exporter

```java
FixEngineBuilder.builder()
        .adminApiExporter(JmxAdminApiSettings.builder()
                .instanceId("my-fix-jmx-admin")
                .jmxDomain("com.example.gateway")
                .build())
        // …
```

| setting | default |
|---------|---------|
| `jmxDomain` | `org.lolaf.staffix` |
| `mBeanServer` | the platform MBean server |

You get an MBean per session exposing `logon()`, `logout()`, `reset(String resetMode)`, `getIncomingSeqNum()`,
`setIncomingSeqNum(long)`, `getOutgoingSeqNum()`, `setOutgoingSeqNum(long)` and `getFixSessionId()`, plus an
engine-level MBean. Any JMX client (JConsole, VisualVM, your monitoring agent) can drive them.

The session MBean's `Probes` and `ProbeStates` attributes list its [probes](alerting.md) and where each stood at its
last evaluation, with each probe's labels and runbook URL; the engine-level MBean's `ActiveAlerts` lists every probe in
alert across the engine, with its scope (`session/group.name`, or `component/ha` for one of the engine's own
components) and runbook URL. Levels are strings, times ISO-8601. The session MBean's `clearAlert(String probeName)`
[clears a probe's alert by hand](alerting.md#clearing-an-alert-by-hand). The engine's own components with probes, such
as its high availability, are listed by the engine-level MBean's `ProbedComponents`, with `getComponentProbes`,
`getComponentProbeStates` and `clearComponentAlert` taking the component's name.

An engine with [high availability](high-availability.md) also registers `type=FixHa`: `Status` and `SessionStatuses`
(the role, the epoch, the leader, what the election supports, each follower and replicated session), and the
operations `switchover()` and `switchoverTo(nodeId)` (answering its outcome), `updateElectable(boolean)` (maintenance
mode), `resync()` and `resyncSession(String fixSessionId, String fixSessionType)`. An engine that does not lead
refuses the session actions above, since running one there would put the session up on both nodes. Changes to a
replicated settings store are refused there too: make them on the leader, which
[passes them to the follower](high-availability.md#session-settings-on-every-node).

The engine-level MBean names a session by its full `toString()` form, `alpha.main:VERSION_44:SENDER->TARGET`, in
both `getInitiatorsTargets()` and `switchInitiatorSession(String)`: a session name is unique only within its group.
Copy the string from the first into the second.

## HTTP, for the staffix admin console

`staffix-admin-api-http-impl` serves the admin API as JSON over HTTP, with the JDK's own HTTP server, and announces
the engine to a [staffix admin console](https://staffix-admin.lolaf.org/), which then shows its sessions and
drives them. Nothing has to be configured on the console side: the engine tells it where it is and which token to use.

```java
FixEngineBuilder.builder()
        .adminApiExporter(HttpAdminApiSettings.builder()
                .port(8686)
                .announcement(HttpAdminApiSettings.AnnouncementSettings.builder()
                        .url("https://staffix-admin.example.com")
                        .username("engine")
                        .password(System.getenv("STAFFIX_ADMIN_ENGINE_PASSWORD"))
                        .build())
                .build())
        // …
```

| setting | default | |
|---------|---------|---|
| `bindAddress` | `0.0.0.0` | |
| `port` | `8686` | 0 picks a free port |
| `sslContext` | none | serves HTTPS when set |
| `apiToken` | random | the bearer token every request must carry; random means only the console it is announced to knows it |
| `readOnlyApiToken` | none | a second token allowed `GET` requests only, for monitoring tools that must not operate sessions |
| `announcement` | none | the console to announce the engine to, below; none serves the API without announcing it |

| `AnnouncementSettings` | default | |
|---------|---------|---|
| `url` | required | the console's URL |
| `advertisedUrl` | derived | where the console reaches the engine; set it behind a proxy or a NAT |
| `username` / `password` | none | a console user with the ENGINE role, used only to announce; they grant nothing on this API |
| `sslContext` | JVM default | trusts an HTTPS console whose certificate the JVM's default truststore does not, such as one from a private CA |
| `interval` | 30 s | the engine announces itself again on every interval, so a restarted console finds it |
| `scheduler` | its own thread | runs the announcements; one you pass is left running at shutdown |

Each engine is served under `/engines/{instanceId}/`, so several engines of one JVM can share a port, each with its
own token. `GET /engines/{instanceId}/` gives the engine's id, its staffix version and the API versions it serves;
every other request is under one of them, `v1` today, so a later incompatible version can be served next to it.

A request has 30 seconds to arrive before its connection is closed, as requests are served one at a time (a
switchover or a change of components, which can take long, does not hold the others). This is the JDK HTTP server's
`sun.net.httpserver.maxReqTime`, in seconds, which applies to every such server of the JVM; set it on the command line to
choose another limit, or `-1` for none.

A session is always addressed by its name: an acceptor session's, or an initiator's main config's, whichever config
the initiator is running. An operation answers once the engine has taken it, not once the session reached the new
state: read `status` again to see it.

Every request is under `v1/`; `{session}` stands for `{group}/{name}`. The OpenAPI document at `GET /openapi.yaml`
has every request and response body.

**Sessions**

| request | does |
|---|---|
| `GET sessions` | the running sessions: their configs (an initiator's main one, then its backups, with their addresses), identities, dictionaries, logger, monitoring plugin and settings store. Its `ETag` changes only when the sessions or their settings do |
| `GET status` | each session's `status` (`LOGGED_IN`, `LOGGED_OUT_BY_OPERATOR`, `LOGGED_OUT_OUTSIDE_SESSION_TIME`, `LOGGED_OUT_INSIDE_SESSION_TIME`), running config, sequence numbers, `pendingSettingsUpdate` and worst ongoing alert; the same for the engine's components with probes; `sessionsVersion` and `alertsVersion` say when to fetch `sessions` or `alerts` again |
| `POST sessions/{session}/logon`, `logout` | logs the session on or out |
| `POST sessions/{session}/reset` | `{"mode": "RESET_SEQUENCE"}`. `LOGOUT_LOGON_RESET_NUM_FLAG`, for an initiator, resets on the next Logon when the session is logged out, and `RESET_SEQUENCE_IN_SESSION` answers 409 then |
| `PUT sessions/{session}/seqnums` | `{"incoming": 1, "outgoing": 1}`, either left out to keep it |
| `POST sessions/{session}/messages` | `{"messages": ["35=B|148=hello|"], "separator": "|", "possDup": false}`: sent in order, stopping at the first refused |
| `POST sessions/{session}/activate` | `{"config": "main-dr"}`: switches an initiator session to one of its configs |

**Settings**

| request | does |
|---|---|
| `GET schemas/session-settings` | the JSON Schema of a session's settings document, every field described with its default |
| `GET sessions/{session}/settings` | the settings as such a document, a `${...}` placeholder shown as it is and not as what it resolves to; secret application settings, and names that look secret, are masked, unless they are a placeholder without a default |
| `PUT sessions/{session}/settings?restart=` | replaces them in their store; a masked value, or a placeholder sent back as it was, keeps the session's. `restart` is required: `true` restarts a live session now, `false` at its next connection; a disconnected one is rebuilt at once. An acceptor session's CompIDs may change, with `restart=true`; an initiator's are set by its targets |
| `DELETE sessions/{session}/settings` | removes the session from its store, which logs it out and stops it |
| `GET sessions/{session}/application-settings` | the [settings the application declares](fix-application.md#settings-the-application-needs) |
| `GET session-settings-stores` | the stores, each saying whether a change survives a restart (`persistent`) |
| `POST session-settings-stores/{id}/reload?restart=` | rereads a store; `restart` as for `PUT settings` |
| `POST session-settings-stores/{id}/sessions` | adds a session, a settings document, which starts it; `201` with its `Location` |
| `GET session-components` | what settings can name: application factories and their application ids, stores, loggers, messages pipelines, alerts publishers, plugins and the plugin types they serve |

**Components**

| request | does |
|---|---|
| `GET components` | every component the engine has now, by kind, with its type and settings; `componentsStore` names the [components store](components-stores.md) holding one, and `componentsStores` lists them with their settings, each saying whether a change survives a restart (`persistent`), without the components one was declared with in code; `usedBy` lists the sessions whose settings choose it, by name or by default, and `usedByHighAvailability` says whether high availability uses it, which stops it from being replaced or removed; a `${...}` placeholder is shown as it is, those of a telemetry address, time unit and step also resolved, as `resolvedTelemetry`; secrets are masked, an [object of your application](getting-started.md#objects-of-your-application), such as a data source, shows its name, and a value set in code only its class, as `javaType`; follows the settings classes, so may change with them |
| `GET components/{kind}/{id}` | the document of one that can change, as its [components store](components-stores.md#the-file-store) holds it but in JSON; secrets are masked and a `${...}` placeholder shown as it is, as for a session's settings |
| `PUT components/{kind}/{id}?restart=&acceptMessagesLoss=` | replaces it with the document sent; a masked secret, or a placeholder sent back as it was, keeps the component's value. `restart` is required: `true` restarts the live sessions using it now, `false` moves each at its next connection. `acceptMessagesLoss`, `false` by default, is needed for a message store that does not store in the same place |
| `POST components/{kind}/{id}/test` | tries the document that `PUT` would replace it with, and changes nothing. `200` with what was `tried` and works, or nothing in it when there is nothing to try; 409 when it does not work, with the reason in its `detail`, or has not answered within a few seconds |
| `DELETE components/{kind}/{id}` | removes it; 409 while something uses it |
| `POST components-stores/{storeId}/components` | starts a new component and saves it to that store; `201` with its `Location` |
| `POST components-stores/{storeId}/components/test` | tries the document that `POST` would add, and changes nothing; answers as the test of a replacement |
| `GET schemas/components` | the types of component the engine can add while it runs, those of your own jars included, each with its `kind`, a `summary` and whether its settings are `described` |
| `GET schemas/components/{type}` | the JSON Schema of one type, for a form, with its guide, also for a component set when the engine is built, such as an application factory; a setting naming an [object of your application](getting-started.md#objects-of-your-application) lists the ones it can name in `x-staffix-objects`, each with its `name` and, if it was given one, its `description`. `404` for a component of your own that does not [describe itself](writing-components.md#describing-it-for-tools) |

A component is addressed by its kind (`messages-store`, `messages-logger`, `messages-pipeline`, `alerts-publisher` or
`session-plugin`) and its `instanceId`. Session plugins of different types can share an id: `?type=` with the plugin's type
then tells which one, and a request without it answers 400.

A document is what a [component file](components-stores.md#writing-the-settings) holds, in JSON. This one, sent to
`POST components-stores/default/components`, adds a message store that sessions can then name:

```json
{"schemaVersion": 1, "type": "JdbcMessageStoreSettings", "instanceId": "orders", "dataSource": "ordersDb"}
```

[Changing components while the engine runs](components-stores.md#changing-components-while-the-engine-runs) has the rules
for what can be replaced or removed, and for placeholders, which this API applies whatever the store. A change that breaks
them answers 409, as does a component that fails to start or cannot be saved, with the reason in its `detail`; an invalid
document answers 400. The engine then keeps what it had. One 409 differs, and its `detail` says so: the
component has changed, but the sessions it names failed to restart on it. With high availability, change the components
[on every node](high-availability.md#components-on-every-node): they are not replicated.

**Alerts and meters**

| request | does |
|---|---|
| `GET alerts` | every probe in alert across the engine, with the `alertsVersion` it is at least as recent as |
| `GET sessions/{session}/probes`, `…/probes/states` | the session's [probes](alerting.md), and where each stood at its last evaluation. The `ETag` is the `probesVersion` in `status` |
| `POST sessions/{session}/probes/{probe}/clear` | [clears an alert by hand](alerting.md#clearing-an-alert-by-hand); 409 when not in alert or refused |
| `GET engine/{component}/probes`, `…/probes/states`, `POST …/probes/{probe}/clear` | the same for an engine component with probes, such as `ha`; 404 for one without |
| `GET sessions/meters`, `GET sessions/{session}/meters` | the meters the sessions publish, with descriptions, the application's own included |
| `GET engine/meters` | the meters of the engine's own components |

**[High availability](high-availability.md)** (404 on an engine without it)

| request | does |
|---|---|
| `GET ha`, `GET ha/sessions` | the node's role, leader and followers, and each replicated session's state; see [Watching it](high-availability-operations.md#watching-it) |
| `POST ha/switchover`, `?to=<node id>` | a [planned switchover](high-availability-operations.md#planned-switchover-and-maintenance); answers its `outcome` |
| `POST ha/electable` | `{"electable": false}` for maintenance, `true` to put the node back; 409 when it cannot |
| `POST ha/resync`, `POST ha/sessions/{session}/resync` | sends the followers a fresh copy of every replicated session, or one; leader only |

**Engine**

| request | does |
|---|---|
| `GET dictionaries/{id}` | a dictionary a session config lists, with its SHA-256 as `ETag` |
| `POST announce` | announces the engine to its console again, at once and then on every interval; 202, the engine logs the console's answer; 409 without an `announcement` |

A session switching config while an operation on it runs answers 409: retry. The read-only token gets 403 for
anything but a `GET`.

With [high availability](high-availability.md#session-settings-on-every-node), a change to a replicated settings
store is made on the leader (409 on a follower) and reaches the follower without the call waiting for it; on a
follower, `GET ha` lists what still differs in `sessionSettingsDifferences`.

An error answers with its status and an `application/problem+json` body, `{"status": 409, "detail": "..."}`. The
OpenAPI 3.1 document is served without a token.

A failed announcement is logged and retried; it never stops the engine or the API. Only a console answering that the
engine's staffix is too old for it ends the announcements: the engine logs the version the console needs, and announces
itself again when it restarts or on a `POST announce`. That request needs the API's token, so set `apiToken` to be able
to send it: a random one is only known to the console.

The announcement is the console's protocol: a `POST` of `{"engineId", "baseUrl", "token", "staffixVersion"}` to
`<url>/api/engines/announce` with HTTP Basic credentials; another tool can receive it on that path. To refuse an engine
as too old, it answers an `application/problem+json` whose `type` is `urn:staffix-admin:engine-too-old`, with the version
it needs as `minimumStaffixVersion`.

Serve it over HTTPS outside a test setup (`sslContext`), and announce to an `https` console: the token travels in
every request and in the announcement, and the API can send messages on your sessions. An engine announcing to a
plain `http` console logs a warning at start.

## Writing your own exporter

If JMX is not your operational protocol, implement `AdminApiExporter` and plug it in with its settings and a factory
like any other part (see [Writing your own components](writing-components.md)): the whole administrative surface is
then available over REST, gRPC or your own management bus.

```java
public class RestAdminApi implements AdminApiExporter {
    // handed the AdminApi; expose its operations however you like
}
```

Swapping transports is then a configuration change rather than a fork. Look at
[`JmxAdminApi`](../admin-apis/jmx/jmx-impl/src/main/java/org/lolaf/staffix/admin/jmx/JmxAdminApi.java) as the
worked example: it is a thin adapter, and yours should be too.

## Spring Boot

The starter wires the JMX and HTTP exporters from properties, and the actuator module adds a `fix-sessions`
endpoint; the properties are in [Spring Boot](spring-boot.md#monitoring-and-admin).

`staffix.actuator.fix-session-state-contributes-to-health-status=true` turns the health endpoint DOWN when a session
that should be logged in is not: it is inside its schedule, nobody logged it out on purpose, and it is not logged in.
A session outside its session time, or logged out through the admin API, stays UP: DOWN is exactly a
`logonStatus` of `LOGGED_OUT_INSIDE_SESSION_TIME`. The health details show each session's `logonStatus`,
`desiredState` and `withinSessionTime`, so a DOWN can be traced to its session. It is off by default: a load
balancer should usually see a counterparty outage, but a liveness probe should not restart the application over it,
so feed it to a readiness check, not a liveness one.

## Switching an initiator to a backup

A counterparty's backup site does not always take the same session: it may use another session id, another host, or
both. Every session an initiator can run is a `FixInitiatorTarget`, a session id with its own addresses: the main
target it starts on, and backup targets it can be switched to:

```java
FixInitiatorBuilder.builder()
        .mainTarget(FixInitiatorTarget.builder()
                .fixSessionId(mainSessionId)
                .connectAddress(new InetSocketAddress("fix.peer.example", 9876))
                .build())
        .backupTarget(FixInitiatorTarget.builder()
                .fixSessionId(backupSessionId)
                .connectAddress(new InetSocketAddress("dr.peer.example", 9876))
                .build())
        .build();
```

The same session on another host is not a backup target: it is one more `connectAddress` of its target, and the
addresses are tried in turn. A backup target runs on the main target's settings, only its session id differs: the main
target needs initiator settings in a settings store, a backup must have none. `newInitiator` fails if the main's
settings are missing, if a backup has settings of its own, if a session id appears twice, or if a backup target is
already used by another initiator or an acceptor; `start()` also fails if a backup has settings of its own.

The initiator **never switches on its own**: moving to a backup usually comes with a decision about sequence numbers
that only the operator can make. Switch with `FixInitiator.switchTo`, `AdminApi.switchInitiatorSession` or the JMX
engine-level MBean. A switch:

- logs the current session out and waits for the counterparty's answer, up to the initiator's `shutdownMaxDelay`,
  before dialling the backup;
- replaces the session: `FixInitiator.getSession()` returns another object, and the per-session MBean follows;
- keeps each session's own sequence numbers, so switching back resumes where the main target stopped;
- on a stopped initiator, only picks the session the next `start()` runs. `stop()` then `start()` keeps the session
  picked; an initiator built again, as when the application restarts, starts on its main target;
- if the new session fails to start, rethrows the failure and leaves the initiator started without a session. It does not
  connect again by itself.

After a switch that failed, any of these gives the initiator a session again:

- switch to another target;
- save the main target's settings, which every target runs on, corrected if they are the cause;
- [replace the component](components-stores.md#changing-components-while-the-engine-runs) that failed, if it is one;
- once the cause is fixed, stop and start the initiator, which retries the same target.

The other admin operations address the session an initiator runs now. A change of the main target's settings applies
to the session running now, whichever target it is, and while they are removed from their store no switch is
possible.

## Reloading settings

`reloadFixSessionsSettingsStore(instanceId, restartLiveSessions)` re-reads one settings store. With the file-backed
store this is how a YAML change reaches a running engine: edit the file, call reload, and the engine picks up the new
settings without a restart.

The engine reconciles what it read against what it manages, keyed by `FixSessionId`, and applies the difference
through the store's `add`, `forget` and `update`, which is what initiators and acceptors react to. It writes and deletes
nothing in the files or the table.

**Reloading is not a read-only operation.** Each difference is applied as the admin API's own calls apply it:

| change | live session | disconnected session |
|--------|--------------|----------------------|
| settings added | started | started |
| settings changed, `restartLiveSessions` false | keeps running on its old settings until it next connects | rebuilt on the new ones at once |
| settings changed, `restartLiveSessions` true | restarted on the new ones now | rebuilt on the new ones at once |
| settings removed | logged out and stopped | stopped |

The reload is refused, and changes nothing, if settings are invalid, or if a new or changed session names a component the
engine does not have or lacks a setting its application declares.

A session that fails to start for another reason does not hold back the others: the reload applies every change, then fails
naming the sessions that did not start (a 409 over HTTP). Reloading again does not retry them, as their settings have not
changed since: once the cause is fixed, save the settings of each again with `updateFixSessionSettings`.

A removal is never deferred: a reload that no longer finds a session's settings stops that session, so check what a
store holds before reloading it on a running engine.

**A session whose id was edited is another session**: the old one is stopped, then the new one is started, also when only
a CompID changed. With the same name and group, it goes on with the old one's stored messages and sequence numbers in the
file and JDBC message stores, which know a session by these two. When the old file or row is still there beside the new
one, both sessions run; the reload is refused if they have the same name and group.

Calling `add`, `remove` or `update` on a store directly, or `updateFixSessionSettings(sessionId, settings, restart)` on
the admin API, applies the same rules. A live session waiting for its next connection reports it:
`FixSession.hasPendingSettingsUpdate()`, and `pendingSettingsUpdate` in `GET status`. An operator's logon or logout
outlives the rebuild, unless the change sets `desiredSessionState` itself.
