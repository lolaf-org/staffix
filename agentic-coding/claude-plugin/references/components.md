# Staffix components: what the catalogue cannot say

Read `catalogue.md` first: the catalogue holds every component's artifacts, settings, defaults, requirements, how
sessions select it and its guide. This file holds only what is not in the code.

## Dependencies

- **Plain Java**: declare the component's `java.artifact`, without a version when the project imports `staffix-bom`,
  at the project's staffix version otherwise.
- **Spring Boot**: declare the `spring.artifact` only. It brings the impl, and an impl declared again, above all in
  test scope, hides it from the autoconfiguration, which then skips the component without a word.
- **A plain Java project packaged as a single jar** must merge the `META-INF/services` files, or the packaged application
  does not start while its tests pass: `docs/getting-started.md`, "Packaging as a single jar". Check it before adding a
  component.

## What a reference project proves

A component proven here runs in a reference project under `skills/new-app/reference-projects/`, or ran in a project
built while writing this plugin; for the others, the generated environment test is the proof.

- Messages stores: memory and file (reference projects), JDBC (a scratch copy of `plain-java-initiator`, PostgreSQL
  in prod and H2 in the test).
- Messages loggers: SLF4J and file (reference projects).
- The async messages pipeline: no reference project; its tests in the staffix repository run it in an engine.
- Sessions settings stores: memory with Spring Boot, file in plain Java (reference projects).
- Micrometer over OTLP (a generated project).
- High availability: no reference project; the staffix repository's `examples/high-availability` runs a pair.

## The doc to read for each kind

| kind | doc |
| :- | :- |
| `messages-store`, `messages-logger`, `messages-pipeline` | `docs/stores-and-loggers.md`, and `docs/async-queue-tuning.md` for the async pipeline |
| `sessions-settings-store` | `docs/session-settings-stores.md`, and `docs/configuring-sessions.md` for what a session holds |
| `components-store` | `docs/components-stores.md` |
| `session-plugin` | `docs/monitoring.md`, `docs/tracing.md`, `docs/session-plugins.md` |
| `alerts-publisher` | `docs/alerting.md` |
| `admin-api-exporter` | `docs/runtime-administration.md` |
| `high-availability` | `docs/high-availability.md`, `docs/high-availability-operations.md`, `docs/high-availability-settings.md`, and its section in `docs/spring-boot.md` |

## Naming a session plugin

A session names its plugins in `fixSessionPluginsInstanceIds`, a map keyed by the plugin class (the schema's
`x-staffix.pluginClasses`): in a session file, the class name as key under `fixSessionPluginsInstanceIds`; in Spring
Boot properties, `...sessions[0].fix-session-plugins-instance-ids.[org.lolaf.staffix.api.monitoring.FixSessionsMonitoringManager]=<id>`.

## High availability

The catalogue holds `ReplicationHaSettings`, not its leader election: `docs/high-availability.md`, "Setting it up",
gives the primos settings.

- **Election artifacts**: plain Java, `staffix-ha-primos` beside the component's `java.artifact`; Spring Boot,
  `staffix-ha-primos-spring-boot` and the primos starter beside its `spring.artifact`; the staffix ones as any other
  staffix artifact. The BOM does not manage primos: take its version from the staffix version's root pom
  (`primos.version`).
- **Three voters**: the two nodes and a witness, on a third machine, run from the `ghcr.io/lolaf-org/primos-witness`
  Docker image. It never leads; it gives the node left after a loss its majority. Losing any two of the three stops the sessions.
- **Per node, from environment variables**: `nodeId`, the primos node id, its durable `stateDirectory`, its own
  storage. The `peers`, the cluster secret, the sessions and their settings are the same on both nodes.
- **A session is replicated only if it asks**: `highAvailability.replicationMode` in a session file,
  `...sessions[0].ha.replication-mode` in Spring Boot properties, the same on both nodes. A mismatch is refused.
  `ASYNC` unless the user cannot lose a message at a failover; the modes and what each loses are in
  `docs/high-availability.md`, "Replication modes".
- **Two nodes never share a store**: same tables or directory, the session is refused. A memory store on both nodes
  loses everything once both stop.
- **Application state is not replicated**: what the application keeps itself, such as open requests, is its own to
  rebuild on the node that takes over.
- **A follower does not run its sessions**: no acceptor bound, no initiator connecting. Counterparties of an acceptor
  pair need both addresses or a virtual address in front.
- **Proving it**: a test starts both nodes and a witness on local ports, waits for a leader, runs the round trip,
  stops the leader, and runs it again against the other node.

## Facts about a whole kind

- **Where a component is declared in plain Java**: the kinds `messages-store`, `messages-logger`, `messages-pipeline`,
  `alerts-publisher` and `session-plugin` in a components store, given to
  `FixEngineBuilder.componentsStore`: `MemoryComponentsStoreSettings`, `FileComponentsStoreSettings` for YAML files,
  or `JdbcComponentsStoreSettings` for a database table. The others are declared on `FixEngineBuilder` itself. Spring
  Boot's starter has a components store of its own, filled from the properties.
- **Replacing a messages store loses its sequence numbers and messages**: the new store starts empty, so the sessions
  start again at 1 unless the counterparty resets too. Switch at a sequence reset agreed with the counterparty.
- **An environment that drops a component the sessions name** keeps one under that id, or the sessions it shares with
  other environments stop naming it: the index's `selectedBy` says which kinds refuse an unknown id.
