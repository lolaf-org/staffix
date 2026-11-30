# High availability

Two engines run the same sessions. One leads and runs them; the other is a **follower**: started, but with no acceptor
bound and no initiator connecting. It receives every write the leader makes to its session stores, over TCP, and
applies it to its own stores. When the leader fails, the follower takes over its sessions from where the leader left
them, close enough that the counterparty only sees a disconnection and, at worst, a sequence gap it fills by itself.

What it is not: **your application's state is not replicated.** Staffix replicates what the session layer stores
(sequence numbers and the messages it may have to resend). The orders, positions or anything else your application
built from the messages it received are yours to make available on the other node.

The pair is two nodes: a leader and one follower. [`examples/high-availability`](../examples/high-availability) runs
one on your machine, with a witness and a counterparty, to kill and restart by hand.

---

## How it fits together

- **A leader election decides which engine leads.** The shipped one is [primos](https://github.com/lolaf-org/primos),
  which runs the election half of Raft. With two nodes it needs a third voter that never leads, a primos **witness**,
  in a third failure domain, or losing either node would leave no majority.
- **An engine that does not lead builds no session.** Its acceptors bind nothing and its initiators connect nowhere until it
  leads. Session actions sent to it through the admin API (logon, reset, send a message) are refused with a clear
  message (HTTP 409), since running one there would put the session up on both nodes.
- **The leader replicates each write as it makes it**, per session, in the mode the session asks for (see below). The
  follower acknowledges what it applied. The replication itself is [replicos](https://github.com/lolaf-org/replicos),
  a library of its own: each replicated session, and the session settings, are one of its streams.
- **A follower that connects late, or lost the stream, catches up**: from where it left off when the leader still holds
  those writes, else by a snapshot of each session. A snapshot carries the session's sequence numbers and the messages
  the follower's store misses: only those after its last messages when its last 16 are byte for byte the leader's, as
  after a restart with a store that keeps them or a drop as too slow; every message the leader's store keeps
  otherwise, as for a store holding nothing or a deposed leader holding messages the new one never got. A snapshot
  goes in chunks between the other sessions' writes, so they keep replicating, and their `SYNC` sends keep flowing,
  while it lasts, if more slowly: `replicationLanes` keeps that to the sessions sharing its lane.
- **On taking over**, the new leader runs the sessions at the sequence numbers the old one left them, when the old
  leader handed over cleanly. After a failure it moves them ahead first, since the old leader may have sent messages it
  never received (see [Failover and sequence numbers](#failover-and-sequence-numbers)).

## Setting it up

Depend on `staffix-ha-impl` and, for the primos election, `staffix-ha-primos`. Then give the engine a
`ReplicationHaSettings`:

```java
FixEngineBuilder.builder()
        // stores, applications, settings stores as usual
        .highAvailability(ReplicationHaSettings.builder()
                .nodeId("1")
                .clusterName("fix-gateway-prod")
                .peer("1", new InetSocketAddress("fix-a.internal", 17101))
                .peer("2", new InetSocketAddress("fix-b.internal", 17101))
                .leaderElection(PrimosLeaderElectionSettings.builder()
                        .cluster(ClusterConfig.builder()
                                .applicationName("fix-gateway")
                                .nodeId(1)
                                .peer(Peer.application(2, "fix-b.internal", 7421))
                                .witness(Peer.witness(Peer.MAX_ID, "witness.internal", 7421))
                                .build())
                        .stateDirectory(Path.of("/var/lib/fix-gateway/primos"))
                        .bindAddress(new InetSocketAddress(7421))
                        .clusterSecret(secret)
                        .build())
                .build())
        .build();
```

- **`peers` is the same map on every node**: where each node accepts replication while it leads. A node binds its own
  entry and connects to the leader's.
- **`clusterName` is the same on every node**, and an engine of another cluster is refused (`CLUSTER_MISMATCH`): name
  each environment's, so a test engine given a production address does not follow it. Unset is `staffix`, which only
  keeps staffix apart from other applications.
- **The replication node ids are the primos node ids, as decimal text**: primos names the leader by its id, and the
  replication looks that name up in `peers`.
- **Each node has its own `stateDirectory`**, durable: primos keeps its term and vote there, and a node that forgets
  them across a restart can elect two leaders.
- **`clusterSecret` signs every primos datagram.** Without it, a forged datagram can make a leader no majority elected.
- When the application already runs a primos node for its own leader-only work, hand it over with `.node(primosNode)`
  instead of `.cluster(...)`: the FIX sessions and that work then follow one election. Staffix only listens to that
  node; it never starts or stops it.

Then ask for replication per session, in its settings:

```yaml
highAvailability:
  replicationMode: ASYNC        # NONE (default), ASYNC, SYNC_RECEIVED or SYNC_APPLIED
  replicationAckTimeout: PT1S   # SYNC modes only: how long a send waits for the follower, zero for ever
  replicationQuorum: 0          # SYNC modes only: how many sync followers a send waits for, 0 (default) for all in sync
  unencryptedMessageTypes: []   # MsgType(35) values an encrypted replication leaves unencrypted, such as [S]; ["*"] for all
```

**The leader keeps the follower's session settings in line with its own**, see
[Session settings on both nodes](#session-settings-on-both-nodes). A node that becomes leader runs the sessions it has.

The other settings of `ReplicationHaSettings`, with their defaults:

| setting | default | what it decides |
|---|---|---|
| `logCapacity` | 16 MiB | Off-heap memory holding the writes the follower has not received yet. A follower this far behind makes the sessions' writes wait for it, at most `logFullTimeout`. The largest message replicated is half of it. |
| `replicationLanes` | 1 | How many lanes the leader splits the sessions over, each its own connection, `logCapacity` log and sender thread, with a network thread on each node. A snapshot, or a follower slow to apply, then holds back only the sessions of its lane, and the follower applies the lanes in parallel. Costs `logCapacity` of off-heap memory and the threads again per lane. The follower opens as many as the leader has. |
| `heartbeatInterval` | 1s | How often an idle leader tells its follower where it stands. |
| `reconnectInterval` | 1s | How long a follower waits between two attempts to reach its leader. |
| `sendBuffers` | 4 | Write buffers per follower lane, a power of two, allocated as first needed. More help a distant follower; each costs the largest event frame (`logCapacity` / 8, 64 KiB at least) of off-heap memory per follower lane. |
| `snapshotChunkBytes` | 64 KiB | The most bytes of a snapshot sent between two batches of the other sessions' writes. The leader reads each chunk from the session's store while the lane's live writes wait, about 70 µs from a file store at 64 KiB. Larger finishes a snapshot sooner under load, smaller delays the other sessions less. |
| `senderIdleStrategy` | backs off | How the leader's sender, a thread per follower lane, waits for writes. It parks when idle, woken by a write; `BusySpinIdleStrategy` saves the wake-up, for a core per follower. |
| `syncAckIdleStrategy` | backs off | How a `SYNC` send waits for its acknowledgement, on the session's thread. `BusySpinIdleStrategy` sees it at once, for that thread's core while it waits. |
| `syncFollowers` | every follower | The peers a `SYNC` send waits for, by node id: those a failover goes to, not a disaster-recovery copy, which then replicates as if `ASYNC`. The same set on every node, its own id included; each must be among the `peers`. See [Replication modes](#replication-modes). |
| `sessionSettingsReplicated` | true | False stops the leader changing the follower's session settings stores: differences are only reported. |
| `replicatedSettingsStores` | every store that can be | Instance ids of the session settings stores the leader replicates to the follower; a memory store cannot be. The others are only compared. The engine refuses to start on a named store it does not have, or one that cannot be replicated. |
| `followerStoreWriterThreads` | 0 | Threads writing what the follower receives into its stores, its lanes spread over them; 0 writes on each lane's network thread. Set it to the lane count with a durable follower store or `SYNC_RECEIVED` sessions: the network thread then keeps reading while a store writes. Fewer threads than lanes make the lanes sharing one wait for each other's writes. A memory store gains nothing. |
| `followerStoreWriterIdleStrategy` | backs off | How a store writer thread waits for what to write, woken by the network thread that read it. |
| `selectStrategy` | betty's, blocking | How the replication's network threads wait, on both nodes. An `IdleStrategySelectStrategy` busy spinning saves a system call per wake-up, for a core on each node. |
| `promotionOutgoingSeqNumJump` | 10 000 | How far a new leader moves its outgoing sequence numbers ahead. |
| `handOverTimeout` | 5s | How long a leader stopping cleanly waits to give its follower every write. |
| `switchoverTimeout` | 30s | How long a planned switchover waits for a follower ready to lead, its sessions running meanwhile, then how long it may take before this node leads again. `0s` does not wait: a follower not ready now is refused, and `handOverTimeout` bounds the rest. |
| `switchoverMaxPendingWrites` | 1 000 | The most a follower may have left to store for a switchover to go ahead. Never 0 under traffic. |
| `followerCheckInterval` | 1s | How often a follower checks again two things: how many writes its stores still have to make, which it reports to the leader for a switchover to wait on, and whether it can now accept a session it refused because its settings were missing. Each check looks at every session of a lane. Must be positive. |
| `followerLagAlertThreshold` | 5s | How long a connected follower may go without applying a write before the leader raises a major alert. A follower stalled while connected still reads as in sync, as of its last acknowledgement. |
| `followerStallTimeout` | 10s | How long a follower owing an acknowledgement may stay silent before the leader drops it as hung; it reconnects and is caught up. A slow follower still acknowledges each read and is kept. Zero never drops. |
| `logFullTimeout` | 1s | How long a write waits for a follower a whole `logCapacity` behind before the leader drops it as too slow; it reconnects and is caught up by snapshot. The wait holds the FIX IO thread writing, and every session on it. Must be positive. |
| `slowFollowerHoldOff` | 1s | How long a follower dropped as too slow is refused before it may resync, since catching it up adds to the load that made it too slow. Doubled at each drop up to a minute, and started over once it stayed in sync that long. Zero never holds a follower off. |
| `pairName` | the election's | Names the pair in the status, the same on both nodes, for a console to group them. Primos gives its `applicationName`; another election gives none unless this is set. |
| `monitoringInstanceId` | none | The monitoring manager publishing the replication's meters. |
| `alertsPublisherInstanceId` | none | The alerts publisher publishing the replication's probes. |
| `encryption` | clear | Whether the replication is encrypted, with which secret and cipher; see [Encrypting the replication](#encrypting-the-replication). |

## Replication modes

Each session picks one.

- **`NONE`**: not replicated. After a failover the session starts from the new leader's own store; see
  [Caveats](#caveats).
- **`ASYNC`**: each write is replicated as it is made, after the message went out. Nothing waits unless a follower is
  a whole `logCapacity` behind, so it costs the session almost nothing; a leader that fails may have sent messages the
  follower never received, which the new leader covers by moving its sequence numbers ahead.
- **`SYNC_RECEIVED`**: a message is replicated before it is sent, and the send waits for the follower to have read it
  into memory, not to have written it. The counterparty never receives a message the follower does not have: a leader
  that fails is replaced by a follower that first writes everything it received. A send does not wait for the
  follower's store write, so a durable follower store costs it nothing, given `followerStoreWriterThreads`; see
  [Latency](#latency).
- **`SYNC_APPLIED`**: as `SYNC_RECEIVED`, but the send waits for the follower to have applied it to its store. Each
  send pays a round trip to the follower and its store write: on one machine with a memory store, about 30 µs more than
  `ASYNC` with the defaults, 15 µs with the replication busy spinning; see [Latency](#latency).

What each mode loses when a node fails:

| Mode | Leader lost | Follower lost | Both lost together |
|---|---|---|---|
| `ASYNC` | The last messages sent, if the follower had not received them yet; the new leader moves its sequence numbers ahead | Nothing | The same, plus what the follower had received but not yet written |
| `SYNC_RECEIVED` | Nothing | Nothing | What the follower had received but not yet written: milliseconds of messages with a store forcing its writes |
| `SYNC_APPLIED` | Nothing | Nothing | Nothing the follower's store keeps across a crash |

A lost follower loses nothing because the leader still has every message: the follower is caught up by snapshot when it
returns. In every mode, the follower is only as durable as its store: a memory store keeps nothing across a crash, a
file store without `syncWrites` nothing across a machine failure.

**Memory stores on both nodes** survive the loss of either node, and are the fastest choice, but not the loss of
both: a stop counts, even a clean one, since a memory store empties when its engine stops. Restarted together, the
nodes hold no session: each logs on from sequence number 1, which the counterparty refuses as too low until the
sequence numbers are reset on both sides. Restart such a pair one node at a time, waiting for the restarted
one to be back in sync, and switch over before stopping the leader. Mind also that the follower's store becomes the leader's at a failover: a memory follower makes the new
leader memory only, whatever the old leader's store was.

**`SYNC` never stops a session for a missing follower.** A send waits at most `replicationAckTimeout` (1 s by default),
then goes out anyway, and the sends after it do not wait for that follower until it has caught up, so a hung follower
costs one timeout, not one per message; the leader drops it after `followerStallTimeout`. With no follower in sync
(not connected, catching up), a send does not wait at all. Either way the
session is flagged `lastSendUnacknowledged` and its `ha-replication` probe alerts, and waiting resumes once a follower is back in
sync. `syncAckLatencyEnabled: true` adds a timer of the wait to the session's own meters.

**With several followers, a `SYNC` send waits only for the sync followers**, `syncFollowers` (every follower when
unset), and only for those in sync. Name the local standby a failover goes to, and leave out a disaster-recovery copy
far away: it then gets every message without slowing a send. **`replicationQuorum` lets a session wait for some of
them**, the first to acknowledge: with two standbys, `1` waits for the faster one. With fewer sync followers in sync
than the quorum, a send does not wait, and is counted unacknowledged. A second node connecting under the id of one
already connected is refused. **Promote a sync follower in sync**: it holds every message a `SYNC` send was
acknowledged for, where a disaster-recovery copy may lack some. **A crash failover does not check it**: the election
picks any electable node. With the default quorum every sync follower in sync holds every acknowledged message; with a
quorum below the number of sync followers, the one elected may lack what only another acknowledged, and the messages
it sent and lacks are then gap filled, so lost. Keep the default quorum where the election is automatic.

`v1/ha` lists the `syncFollowers`, connected or not, and tags each follower connection `syncFollower`, with its
`appliedOffset`: on one lane, the gap between two followers' is how many bytes of the log one is behind the other.
`catchUpNanos` is how long the lane's last return to sync took, after connecting, a re-sync or a session added; -1
before the first.
**To promote a disaster-recovery copy by hand, compare positions first**: with the leader down, each node's
`lanePositions` gives the last write it holds on each lane; two compare only at the same `epoch` and `leadership`,
the larger `offset` holding more. Keep a disaster-recovery copy unelectable (`{"electable": false}`, see
[maintenance mode](#planned-switchover-and-maintenance)), or an election after a crash may promote it short of some
writes; make it electable again to switch over to it.

**A follower that cannot keep up slows the writes, briefly, and is then dropped.** The leader keeps what a connected
follower has not been sent in its replication log, `logCapacity` bytes. When the follower falls that far behind, a
session's next write waits for it, holding the FIX IO thread it runs on, and every session on that thread, for at most
`logFullTimeout` (1 s by default). Past that, the leader drops the follower, carries on, and refuses it for
`slowFollowerHoldOff` (1 s, doubling at each drop up to a minute; `0s` never refuses it) before it catches up by
snapshot, so its catching up does not add to the load. Until it is back in sync, the `ha-followers` probe raises a
major alert and the status lists it under `droppedFollowers`. Size `logCapacity` so a healthy follower never falls a
whole log behind.

**More replication lanes keep a slow stream to its own sessions.** With `replicationLanes` above 1, session `n` (in
the order the sessions were created) goes over lane `n` modulo the lane count. Each lane has its own log, so a follower
behind on one lane makes only that lane's sessions wait, and is dropped from that lane alone; a snapshot of a session
with many messages delays only its lane's sessions. The status has an entry per follower and lane, and the
per-follower meters a `lane` tag. Raise it when snapshots of a busy session slow the others, or when the follower's
store applies one stream too slowly, a database for instance.

No mode replicates what the session receives as it arrives: only the expected incoming sequence number, after the
message was processed. A new leader that is a few messages behind asks the counterparty to resend them, which it does.

## Latency

A `SYNC` send waits for the leader's sender to pick the write up, for the follower to apply it and acknowledge it, and
for the session to see the acknowledgement. By default each of those threads backs off when idle and parks, and the
write or the acknowledgement wakes it, so most of the wait is wake-ups, not work. Three settings trade cores for it:

- **`senderIdleStrategy`**: the leader's sender, one thread per follower lane, busy spinning. One core per lane.
- **`syncAckIdleStrategy`**: the session thread waiting for its acknowledgement, busy spinning. That thread's core,
  for as long as it waits.
- **`selectStrategy`**: the replication's network threads on both nodes, busy spinning instead of blocking in the
  selector. One core on each node.

`BusySpinIdleStrategy` (from ringos) for the first two, and an `IdleStrategySelectStrategy` around it for the third;
in Spring Boot, `busy-spin` for each. Measured with `HaRttBenchmark` (in `benchmarks`): a counterparty's request and the
leader's answer, the answer's store write replicated `SYNC`, leader, follower and counterparty in one JVM on 14 cores,
the FIX side busy spinning. Round trip in µs, mean / p99:

| busy spinning | one session | beside a second session sending continuously |
|---|---|---|
| nothing (the defaults) | 43 / 60 | 82 / 98 |
| sender | 42 / 57 | 79 / 85 |
| sender and waiter | 35 / 41 | 73 / 86 |
| sender, waiter and network threads | 28 / 31 | 51 / 56 |

For comparison, the same round trip is 11 µs without replication and 15 µs with `ASYNC`.

- **Spin all three, or none.** Spinning the sender or the waiter alone saves a few µs; spinning the network threads
  too is what pays. Each spinning thread needs a core of its own: pin them, or keep their count below the free cores,
  else a thread still blocking wakes late.
- **These are lower bounds.** Both nodes ran in one JVM over loopback: a network between them adds its round trip to
  every `SYNC` send, typically tens of microseconds in one data center.
- **One message at a time.** The benchmark waits for each answer before sending the next, which measures latency, not
  the latency at a high message rate.
- **A snapshot slows the `SYNC` sends of its lane while it runs.** The leader sends a snapshot in chunks between the
  lane's live writes, so a write can wait for the chunk in progress, and the follower for the one it is applying.
  With a snapshot always running beside a busy session, a `SYNC` send's wait for its acknowledgement went from 35 to
  93 µs at p50 and from 68 to 229 µs at p99. A snapshot is the exception (a follower that connects late or lost the stream, one dropped as
  too slow, a re-sync from the admin API), `ASYNC` sends do not wait for it, and more `replicationLanes` keep it to the
  sessions of one lane.

**A durable follower store is where the modes part.** A store forcing its writes to disk, a file store with
`syncWrites` or a database, adds its write to every `SYNC_APPLIED` send. `SYNC_RECEIVED` skips it, but only with
`followerStoreWriterThreads` set to the lane count: otherwise the follower's network thread writes, and reads the next
send only once the write before it is forced. Same benchmark, a file store with `syncWrites` on an NVMe disk as the
follower's, the defaults otherwise, mean / p99 in µs:

| mode | store writer threads | one session | beside a second session sending continuously |
|---|---|---|---|
| `SYNC_APPLIED` | 0 or 1 | 2 625 / 3 386 | 5 657 / 8 765 |
| `SYNC_RECEIVED` | 0 | 2 043 / 5 259 | 5 304 / 7 932 |
| `SYNC_RECEIVED` | 1 | 52 / 81 | 90 / 169 |

With a writer thread, `SYNC_RECEIVED` costs what it does with a memory store, while the follower's store stays a few
milliseconds behind: a writer forces many messages at once and keeps up. A memory store gains nothing from a writer
thread and pays a few µs for the hand-off.

In production, `ha.follower.ack.latency` times the follower's part (a batch sent to its acknowledgement) and
`ha.sync.ack.latency` the whole wait; a large gap between them is the leader's wake-ups. See [Monitoring](monitoring.md).

## Failover and sequence numbers

**When the old leader hands over cleanly, the new one carries on at the same sequence numbers.** The counterparty sees
a Logout from one node and a Logon from the other, and nothing else. That is the case for:

- **a planned switchover**, below;
- **a leader engine stopping cleanly**: it logs its sessions out, sends its followers every remaining write, then tells
  them so. With the primos election staffix runs, or your own with `leadershipControl`, it then hands leadership to
  the sync follower in sync with the least left to store, never to a disaster-recovery copy; with none in sync,
  primos picks. With your own primos node, stop the engine before the node.

**When the old leader failed instead** (crashed, killed, cut off), the new leader cannot know whether it sent messages
the follower never received. Reusing their numbers would make the counterparty refuse the next message as too low, so
the new leader moves the outgoing sequence number of every replicated session ahead by `promotionOutgoingSeqNumJump`
before running it. The counterparty sees a gap, asks for it, and gets a SequenceReset-GapFill. A resend request and a
gap fill after an unplanned failover are expected.

The same applies to a follower that was not fully caught up when the leader stopped, and to **the first leader of a
fresh pair**: a node cannot tell a first start from a failover after the other node crashed, so a new deployment's
first logon already shows a gap of the jump's size.

**A node restarting as leader jumps too, even after its own clean stop.** A clean stop proves something to a running
follower, not to the node's next start: that node cannot prove no other node led in between, and reusing numbers
another leader sent would get the session refused. So stopping a pair, or a leader whose follower is down, and starting
it again shows the same gap on every replicated session, each time. No message is lost, and the resend request and gap
fill are expected. Warn counterparties that watch their sequence numbers before a planned restart of the whole pair;
to avoid the gap, restart one node at a time, with a switchover between the two.

## Planned switchover and maintenance

The high availability has its own admin entry point, `AdminApi.getHa()`, also over HTTP (under `v1/ha`) and JMX (MBean
`type=FixHa`); see [Runtime administration](runtime-administration.md).

- **Switchover** (`POST v1/ha/switchover`) hands leadership to the follower while this node keeps running: once the
  follower holds every replicated session, this node logs its sessions out, gives the follower every write, then has
  the election transfer leadership. The counterparty sees an orderly Logout and logs on to the new leader at the same
  sequence numbers. A follower also has to be close to done storing what it received, as it must store
  all of it before it can lead: see `switchoverMaxPendingWrites`. With several followers, leadership goes to the
  sync follower in sync with the least left to store; `?to=<node id>` names the follower to hand it to, a
  disaster-recovery copy included, and waits for that one. As it is given every write first, it loses none. The answer names the outcome: `TRANSFERRED`;
  `NO_FOLLOWER_IN_SYNC` or `FOLLOWER_STORE_BEHIND`, nothing was changed; `NOT_HANDED_OVER` or `NOT_TRANSFERRED`, this node
  leads its sessions again.
- **Maintenance mode** (`POST v1/ha/electable`, `{"electable": false}`) takes a node out of elections: it still votes,
  but will not lead. A leader withdrawing switches over first, so its sessions move as cleanly as in a switchover;
  when that does not succeed the call fails, and the node stays electable and keeps leading.
- **Re-sync** (`POST v1/ha/resync`, or one session with `POST v1/ha/sessions/{group}/{name}/resync`) sends the follower
  a fresh copy of each replicated session. Until it holds a session again, that session's `SYNC` sends do not wait
  for it.

Switchover and maintenance need an election that can do them. A primos node staffix runs always can. With your own
primos node, set `PrimosLeaderElectionSettings.leadershipControl(true)` to let staffix move a leadership your
application shares. `v1/ha` reports what the election supports.

## Fencing

**A leader that can no longer prove it leads stops its sessions at once, without a Logout.** With primos, that is a
leader cut off from the majority (its follower and the witness). No other node can be elected until one minimum
election timeout (`electionTimeoutMin`) after the last heartbeat the majority answered was sent: the witness refuses to
vote before then. Staffix drops the leader's sessions `fencingMargin` (`PrimosLeaderElectionSettings`, Spring
`staffix.ha-replication.fencing-margin`, 50 ms by default) before that instant, so they are down before the other node
can even be elected.

Raise `fencingMargin` when dropping your sessions takes longer, or your machines' clocks may drift apart over an
election timeout (they rarely do by more than a fraction of a millisecond). It must stay below `electionTimeoutMin`:
a leader whose heartbeats go unanswered for longer than the difference drops its sessions, then leads them again with
a sequence number jump once contact is back. Keep the primos timings the same on all three nodes, and put the witness
where neither node's network failure takes it down too.

## Session settings on both nodes

The leader sends its session settings to the follower over the replication link, so a session added, changed or removed
at runtime reaches both nodes. It works out of the box, with a store per node (a directory or a database each) as with
one both nodes share. Give the stores the same instance id on both nodes, and change them **on the leader**: on a
follower the admin API and JMX refuse to add, update, remove or reload a replicated store (HTTP 409). This guards the
admin API only: code calling a store directly on a follower is not stopped.

- **What is replicated:** every store that can name its storage, such as the directory and JDBC stores.
  `replicatedSettingsStores` restricts it to the stores you list, and `sessionSettingsReplicated=false` turns it off.
  Memory stores and stores read from URIs are only compared.
- **A follower sharing the leader's storage only reads it.** It reloads after each change and never writes. Two nodes on
  one JDBC table each have their own rows unless they are given the same `engineIdOverride`, see
  [the JDBC store](session-settings-stores.md).
- **A session is deleted from a follower only when it was removed on the leader.** A session only the follower has is
  kept and reported, so a leader started empty or on the wrong directory deletes nothing. A removal made while the
  follower is away is sent when it returns, unless the leader restarted meanwhile: the session then stays on the
  follower and is reported.
- **Placeholders travel as expressions.** The follower resolves a `${...}` with its own store's resolvers, so a resolved
  value does not cross the link or reach the follower's disk, and two nodes may rightly resolve one to different values
  without it counting as a difference.
- **The change does not wait for the follower.** It is complete once the leader's store has it. A change the leader
  had not sent when it failed is lost: the new leader's settings win when the old one returns.

A settings difference does not stop replication, since it should not remove protection: the follower lists it in the
status as `sessionSettingsDifferences` (`MISSING_HERE`, `EXTRA_HERE` or `DIFFERENT`) and its `ha-session-settings` probe
raises a `WARNING`, as a failover would run that node's own settings. A follower whose own `replicationMode` for a
session differs still replicates it: the leader's mode decides how a send waits.

## Each node needs its own storage

Replication gives each node its own copy of every session, so the two nodes must not share a message store (session
settings stores may): the same database tables or the same directory. Replicating into the leader's own storage would rewrite its data, so the follower
detects it, logs an error and refuses the session, and the leader's `ha-replication` probe alerts until it is fixed:
the session is not in sync, and a switchover answers `NO_FOLLOWER_IN_SYNC`. Give each node its own schema or table
prefix, or its own directory. A highly available database is fine underneath, with one copy per node.

Each store names its storage: the JDBC store from the database server's own id (or its URL) plus catalog, schema and
table prefix; the file store from a marker file in its directory. When the derived names match for two different
databases (cloned servers), set `JdbcMessageStoreSettings.storageIdentity` to a different value on each node. A
storage that cannot be identified is refused too, rather than risk it.

## Encrypting the replication

The replication carries every message the sessions store, their identities and their settings (which may hold a Logon
password), in clear by default. With a secret both nodes share, it encrypts them:

```java
.highAvailability(ReplicationHaSettings.builder()
        // nodeId, peers and leaderElection as above
        .encryption(ReplicationEncryptionSettings.builder()
                .mode(EncryptionMode.REQUIRED)
                .secret(replicationSecret)
                .build())
        .build())
```

In Spring Boot, `staffix.ha-replication.encryption.mode` and `.secret`; see [Spring Boot](spring-boot.md#high-availability).

- **The secret** is at least 16 bytes, the same on both nodes, and keep it out of the code as `clusterSecret`. It is
  never sent nor logged: the nodes prove they share it when they connect, and each connection derives keys of its
  own from it.
- **Each node has a mode**, and the two decide each connection:

  | this node | the other node | the connection |
  |---|---|---|
  | `DISABLED` (default) | `DISABLED` | clear |
  | `PREFERRED` | `DISABLED` | clear; an error logged, and the `ha-encryption` warning raised, on the `PREFERRED` node |
  | `REQUIRED` | `DISABLED` | refused, an error logged on both |
  | `PREFERRED` or `REQUIRED` | `PREFERRED` or `REQUIRED`, the same secret and cipher | encrypted, the cipher logged |
  | `PREFERRED` or `REQUIRED` | `PREFERRED` or `REQUIRED`, another secret or cipher | refused, an error logged on both: it never falls back to clear |

  A refused follower keeps trying every `reconnectInterval`, and the leader's `ha-followers` probe alerts that it has
  no follower.
- **Only `REQUIRED` stops an attacker on the network.** Under `PREFERRED`, one who rewrites the connection's opening
  to say the other node has encryption disabled gets the replication in clear. `PREFERRED` is for the rollout.
- **Every frame after the connection's opening is authenticated**, the acknowledgements, the heartbeats and the
  hand over of a clean stop included: one forged, altered, replayed, dropped or reordered closes the connection, and
  the follower reconnects. An attacker on the network can cut the replication, which the alerts report, but cannot
  acknowledge a `SYNC` send the follower never received, nor have a follower take over without moving its seqnums
  ahead. Only the refusals of the opening go unauthenticated, as the two nodes have no agreed keys yet: forging one
  refuses the connection, nothing more.

**Rolling it out on a running pair**, without stopping the sessions:

1. Set `PREFERRED` and the secret on the follower, and restart it. It replicates in clear, and warns that it does.
2. Switch over, so that it leads.
3. Set the same on the other node, now the follower, and restart it. The replication is encrypted.
4. Set `REQUIRED` on the follower and restart it, switch over, then do the same on the other node.

A restarted follower is caught up by snapshot. There is no rotation: two different secrets refuse each other in every
mode, so a new secret goes through clear, one node back to `DISABLED` beside a `PREFERRED` one, then the rollout again.

**The cipher**, set the same on both nodes, as a difference refuses the connection like a wrong secret:

| setting | default | what it decides |
|---|---|---|
| `cipher` | `AES/CTR/NoPadding` | `AES/CTR/NoPadding` or `ChaCha20`, authenticated by `mac`; or `AES/GCM/NoPadding` or `ChaCha20-Poly1305`, which authenticate themselves |
| `keyBits` | 256 | 128, 192 or 256 for AES; 256 for ChaCha20 |
| `mac` | `HmacSHA256` | The JCE MAC of `AES/CTR/NoPadding` and `ChaCha20`, making tags of 16 bytes or more |
| `provider` | the JVM's | A JCE provider to take the cipher and MAC from, installed by the application |

- **The default allocates nothing per message**, on every JDK from 11, so encryption adds no garbage collection. The AEADs allocate on each frame, an acknowledgement included, in the JDK itself: about 1 KiB for
  `AES/GCM/NoPadding`, 1.2 to 3.5 KiB for `ChaCha20-Poly1305`, which also holds twice the message to decrypt it up to
  JDK 21. A node set with one says so at start, in an INFO naming the allocation-free default.
- **For large messages, AES-GCM is faster.** Measured with replicos' `FrameCipherBenchmark` on a laptop
  CPU with AES-NI, JDK 21, encrypting one message on the leader, in µs:

  | message | AES-CTR + HmacSHA256 | JDK AES-GCM 256 | Corretto AES-GCM 256 |
  |---|---|---|---|
  | 200 B | 0.46 | 0.53 | 0.50 |
  | 1 KiB | 1.2 | 0.93 | 0.81 |
  | 16 KiB | 14 | 9.1 | 6.5 |

  Decrypting on the follower costs about as much again. [Amazon Corretto Crypto Provider](https://github.com/corretto/amazon-corretto-crypto-provider)
  (`provider` `AmazonCorrettoCryptoProvider`) allocates 128 B a message against the JDK's 1 KiB: the choice when
  most messages are a kilobyte or more, at the price of a native library to ship. ChaCha20 is slower than AES on any
  CPU with AES-NI, and Bouncy Castle slower than the JDK.
- **On a `SYNC` round trip, encryption costs about 2 µs** with the default and 3.5 µs with AES-GCM, with every
  thread busy spinning ([Latency](#latency)); with the defaults, it is lost in the wake-ups. Authenticating the
  follower's acknowledgement accounts for 0.5 µs of it, its RECEIVED as much again under `SYNC_RECEIVED`. Spinning, the JDK's AES-GCM
  showed in the tail through its garbage collections: 3 ms at p99.9, where the default stayed under 60 µs.

**A session can leave some of its messages unencrypted**, with `unencryptedMessageTypes` in its `highAvailability`
settings: a list of MsgType(35) values, or `["*"]` for all. For a market data session, `[S]` or `[W, X]` leaves its
quotes or its snapshots and updates unencrypted, so they cost the replication less, while its other messages, its
identity and its settings stay encrypted. An unencrypted message is still authenticated, so it cannot be altered in
transit. A Logon, which carries the password, is always encrypted: a list naming `A` is refused. The leader's settings
decide, as it is the one encrypting.

## Caveats

- **Application state is not replicated.** See the introduction.
- **A session not replicated (`NONE`) starts on the new leader from that node's own store**, empty or stale. Its
  counterparty refuses the new leader's Logons as MsgSeqNum too low, but each refused Logon still uses a sequence
  number, so after enough reconnections one is accepted. The new leader then asks for everything it never received,
  and **the counterparty's old messages, which the old leader already processed, reach your application again**, as
  possible duplicates. Replicate every session that must survive a failover, or give it `resetSeqNumOnLogon`.
- **A message longer than half of `logCapacity` is not replicated** (8 MiB with the default). The session logs an
  error and alerts; a resend of that message after a failover is gap filled. Messages up to that size are replicated
  in pieces, but a large message takes a large share of the log, and a follower a whole log behind makes writes wait:
  size `logCapacity` to at least four times your largest message.
- **A snapshot copying a whole session copies every message the leader's store keeps, and the follower's store then
  keeps what its own settings allow.** Give the follower's store at least the leader's retention (`maxEntriesInMemory`, the file store's
  `blocksCount` and `blockSize`, `maxMessagesPerSession`): a resend asking for a message it dropped is answered with a
  gap fill once it leads. A store keeping everything makes a long snapshot, which slows the `SYNC` sends of its lane a little
  (see Latency), and the session is not in sync until it ends.
- **A restarted follower is caught up by snapshot**: it does not remember where it left the stream. With a store that
  keeps its messages across the restart, the snapshot copies only those it misses.

## Watching it

- **Meters** (`ha.*`): role, epoch, followers connected and in sync, unsent bytes, how far each follower is behind,
  `SYNC` sends that went out unacknowledged, snapshots, followers dropped as too slow, writes held by a full log, the
  acknowledgement round trip per follower and lane, connections closed by reason, and on the
  follower its reconnections and what it received; see [Monitoring](monitoring.md).
- **Probes**: the node's (`ha-followers`, `ha-leader-connection`, `ha-leadership`, `ha-session-settings`, `ha-encryption`)
  and each replicated session's (`ha-replication`); see [Alerting](alerting.md).
- **Status**: `GET v1/ha` and `GET v1/ha/sessions` say who leads, whether the follower holds each session and how far
  behind it is, which followers were dropped as too slow and are not back in sync, and, on the follower, whether a
  session would be taken over cleanly now. Each follower lane's `cipher`, on the leader, and the leader's, on the
  follower, names the cipher of an encrypted replication, and is absent in clear. With several followers,
  `syncFollowers`, `appliedOffset` and `lanePositions` tell them apart: see [Replication modes](#replication-modes).
- **A follower in sync may still have writes to store.** With the async store, in sync means queued: `pendingWrites` in
  `GET v1/ha/sessions` counts what it has not stored yet, and it must store all of it before it can lead, so a large
  count delays a takeover, a snapshot after a restart above all. A switchover waits for it; a failover cannot, and past
  `flushPendingMessagesOnStartupDelay` a session fails to start. So set `eventsBatching` on an async store in front of a
  database: on one machine with Postgres, a snapshot of about 58 000 messages took 126 s to store one at a time and under
  3 s with `eventsBatching` 1000, and a leader killed during it left no leader for 123 s, against 2 s.
- **A store can lose a write and the node stay in sync.** A write failing with its resource up, a bug or a message the
  store refuses, is given up rather than stopping the session or the replication of the others, on either node.
  `lostWrites` in `GET v1/ha/sessions` counts them, per node, and a resend gap fills them. Clearing `messages-lost` on the
  leader acknowledges its count. A re-sync clears the follower's by copying the leader's store, so it wipes what only
  the follower holds: compare both counts first. A follower's store alerts are on its engine, though it has no sessions. With
  the resource down nothing is lost: the follower's stream resumes once it is back.
