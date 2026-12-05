# Staffix async messages store

Wraps any message store so its writes go through a Chronicle Queue, off the session thread: see
[Taking I/O off the session thread](https://staffix.lolaf.org/stores-and-loggers/#taking-io-off-the-session-thread)
and [Tuning the async queue](https://staffix.lolaf.org/async-queue-tuning/)
([source](../../../docs/stores-and-loggers.md), [source](../../../docs/async-queue-tuning.md)).
