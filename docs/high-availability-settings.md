# High availability settings

The settings of a [high availability](high-availability.md) cluster. Each session asks for replication in its own
settings, see [Setting it up](high-availability.md#setting-it-up); the Spring Boot properties are in
[Spring Boot](spring-boot.md#high-availability).

## `ReplicationHaSettings`

| setting | default | what it decides |
|---|---|---|
| `logCapacity` | 16 MiB | Off-heap memory holding the writes the follower has not received yet. A follower this far behind makes the sessions' writes wait for it, at most `logFullTimeout`. The largest message replicated is half of it. |
| `replicationLanes` | 1 | How many lanes the leader splits the sessions over, each its own connection, `logCapacity` log and sender thread, with a network thread on each node. A snapshot, or a follower slow to apply, then holds back only the sessions of its lane, and the follower applies the lanes in parallel. Costs `logCapacity` of off-heap memory and the threads again per lane. The follower opens as many as the leader has. |
| `heartbeatInterval` | 1s | How often an idle leader tells its followers where it stands. |
| `reconnectInterval` | 1s | How long a follower waits between two attempts to reach its leader. |
| `sendBuffers` | 4 | Write buffers per follower lane, a power of two, allocated as first needed. More help a distant follower; each costs the largest event frame (`logCapacity` / 8, 64 KiB at least) of off-heap memory per follower lane. |
| `snapshotChunkBytes` | 64 KiB | The most bytes of a snapshot sent between two batches of the other sessions' writes. The leader reads each chunk from the session's store while the lane's live writes wait, about 70 µs from a file store at 64 KiB. Larger finishes a snapshot sooner under load, smaller delays the other sessions less. |
| `asyncBatchDelay` | 0 | How long the leader may hold the writes of `ASYNC` sessions, to send more of them at once: less CPU on both nodes under load, for a follower up to the delay further behind, so a failover may lose up to the delay more of them. A `SYNC` send is never held, and takes along what is. Zero sends every write at once. |
| `asyncAckInterval` | 1ms | How often the leader asks a follower to acknowledge the writes of `ASYNC` sessions, which no send waits for. Longer spares CPU on both nodes, and the leader sees a follower fall behind up to the interval later. Never longer than `heartbeatInterval`, nor than half of `followerStallTimeout`. Zero asks with every batch of writes. |
| `senderIdleStrategy` | backs off | How the leader's sender, a thread per follower lane, waits for writes. It parks when idle, woken by a write; `BusySpinIdleStrategy` saves the wake-up, for a core per follower. |
| `syncAckIdleStrategy` | backs off | How a `SYNC` send waits for its acknowledgement, on the session's thread. `BusySpinIdleStrategy` sees it at once, for that thread's core while it waits. |
| `syncFollowers` | every follower | The peers a `SYNC` send waits for, by node id: those a failover goes to, not a disaster-recovery copy, which then replicates as if `ASYNC`. The same set on every node, its own id included; each must be among the `peers`. See [Replication modes](high-availability.md#replication-modes). |
| `sessionSettingsReplicated` | true | False stops the leader changing its followers' session settings stores: differences are only reported. |
| `replicatedSettingsStores` | every store that can be | Instance ids of the session settings stores the leader replicates to its followers; a memory store cannot be. The others are only compared. The engine refuses to start on a named store it does not have, or one that cannot be replicated. |
| `followerStoreWriterThreads` | 0 | Threads writing what the follower receives into its stores, its lanes spread over them; 0 writes on each lane's network thread. Set it to the lane count with a durable follower store or `SYNC_RECEIVED` sessions: the network thread then keeps reading while a store writes. Fewer threads than lanes make the lanes sharing one wait for each other's writes. A memory store gains nothing. |
| `followerStoreWriterIdleStrategy` | backs off | How a store writer thread waits for what to write, woken by the network thread that read it. |
| `selectStrategy` | betty's, blocking | How the replication's network threads wait, on every node. An `IdleStrategySelectStrategy` busy spinning saves a system call per wake-up, for a core on each node. |
| `promotionOutgoingSeqNumJump` | 10 000 | How far a new leader moves its outgoing sequence numbers ahead. |
| `handOverTimeout` | 5s | How long a leader stopping cleanly waits to give its followers every write. |
| `switchoverTimeout` | 30s | How long a planned switchover waits for a follower ready to lead, its sessions running meanwhile, then how long it may take before this node leads again. `0s` does not wait: a follower not ready now is refused, and `handOverTimeout` bounds the rest. |
| `switchoverMaxPendingWrites` | 1 000 | The most a follower may have left to store for a switchover to go ahead. Never 0 under traffic. |
| `followerCheckInterval` | 1s | How often a follower checks again two things: how many writes its stores still have to make, which it reports to the leader for a switchover to wait on, and whether it can now accept a session it refused because its settings were missing. Each check looks at every session of a lane. Must be positive. |
| `followerLagAlertThreshold` | 5s | How long a connected follower may go without applying a write before the leader raises a major alert. A follower stalled while connected still reads as in sync, as of its last acknowledgement. |
| `followerStallTimeout` | 10s | How long a follower owing an acknowledgement may stay silent before the leader drops it as hung; it reconnects and is caught up. A slow follower still acknowledges what it applied and is kept. Zero never drops. |
| `logFullTimeout` | 1s | How long a write waits for a follower a whole `logCapacity` behind before the leader drops it as too slow; it reconnects and is caught up by snapshot. The wait holds the FIX IO thread writing, and every session on it. Must be positive. |
| `slowFollowerHoldOff` | 1s | How long a follower dropped as too slow is refused before it may resync, since catching it up adds to the load that made it too slow. Doubled at each drop up to a minute, and started over once it stayed in sync that long. Zero never holds a follower off. |
| `pairName` | the election's | Names the cluster in the status, the same on every node, for a console to group them. Primos gives its `applicationName`; another election gives none unless this is set. |
| `monitoringInstanceId` | none | The monitoring manager publishing the replication's meters. |
| `alertsPublisherInstanceId` | none | The alerts publisher publishing the replication's probes. |
| `encryption` | clear | Whether the replication is encrypted, with which secret and cipher; see [Encrypting the replication](high-availability.md#encrypting-the-replication). |

## Encryption

The cipher is the same on every node:

| setting | default | what it decides |
|---|---|---|
| `cipher` | `AES/CTR/NoPadding` | `AES/CTR/NoPadding` or `ChaCha20`, authenticated by `mac`; or `AES/GCM/NoPadding` or `ChaCha20-Poly1305`, which authenticate themselves |
| `keyBits` | 256 | 128, 192 or 256 for AES; 256 for ChaCha20 |
| `mac` | `HmacSHA256` | The JCE MAC of `AES/CTR/NoPadding` and `ChaCha20`, making tags of 16 bytes or more |
| `provider` | the JVM's | A JCE provider to take the cipher and MAC from, installed by the application |

- **The default allocates nothing per message.** `AES/GCM/NoPadding` and `ChaCha20-Poly1305` allocate a kilobyte or
  more on every frame, in the JDK.
- **For messages of a kilobyte or more, AES-GCM is faster**, the more so with the
  [Amazon Corretto Crypto Provider](https://github.com/corretto/amazon-corretto-crypto-provider) (`provider`
  `AmazonCorrettoCryptoProvider`), which also allocates less, at the price of a native library. ChaCha20 is slower
  than AES on a CPU with AES-NI.
- **Encryption adds a few microseconds to a `SYNC` round trip**, lost in the wake-ups unless every thread busy spins;
  see [Latency](high-availability-operations.md#latency).
