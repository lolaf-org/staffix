# Writing a FixApplication

A `FixApplication` is your code's side of a session. The engine asks it which messages it reads and sends, and calls it
as the session comes up, carries messages and goes down. [Getting started](getting-started.md#the-application) shows a
small one; this page covers the rest of the interface.

Two methods are required: `getDictionaryId`, the dictionary every session bound to the application speaks (see
[FIX versions and dictionaries](fix-versions-and-dictionaries.md#generating-a-package-from-your-own-dictionary)), and
`setup`, which returns the decoders (see [Decoding a message](decoding-messages.md#registering-it)). Every other
callback has a default that does nothing or logs.

## One application, several sessions

A session names its application by `fixApplicationInstanceId`, so one instance can serve several sessions, and every
callback is handed the session it is about. Each session calls it from its own I/O thread (see
[Threading model](threading-model.md)): state kept per session needs no locking, state shared between sessions does.

An exception thrown from a callback is logged and the session carries on. Two callbacks return a decision, and an
exception decides it for you: `validateLogon` rejects the logon, and `onResendRequest` leaves the message out of the
resend.

## A session from start to end

| callback | when |
|----------|------|
| `setup` | the session is being built. Its plugins are not up yet: `getPluginContext` finds nothing |
| `onSessionCreated` | the session exists and its plugins are up, nothing is connected. Add probes here (see [Alerting](alerting.md#writing-a-probe)) |
| `onInsideSessionTime` | the schedule window opens, and the session may log on |
| `validateLogon` | the peer's Logon arrived; see [Checking a logon](#checking-a-logon) |
| `onResendRequestInitiated`, `onResendRequestTerminated` | the Logon showed a gap: the missing messages are asked for, then all received. Both come before `onLogon` |
| `onLogon` | the session is usable, sequence numbers are settled |
| `onPreOutsideSessionTime` | the window closes in `outsideSessionTimePreTriggerDelay` (2 seconds by default) |
| `onOutsideSessionTime` | the window has closed: the session logs out and stays down until it reopens |
| `onPreLogout` | a Logout is about to be sent or answered: the last moment to send a message |
| `onLogout` | the logout is complete and the connection closed |
| `onDisconnected` | the connection is gone |
| `onSessionPreDestroy` | the session is being stopped; it may still be logged in, so a last message can go out |
| `onSessionDestroyed` | the session is logged out and can send nothing more |
| `destroy` | the application itself is discarded, when its factory stops with the engine |

`onPreLogout` is always followed by exactly one `onLogout`. A connection lost while logged on gets `onLogout` alone,
with a null Logout message.

**A settings change rebuilds the session.** The old one goes through `onSessionPreDestroy` and `onSessionDestroyed`, a
new one through `setup` and `onSessionCreated`. Anything an application attaches to a session, such as probes or a
reference to the `FixSession`, belongs in `onSessionCreated`, not in startup code. See
[When settings change under a running session](configuring-sessions.md#when-settings-change-under-a-running-session).

[`SessionLifecycleExample`](../examples/staffix-api-examples/src/main/java/org/lolaf/staffix/examples/SessionLifecycleExample.java)
shows the whole sequence. It implements every callback with one log line and sends no business message. Its schedule
is computed when it starts: a window opening two seconds later and closing five seconds after that, then a second
window after a three-second gap (`-w`, `-g` and `-u` change the three durations). The session logs on when the window
opens, logs out when it closes, logs on again when it reopens, and the engine is stopped while it is up:

```
12:00:17.083 [acceptor ] setup: decoders are asked for on acceptor-session-1, before anything else. This application maps none
12:00:17.085 [acceptor ] onSessionCreated: acceptor-session-1 exists and its plugins are up, nothing is connected yet
12:00:17.125 [initiator] setup: decoders are asked for on initiator-session-1, before anything else. This application maps none
12:00:17.125 [initiator] onSessionCreated: initiator-session-1 exists and its plugins are up, nothing is connected yet
12:00:19.171 [initiator] onInsideSessionTime: the schedule window is open, the session may come up
12:00:19.189 [acceptor ] onFixSessionAccepted: a connection is bound to acceptor-session-1
12:00:19.191 [acceptor ] validateLogon: the peer's Logon is in, credentials would be checked here
12:00:19.193 [acceptor ] onLogon: the session is usable, sequence numbers are settled
12:00:19.193 [initiator] onLogon: the session is usable, sequence numbers are settled
12:00:20.006 [initiator] onHeartbeat: sent by the peer at 2026-08-17T10:00:20.003679Z
        ... a heartbeat a second, each with the onAdminMessageEncoding hook that let fields be added to it ...
12:00:22.506 [acceptor ] onPreOutsideSessionTime: the window closes in 773ms
12:00:23.502 [initiator] onOutsideSessionTime: the window is closed, the session logs out and stays down until it reopens
12:00:23.503 [initiator] onPreLogout: this end is sending a Logout, a last message could go out here - 'Outside of session timeframe'
12:00:23.503 [acceptor ] onPreLogout: this end is sending a Logout, a last message could go out here - 'Outside of session timeframe'
12:00:23.506 [initiator] onLogout: logged out - 'Outside of session timeframe' (Logout received)
12:00:23.506 [initiator] onDisconnected: the connection is gone
12:00:23.508 [acceptor ] onLogout: logged out - 'Outside of session timeframe' (Logout received)
12:00:23.508 [acceptor ] onDisconnected: the connection is gone
12:00:26.522 [initiator] onInsideSessionTime: the schedule window is open, the session may come up
12:00:26.525 [acceptor ] onLogon: the session is usable, sequence numbers are settled
        ... up again, until the engine is stopped ...
12:00:31.325 [initiator] onSessionPreDestroy: the session is going away; it may still be logged in, so a last message could go out here
12:00:31.326 [initiator] onPreLogout: this end is sending a Logout, a last message could go out here - 'Fix initiator stop'
12:00:31.326 [acceptor ] onPreLogout: the peer asked to log out, this end answers next, a last message could go out here - 'Fix initiator stop'
12:00:31.327 [initiator] onLogout: logged out - 'Fix initiator stop' (Logout received)
12:00:31.327 [initiator] onDisconnected: the connection is gone
12:00:31.327 [acceptor ] onLogout: logged out - 'Fix initiator stop' (Logout received)
12:00:31.327 [acceptor ] onDisconnected: the connection is gone
12:00:31.380 [acceptor ] onSessionDestroyed: logged out and past sending anything
12:00:31.390 [acceptor ] destroy: the application itself is being discarded
```

There is no `onConnected`: a TCP connection is not a session event. An acceptor learns of it through
`FixSessionEventsListener.onFixSessionAccepted` (logged above), and an initiator only sees the logon that follows.

Run it with [`SessionLifecycleExample.sh`](../examples/staffix-api-examples/SessionLifecycleExample.sh) (see
[Examples](examples.md#running-one)). It starts at once rather than waiting for a keypress, since its windows are
computed at startup.

## Checking a logon

`validateLogon` is called for every Logon received: the initiator's on the acceptor, and the answer on the initiator.
The engine's own checks run first (session time, test mode, heartbeat interval bounds, `MaxMessageSize`), so it only
sees a Logon they let through. It returns a future, so a check can take its time without holding the I/O thread:

| `validateLogon` returns | the engine |
|---|---|
| `null` (the default) | accepts the logon |
| a future completing with `Optional.empty()` | accepts the logon |
| a future completing with `Optional.of(text)` | answers with a Logout carrying `text` |
| a future failing, or an exception | answers with a Logout: `Failed to validate logon request` |

```java
@Override
public CompletableFuture<Optional<String>> validateLogon(FixSession session, DecodedFixMessage logon, Executor executor) {
    return CompletableFuture.supplyAsync(
            () -> credentials.accepts(logon) ? Optional.empty() : Optional.of("Unknown credentials"),
            credentialsChecks);
}
```

The `executor` parameter is the acceptor's or initiator's scheduler: one thread by default, which also runs the
heartbeats and timeouts of all its sessions. It suits a check that takes microseconds; a directory or database lookup
needs an executor of your own, `credentialsChecks` above.

The peer may send messages before the check is over, an initiator's in particular: the acceptor is logged on as soon as
it has answered. They wait for the outcome, a TestRequest included:

- **The logon is accepted**: they are processed in the order they arrived, right after `onLogon`.
- **The logon is refused**: they are dropped without being counted, so the peer sends them again after the next logon.
- **The peer logs out meanwhile**: the session ends, and the answer of the check is ignored.

`maxOutOfSequenceMessagesQueued` limits how many wait. Those over it are asked for again once logged on.

For JAAS, `JaasHelper.jaasLogin(session, logon, executor, YourLoginModule.class, options, "Invalid credentials")`
passes Username(553) and Password(554) to the login module and, on success, sets the subject
`session.getAuthenticatedSubject()` returns.

## Settings the application needs

An application that needs a value per session, an account or a password, declares it in
`getRequiredFixSessionSettings` and reads it in `setup`:

```java
static final FixApplicationSessionSettingDescriptor ACCOUNT =
        FixApplicationSessionSettingDescriptor.of("account", "Account the session's messages carry");

@Override
public Collection<FixApplicationSessionSettingDescriptor> getRequiredFixSessionSettings() {
    return List.of(ACCOUNT);
}

@Override
public List<FixMessageDecoder> setup(FixSessionSettings settings, FixSession session, Set<MessageType> encodedMessagesTypes) {
    String account = settings.getFixApplicationSessionSettings().get(ACCOUNT);
    ...
}
```

A session gives the value with `fixApplicationSessionSetting(ACCOUNT, "ACC-1")` on its settings builder, or under
`fixApplicationSessionSettings` in a YAML settings file, and fails to start without it. A descriptor made with
`FixApplicationSessionSettingDescriptor.secret(...)` holds a credential: the
[runtime administration](runtime-administration.md) APIs never show its value.

## The other callbacks

| callback | called when |
|----------|-------------|
| `onNoDecoderSetupForMessage` | a message arrives whose type has no decoder. Logs a warning by default; return `true` to answer with a BusinessMessageReject |
| `onMessageReject`, `onBusinessMessageReject` | the peer rejected one of your messages, at the session or the application level. Both log a warning by default |
| `onMessageSendingFailure` | a message could not be written; see [Knowing a message went out](sending-messages.md#knowing-a-message-went-out) |
| `onResendRequest` | a message is about to be resent at the peer's request: return `false` to have it covered by a gap fill instead |
| `onSequenceReset` | this side sends a SequenceReset, as a gap fill or a reset |
| `onHeartbeat`, `onTestRequest`, `onTestRequestResponse` | a Heartbeat, a TestRequest or its answer arrived. [Network monitoring](network-monitoring.md) derives round-trip time and clock offset from them |
| `onAdminMessageEncoding`, `onMessageEncoding` | a session-level or an application message is being encoded: append fields to its header or trailer, and to the body of a session-level one |
| `onCancelOnDisconnectTriggered` | cancel on disconnect fired; see [Cancel on disconnect](configuring-sessions.md#cancel-on-disconnect) |
| `onNetworkWatermarkEvent` | the bytes waiting for the socket crossed a watermark: the signal to pause sending, or to resume. See [When the peer reads slower than you send](sending-messages.md#when-the-peer-reads-slower-than-you-send) |
| `getFixApiVersion` | the name and version of the API this application implements, sent in the Logon as ApplicationSystemName(1603) and its version (1604) when the session sets `advertiseApplicationOnLogon`. Defaults to the dictionary's FIX version |
