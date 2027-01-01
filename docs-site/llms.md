# Staffix

> Open-source FIX protocol engine for Java, an alternative to QuickFIX/J and Artio.

Staffix is a FIX protocol implementation for Java 11 and up: session layer, type-safe message encoders for FIX 4.2,
4.3, 4.4, 5.0, 5.0 SP1, 5.0 SP2, FIXT.1.1 and FIX Latest, message stores and loggers, monitoring, alerting, runtime
administration, Spring Boot and high availability. It is an ordinary library that runs in the application's process
and on its threads, and its message path does not allocate.

- Maven Central, groupId `org.lolaf.staffix`; the engine is `staffix-impl`.
- Source: https://github.com/lolaf-org/staffix, Apache License 2.0.
- A Claude Code plugin creates staffix applications, changes their components and migrates QuickFIX/J applications:
  https://github.com/lolaf-org/staffix/blob/main/agentic-coding/claude-plugin/README.md

## Docs

- [Overview](index.md): what Staffix is, what it offers and its measured figures
- [Getting started](getting-started.md): How do I run a first session, which dependencies and plugin do I add, and what does a program look like?
- [Examples](examples.md): What does a working Staffix program look like, and which one do I copy from?
- [Threading model](threading-model.md): Which thread runs my code, what may I share, and how do I get work off the message path?
- [Writing a FixApplication](fix-application.md): Which callbacks does a session call, in what order, and how do I check a logon without blocking?
- [Decoding a message](decoding-messages.md): How do I read an inbound message, and why does Staffix only decode the fields I asked for?
- [Decoding in depth](decoding-messages-advanced.md): Why decoding works this way, what a header field costs, and what do I use when typed bindings are not enough?
- [Sending messages](sending-messages.md): Which encoder do I use from which thread, how do I batch, and how do I know a message went out?
- [Efficient identifier usage](efficient-identifiers-usage.md): How do I mint and decode ids without allocating, and do I want a UUID or a Snowflake?
- [Configuring a session](configuring-sessions.md): How do I declare a session, wire it to the engine's parts, and make it behave the way my counterparty expects?
- [Acceptors and initiators](acceptors-and-initiators.md): How do I connect a session: reconnection, backup targets, TLS, I/O threads, socket options and stopping?
- [Session settings stores](session-settings-stores.md): Where are my session settings kept, and how do I load them from YAML, the classpath or the environment?
- [Components stores](components-stores.md): Where are my message stores, loggers and plugins declared, and how do I load them from YAML files or a database?
- [FIX versions and dictionaries](fix-versions-and-dictionaries.md): Which package do I depend on, how do I run several FIX versions at once, and how do I generate one from a counterparty's dictionary?
- [Stores and loggers](stores-and-loggers.md): Where do my messages get persisted and logged, and how do I keep that off the latency path?
- [Spring Boot](spring-boot.md): How do I declare the whole engine in `application.properties`?
- [Monitoring](monitoring.md): How do I get metrics and dashboards without putting them on the message path?
- [Tracing](tracing.md): How do I trace each message through my application and across to my counterparty, and what does it cost?
- [Alerting](alerting.md): How do I get told when a session is down, a store falls behind, or my own condition goes wrong?
- [Choosing an HTTP client](http-clients.md): Which HTTP client should OTLP logs, metrics, traces and Alertmanager publish through, and how do I plug it in?
- [Network monitoring](network-monitoring.md): How long is the line to my counterparty, and do our clocks agree?
- [Runtime administration](runtime-administration.md): How do I log a session on, reset a sequence number, or reload settings on a running engine, over the protocol I actually use?
- [High availability](high-availability.md): How do I run a follower engine that takes over my sessions when the leader fails, and what does my counterparty see?
- [Operating high availability](high-availability-operations.md): What happens to sequence numbers on a failover, how do I switch over or fence a leader, and what do I watch?
- [High availability settings](high-availability-settings.md): What does every high availability setting decide, and what is its default?
- [Performance](performance.md): What are the measured latency and allocation figures, and how is that latency achieved?
- [Tuning for latency](tuning-for-latency.md): What do I actually change to get the numbers in [Performance](performance.md), and what does each one cost?
- [Tuning the async queue](async-queue-tuning.md): Where do I put the async messages pipeline's queue, should it use huge pages, and what do the pretouch, batching and reader settings change?
- [JVM warmup](jvm-warmup.md): How do I get the message path compiled before the first real message arrives?
- [Session plugins](session-plugins.md): How do I attach my own behaviour to every message (stamp a field, audit, measure) without touching the application?
- [Writing your own components](writing-components.md): How do I write my own message store, logger, settings store, publisher or admin exporter, test it and plug it into Spring Boot?
- [Compared to other FIX engines](comparisons.md): How does Staffix differ from QuickFIX/J and Artio, and when should I pick one of them instead?
