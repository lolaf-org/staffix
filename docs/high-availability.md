# High availability

Two or more engines run the same sessions. One leads and runs them; the others are **followers**: started, but with no
acceptor bound and no initiator connecting. Each receives every write the leader makes to its session stores, over TCP,
and applies it to its own stores. When the leader fails, a follower takes over its sessions from where the leader left
them, close enough that the counterparty only sees a disconnection and, at worst, a sequence gap it fills by itself.

What it is not: **your application's state is not replicated.** Staffix replicates what the session layer stores
(sequence numbers and the messages it may have to resend). Whatever your application built from the messages it
received is yours to make available on the other nodes.

The smallest cluster is two nodes, a leader and one follower. More followers add a second standby, or a
disaster-recovery copy far away: see [Replication modes](#replication-modes).
[`examples/high-availability`](../examples/high-availability) runs two nodes on your machine, with a witness and a
counterparty, to kill and restart by hand.

## How it fits together

- **A leader election decides which engine leads.** The shipped one is [primos](https://github.com/lolaf-org/primos),
  which runs the election half of Raft. An even number of nodes, such as two, needs one more voter that never leads, a
  primos **witness**, in another failure domain, or losing half of them would leave no majority.
- **An engine that does not lead builds no session.** Its acceptors bind nothing and its initiators connect nowhere
  until it leads. Session actions sent to it through the admin API (logon, reset, send a message) are refused with a
  clear message (HTTP 409), since running one there would put the session up on two nodes.
- **The leader replicates each write as it makes it**, per session, in the mode the session asks for (see below). The
  follower acknowledges what it applied. The replication itself is [replicos](https://github.com/lolaf-org/replicos),
  a library of its own: each replicated session, and the session settings, are one of its streams.
- **A follower that connects late, or lost the stream, catches up**: from where it left off when the leader still holds
  those writes, else by a snapshot of each session. A snapshot carries the session's sequence numbers and the messages
  the follower's store misses. When the follower's last 16 messages are byte for byte the leader's (after a restart
  with a store that keeps them, or a drop as too slow), only the messages after them are sent; otherwise (an empty
  store, a deposed leader holding messages the new one never got), every message the leader's store keeps. A snapshot
  goes in chunks between the other sessions' writes, so they keep replicating while it lasts, if more slowly;
  `replicationLanes` limits that to the sessions of its lane.
- **On taking over**, the new leader runs the sessions at the sequence numbers the old one left them, when the old
  leader handed over cleanly. After a failure it moves them ahead first, since the old leader may have sent messages it
  never received (see [Failover and sequence numbers](high-availability-operations.md#failover-and-sequence-numbers)).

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

**The leader keeps its followers' session settings in line with its own**, see
[Session settings on every node](#session-settings-on-every-node). A node that becomes leader runs the sessions it has.

Every other setting of `ReplicationHaSettings`, with its default, is in
[High availability settings](high-availability-settings.md).

## Replication modes

Each session picks one.

- **`NONE`**: not replicated. After a failover the session starts from the new leader's own store; see
  [Caveats](#caveats).
- **`ASYNC`**: each write is replicated as it is made, after the message went out. Nothing waits unless a follower is
  a whole `logCapacity` behind, so it costs the session almost nothing; a leader that fails may have sent messages the
  follower never received, which the new leader covers by moving its sequence numbers ahead.
- **`SYNC_RECEIVED`**: a message is stored and replicated before it is sent, and the send waits for the follower to have
  read it into memory, not to have written it. The counterparty never receives a message the follower does not have: a leader
  that fails is replaced by a follower that first writes everything it received. A send does not wait for the
  follower's store write, so a durable follower store costs it nothing, given `followerStoreWriterThreads`; see
  [Latency](high-availability-operations.md#latency).
- **`SYNC_APPLIED`**: as `SYNC_RECEIVED`, but the send waits for the follower to have applied it to its store, or with
  the [async pipeline](stores-and-loggers.md#taking-io-off-the-session-thread) on the follower, to have queued it. Each
  send pays a round trip to the follower and that write: on one machine with a memory store, about 30 µs more than
  `ASYNC` with the defaults, 15 µs with the replication busy spinning; see
  [Latency](high-availability-operations.md#latency).

A `SYNC` message is written to the leader's own store before it goes out, where any other is written after: a store that
forces its writes to disk, without the [async pipeline](stores-and-loggers.md#taking-io-off-the-session-thread), then
adds that write to the latency of each send. Through the async pipeline a `SYNC` message is also logged before it goes
out, so its log time is earlier than its departure by the wait for the follower.

What each mode loses when a node fails:

| Mode | Leader lost | Follower lost | Both lost together |
|---|---|---|---|
| `ASYNC` | The last messages sent, if the follower had not received them yet; the new leader moves its sequence numbers ahead | Nothing | The same, plus what the follower had received but not yet written |
| `SYNC_RECEIVED` | Nothing | Nothing | What the follower had received but not yet written: milliseconds of messages with a store forcing its writes |
| `SYNC_APPLIED` | Nothing | Nothing | Nothing the follower's store keeps across a crash |

A message sent while its session has no connection is replicated without waiting, in the `SYNC` modes too: a leader that
fails before the follower received it loses it, though the counterparty never had it. The next Logon waits for
everything sent before it.

A lost follower loses nothing because the leader still has every message: the follower is caught up by snapshot when it
returns. In every mode, the follower is only as durable as its store: a memory store keeps nothing across a crash, a
file store without `syncWrites` nothing across a machine failure.

**Memory stores on every node** survive the loss of a node, and are the fastest choice, but not the loss of all of them:
a stop counts, even a clean one, since a memory store empties when its engine stops. Restarted together, the nodes hold
no session: each logs on from sequence number 1, which the counterparty refuses as too low until the sequence numbers
are reset on both sides. Restart such a cluster one node at a time, waiting for the restarted one to be back in sync,
and switch over before stopping the leader. Mind also that the follower's store becomes the leader's at a failover: a
memory follower makes the new leader memory only, whatever the old leader's store was.

**`SYNC` never stops a session for a missing follower.** A send waits at most `replicationAckTimeout` (1 s by default),
then goes out anyway, and the sends after it do not wait for that follower until it has caught up, so a hung follower
costs one timeout, not one per message; the leader drops it after `followerStallTimeout`. With no follower in sync (not
connected, catching up), a send does not wait at all. Either way the session is flagged `lastSendUnacknowledged` and its
`ha-replication` probe alerts, and waiting resumes once a follower is back in sync. `syncAckLatencyEnabled: true` adds a
timer of the wait to the session's own meters.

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

No mode replicates what the session receives as it arrives: only the expected incoming sequence number, after the
message was processed. A new leader that is a few messages behind asks the counterparty to resend them, which it does.

## Session settings on every node

The leader sends its session settings to its followers over the replication link, so a session added, changed or
removed at runtime reaches every node. It works out of the box, with a store per node (a directory or a database each)
as with one the nodes share. Give the stores the same instance id on every node, and change them **on the leader**: on a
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

## Components on every node

Components (message stores, loggers, pipelines, alerts publishers, plugins) are set on each node and are not replicated
nor compared, as they may rightly differ: each node has its own directories and databases. What must match is the
**instance ids** the session settings name. Nodes may share the table of a
[JDBC components store](components-stores.md#the-jdbc-store): each has its own rows there, provided their engines
have different instance ids.

- **Add a component on every node before a session names it.** A follower without it refuses the session's settings, logs
  an error naming the component and reports the session in `sessionSettingsDifferences`. It applies them once the
  component is added there.
- **A follower does not replace a message store it replicates into by one that stores elsewhere**, even when the loss of
  messages is accepted: a failover would run its sessions without them.

## Each node needs its own storage

Replication gives each node its own copy of every session, so no two nodes may share a message store (session settings
stores may): the same database tables or the same directory. Replicating into the leader's own storage would rewrite its
data, so the follower detects it, logs an error and refuses the session, and the leader's `ha-replication` probe alerts
until it is fixed: the session is not in sync, and a switchover answers `NO_FOLLOWER_IN_SYNC`. Give each node its own
schema or table prefix, or its own directory. A highly available database is fine underneath, with one copy per node.

Each store names its storage: the JDBC store from the database server's own id (or its URL) plus catalog, schema and
table prefix; the file store from a marker file in its directory. When the derived names match for two different
databases (cloned servers), set `JdbcMessageStoreSettings.storageIdentity` to a different value on each node. A
storage that cannot be identified is refused too, rather than risk it.

## Encrypting the replication

The replication carries the sessions' messages, identities and settings (a Logon password included), in clear by
default. With a secret every node shares, it encrypts and authenticates them:

```java
.highAvailability(ReplicationHaSettings.builder()
        // nodeId, peers and leaderElection as above
        .encryption(ReplicationEncryptionSettings.builder()
                .mode(EncryptionMode.REQUIRED)
                .secret(replicationSecret)
                .build())
        .build())
```

In Spring Boot, `staffix.ha-replication.encryption.mode` and `.secret`; see [Spring
Boot](spring-boot.md#high-availability).

- **The secret** is at least 16 bytes, the same on every node; keep it out of the code. It is never sent nor logged.
- **The modes of the two ends decide each connection:**

  | modes | the connection |
  |---|---|
  | both `DISABLED` (default) | clear |
  | `PREFERRED` and `DISABLED` | clear, with an error and the `ha-encryption` warning on the `PREFERRED` node |
  | `REQUIRED` and `DISABLED` | refused |
  | `PREFERRED` or `REQUIRED` on both, same secret and cipher | encrypted |
  | `PREFERRED` or `REQUIRED` on both, another secret or cipher | refused, never clear |

  A refused follower keeps retrying, and the leader's `ha-followers` probe alerts.
- **Use `REQUIRED` once rolled out.** `PREFERRED` is for the rollout: an attacker on the network can turn it to clear.
- **Every frame is authenticated**, acknowledgements and heartbeats included, and one tampered with closes the
  connection. An attacker can cut the replication, which the alerts report, but not fake an acknowledgement.

**Rolling it out on a running cluster**, without stopping the sessions:

1. Set `PREFERRED` and the secret on each follower, restarting one at a time.
2. Switch over to one of them.
3. Do the same on the old leader. The replication is now encrypted.
4. Repeat the three steps with `REQUIRED`.

There is no rotation: two secrets refuse each other, so a new secret goes through clear (every node to `PREFERRED`,
then one at a time to `DISABLED`), then the rollout again.

**The cipher** defaults to AES-CTR with an HMAC, which allocates nothing per message; the others are in
[High availability settings](high-availability-settings.md#encryption).

**A session can leave some message types unencrypted**, so they cost the replication less: `unencryptedMessageTypes`
in its `highAvailability` settings, such as `[S]`, or `["*"]` for all. They stay authenticated, and the session's
other messages, identity and settings stay encrypted. A Logon is always encrypted: a list naming `A` is refused. The
leader's settings decide.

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
  keeps what its own settings allow.** Give the follower's store at least the leader's retention (`maxEntriesInMemory`,
  the file store's `blocksCount` and `blockSize`, `maxMessagesPerSession`): a resend asking for a message it dropped is
  answered with a gap fill once it leads. A store keeping everything makes a long snapshot, which slows the `SYNC` sends
  of its lane a little (see [Latency](high-availability-operations.md#latency)), and the session is not in sync until it
  ends.
- **A restarted follower is caught up by snapshot**: it does not remember where it left the stream. With a store that
  keeps its messages across the restart, the snapshot copies only those it misses.

## Next

- [Operating high availability](high-availability-operations.md): failover, switchover, fencing, slow followers,
  latency, and what to watch.
- [High availability settings](high-availability-settings.md): every setting and its default.
