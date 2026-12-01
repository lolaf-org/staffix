# Runtime administration

Sessions need operating: log one on, reset a sequence number after a counterparty's overnight, reload settings
without a restart. Staffix separates **what those operations are** from **how they reach the engine**, so you are not
forced onto a management protocol you do not use.

---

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
| `registerSessionLifecycleListener` / `unregister…` | be told as sessions come and go |

**`AdminApiExporter`** is the SPI that publishes that contract over a transport. `JmxAdminApi` and `HttpAdminApi`
are two implementations of it, and nothing more privileged than that.

---

## JMX, the shipped exporter

```java
FixEngineBuilder.builder()
        .adminApiExporter(JmxAdminApiSettings.builder()
                .instanceId("my-fix-jmx-admin")
                .jmxDomain("com.example.trading")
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
operations `switchover()` and `switchoverTo(nodeId)` (answering its outcome), `updateElectable(boolean)` (maintenance mode), `resync()` and
`resyncSession(String fixSessionId, String fixSessionType)`. An engine that does not lead refuses the session actions above, since
running one there would put the session up on both nodes. Changes to a replicated settings store are refused there too:
make them on the leader, which [passes them to the follower](high-availability.md#session-settings-on-every-node).

The engine-level MBean names a session by its full `toString()` form, `alpha.trading:VERSION_44:SENDER->TARGET`, in
both `getInitiatorsTargets()` and `switchInitiatorSession(String)`: a session name is unique only within its group.
Copy the string from the first into the second.

---

## HTTP, for the staffix admin console

`staffix-admin-api-http-impl` serves the admin API as JSON over HTTP, with the JDK's own HTTP server, and announces
the engine to a [staffix admin console](https://github.com/lolaf-org/staffix-admin), which then shows its sessions and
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

A session is always addressed by its name: an acceptor session's, or an initiator's main config's, whichever config
the initiator is running. An operation answers once the engine has taken it, not once the session reached the new
state: read `status` again to see it.

| request, under `v1/` | |
|---------|---|
| `GET sessions` | every running session: its configs (for an initiator the main one, then its backups, with the addresses each dials), each config's identity and dictionaries, its messages logger and monitoring plugin instance ids, the session settings store holding it; with a `version`, also its `ETag`, that changes only when the sessions or their settings do |
| `GET status` | every session's `status` (`LOGGED_IN`, `LOGGED_OUT_BY_OPERATOR`, `LOGGED_OUT_OUTSIDE_SESSION_TIME`, `LOGGED_OUT_INSIDE_SESSION_TIME`), running config, sequence numbers, whether an update of its settings waits for its next connection (`pendingSettingsUpdate`), `probesVersion` and the worst level of its ongoing alerts (`alertLevel`, absent when none), the same for each of the engine's own components with probes (`components`), with `sessionsVersion` and `alertsVersion`: fetch `sessions` or `alerts` again when one differs |
| `GET alerts` | every probe in alert across the engine: session (or `component`), probe, level, message, since and runbook URL, with the `alertsVersion` it is at least as recent as |
| `GET sessions/{group}/{name}/probes` | the session's [probes](alerting.md): name, description, intervals, labels and runbook URL; the `ETag` is its `probesVersion` in `status`, which changes only when a probe is added or removed |
| `GET sessions/{group}/{name}/probes/states` | where each probe stood at its last evaluation: level, message and since while in alert |
| `POST sessions/{group}/{name}/probes/{probe}/clear` | [clears the probe's alert by hand](alerting.md#clearing-an-alert-by-hand); 409 when it is not in alert or its evaluator refuses |
| `GET engine/{component}/probes`, `GET engine/{component}/probes/states`, `POST engine/{component}/probes/{probe}/clear` | the same for one of the engine's own components with probes, such as `ha`; 404 for a component without probes |
| `GET schemas/session-settings` | the JSON Schema of a session's settings document, every field described, with its default |
| `GET sessions/{group}/{name}/settings` | the session's settings as a document of that schema; an application setting declared secret, or whose name looks secret, is masked |
| `PUT sessions/{group}/{name}/settings?restart=true\|false` | replaces them in the store holding them. `restart` is required: `true` restarts a live session on them now, `false` leaves it on its old settings until it next connects; a disconnected session is rebuilt on them at once either way. A masked value keeps the session's. An acceptor session's CompIDs may change, with `restart=true`; an initiator's id is set by its targets |
| `DELETE sessions/{group}/{name}/settings` | removes the session from its store, which stops it: a live session is logged out and disconnected |
| `GET sessions/{group}/{name}/application-settings` | the application settings the session's application declares, `{"id", "description", "secret"}` |
| `POST sessions/{group}/{name}/logon`, `logout` | |
| `POST sessions/{group}/{name}/reset` | `{"mode": "RESET_SEQUENCE"}` |
| `PUT sessions/{group}/{name}/seqnums` | `{"incoming": 1, "outgoing": 1}`, either may be left out |
| `POST sessions/{group}/{name}/messages` | `{"messages": ["35=B|148=hello|"], "separator": "|", "possDup": false}`, sent in order; stops at the first refused one |
| `POST sessions/{group}/{name}/activate` | `{"config": "trading-drp"}` switches an initiator session to one of its configs |
| `GET sessions/meters`, `GET sessions/{group}/{name}/meters` | the meters each running session (or this one) publishes, with their descriptions: the monitoring's own and the application's custom timers once it asked for them |
| `GET engine/meters` | the meters of the engine's own components, such as its high availability, tagged with the engine alone |
| `GET ha`, `GET ha/sessions` | the engine's [high availability](high-availability.md): role, epoch, leader, what its election supports, each follower (connected, in sync, unsent bytes, lag) or the connection to the leader; and per replicated session, its mode, whether a follower holds it, and on a follower whether it would be taken over cleanly now. 404 on an engine without |
| `POST ha/switchover` | hands leadership to the sync follower with the least left to store, or `?to=<node id>`'s, a disaster-recovery copy included (400 for a node that is not a peer): logs the sessions out, hands every write over, transfers; answers `{"outcome": "TRANSFERRED"}`, or `NO_FOLLOWER_IN_SYNC`, `FOLLOWER_STORE_BEHIND` (nothing changed), `NOT_HANDED_OVER`, `NOT_TRANSFERRED` (this node leads again) |
| `POST ha/electable` | `{"electable": false}` takes the node out of elections for maintenance, `true` puts it back; a leader switches over first; 409 when the election cannot, or that switchover does not succeed |
| `POST ha/resync`, `POST ha/sessions/{group}/{name}/resync` | sends the follower a fresh copy of every replicated session, or of one, named as `ha/sessions` lists it; leader only (409 otherwise) |
| `GET session-components` | what a session's settings can name: application factories with their application ids, message stores, messages loggers, session plugins with the plugin types (full class names) they serve |
| `GET session-settings-stores`, `POST session-settings-stores/{id}/reload?restart=true\|false` | each store says whether a change made through the API survives a restart (`persistent`); a reload takes the required `restart` as `PUT sessions/{group}/{name}/settings` does |
| `POST session-settings-stores/{id}/sessions` | adds a session, a settings document, to the store, which starts it; answers `201` with its `Location` |
| `GET components` | the messages loggers and session plugins the engine was built with, each with its type and plain settings (nested ones included; functions, executors and credentials left out or masked); a plugin also lists the plugin types it serves, a wrapper's delegates included. Introspection: the fields follow the settings classes and may change with them |
| `GET dictionaries/{id}` | a dictionary a session config lists in `sessions`, with its SHA-256 as `ETag` |

A session switching config while an operation on it runs answers 409: retry. The read-only token is answered 403 for
anything but a `GET`.

With [high availability](high-availability.md#session-settings-on-every-node), a change to a replicated settings store is
made on the leader (409 on a follower) and reaches the follower without the call waiting for it; on a follower,
`GET ha` lists what still differs in `sessionSettingsDifferences`.

An error answers with its status and an `application/problem+json` body, `{"status": 409, "detail": "..."}`.
The API is described by an OpenAPI 3.1 document at `GET /openapi.yaml`, served without a token.
A failed announcement is logged and retried; it never stops the engine or the API. The announcement is the console's
protocol: a `POST` of `{"engineId", "baseUrl", "token", "staffixVersion"}` to `<url>/api/engines/announce`
with HTTP Basic credentials; another tool can receive it on that path.

Serve it over HTTPS outside a test setup (`sslContext`), and announce to an `https` console: the token travels in
every request and in the announcement, and the API can send messages on your sessions. An engine announcing to a
plain `http` console logs a warning at start.

---

## Writing your own exporter

If JMX is not your operational protocol, implement `AdminApiExporter` and register it with a settings object like
any other part: the whole administrative surface is then available over REST, gRPC or your own management bus.

```java
public class RestAdminApi implements AdminApiExporter {
    // handed the AdminApi; expose its operations however you like
}
```

The exporter is chosen by settings like every other pluggable part, so swapping transports is a configuration change
rather than a fork. Look at
[`JmxAdminApi`](../admin-apis/jmx/jmx-impl/src/main/java/org/lolaf/staffix/admin/jmx/JmxAdminApi.java) as the
worked example: it is a thin adapter, and yours should be too.

---

## Spring Boot

The starter wires the JMX and HTTP exporters from properties, and the actuator module adds a `fix-sessions` endpoint; the
properties are in [Spring Boot](spring-boot.md#monitoring-and-admin).

`staffix.actuator.fix-session-state-contributes-to-health-status=true` turns the health endpoint DOWN when a session
that should be logged in is not: it is inside its schedule, nobody logged it out on purpose, and it is not logged in.
A session outside its session time, or logged out through the admin API, stays UP: DOWN is exactly a
`logonStatus` of `LOGGED_OUT_INSIDE_SESSION_TIME`. The health details show each session's `logonStatus`,
`desiredState` and `withinSessionTime`, so a DOWN can be traced to its session. It is off by
default: a load balancer should usually see a counterparty outage, but a liveness probe should not restart the
application over it, so feed it to a readiness check, not a liveness one.

---

## Switching an initiator to a backup

A counterparty's backup site does not always take the same session: it may use another session id, another host, or
both. Every session an initiator can run is a `FixInitiatorTarget`, a session id with its own addresses: the main
target it starts on, and backup targets it can be switched to:

```java
FixInitiatorBuilder.builder()
        .mainTarget(FixInitiatorTarget.builder()
                .fixSessionId(mainSessionId)
                .connectAddress(new InetSocketAddress("fix.broker.com", 9876))
                .build())
        .backupTarget(FixInitiatorTarget.builder()
                .fixSessionId(backupSessionId)
                .connectAddress(new InetSocketAddress("dr.broker.com", 9876))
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
- on a stopped initiator, only picks the session the next `start()` runs. A restarted initiator starts on its main
  target;
- if the new session fails to start, stops the initiator and rethrows the failure. That session stays picked, so
  once the cause is fixed, `start()` retries it.

The other admin operations address the session an initiator runs now. A change of the main target's settings applies
to the session running now, whichever target it is, and while they are removed from their store no switch is
possible.

---

## Reloading settings

`reloadFixSessionsSettingsStore(instanceId, restartLiveSessions)` re-reads one settings store. With the file-backed
store this is how a YAML change reaches a running engine: edit the file, call reload, and the engine picks up the new
settings without a restart.

The engine reconciles what it read against what it manages, keyed by `FixSessionId`, and applies the difference
through the store's `add`, `remove` and `update`, which is what initiators and acceptors react to.

**Reloading is not a read-only operation.** Each difference is applied as the admin API's own calls apply it:

| change | live session | disconnected session |
|--------|--------------|----------------------|
| settings added | started | started |
| settings changed, `restartLiveSessions` false | keeps running on its old settings until it next connects | rebuilt on the new ones at once |
| settings changed, `restartLiveSessions` true | restarted on the new ones now | rebuilt on the new ones at once |
| settings removed | logged out and stopped | stopped |

A removal is never deferred: a reload that no longer finds a session's settings stops that session, so check what a
store holds before reloading it on a running engine.

Calling `add`, `remove` or `update` on a store directly behaves as a reload with `restartLiveSessions` false.
