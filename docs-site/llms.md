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
