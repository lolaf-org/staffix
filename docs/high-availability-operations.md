# Operating high availability

How a [high availability](high-availability.md) cluster behaves when a node fails or is stopped, how to move
leadership by hand, and what to watch. The settings named here are in
[High availability settings](high-availability-settings.md).

## Failover and sequence numbers

**When the old leader hands over cleanly, the new one carries on at the same sequence numbers.** The counterparty sees
a Logout from one node and a Logon from another, and nothing else. That is the case for:

- **a planned switchover**, below;
- **a leader engine stopping cleanly**: it logs its sessions out, sends its followers every remaining write, then tells
  them so. With the primos election staffix runs, or your own with `leadershipControl`, it then hands leadership to
  the sync follower in sync with the least left to store, never to a disaster-recovery copy; with none in sync,
  it logs a warning and primos picks. With your own primos node, stop the engine before the node.

**When the old leader failed instead** (crashed, killed, cut off), the new leader cannot know whether it sent messages
the follower never received. Reusing their numbers would make the counterparty refuse the next message as too low, so
the new leader moves the outgoing sequence number of every replicated session ahead by `promotionOutgoingSeqNumJump`
before running it. The counterparty sees a gap, asks for it, and gets a SequenceReset-GapFill. A resend request and a
gap fill after an unplanned failover are expected.

The same applies to a follower that was not fully caught up when the leader stopped, and to **the first leader of a
fresh cluster**: a node cannot tell a first start from a failover after the leader crashed, so a new deployment's
first logon already shows a gap of the jump's size.

**A node restarting as leader jumps too, even after its own clean stop.** A clean stop proves something to a running
follower, not to the node's next start: that node cannot prove no other node led in between, and reusing numbers another
leader sent would get the session refused. So stopping a cluster, or a leader whose followers are down, and starting it
again shows the same gap on every replicated session, each time. No message is lost, and the resend request and gap fill
are expected. Warn counterparties that watch their sequence numbers before a planned restart of the whole cluster; to
avoid the gap, restart one node at a time, switching over before stopping the leader.

## Planned switchover and maintenance

High availability has its own admin entry point, `AdminApi.getHa()`, also over HTTP (under `v1/ha`) and JMX (MBean
`type=FixHa`); see [Runtime administration](runtime-administration.md).

- **Switchover** (`POST v1/ha/switchover`) hands leadership to a follower while this node keeps running. Once the
  follower holds every replicated session, with at most `switchoverMaxPendingWrites` left to store (it must store all
  of it before it can lead), this node logs its sessions out, gives the follower every write, then has the election
  transfer leadership. The counterparty sees an orderly Logout and logs on to the new leader at the same sequence
  numbers. With several followers, leadership goes to the sync follower in sync with the least left to store,
  leaving out a node in maintenance; `?to=<node id>` names one instead, a disaster-recovery copy included, and waits
  for it. The answer names the outcome
  (table below).
- **Maintenance mode** (`POST v1/ha/electable`, `{"electable": false}`) takes a node out of elections: it still votes,
  but will not lead. A leader withdrawing switches over first, so its sessions move as cleanly as in a switchover;
  when that does not succeed the call fails, and the node stays electable and keeps leading.
- **Re-sync** (`POST v1/ha/resync`, or one session with `POST v1/ha/sessions/{group}/{name}/resync`) sends the follower
  a fresh copy of each replicated session. Until it holds a session again, that session's `SYNC` sends do not wait
  for it.

| switchover outcome | what happened |
|---|---|
| `TRANSFERRED` | the follower leads, with every write |
| `NO_FOLLOWER_IN_SYNC`, `FOLLOWER_STORE_BEHIND`, `ELECTION_REFUSES_SUCCESSOR` | nothing was changed |
| `NOT_HANDED_OVER`, `NOT_TRANSFERRED` | this node leads its sessions again |

Switchover and maintenance need an election that can do them. A primos node staffix runs always can. With your own
primos node, set `PrimosLeaderElectionSettings.leadershipControl(true)` to let staffix move a leadership your
application shares. `v1/ha` reports what the election supports.

## Fencing

**A leader that can no longer prove it leads stops its sessions at once, without a Logout.** With primos, that is a
leader cut off from the majority (with two nodes, its follower and the witness). No other node can be elected until one
minimum election timeout (`electionTimeoutMin`) after the last heartbeat the majority answered was sent: the witness
refuses to vote before then. Staffix drops the leader's sessions `fencingMargin` (`PrimosLeaderElectionSettings`, Spring
`staffix.ha-replication.fencing-margin`, 50 ms by default) before that instant, so they are down before another node can
even be elected.

Raise `fencingMargin` when dropping your sessions takes longer, or your machines' clocks may drift apart over an
election timeout (they rarely do by more than a fraction of a millisecond). It must stay below `electionTimeoutMin`: a
leader whose heartbeats go unanswered for longer than the difference drops its sessions, then leads them again with a
sequence number jump once contact is back. Keep the primos timings the same on every node, the witness included, and put
the witness where no node's network failure takes it down too.

## Slow followers and lanes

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

## Promoting a disaster-recovery copy

**Keep a disaster-recovery copy unelectable** (`{"electable": false}`, see
[maintenance mode](#planned-switchover-and-maintenance)), or an election after a crash may promote it short of some
writes. Make it electable again to switch over to it.

**To promote one by hand, compare positions first**: with the leader down, each node's `lanePositions` in `v1/ha`
gives the last write it holds on each lane. Two compare only at the same `epoch` and `leadership`, the larger `offset`
holding more.

`v1/ha` also lists the `syncFollowers`, connected or not, and tags each follower connection `syncFollower`, with its
`appliedOffset`: on one lane, the gap between two followers' is how many bytes of the log one is behind the other.
`catchUpNanos` is how long the lane's last return to sync took, after connecting, a re-sync or a session added; -1
before the first.

## Latency

A `SYNC` send waits for the leader's sender to pick the write up, for the follower to apply it and acknowledge it, and
for the session to see the acknowledgement. By default each of those threads backs off when idle and parks, and the
write or the acknowledgement wakes it, so most of the wait is wake-ups, not work. Three settings spend cores on it:

- **`senderIdleStrategy`**: the leader's sender, one thread per follower lane, busy spinning. One core per lane.
- **`syncAckIdleStrategy`**: the session thread waiting for its acknowledgement, busy spinning. That thread's core,
  for as long as it waits.
- **`selectStrategy`**: the replication's network threads on every node, busy spinning instead of blocking in the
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

For comparison, the same round trip is 11 µs without replication and 12 µs with `ASYNC`, 12 and 15 µs beside a busy
session.

- **Spin all three, or none.** Spinning the sender or the waiter alone saves a few µs; spinning the network threads
  too is what pays. Each spinning thread needs a core of its own: pin them, or keep their count below the free cores,
  else a thread still blocking wakes late.
- **Between two hosts, the network threads can busy poll instead**: a `BusyPollSelectStrategy`, `busy-poll` in Spring Boot,
  takes packets from the network card without waiting for its interrupt. It gains nothing over loopback, so it is not in the
  table, and it [needs Linux 6.9 and a JVM flag](https://betty.lolaf.org/select-strategies/#busypollselectstrategy).
- **These are lower bounds.** Both nodes ran in one JVM over loopback: a network between them adds its round trip to
  every `SYNC` send, typically tens of microseconds in one data center.
- **One message at a time.** The benchmark waits for each answer before sending the next, which measures latency, not
  the latency at a high message rate.
- **A snapshot slows the `SYNC` sends of its lane while it runs.** The leader sends a snapshot in chunks between the
  lane's live writes, so a write can wait for the chunk in progress, and the follower for the one it is applying. With a
  snapshot always running beside a busy session, a `SYNC` send's wait for its acknowledgement went from 35 to 93 µs at
  p50 and from 68 to 229 µs at p99. A snapshot is the exception (a follower that connects late or lost the stream, one
  dropped as too slow, a re-sync from the admin API), `ASYNC` sends do not wait for it, and more `replicationLanes` keep
  it to the sessions of one lane.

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
`ha.sync.ack.latency` the whole wait; a large gap between them is the leader's wake-ups. See
[Monitoring](monitoring.md).

## Watching it

- **Meters** (`ha.*`): role, epoch, followers connected and in sync, unsent bytes, how far each follower is behind,
  `SYNC` sends that went out unacknowledged, snapshots, followers dropped as too slow, writes held by a full log, the
  acknowledgement round trip per follower and lane, connections closed by reason, and on the follower its
  reconnections and what it received; see [Monitoring](monitoring.md#the-high-availabilitys-meters).
- **Probes**: the node's (`ha-followers`, `ha-leader-connection`, `ha-leadership`, `ha-session-settings`,
  `ha-encryption`) and each replicated session's (`ha-replication`); see [Alerting](alerting.md).
- **Status**: `GET v1/ha` and `GET v1/ha/sessions` say who leads, whether each follower holds each session and how far
  behind it is, which followers were dropped as too slow and are not back in sync, and, on the follower, whether a
  session would be taken over cleanly now. Each follower lane's `cipher`, on the leader, and the leader's, on the
  follower, names the cipher of an encrypted replication, and is absent in clear. With several followers,
  `syncFollowers`, `appliedOffset` and `lanePositions` tell them apart: see
  [Promoting a disaster-recovery copy](#promoting-a-disaster-recovery-copy).
- **A follower in sync may still have writes to store.** With the async pipeline, in sync means queued: `pendingWrites`
  in `GET v1/ha/sessions` counts what it has not stored yet, and it must store all of it before it can lead, so a large
  count delays a takeover, a snapshot after a restart above all. A switchover waits for it; a failover cannot, and past
  `storeReader.flushPendingMessagesOnStartupDelay` a session fails to start. So set `storeReader.eventsBatching` in
  front of a database: on one machine with Postgres, a snapshot of about 58,000 messages took 126 s to store one at a
  time and under 3 s with `eventsBatching` 1000, and a leader killed during it left no leader for 123 s, against 2 s. A
  follower logs nothing: the log entries its node left queued when it last led the session are dropped, with a warning.
- **A store can lose a write and the node stay in sync.** A write failing with its resource up, a bug or a message the
  store refuses, is given up rather than stopping the session or the replication of the others, on either node.
  `lostWrites` in `GET v1/ha/sessions` counts them, per node, and a resend gap fills them. Clearing `messages-lost` on
  the leader acknowledges its count. A re-sync clears the follower's by copying the leader's store, so it wipes what
  only the follower holds: compare both counts first. A follower's store alerts are on its engine, though it has no
  sessions. With the resource down nothing is lost: the follower's stream resumes once it is back.
