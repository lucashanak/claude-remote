# Connection Layer

The connection layer manages SSH, Mosh, and tmux — the three protocols that make remote Claude Code control possible.

## Overview

```
App ──SSH──► Remote Server ──shell──► tmux session ──► claude CLI
        │
        └─(future)─ Mosh ──► same flow
```

All connections go through `SessionOrchestrator`, which coordinates `SshManager`, `TmuxManager`, and `MoshManager`.

## SSH Manager

**File:** `shared/src/commonMain/.../connection/SshManager.kt`
**Library:** JSch 0.2.21

### Connection Flow

```
1. Create JSch instance
2. Configure authentication:
   ├─ PASSWORD: session.setPassword(password)
   └─ KEY: jsch.addIdentity("key", privateKeyBytes, null, null)
3. Host key verification (TOFU), `Session.connectVerified` — see "Host Key Verification" below
4. Set session config:
   ├─ PreferredAuthentications = "publickey,password"
   ├─ timeout = connect timeout, THEN ServerAliveInterval = 10 s, 2 misses (keepalive; the pool-wide value from
   │  setKeepAlive). The order matters: the interval also sets the read timeout, and JSch sends a keepalive only
   │  when a read times out — set the other way round, the 15 s connect timeout was the keepalive pace (C1).
   └─ Cloudflare: the proxy has no socket, so JSch never sends a keepalive there; the proxy's own timer does
      (`TunnelKeepAlive`, armed right after connect by `CloudflareProxy.armKeepAlive`) with JSch's public
      `sendKeepAliveMsg`, on JSch's rules (below). Before that the handshake has the proxy's limit of the connect
      timeout (at least 10 s). Before C1 no keepalive ran over Cloudflare at all.
5. session.connectVerified(serverId, name, timeout) — a direct (non-Cloudflare) transport rides the socket of `TransportWriteGuard` (C5, below)
6. Set up port forwarding (if configured):
   ├─ Local ("L"): session.setPortForwardingL(localPort, remoteHost, remotePort)
   └─ Remote ("R"): session.setPortForwardingR(remotePort, remoteHost, localPort)
7. Open shell channel:
   ├─ channel.setPtyType("xterm-256color")
   ├─ channel.setPtySize(cols, rows, 0, 0)
   └─ channel.connect()
8. Start read loop (coroutine):
   └─ Read from channel.inputStream → decode UTF-8 → onOutput(data)
9. On EOF/error → onConnectionLost()
```

### Key Methods

```kotlin
// Establish connection
suspend fun connect(
    server: SshServer,
    onOutput: (String) -> Unit,       // Terminal output stream
    onConnectionLost: () -> Unit       // Disconnection callback
): Session

// Send text input (user typing)
fun sendInput(data: String)

// Send raw bytes (mouse events, special keys)
fun sendBytes(data: ByteArray)

// Resize PTY (terminal dimensions changed). C5: returns at once; the window-change goes out on the manager's IO
// scope, serialized with the input writes, a burst coalesced into its last size (see "Writes on a direct socket")
fun resize(cols: Int, rows: Int)

// Upload file via SFTP
suspend fun uploadFile(
    localPath: String,
    remotePath: String,
    onProgress: (Float) -> Unit
)

// Clean disconnect
suspend fun disconnect()
```

### Output Streaming

The read loop runs in a coroutine, reading chunks from the SSH channel's input stream:

```kotlin
val buffer = ByteArray(8192)
while (!channel.isClosed) {
    val bytesRead = inputStream.read(buffer)
    if (bytesRead > 0) {
        val text = String(buffer, 0, bytesRead, Charsets.UTF_8)
        onOutput(text)
    } else if (bytesRead == -1) {
        break  // EOF → connection lost
    }
}
onConnectionLost()
```

### Host Key Verification (TOFU)

`connection/HostKeys.kt`. `Session.connectVerified` is the only way the app connects a JSch session (`HostKeyGateTest`
holds that). JSch 0.2.21 asks the `HostKeyRepository` after the key exchange and before `SSH_MSG_NEWKEYS`, so with another
key no password, signature or input is ever sent (`HostKeyIntegrationTest`). `StrictHostKeyChecking` is `yes`.

- **One key per server id**, not per hostname: LAN, Tailscale and Cloudflare routes of one server are held to it. One
  record per server (`host_key_pin_<id>`) with the whole public key and its type; only `SHA256:` fingerprints are shown
  or logged. A duplicated server entry copies the record.
- **First connect** (also the first one after an update) saves the key without asking. Concurrent first connects save one.
  A record that exists but cannot be read is NOT a first connect: it is refused and left as it is until the user saves the
  key again. The desktop preferences file is written atomically (temp file + rename).
- **Later connects** put the saved key's type first in `server_host_key` (`ssh-rsa` as `rsa-sha2-512/256`). A server that
  no longer has that type shows another key and is refused; a second type is never learned on the side.
- **Mismatch** throws `HostKeyMismatchException` (a `JSchException`) with both fingerprints and blocks that server at that
  `host:port`: further SSH connects there fail at once without a connection (reachability probes of the transport
  resolver still open TCP). Other routes of the server may be tried against the same key; under AUTO two failures on the
  Tailscale address arm the usual cooldown, which leads to Cloudflare. Once every route is blocked a tab's reconnect loop
  ends. A banner above the terminal and chat opens Edit server.
- **Live transports keep running** after a refusal elsewhere: they were verified with the saved key. A pool lease may
  therefore succeed without any new connection; every new connection is checked.
- **Accepting a new key ends them** (`HostKeyPins.trust` → `HostKeyLinks.closeOthers`; "Keep saved key" ends nothing). Whatever
  this process has connected to that server entry under another key is closed: pooled, exec and standalone transports, helper
  sessions, mosh clients (they outlive their SSH session) and direct CRP pipes. What runs inside a transport (CRP over SSH, a
  terminal over crd, port forwards) falls with it. ET loses its carrier; its client process is not ended and comes back on a new,
  verified SSH session, so nothing of it goes to the old key's holder any more. A mosh client that comes up only after the
  decision is ended by its own connect (`endIfRevoked`). The pool leases such a transport to nobody from that moment, the socket is
  closed first (`LinkPulse.abort`), all in the background, for the decision comes from the UI's thread; `reconnectAfterHostKey`
  waits for it (at most 3 s) before it connects the dead tabs. A tab that was ACTIVE sees an ordinary loss and reconnects, so the
  rule of the old input (below, "Coming back sooner") holds unchanged. A connection that was just being made is checked again once
  it is up (`connectVerified`) and dropped when the saved key is another one by then. Not closed: connections of a second entry
  of the same machine (its key was not decided about), and those of an entry whose copied key is dropped by editing its address.
- **Another route:** `TransportResolver.resolveTransport` leaves a refused address for the server's other one at once.
- **Ways out:** Edit server ("Trust new key", confirmed by a second tap, saves exactly the refused key; "Keep saved key
  and retry"; a damaged record only offers "Save this key"), both reconnect at once. An app restart or a network change
  (`onNetworkAvailable`) lifts the blocks (the saved key stays, the next connect is checked again). Deleting the server
  removes its blocks; adding it again starts over. Editing host or port keeps a key the entry learned itself; a key
  copied by duplicating a server is dropped when the copy is pointed at another host or port.
- **Unbound store:** before `ServerStorage` exists nothing connects.
- **Other ssh processes:** the desktop mosh bootstrap runs the system `ssh`, whose refusal cannot be told apart from any
  other failure. Before it the key is asked for over JSch without credentials (`probeHostKey`: ends as soon as the key is accepted, so sshd logs no failed authentication; saves it on first contact,
  refuses another one with the banner), then `ssh` gets the saved key as its only known host (temp file, removed
  afterwards). Limit: a host JSch cannot reach (an ssh config alias, ProxyJump) with no saved key is left to the user's
  OpenSSH checking. Android mosh uses JSch. ET starts no ssh of its own: `etterminal` runs over the verified carrier.

### Android backup

Server records (with SSH passwords and private keys) and the saved host keys are plain SharedPreferences, so no app data
goes to a cloud backup, and a direct device-to-device transfer keeps all of it (`BackupRulesTest`):
API 31+ `res/xml/data_extraction_rules.xml`; API 28-30 `res/xml-v28/backup_rules.xml`
(`requireFlags="deviceToDeviceTransfer"`); API 26-27 `res/xml/backup_rules.xml` backs up nothing, so those releases lose
the settings on a phone change. Follow-up, not done: encrypt the secrets with an Android Keystore key.

## Tmux Manager

**File:** `shared/src/commonMain/.../connection/TmuxManager.kt`

Manages tmux sessions and remote folder operations using SSH exec channels (separate from the shell channel).

### Session Management

```kotlin
// List all tmux sessions on the server
suspend fun listSessions(session: Session): List<TmuxSession>
// Parses: tmux list-sessions -F "#{session_name}|#{session_windows}|..."

// Kill a named session
suspend fun killSession(session: Session, sessionName: String): Boolean
// Runs: tmux kill-session -t 'sessionName'

// Build attach-or-create command
fun buildAttachCommand(sessionName: String): String
// Returns: tmux new-session -A -s 'name' \; set-option -g mouse on

// What a NEW session must not be named: tmux sessions + names in sessions.json; THROWS on failure
suspend fun listForFreshName(session: Session): FreshNameListing
```

`listForFreshName` (quick connect, Connect screen) never gives up its channel in the middle of the OPEN (K5-1):
jsch abandons a channel interrupted before the server confirmed it without sending CLOSE (it has no recipient
yet), and the late confirmation left sshd a session nobody closes — one `MaxSessions` slot gone for the life of the
transport, while the client had returned its permit. So only the read is interruptible (the caller's 3 s / 6 s
timeout ends it, and the opened channel is closed); a stalled OPEN delays the timeout by up to its 5 s connect
limit. The server bounds the listing itself (K5-2): `timeout 2 sh -c "tmux list-sessions …; cat sessions.json"`
(the signal reaches the tmux CLIENT and `cat`, never the tmux server); status 124 or a missing status line reads as
a failure, so a hung tmux or file read never keeps sshd's session after the client gave its slot back. The creation
of a new session is bounded the same way (K6-1, `ClaudeConfig.buildFreshCreateCommand`: 10 s for the creation,
3 s for each check, below the client's 20 s). Both need coreutils `timeout` on the server: without it (N7-2, a limit
kept) no new session can be created — every launch fails with the server's "timeout: not found". Creation and the
cleanup let every tmux client write into a temp file (`mktemp`, removed by a `trap` on every way out), never into the
channel's pipe or a `$(…)` (N7-1); so do the tmux probes of `TmuxProbes` (has-session, the redraw kick's
list-clients/refresh-client, each bounded by `timeout 3` where coreutils has it; has-session prints NO only for tmux's
own answers with status 1, read under `LC_ALL=C` from its stderr in the temp file: "can't find session", "no server
running" or "error connecting … (No such file or directory)" — also for a LIVE server whose socket file was deleted
(the 2026-11-02 shape; kolo 6, adv H1: kolo 5's fail-open there led to a plain attach that failed and left a bare
login shell under an ACTIVE tab). NO leads to Rebuild, whose launch line goes through `tmux-sockheal.sh` (SIGUSR1
brings the socket back, then the existing session is attached; nothing is killed); ForgetClosedElsewhere on NO stays
as since 18faa58: only for a tombstoned name, or an untracked one while other live sessions answer (they cannot when
the socket is gone). Any other failure (tmux missing, a socket path too long, no permission) prints nothing:
fail-open, kolo 4 adv N8; and every line `sendTmuxCommand` types into the login shell ends that shell when it fails:
the SSH attach line (`buildAttachCommand … || exit 1`, kolo 6) and the launch line of each Rebuild branch and of
FreshLaunch (`{ <launch>; } || exit 1`, dávka D2) — so a failed attach, or a `tmux-sockheal.sh` that refuses (split
brain, its lock held: the line's `false`), goes the usual reconnect way instead of a bare bash under an ACTIVE tab. The
wrapper is added in the orchestrator, never in `ClaudeConfig.buildTmuxLaunchCommand` (which `cr-session` and the
detached create share; `TmuxRunGoldenTest` pins its bytes). ET types its line into a login shell too: `<attach>
2>/dev/null || { <relaunch> ; } || exit 1` (D2), and its fresh-launch line `{ <launch>; } || exit 1` (R6, as dead as
the SSH one); mosh runs its command as the session's own process, which ends with it. FreshLaunch in a tab is a dead
backstop: every entry calls it with `isNewTmuxSession = false`, `launchSession` creates new sessions over exec. A loss
soon after the line of a reconnect that ended ACTIVE counts as a failed attempt (kolo 7, adv N1: on a slow link the
failed attach's exit comes after ACTIVE, and every round began at attempt 1 with no wait, ~1.6 s apart for ever). The
brake counts from the line, stamped before `sendTmuxCommand` sends it, not from ACTIVE, and its window depends on the
line: 5 s after an attach (`EARLY_DEATH_MS`), 13.5 s after a Rebuild or FreshLaunch line (`LAUNCH_EARLY_DEATH_MS`, R1:
the guard's longest refusal — two heal tries 0.5 s apart, each up to `flock -w 2` for the lock plus the 2 s socket deadline
once it has it (the two waits add up when the lock comes late, as with every tab of a server at once), 8.5 s; one hung
probe of `timeout -k 1 5` is 6 s — plus the attach's 5 s; with 5 s from ACTIVE a 4.5–4.7 s refusal that came back over a link
slower than ~0.5 s read as a connection that held, and every tab of the server reconnected every 6–10 s). A reconnect
that typed no line (mosh, ET) counts 5 s from ACTIVE as before. Such losses in a row wait 4 s, 8 s, 16 s … (cap 60 s); a
connection that held longer starts the count over. A sockheal that keeps refusing thus reconnects every 4 … 60 s for as
long as it refuses (unless its `ss`/`find` look-ups of the listener themselves hang past the window); each refusal is on
the tab's terminal and in
`~/.claude-remote/sockheal.log` (one line per cause per 15 min). Not covered (older, in the hand-over): a tmux client
that ENDS with status 0 — another client detached ours, `prefix d` — still leaves the login shell under the ACTIVE tab
(an unconditional `; exit` would make two tabs of one device on one session detach each other for ever through the
single-client preamble: dávka E). The probes are
spelled out in both branches of
`if command -v timeout …; then timeout 3 tmux …; else tmux …; fi`, never a command kept in a shell variable: zsh does
not word-split an unquoted `$CR_T`, so round 2's `$CR_T tmux has-session` ran `timeout 3` as one command name and
read NO for a live session (kolo 3, adv N3; `TmuxProbeShellTest` runs the probes under sh and bash with zsh's
splitting rule, and under zsh where it exists)): a tmux client hands its stdout to the
server, and a STOPPED server kept that pipe — and sshd's session — open after `timeout` killed the client. Measured
with SIGSTOP of a private tmux server: the cleanup's channel ends after its 3 s limit, the creation's after 13 s; 70 s
of a stopped tmux behind 4 probe pollers cost no replacement of the exec transport and no failed interactive `echo`
(round 1: 3 replacements, 10 of 14 echoes refused). The cleanup asks `display-message -t '=name:'` (a pane target:
`'=name'` resolves to nothing) whether a client is attached, and leaves the session to it if one is (LOW3). Not
bounded yet: the pid probe of the manifest commands (`ManifestCommands`, not this batch's). Limits: the creation budget of 10 s is tight against the socket guard's own
waits on a slow but answering tmux (LOW5: `sg_probe` 5 s, `list-sessions` 5 s, `flock` 2 s; then Lost x 3 and an
error); and a creation cut short while tmux hangs may still be carried out once tmux recovers, after the launch has
ended — the session then stays (LOW4; the cleanup's check is cut short too and says so: "unknown whether the
session it may have created is there").

### Remote Folder Operations

```kotlin
// List directories at path
suspend fun listFolders(session: Session, path: String = "~"): List<String>
// Runs: ls -1 -d path/*/ 2>/dev/null

// Check if folder exists, create if not
suspend fun ensureFolder(session: Session, path: String): Boolean
// Runs: mkdir -p path && echo OK
```

### TmuxSession Data

```kotlin
data class TmuxSession(
    val name: String,       // e.g., "claude-prod-myproject"
    val windows: Int,       // Number of windows
    val attached: Boolean,  // Currently attached by another client
    val created: String     // Creation timestamp
)
```

### Session Naming Convention

Sessions are named: `claude-{serverName}-{folderName}`

Example: server "prod", folder "~/myproject" → `claude-prod-myproject`

## Mosh Manager

**File:** `shared/src/commonMain/.../connection/MoshManager.kt` (expect class)

Mosh (Mobile Shell) provides UDP-based connections that survive network changes and high latency. Currently implemented but not actively used (SSH is the default).

### Android Implementation

**File:** `shared/src/androidMain/.../connection/MoshManager.kt`

Uses a cross-compiled `mosh-client` binary (built by `build-mosh.sh`):

```kotlin
// 1. SSH exec to start mosh-server
val output = sshExec(session, "mosh-server new")
// Parse: MOSH CONNECT <port> <key>
val (port, key) = parseMoshConnect(output)

// 2. Launch mosh-client process
val process = ProcessBuilder(
    moshBinaryPath,    // jniLibs/arm64-v8a/libmosh.so
    server.host,
    port.toString()
).apply {
    environment()["MOSH_KEY"] = key
}.start()

// 3. Read output in coroutine
launch {
    process.inputStream.bufferedReader().forEachLine { line ->
        onOutput(line)
    }
}
```

### Desktop Implementation

**File:** `shared/src/desktopMain/.../connection/MoshManager.kt`

Uses system-installed `mosh` command:

```kotlin
val process = ProcessBuilder(
    "mosh",
    "--ssh=ssh -p ${server.port}",
    "${server.username}@${server.host}",
    "--", startupCommand
).start()
```

## SessionOrchestrator Integration

**File:** `shared/src/commonMain/.../session/SessionOrchestrator.kt`

The orchestrator ties all connection components together:

```kotlin
suspend fun launchSession(
    server: SshServer,
    folder: String,
    mode: ClaudeMode,
    model: ClaudeModel,
    connectionType: ConnectionType,
    tmuxSessionName: String
): ClaudeSession {
    // 0. V16: a NEW session is created first, over an exec channel (exec transport / counted channel / the pooled
    //    transport the tab leases next): `new-session -d … -e CR_LAUNCH=<nonce>`; a taken name moves on to the next
    //    free one, a lost answer is recognised by the nonce. No channel or a refusal: readable error, no tab.
    //    The server bounds the creation (`timeout 10 sh -c …`, 3 s per check; status 124 = lost answer, K6-1).
    //    Ended without its tab after a creation was sent (cancelled, every answer lost): the session it created is
    //    killed only when it carries the nonce and no client is attached to it (R6-2/R6-3, LOW3: an attached client
    //    is another device that took it over). A second launch of the same (server, requested name) while this one
    //    creates joins it: its tab, or its error (R6-1); so does an attach of that name (LOW1). The claim of the name
    //    ends when its tab exists (LOW2), so a launch after that tab was closed creates anew.
    //    The tab below then ATTACHES it (single-client attach), on SSH, mosh and ET alike.
    // 1. Create session object
    val session = ClaudeSession(...)
    tabManager.addTab(session)

    // 2. Connect SSH
    val sshSession = sshManager.connect(server, onOutput = { data ->
        outputBuffers[session.id]?.append(data)
        onTerminalOutput?.invoke(session.id, data)
    }, onConnectionLost = {
        handleDisconnect(session.id)
    })

    // 3. Wait for shell prompt
    delay(500)

    // 4. Run startup command
    if (server.startupCommand.isNotEmpty()) {
        sshManager.sendInput(server.startupCommand + "\n")
        delay(300)
    }

    // 5. Launch tmux + claude
    val launchCmd = ClaudeConfig.buildTmuxLaunchCommand(
        tmuxSessionName, folder, mode, model
    )
    sshManager.sendInput(launchCmd + "\n")

    // 6. Mark active
    tabManager.updateTabStatus(session.id, SessionStatus.ACTIVE)
    return session
}
```

### Auto-Reconnect

`SessionOrchestrator.autoReconnect` runs when a shell reports its loss (`SshManager`'s `onConnectionLost`, the ET client's
`onDisconnect`, an ET carrier rebuild that gives up). One reconnect of a tab at a time: `autoReconnect`,
`reconnectSession` and `reconnectEtCarrier` share the per-tab lock `reconnectingSessionIds`.

- **Attempts.** Up to 3 (`maxAttempts`): attempt 1 at once (a Starlink handover is usually over by then; a Cloudflare
  route that died early twice in a row raises it, `cfEarlyDeathBackoffMs`), then 2 s, 4 s … (cap 30 s) + 0–500 ms
  jitter (`ReconnectPolicy.foregroundDelayMs`). Each attempt drops the old shell, waits for the exec transport inside
  a wave window, builds a new shell, waits for the prompt, sends Ctrl-C + Enter, attaches tmux
  (`sendTmuxCommand`, `checkClosedElsewhere = true`) and sends the pty size (`effectiveSize`, read after the 200 ms
  settle — kolo 4: a rotation during it wins).
- **Never ACTIVE over a dead shell (C4).** The shell can die during the attempt (measured 2026-11-07: 439 ms after
  its connect); the attach then went nowhere (`sendInput` on a disconnected manager does nothing). Before the tab is
  set ACTIVE and "Reconnected!" is printed, the attempt checks `sshManager.isConnected`; a dead one is a failed attempt
  (the next one runs). `connectSsh` checks the same at its end for the caller that holds the tab's lock
  (`requireAliveAtEnd`: `reconnectSession`, through the ET and mosh fallbacks too), so `reconnectSession` ends in its
  error path (ERROR + `armReconnectRetry`). A launch holds no lock (kolo 3, adv N2): the loss of its first shell is
  reported, `autoReconnect` heals the tab, and the launch ends as one that worked — persisted (`persistLaunched`:
  SessionStorage, tombstone, sessions.json), not as "launch failed" with nothing persisted. Kolo 4 (adv N9): the launch
  does not set ACTIVE over a tab its reconnect left DISCONNECTED (that reconnect sets ACTIVE, or the background retry
  has the tab), and its server bookkeeping is not skipped while the tab's shell is being rebuilt: over the exec
  transport it needs no shell, the legacy way waits for the tab's live shell up to 30 s.
- **A loss reported during a reconnect is kept (C4).** The shell a reconnect builds reports its own loss while that
  reconnect still holds the lock; the report's `autoReconnect` used to return silently. It now records the loss
  (`lostDuringReconnect`, under the lock) and `endReconnect` looks at it when the reconnect ends (the lock and the
  record go in one critical section, kolo 3, so a report after that point runs its own reconnect): a reconnect that
  ended ACTIVE over a connection that is no longer alive (`hasLiveTransport`: the ET client for an ET tab — its carrier
  shell carries no terminal, also once the dead client was taken out of the registry: the carrier stays marked,
  `ConnectionRegistry.isEtCarrier`, kolo 4 —, else mosh or the SSH shell) sets the tab and its activity DISCONNECTED
  and runs `autoReconnect` again,
  with its attempt count and backoff starting over like any loss. A reconnect that failed has handed the tab to the
  background retry already, so nothing loops. `reconnectEtCarrier` ends through `endReconnect` too (kolo 3, adv N5).
- **No input queue (kolo 5, decision of the lead).** Input for a tab without a deliverable route is never sent later:
  `sendInput`, `sendBytes` and `sendClaudeCommand` print "Not connected — not sent" and keep nothing. Three rounds
  showed a delayed send cannot be made safe — "1⏎" typed at a frozen dialog answered whatever dialog was open when the
  tab came back (the background retry reconnects without a bound); the prompt token is gone after a loss; the UI sends
  keys as "messages"; order; a killed process. The one exception is a terminal over crd: printable text waits for its image, at most 2 s,
  and goes only into Claude's input box ("Typing at once" below). Replies from the watch, the notifications and the quick reply are not
  input of the tab: they go over exec through `sendReply` + `ReplyGuard` (`docs/architecture.md` "A text from a notification, the watch or the Velín").
- **One input queue per SSH connection, in call order.** `SshManager.sendInput` / `sendBytes` only append to the
  connection's queue (never block, never write, safe on Android's main thread); one coroutine writes it. A coroutine per
  send behind a mutex did not keep the order (desktop: `<AbCdEf>` arrived as `<AbCdf>E`, so an Enter could overtake its
  message). Keys, text, emulator replies and the app's own commands share it; the window-change does not.
  - The queue dies with the connection (disconnect, read EOF, write failure): the rest is dropped and never goes into
    another connection.
  - An input goes out in pieces of 32 KiB under one hold of the write lock (nothing gets between them), each piece watched
    on its own. A piece not written within 5 s drops nothing yet: it may wait behind the input's own bytes on a slow or
    lossy uplink. The server is asked (a `direct-tcpip` open, sent from 3 s on; no `MaxSessions` slot; a refusal is an
    answer) and then:
    - no answer and silence of 5 s + (bytes written in the last 30-60 s) / 20 kB/s, at most 30 s (any incoming byte
      starts it anew; `LinkPulse`: the socket streams of `TransportWriteGuard`, the pipe of `CloudflareProxy`): the
      transport is dead. Only this verdict reports the pooled transport dead, and closes its socket (else whatever writes on
      it next waits behind the stuck write). It is given also when the tab was closed meanwhile ("Coming back sooner"). A key into a dead link: about 5 s; but the
      bytes counted include delivered ones, so within a minute of an upload or a paste over ~500 kB (also in the middle
      of one) it takes up to 30 s;
    - answered, and the piece still does not move 5 s later: the program does not read. Only this tab's channel is closed
      (after about 10 s), the sibling tabs keep the transport;
    - heard but never answered (a neighbour keeps printing over a clogged uplink): asked again every 30 s, one probe out
      at a time, and after 60 s the tab's channel is closed, the transport not reported.
    Time the process was frozen counts for none of these (a jump of over 2 s between two looks of the watchdog).
    The probe opens through `ChannelMeter.connect`, on purpose not `ChannelOpen`: a refusal is an answer here and must
    not mark the transport `full`. The 20 kB/s and the 60 s are choices, not measurements.
  - The loss is reported once per connection, whoever notices it first (reader, writer, full queue).
  - Limit 4 MiB of queued or unfinished input, where one send counts for at most 2 MiB: a huge paste and the Enter behind
    it still go, but two huge pastes not yet written leave no room for anything more. Over the limit the whole connection
    is dropped as lost, with everything queued, never a single send: a later Enter would submit a message with a hole. The
    transport is not reported dead.
  - `sendInput` / `sendBytes` return whether the queue took the input. What it did not (no connection, over the limit) is told like
    input without a route ("Not connected — not sent", in the chat "Nedošlo: …") and sets no WORKING. What it took and the connection
    then lost is only the lost connection; it is not sent again, and the chat may show "delivered" for it.
  - ET and mosh write to their local client's pipe in the caller's thread, so their order was never at risk (unchanged).
- **Input only into an ACTIVE tab (kolo 5, adv N3/N4).** `ClaudeControlService.route` gives a route only while the tab
  is ACTIVE: during a reconnect its new shell is a bare login shell until the attach (a message typed then ran as a
  command in `$HOME`), and the input never goes into an ET tab's carrier shell. `reconnectSession` and `autoReconnect`
  stop and remove the old ET and mosh clients first (kolo 6, adv M3/H2; a carrier rebuild that hands the tab to a full
  reconnect did so since kolo 5), and a mosh client that died leaves the registry (`isConnected` = the process lives),
  so the rebuilt SSH terminal gets the input, not a zombie `et` or a dead mosh-client. (`canDeliverNow`, the staleness
  input of `ReplyGuard`, still asks only whether the transport is up.)
- **The emulator's own answers are no user input (kolo 6).** tmux asks the terminal (DA, XTVERSION, CPR …) at every
  attach, and the answer comes one round trip later — inside a reconnect, before ACTIVE. Those answers go through
  `sendTerminalReply`: whenever the transport is up, never "not sent". The platforms hand them in apart from the keys:
  Termux (`SshTerminalSession`) — what the emulator writes while it processes received bytes (a paste or a mouse
  report, written outside that, stays user input); JediTerm — `TerminalStarter.sendBytes(…, userInput = false)`.
  Stored output shown again (a tab switch, the terminal view coming back, a new activity) gets no answers: tmux takes such an
  answer only to its own open question and passes a late DA or CPR to the pane as keys. What decides is the piece the emulator works
  in, not the time: on the desktop the queue marks it (`EmulatorQueue.replaying`), on Android the replay runs in one call
  (`SshTerminalSession.replay`). A query cut by the end of the stored output and finished by the live one is answered.
  Known limits: a tab attached in the background may not know the terminal's colours on its first show (tmux's question is
  only in the stored output), and every SSH attach of a shown tab still types one `ESC[?6c` into the pane.
- **One message, one tab (kolo 6, adv M2).** The input bar's send (a slash command key by key, other text as body +
  Enter) runs in `ClaudeControlService.sendMessage` for the tab read once at the send; a part that is not sent prints
  one "not sent" and stops the rest — never an Enter alone (also for the app's own slash commands and the login code).
  With `crd-in` on for the server the chat's messages go through crd instead ("Chat messages over crd" below); there is
  still no queue that sends later, and a message that did not arrive is only shown, never repeated.
- **Limit (adv M1, open).** ET and mosh clients buffer what they are given and deliver it when their link comes back;
  such a tab stays ACTIVE until its keepalive notices the loss (ET: its carrier is a pool transport — keepalive
  10 s in the foreground, 60 s in the background (`setBackgroundMode`), `serverAliveCountMax` 2, dead after 3
  intervals: ~30 s / ~3 min; mosh: while the mosh-client process lives, no bound). Input typed into a frozen ET or mosh tab in that window can still arrive later. A staleness
  gate for ET/mosh is in the hand-over, not in this batch.
- **After 3 failed attempts** "Reconnect failed after 3 attempts", DISCONNECTED, and `armReconnectRetry` keeps calling
  `reconnectSession` (2 s → 60 s + jitter, unbounded) until the tab is ACTIVE or gone.
- **Safety net (C4).** The network sweep `reconnectDeadTabs` takes DISCONNECTED, ERROR **and ACTIVE tabs without a
  live transport**; `kickRedraw` (a tab shown: switch, back from Chat) of an ACTIVE tab without a live transport calls
  `reconnectSession` instead of kicking a dead shell, so showing a frozen tab heals it. Both go through
  `reconnectSession`'s single flight, so a reconnect already running is never doubled. The sweep's list can be 2 s
  old (the size wait below): each tab is checked again right before its reconnect, and one that is ACTIVE over a live
  transport by then is left alone (kolo 3). A DISCONNECTED tab is not reconnected by a kick: its own reconnect or retry
  has it.
- **The app's own lines are not tmux's output (C4).** "Connection lost. Reconnecting (n/3)…", "Reconnected!" and
  "Reconnect failed …" are announced to the attach trace (`AttachTrace.ownOutput`) before they are printed, so they do
  not close the `Attach … firstByte` measurement (a dead attach used to read as a 200 ms one).
- **Size at a cold start (C4).** The restore wave (`restoreAndReconnect`) and the sweep wait for the first size the
  terminal view reports (`TerminalIOService.awaitFirstViewSize`, at most `VIEW_SIZE_WAIT_MS` = 2 s counted from the
  first wait, once per orchestrator; then the default 80x24 as before): a tab connected before it starts its tmux client
  at 80x24, and a tab in the background gets no resize until it is shown (none is sent to background tabs on purpose,
  `window-size latest`). `kickRedraw` resizes through `TerminalIOService.resize`, so the tab remembers the size it was
  shown at for its next reconnect.
- **Background park (Android, battery; `BackgroundPark`).** Measured 2026-12-04 (phone log 706cbd7b, 07:25-21:26 in
  the background): every default-network change (13 that day, a new Wi-Fi netId each time) re-attached all 51 tabs at
  once, a second time when the first wave guessed Cloudflare on a half-up network (the WebSockets got no pong and died
  ~29.5 s later), and the 51 attached terminals streamed 0.15-0.9 MB/min nobody saw (median 508 KB/min of terminal
  content against 11.6 KB/min of transcripts). While the app is hidden (`setAppHidden(true)` from `onStop`; not
  `onPause`, which a split screen or a dialog over the visible app also fires) a **parkable** tab
  (`BackgroundPark.parkable`: plain SSH, not ET or mosh; `exec` and `hooks` effective for the server; hooks v2
  `INSTALLED` per the bootstrap and no `hookev.off`; an unknown state is "no") is handled so:
  - its live shell is let go once the server's grace is over (`comm_bg_park_grace_s`, default 120 s, one timer per
    server): under one lock with the hidden flag the tab is set DISCONNECTED (input only goes to ACTIVE tabs) and
    taken out of the registry, then the shell is closed on IO; its activity is left alone (the hooks keep driving it;
    a DISCONNECTED activity would make the watch skip the next transition). Only an ACTIVE tab over a live shell is
    let go: a launch or connect still building its shell, and a tab that is reconnecting, are left alone, and
    `endReconnect` lets the shell of a reconnect that ends in a server whose grace is over go too, and parks a tab whose
    reconnect ended over no live shell;
  - a dead shell is not rebuilt: the loss reports, `autoReconnect` (at its start and before each attempt),
    `reconnectSession`, the network sweep and the retry loop all ask `holdInBackground` first, which parks the tab
    (DISCONNECTED; ERROR stays ERROR) and logs `Background park: <id> is not reconnected in the background (<why>)`
    once per tab and stint;
  - a reply from the watch or a notification still goes in: `ClaudeControlService.canDeliverNow` counts a parked tab
    as deliverable while its server's exec transport is up (the reply rides exec and the server checks it against the
    hook event log, as before);
  - MainActivity does not stop `KeepAliveService` because no tab is ACTIVE while a tab is parked (`hasParkedTabs`):
    the process carries the exec transport;
  - a server that says no for sure while hidden (`hookev.off`, hooks v2 ABSENT/PARTIAL/NEWER, a flag off; watched on
    `HookInstallControl.status` and the server's `CommFlags.effectiveFlow`) gets its parked tabs reconnected at once;
    a doubt (UNKNOWN, UNREADABLE) frees nothing and a parked tab stays held through it (`BackgroundPark.definitelyNot`).
    Once such a server qualifies again, its shells are let go again (its grace is over). The bootstrap itself keeps
    the last hooks v2 state when its output was cut off or lost that section, except a definite no printed whole
    before the cut (`HOOKEV_OFF=1`, ABSENT/PARTIAL/NEWER): hookev.off stays the instant off switch;
  - a tab closed or forgotten while parked no longer counts as parked (`hasParkedTabs` prunes it).
  `setAppHidden(false)` (`onStart`) cancels the timers, ends every park and re-attaches the parked tabs itself — not
  through the onResume sweep, which skips while another sweep runs (the sweep leaves them to this while it runs): the
  reconnect wave opens first (the leases wait for the exec transport, shell cap 8), the tab on screen goes first, the
  others once it is back or after 3 s (`REATTACH_HEAD_START_MS`), each through `reconnectSession`'s single-flight. Until
  such a tab is ACTIVE again (at most until the re-attach job ends, or the app is hidden again) a reply still goes
  over exec, and its re-attach keeps the activity the hooks set meanwhile (IDLE only if it was DISCONNECTED or
  unknown). What stays up while hidden is the exec transport (hook watcher, streamd, replies) with its own background
  pace. A non-parkable tab keeps everything above as it was.
  `data/60s parked=` counts the parked tabs. Rollback: `comm_hooks` off on the device, or `{"off":["hooks"]}` in the
  server's `client-flags.json`, makes no tab parkable. Limits: the grace timers start when the app is hidden,
  so a server whose bootstrap had not answered by the end of its grace keeps its shells for that stint (the watch
  above only gives tabs back, it never parks late); the visible-first order is not staggered beyond that;
  the minute-tick gaps in that log (3-6 min from 08:29, after the 30 min wake lock of `KeepAliveService` lapsed at
  07:55) are not addressed here.
- **Limits.** The atomic `endReconnect` has no deterministic test (a race inside one critical section, E1/M5f: it
  would need a hook in production code); the ET carrier path is tested without the ET binary (kolo 4). On the phone
  measured 2026-11-07
  13:03 the first view size came 9.5 s after the cold start, past the 2 s limit: those tabs still start at 80x24
  until they are shown.

### Output Buffering

Each session has a 256KB ring buffer for:
- **Tab switching** — Replay buffered output when switching to a background tab
- **Reconnection** — Restore terminal state after SSH drops

## Transport pool and exec transport

**Files:** `connection/ServerTransportPool.kt`, `connection/SingleFlight.kt`,
`session/service/ExecTransportManager.kt`, `session/service/RemoteExec.kt`.

One `ServerTransportPool` per server holds the shared SSH transports (jsch `Session`s).
A transport has a **role** and the pool key is `(host, port, viaProxy, role)`:

| Role | Carries | Capacity |
|------|---------|----------|
| `SHELL` | the tabs' shell channels | 8 only when `comm_pool` and `comm_exec` are on AND the server's exec transport really runs (the pool's `execWired` predicate, default `false`); otherwise 3. With the transient exec channels still on the tab transports, 8 shells plus their execs would overflow sshd's default `MaxSessions` 10 |
| `EXEC` | the transient exec/SFTP channels of the services and the server's port forwards | one transport per key; its channels are budgeted by `GatedExecChannels` |

**Leasing a shell transport** (`lease`, called by `SshManager.connect`):
- `comm_pool` **off**: the legacy lease, unchanged: one handshake at a time under the pool
  mutex, 3 shells per transport.
- `comm_pool` **on**: under the mutex the pool takes a free slot of a live transport (slots
  promised to waiters of a pending handshake count as taken) or joins a pending handshake;
  the handshake itself runs outside the mutex in a pool-owned coroutine (`SingleFlight`). A
  reconnect wave of N tabs therefore starts at most `ceil(N / cap)` handshakes, at most
  `MAX_PARALLEL_HANDSHAKES` = 3 of them at once (the bound lives in the pool: `SingleFlight.tryJoin`
  refuses a fourth connect of the key and the claimant waits until ANY of the key's running connects ends
  (`select` over the snapshot `SingleFlight.pendingAll`, taken under the mutex with the refusal), then asks again; see
  "Handshake gate"). Waiting for the oldest one held a throttled tab behind a slow handshake although a fast one had
  long freed a slot. That wait is bounded: when no handshake of the key has succeeded for `connectTimeout` (counted
  from the lease's start, restarted by every success it sees), the lease fails with `IOException("no handshake slot
  ...")` like a claimant whose handshake timed out. A blackhole thus fails a wave of 49 tabs after one
  `connectTimeout` (+ at most one handshake) instead of round after round; a slow wave that keeps connecting is never
  cut. The shell cap is read again on every pass of the lease loop, so tabs still waiting when the exec transport
  comes up pack by 8, not 3.
  A cancelled initiator neither cancels the handshake for the others nor leaks its session:
  when the handshake finishes with nobody left it is disconnected. A failed handshake fails
  every waiter at once and is forgotten.
- **Spill**: when the server refuses a shell channel (`MaxSessions`: jsch reports
  `JSchException("channel is not opened.")` with `exitStatus` 1 or 2), `SshManager` marks the
  transport full (`reportFull`) and leases once more, which lands on another transport. A counted channel sshd
  refuses on a shell transport (a poll, a fallback; seen through `ChannelOpen.lastRefusedNanos` when its slot is given
  back, `releaseChannel`) marks it full the same way (dávka F, D-F4-2). The siblings on a full transport keep their
  shells, but with a room check their polls pause: a full transport takes no shell lease, no LONG channel, no transfer
  and no fallback that looks for room first (`fallbackHeadroom`), and of the counted channels only ONE short one at a
  time — the probe (`reserveFallbackChannel(…, probe = true)`, given back with `releaseChannel(…, probe = true)`) —
  when no other probe runs there and the last probe (or the refusal itself) was `FULL_PROBE_EVERY_MS` (15 s) ago. A
  LONG channel or an older poll still running there does not stop it (kolo 2, RA-1: a watcher on the tab transport
  blocked every probe and `full` for as long as it lived). The probe is usually the next poll of a tab on it
  (`reserveTabChannel`); a fallback of the server (`onFallbackTab`) probes a full transport only when no transport
  that is not full has room, now or once its settling slots came back within the caller's budget (RA-3: a one-off went
  into the full transport's refusal while another had room); meanwhile a tick is skipped as before. A probe that sshd
  did not refuse but that did not end `full` either (its channel opened with a bare `connect`, which `ChannelOpen` never
  sees, or no channel at all) gives the pace back once, so the next probe may start at once; the one after it keeps
  the pace whatever it does (RA-4: at most two probes per pace, and a session-id tick or a stop-hook that grabbed the
  probe no longer delays the end of `full` by 15 s). Limit (kolo 3, V2A-2, what is left of RA-4): the probe is often
  taken by a token that opens no channel through `ChannelOpen` — the session-id tick (mostly a hit of its 12 s cache,
  else a bare `connect`), the stop-hook, scroll, SFTP stat. With 8 tabs on a full transport and the exec transport up,
  their session-id ticks (8 per 15 s) outnumber git (8 per 90 s, through `ChannelOpen`) for the two probes of a pace:
  a rough estimate is a proof in ~26 % of paces, so `full` lasts ~1 min on average with a geometric tail, and
  meanwhile those tabs skip status, git, session-id and stop-hook. It never sticks (every pace is a new chance). Left
  for a later batch: move those four sites onto `ChannelOpen.connect`, or let no token that opens no channel be the
  probe. `full` ends (H16, one line `no longer full`) when a counted slot
  comes back settled (`releaseChannel` → `afterSettled`) and sshd confirmed an open on the transport after its last
  refusal — the one folded into `full` and the latest one `ChannelOpen` saw (`lastConfirmedNanos` > both; RA-5: a
  refusal after the proof that no release had folded in yet): sshd surely had a free session then. The end takes that
  latest refusal in (kolo 3, V2T-1): the next release does not fold it in again (it made the transport full once more,
  with a limit from the occupancy of that moment). A refused probe
  proves nothing (it comes back at once, nothing was confirmed), and neither does a shell's `release` (it runs before
  sshd reaped the `tmux attach`). From then on a new shell is leased there only while the occupancy it makes (shells +
  reserved + borrowed channels) stays below the one sshd refused, so a reconnect wave does not spill into the same
  refusal again; polls and fallbacks are free at once. That limit goes up one step (one line `new shells below <n>
  now`) each time sshd confirmed an open while the counted occupancy, that channel included, stayed at the limit or
  above since before the open, with no refusal since (RA-2: one refusal, even of an uncounted channel, capped the
  transport for its life). One step, not away (kolo 3, V2A-1): the counted occupancy may hold a token that opens no
  channel (a session-id tick that hit its cache), so such a proof can be false — it costs one step at most, at worst
  one refused shell, which makes the transport full again; real proofs keep raising the limit step by step. The price: each probe on a transport that is really full is one `channel open failed` line
  per 15 s (two at most when the first was not seen); after the end of `full` at most one refusal (a lease's or a
  poll's), which makes it full again. `full` and its stamps are swapped atomically (`AtomicReference`, CAS) and read
  and changed under the pool's mutex, the occupancy kept with a refusal too (RA-7); `ChannelOpen` never calls back into
  the pool. A shell transport is never replaced for orphans (the orphan rule has only the exec transport, see "Channel
  budget"): orphans there end with the transport. Without a room check (`needsRoom` false: exec routing off and no
  packed transport) nothing is counted, `releaseChannel` never runs and `full` after a spill never ends — as before
  dávka F; it only keeps new leases off the transport, no poll waits for it (RT-7).

**Keepalive**: `setKeepAlive(ms)` on the pool (also reached through
`SshManager.setKeepAliveInterval` for a leased session and `ExecTransportManager.setKeepAlive`)
applies to every live transport and to transports connected later; `0` turns it off. This holds
also with `comm_pool` off: the lease is the old one, but a transport connected in the background
starts with the background interval. A link that stops carrying data is down after interval x 3 (2 unanswered
keepalives, then the third timeout): ~30 s in the foreground, ~3 min in the background (60 s). The same holds over
Cloudflare since C1: `TunnelKeepAlive` sends a keepalive after each interval without an incoming byte, reading
`serverAliveInterval` on every tick (before the arm a tick every 250 ms for the handshake's limit; after it the next tick
is scheduled for the moment one can act, an interval after the later of the last byte and the last keepalive, so an
idle tunnel wakes once per interval instead of 4 times a second; `ConnectionRegistry.setKeepAliveIntervalAll` calls
`TunnelKeepAlive.rescheduleAll()`, so the background switch applies at once), and closes the tunnel once
`serverAliveCountMax` (2) keepalives SENT since the last byte stayed unanswered for one more interval — JSch's own rule
on a socket, interval x 3 of silence at a steady interval. Kolo 3 (adv N1): death counts sent keepalives, never the
idle time against the interval of the moment; the old rule closed every idle healthy tunnel 31-59 s after its last byte
when `onResume` shortened the interval 60 s -> 10 s (about half the returns from the background), now the first tick
sends a keepalive instead. It never throws into JSch's read (round 1 did, and a pause inside an SSH packet broke the
stream); a pause shorter than the dead limit is harmless. Doze and a frozen process: the first tick after the wake sends
a keepalive (no death without unanswered keepalives); the one case left is a freeze right after the second unanswered
keepalive, whose answer may still sit unread when the first tick runs. On a direct socket JSch's read timeout fires
first after a wake and the count of 2 stays (two keepalives must go unanswered AFTER the wake).

**Writes on a direct socket (C5, trace-lan-umrti)**: JSch encrypts and compresses a packet (AES-CTR counter, deflate
state) before it writes it. A write that throws after that — on Android a socket write from the main thread throws
`NetworkOnMainThreadException` before a byte leaves — leaves the client's cipher a packet ahead of sshd's, and sshd
reads the next packet as garbage (`Corrupted padlen`, `Invalid ssh2 packet type: 0`, or a silent RST/FIN). Measured
2026-11-07 on the phone over Wi-Fi: LAN attach + refit 56 deaths / 17 survivals, Cloudflare 0/18 (the WebSocket only
queues the bytes; a send that fails there makes OkHttp close the tunnel). `SshManager.resize` was the writer: the
layout and the redraw kick call it on the main thread, and JSch's `setPtySize` swallows the exception. Now:
- `resize` sends on the manager's IO scope, serialized with the input writes (`writeMutex`), a burst coalesced into its
  last size; `disconnect` closes the channel (and a standalone session) off the caller's thread — the UI closes a tab
  from the main thread, and the channel's close packet rides the transport its sibling tabs share;
- every direct transport of the app's connection layer (pool, `SshManager`'s standalone and cleanup connections,
  `SshSessionHelper`'s fresh one) rides the socket of `TransportWriteGuard`: a failed write closes the socket at once —
  the transport is broken, every channel on it reports its loss and reconnects onto a new one — and logs
  `Transport write to <ip>:<port> failed on thread <name>: <exception>` once; a write to a socket that was already
  closed (our own cleanup) says so instead and claims nothing about the cipher (kolo 4, adv N7). Never a transport kept
  with a broken cipher. JSch applies no connect timeout to a socket from a factory: the guard does, the name lookup
  included (kolo 4, adv N6: a lookup on a thread of its own, waited for within the connect timeout; kolo 5 tests a
  lookup that hangs through the seam `TransportWriteGuard.resolverForTest`).
- the writes the UI could start on the main thread, audited (kolo 3 and 4) and moved off it: `SshManager.resize`
  and `disconnect` (the channel's close, a standalone session's disconnect, the pool's release of the last lessee),
  the notify watcher's CLOSE when the last tab of a server is closed (`NotificationService.unregisterNotifyWatcher`,
  review MEDIUM-1), the whole `reconnectSession` (the Reconnect button runs it from the UI scope, adv N3), the
  watchdog's and the `finally`'s CLOSE of `execReadWithWatchdog`, the `finally` CLOSE of `PooledRemoteExec.runOnce` and
  of `GatedExecChannels.use` (kolo 5, adv N5: the account usage screen runs an exec from the UI scope), and the legacy
  has-session probe on a tab's own shell (`TmuxProbes.probeTmuxSession(SshManager)`, now suspend on IO). Already off
  it: port forwards (inside `connect` on IO, `reconnectScope`, the exec manager's scope), the watchdog of
  `PooledRemoteExec.runOnce` (`Dispatchers.Default`), the opens of `ChannelOpen` (a thread of their own), the upload and
  the SFTP save (IO), the network-callback teardown (ConnectivityThread). Left: `MoshManager` (Android) and
  `SshKeyManager` open JSch sessions of their own without the guard (on IO, short-lived) — out of this batch.
Tested against a real sshd (`TransportWriteGuardIntegrationTest`): one failed write inside `setPtySize` and one
keystroke — sshd ends the connection (the mechanism, without the guard); with the guard the shell reports its loss at
once and the next lease builds a new working transport (pool, standalone and the helper's fresh connection), and the
last shell closed from a "main" thread leaves the pool's disconnect to another one; `MainThreadWritesTest` calls the
other paths from a "main" thread. Limit: the window-change toggle of the redraw fallback (`cols-1`, then `cols` 80 ms
later) can coalesce into one send under load (no SIGWINCH then; the refresh-client kick is the main path).

**Log lines** (parsed by the metrics extractor, so keep the shape):
`New transport to <host>:<port> role=shell|exec route=lan|tunnel|cf|unknown (<n> in pool)`,
`Awaited in-flight transport (<ms>ms)`, `Transport for <server>: <choice> -> <host> (cf=<bool>) route=...`,
`Exec transport <server> up via TS|CF|DIRECT in <ms>ms route=... (resolve=<ms>ms lease=<ms>ms forwards=<ms>ms total=<ms>ms wall=<ms>ms)`
(the phases and `in` are monotonic (`nanoTime`), so a process frozen by Doze no longer shows up as a 400 s connect;
`wall` is the wall-clock span for diagnosis),
`Exec transport <server> down after <ms>ms via TS|CF|DIRECT[ (network lost)]`,
`Tailscale transport died <ms>ms after connect for <tab> on <server>[ transport=<id>][ transport_age=<ms>ms]` (one line
per tab; `<ms>` is the TAB's age, which the strike rule uses; `<id>` is the hex identity hash of the shared jsch session,
the key of the strike debounce, left out when the tab's transport is unknown; `transport_age` is the transport's own age,
counted from the first tab that connected on it, left out when unknown). Metric M7 (decision V13) counts TRANSPORTS on
both sides: the numerator is the Tailscale transports that died young (by `transport_age` where the line has it, else by
the tab's age: a tab that joined a transport up for an hour and died with it is no young death; the tab lines of one
server and transport id within 30 s are one death, an exec `down ... via TS` line is one, and one lost with the network
is none), the denominator the `New transport ... role=` lines (shell and exec) to a host some
`Transport for <server>: TAILSCALE -> <host>` decision chose, so a server without Tailscale does not dilute it. A link
outage that takes a server's 3 transports is 3 of 3. Lines without an id (older logs) fall back to one wave per server
within 2 s. The numerator counts only deaths of the same log generation as the denominator, i.e. after a
`New transport ... role=` line: a build before that logged `New transport ... (<n> in pool)` without `role=`, so on the
day of an update its deaths had no transports to divide by (2026-11-03 on the phone: 218/18 = 12.1, now 1/18); a day
with no denominator is `n/a`. Known limits: a server pinned to Tailscale logs no decision line, so its transports are not
in the denominator; the transport's age starts at its first tab's connect, not its handshake (the attach is not in it). `tools/relay-metrics` and `TransportResolverDeathLineTest` keep the two sides in step,
`Exec transport <server> reroute probe: direct endpoint offered|still the fallback (<n>/2)`,
`Exec transport <server> rerouted <via> -> <via> in <ms>ms route=...`,
`Exec transport <server> reroute <via> -> <via> failed after <ms>ms, staying on <via>: ...`,
`Transport for <server>: CLOUDFLARE (cooling down|no tailscale host|probe failed|probe still running after <ms>ms)[ [exec]]`,
`Transport for <server>: TAILSCALE -> <host> (cf=false) route=... [late]` (somebody had already gone to Cloudflare; not
counted as a connect), `Transport probe <server> abandoned`,
`Transport probe <server> <host>:<port> attempt <n>/2 ok after <ms>ms|failed after <ms>ms: <reason>`,
`Transport to <host>:<port> role=shell|exec route=... ended after <ms>ms: cause=<reason>` and the tab's
`Connection lost cause=<reason> ...` (see "Why a transport ended"). `route` says which path the
socket really took: `cf` (Cloudflare tunnel), `tunnel` (the socket's local or remote address is in
Tailscale's 100.64.0.0/10 or fd7a:115c:a1e0::/48, or its interface is a tun/tailscale one), `lan`
(anything else, loopback included), `unknown` (the local address could not be read). A Tailscale
endpoint reached over the LAN with the VPN off is `lan`, not `tunnel`.

### Exec transport

`PoolExecTransportManager` (the real `ExecTransportManager`) keeps one `EXEC` transport per
server for as long as the server has a tab (`ensure` / `close`). One supervisor coroutine per
server resolves the endpoint with the tabs' TS/CF/AUTO decision, leases the transport, registers
the server's L/R port forwards on it, publishes `LinkState.Up(via)`, polls it every 5 s (and at
once when a channel failure is reported), and on death logs, bumps `generation`, feeds the
Tailscale strike rule and reconnects after a backoff.

- States: `Up(via)`, `Connecting`, `Down` (dead, retried with backoff), `DownNetwork` (network
  gone), `Closed`.
- `DownNetwork` heals by itself: it retries every 10 s (30 s in the background), at once on
  `onNetworkAvailable`, and on demand when someone `await`s or asks for the `session`.
- `Closed` is never revived by `await`, `session` or the network callbacks; only an explicit
  `ensure` re-opens it. The supervisor writes its states under the entry lock and only while it is the entry's run
  and the entry is not closed (review B-3 F1): a `close()` that lands after its last `closed` check (just before
  `Connecting`, during a connect that then fails, while it lets a dead transport go) stays `Closed`, and a connect that
  fails after the close is no Tailscale strike, not even when an `ensure` has opened a new run in between (only the
  entry's current run strikes, review B-4 K4-5). The same holds at the end of the watch (review B-5 K5-3): a run that
  `close()` and a new `ensure()` ended while it was in non-suspending code (e.g. a forward re-bind) leaves the watch
  without a "down after" line, a generation bump on the new run's transport, a strike, or a stable report
  (`onStable`), and the strike is checked again after the lifetime is read. `onNetworkLost` / `onNetworkAvailable` check `closed` and write under
  the same lock (review B-4 L2), so a `close()` racing the network callback also stays `Closed`.
- Backoff: 0, 1, 2, 4, 8, 16, 30 s in the foreground; twice that, at least 5 s and at most 60 s,
  in the background (`background = true`). A transport that lived 60 s resets it.
- Strikes: only a Tailscale transport that died within 30 s of coming up counts
  (`TransportResolver.noteServerEarlyDeath`, which skips deaths right after a network teardown
  we caused), and a failed connect attempt counts like a tab's failure, except while the network
  is gone (`networkLost`): then every attempt fails and none says anything about Tailscale.
  A Tailscale transport that stays up past the 30 s window clears the strike streak
  (`TransportResolver.noteServerTransportStable`). Cloudflare is the last resort and never strikes.
  The tabs of ONE shared transport report its death one by one within milliseconds; they are one strike, not one
  per tab (`TransportResolver.tsStrikeDebounced`: one strike per transport identity per 1 s; two different
  transports dying together are still two). A strike for a LAN death stays: the strike rule itself is unchanged.
- **AUTO decides at 1.8 s.** At most one probe runs per SERVER (it can take 14.5 s; it belongs to the resolver, so a
  cancelled caller does not stop it, and it never holds up another server). A caller of a server with a Cloudflare proxy
  waits for it at most 1.8 s from the caller's OWN arrival (`DECIDE_AFTER_MS`), then takes Cloudflare; callers wait side
  by side. That give-up is never cached: only the probe's answer is (direct, or probe failed), for 10 s by the monotonic
  clock AND the wall clock (deep sleep; a negative age is expired). A success after somebody gave up is logged `[late]`
  and taken by a connect within those 10 s (later ones probe again); live tabs are not touched.
  - Network change: `clearResolvedCache` (lost) and `onNetworkAvailable` (before the exec transports wake; a probe
    younger than 300 ms and a direct decision stay) discard the probe: socket closed, nothing cached, its waiters START
    OVER with a new probe and 1.8 s, never longer than 3.6 s from arrival (`DECIDE_CAP_MS`). A Tailscale failure
    discards it the same way.
  - Freeze: the wait runs in 200 ms slices; one that takes over 1 s longer means the process stood still, and the 1.8 s
    start over, once per resolve (the gap does not count into the 3.6 s).
  - A server without a Cloudflare proxy waits for the whole probe.
  - Accepted limits: a direct path that is slower than 1.8 s without a freeze (phone log 9.-24. 12.: 4 of 436
    successful probes) goes over Cloudflare for whoever gives up; a wave can then split over both paths (channels are
    counted per transport, so it costs transports only). On a mobile-to-Wi-Fi start the exec transport may already have
    taken Cloudflare before Wi-Fi appeared; it returns by the probe that `onAvailable` starts.
  The exec transport resolves inside `withContext(ResolveForExec)` and does not take a cached decision that
  came from a FAILED probe (the tabs take it for 10 s): it joins the running probe or starts one, and every attempt
  may wait its 1.8 s again. Its reroute probe adds `ResolveFully` and waits for the probe's own answer (it runs
  detached), so a direct path slower than the deadline can still be moved back to.
- **Back from the fallback (F1).** An exec transport that came up on the fallback endpoint (Cloudflare on the phone)
  of a server with a Tailscale/LAN host, not pinned to Cloudflare, looks for the way back from its watch loop: after
  it has lived 60 s, at most one probe (a fresh `resolve` as the exec transport) per 60 s, only in the foreground,
  never within 5 min of the last move or tried move (`ExecTransportPolicy.REROUTE_*`). Two probes IN A ROW that
  offer the direct endpoint move it, make-before-break: lease the new transport, publish it (`generation++`, state
  `Up(newVia)`), move the port forwards, and let the old transport go 5 s later (later while a transfer runs on it). A failed move keeps the old transport
  and is no strike. A new default network is asked about at once ("Coming back sooner"). The probe runs detached, so a death is still noticed while it runs; a gap of more than 30 s
  between two watch passes (a wake from Doze) restarts the schedule, so the wake adds no probe to its reconnect wave.
- A `DownNetwork` nudge (from `session()`/`await()`) is limited to once per 2 s in the foreground
  and once per half retry period in the background, so a poller does not turn the slow
  background pace into a connect every 2 s.
- `generation(serverId)` increases on every death, network loss, close and move back from the fallback.
- Port forwards: while the exec manager owns a server's forwards
  (`ServerTransportPool.setExecForwardsOwned`) a shell session does not register them; the
  manager registers them again after every reconnect. They therefore keep working with zero tabs.
  Known limit: ownership starts at `ensure`, not when the transport is `Up`, so while the exec
  transport is down in a backoff (up to 30 s in the foreground, 60 s in the background) the
  forwards are not available even though the tabs run. Shell sessions do not bind them in the
  meantime on purpose: a forward bound on a shell would collide with the exec transport's bind
  when it comes back, and would die with that shell's transport without anyone rebinding it.
  A move back from the fallback (F1 above) unbinds them on the old transport and binds them on the new one
  right after it is published. They cannot be bound on the new one first: an L port is a listener of this process,
  an R port one of the old sshd process, and a second bind of either fails. The port may also stay taken for a moment
  after the unbind (the old listener under load; for R, jsch sends `cancel-tcpip-forward` with want-reply=0, so the
  old sshd may not have let the port go yet). So each bind of a move is tried up to 5 times, 200 ms apart
  (`ExecTransportPolicy.FORWARD_BIND_TRIES` / `FORWARD_BIND_RETRY_MS`), and a forward still unbound after that (or
  after a reconnect's single try) is bound again on every watch pass (5 s) for as long as the transport lives, so at
  the latest one pass after the old transport is gone. Only a quick refusal is retried: a try that failed after more
  than 1 s (`FORWARD_BIND_QUICK_MS`), or on a transport that is no longer connected, ends the move's tries and leaves
  the forward to the watch. A transport that stalls without a RST makes jsch wait 10 x 1 s for the reply of each R
  request, so 5 tries held the move, and the watch it runs in, for 51 s; a taken port is refused at once. Such a slow
  (or dead-transport) failure also ends the whole pass, in a move, a connect and every watch pass alike (review B-3
  R3-2, OQ1): the forwards not tried yet go to the watch untried, so a stalled transport costs one 10 s wait per pass,
  not one per R forward (a move with 2 R forwards took 20 s). The untried forwards go first on the next pass, so one
  forward that always fails slowly does not keep the watch from the others. Lines:
  `Exec transport <server>: port forward <L|R> <localPort> <-> <host>:<remotePort>[ (try <n>/5)| bound again]`,
  `... port forward <L|R> <localPort> failed|not bound after 5 tries|not bound (try <n>/5 took <ms>ms|try <n>/5, the
  transport is down): <reason>; the watch binds it again` (logged once; the watch's failed re-binds are silent),
  `... <n> more forward(s) left to the watch untried (<why>)` and `... not freed on the old transport: <reason>`.
  Known limit (review B-2, OQ1): an R forward is requested for `localhost`, which sshd (with `GatewayPorts no`) binds on
  127.0.0.1 and ::1 and reports bound when either family succeeds. If a foreign process held one family's port (the old
  sshd frees both in one cancel), the forward would be bound on the other family only: jsch counts it bound, nothing
  retries it, and clients of the held family are refused until the transport ends. It is not bound on `127.0.0.1`
  explicitly, because that would drop the ::1 listener that `localhost` clients may try first.

### Coming back sooner

- **A new connection takes no input before the old one's surely ended.** Both type into the same tmux session, so a late "1" or
  Enter of the old one could confirm another dialog. `SshManager.connect` gets what it types into (`into`: tab and tmux session;
  either one names it) and, once its channel is open and before anything is written to it, waits in
  `ServerTransportPool.awaitOldInput` until every closed shell of the same target is over. Over means:
  - sshd closed the channel. It does so only once the pty took all input that came before our CLOSE. JSch's `Channel.disconnect`
    forgets the channel before the answer comes, so shells are `com.jcraft.jsch.WatchedShell`: it sends the CLOSE, is read on
    until sshd answers and tells sshd's CLOSE from the end of its own session;
  - or the transport's socket is closed. All our sockets have `SO_LINGER 0` (`TransportWriteGuard`, the WebSocket of
    `CloudflareProxy`): closed, they drop what was not sent, where the kernel would go on delivering it for minutes.
    **Over Cloudflare or another tunnel (Tailscale) this is not certain:** what the tunnel has taken over it may still deliver
    after the new connection's input, a single key too. Only sshd's CLOSE is certain there.
  An end not confirmed 5 s after the close (`OLD_INPUT_WAIT_MS`, counted from the close, not from the new connection) costs the
  whole transport: its socket is closed, and the tabs that ride it reconnect (their input stood in the same socket). When not
  even that can be done the connect fails. Meanwhile the tab is not ACTIVE: it shows "Reconnecting", what is typed is refused with
  "Not connected — not sent", nothing is kept for later. ET, mosh and a terminal over crd wait at the same place
  (`SessionOrchestrator.awaitOldInput`). The closed shells are kept per process, not per pool: a recreated Android activity builds a
  new orchestrator with pools of its own, and `shutdown()` announces the replaced one's shells (`announceEnd`) before it lets their
  last input land. The 5 s count from that announcement, so a big paste over a slow link has 5 s to land instead of 10 s when the
  new activity opens the same session again; counted from the close itself, the new shell would wait up to 15 s.
  An old shell belongs to the machine, not to the server entry: one saved twice (its LAN address and its tunnel) is
  known by its host key (`Machine`), or by the address when the two entries saved keys of different types. Another machine with a
  session of the same name does not wait. An ordinary reconnect takes no longer for it: the old shell's end is confirmed while the new channel opens.
- **What goes in another way is refused while an old shell may still type** (`ConnectionRegistry.oldInputPending`): a chat message
  or Escape over crd, a checked reply (notification, watch, Velín, Jarvis) and a step of the dialog card. All of them work without
  the tab's terminal, so nothing else holds them back. It is one look, no wait: nothing is sent, put off or sent another way, a
  message stays in the strip as "Nedošlo", from where it can go back into the field. An end not confirmed after 5 s is closed by that
  look too, so the next try passes. A shell counts as old from its loss (a write given up, a full input queue), not only from its
  `disconnect()`, which for a tab parked in the background comes with the return. The 5 s run from the loss too, for sshd is asked
  to close the shell right then; by themselves they cost nobody anything. Only a new connection to that very session, or an answer
  or message for it, closes the transport over an unconfirmed end, and its neighbours with it. That the card and "Ano"
  compare the screen in the same step as the key is not enough: it proves which dialog this key goes to, while the old input
  comes behind it, into the next one. A text reply does not compare the screen at all.
- **Input sent over crd is old input too** (`crp/input/InputFence`). A key or a message whose answer has not come may still be written by the
  daemon, whatever ended the terminal: a lost connection, `crd-term` or crd switched off, too many losses, the tab itself.
  So `awaitOldInput` of a terminal in the same session waits for it as well: a key's 5 s to `exp` and `KEY_WRITE_MS` for the
  writing, a message's 10 s (Escape 4 s) and `IN_WRITE_MS`. An answer (applied or refused) ends the wait at once, and without
  unanswered input there is none. Only the time makes it sure: a new connection ends the old one of the same name in the daemon,
  but not of another name, and a write that has begun is not taken back. The mouse and the emulator's replies count as well; a terminal
  that has ended goes on taking the answers to its input for that long.
  - **What goes another way than the terminal** (a notification, the watch, the dialog card, a chat message) does not wait, it is refused
    (`ConnectionRegistry.oldInputPending`, `InputFence.overdue`): while input has no answer though its connection has ended, or for 1 s
    already (`ANSWER_MS`). Input whose connection has ended stops counting with the next connection of the same name: the daemon has
    ended the old one then and drops what it held. Right behind a key it goes through.
  - **Known limits:** input that has hung for less than 1 s is overtaken (without that second every answer right behind a key would be
    refused), and so is a write the daemon had begun when the new connection came. A new terminal waits for both all the same.
  - **Who waits:** a terminal over SSH, ET, mosh and one over crd, only for what was sent before the wait began. Over SSH the wait holds one
    of the server's three connect permits (`SshManager.connect`); the other tabs have two. At most 11 s for a key, 20 s for a message.
  - **The strip says so** (`OldInputWaits`, `ui/ConnectionBanner`). A terminal that has waited in `awaitOldInput` for 1 s shows "Waiting for earlier
    input to expire…" over the tab instead of "Connecting…" or "Reconnecting…", a first connect too, which has no strip otherwise. No time is
    named, for it depends on the input. The text goes with the wait, however that ends. The waits are the process's, one per tab and call, so two
    tabs of a session and two servers do not mix; a wait that begins during another of the same tab goes on with its time. Limits: only the active tab has the strip; a tab queued for a connect permit behind a waiting one
    says "Connecting…"; the wait of a connection to crd under another device name (`CrpConnection.awaitOldInput`) is not shown.
  - **Which session:** by the server entry and by the name or the tab, so a renamed session is still known. Limit: two entries of the same
    server are two servers here.
  - **Clocks.** The time is the monotonic one. It may stand still in deep sleep, so after waking the rest of the wait is still to come: longer,
    never too short. Limit: the daemon accepts a key for 5 s from its arrival, by the time the app believes the daemon has. A frame the
    network held for longer than the wait is refused as expired, but not when the device's clock had jumped before the key was sent.
- **A tab closed while it connects keeps nothing.** `disconnect()` may come before the pool has a lease to give back; the connect
  gives it back itself once the handshake ends (`SshManager.giveUp`), also when its caller was cancelled.
- **Closing a tab never waits for a dead link.** A tab's CLOSE is a packet, and it waits behind a write stuck in the socket.
  `SshManager.disconnect` waits 1 s for it to go out (`CLOSE_WAIT_MS`; not at all when another tab of the transport already waits),
  then leaves the closing to the background and tells the pool (`ServerTransportPool.abandon`):
  - other tabs still ride the transport: it stays, and the closed one keeps its slot until sshd confirmed its close. Nobody
    new is leased onto it meanwhile. It is closed on the write watchdog's verdict, which the closed tab's own stuck write still
    gives, so a quiet sibling learns of the dead link: "dead" (silence, see "One input queue"), or a piece still not written after
    60 s although the server is heard, for nothing else would end the closed shell; or when a new connection to the closed tab's
    session needs it (above);
  - only such tabs are left: the pool forgets the transport and closes its socket at once.
  A transport of the tab's own (no pool) loses its socket the same way. The next connection of the same `SshManager` shares nothing
  with the one still closing (end flag, write lock, lease, session), and nothing the closed one still reads is shown or answered.
- **The last tab's last input still lands.** A CLOSE that went out is not yet an input that arrived, and closing the socket would
  drop it. So a transport whose last tab was closed stays until sshd confirmed the close, at most 30 s (`LANDING_MS`), out of the pool.
- **No `disconnect()` under the pool's lock.** Under it a transport is only taken off the list; the disconnect runs in the
  background, and after 300 ms (`CUT_WAIT_MS`) its socket is closed (`LinkPulse.abort`): a dead link nobody reported yet still looks
  usable, and a `disconnect()` waits behind a write stuck in it (an upload on the exec transport), once for over 90 s. Transports
  known to be dead, and all of them in `teardownAll`, lose their socket first. Over Cloudflare `abort` cancels the WebSocket.
- **A new exec transport ends the CRP backoff** (`CrpTransport.awaitReplaced`): another transport than the one of the last attempt
  runs now (a look, no lease). One attempt per transport: the next failure on the same
  one waits the whole backoff. Not cut: the waits the daemon asked for (`busy`, `shutdown`, `superseded`), `proto`, `stale`,
  `gap`, `daemon-down`, and the cap of 6 attempts in 10 min, which also keeps a relay that kills its transport from looping.
- **A new default network while the exec transport is on the fallback** (`onNetworkAvailable`): one probe at once, whatever the
  60 s dwell, the pace and the 5 min cooldown say, and one good answer moves it (make-before-break as in F1). It takes no decision
  made before the network came. A burst of `onAvailable` makes one move, and within 30 s of a move the next edge waits
  (`REROUTE_EDGE_SPACING_MS`: a Wi-Fi that flaps); in the background the probe waits for the foreground; an edge seen on the direct
  path is forgotten. A bad answer counts as the periodic probe of its minute. Every move lets a transfer on the old transport (stdin
  pump, SFTP: `TransportBusy`) finish, at most 10 min (`REROUTE_TRANSFER_MS`); closing the server ends that transport too.
- Known limits:
  - what has already left for a tunnel (cloudflared, Tailscale) or is on its way in the network cannot be taken back. A closed
    socket's reset goes the same way behind it, so on a direct path it normally arrives before the new connection is through;
  - two entries of one machine that saved host keys of different types and reach it at different addresses are not known to be one;
    two machines with the same host key (a clone) count as one, and at worst wait for each other;
  - a restart of Claude, an account switch and the confirmation of "This session belongs to another account" after it (`OwnerDialog`)
    do not ask about old input;
  - an end is unconfirmed also when all input had landed before the link died: then up to 5 s of refusals for nothing. `endInput` is no
    proof of the contrary: it goes by a time measured for sshd to pass the input on, not by sshd's word;
  - an old shell is known by its tab or its session's name: a session renamed and then opened in another tab is not recognised;
  - only shells and crd's connections (below) are watched, not an ET client's input that is already in its forwarded port;
  - input still in the socket when its transport is closed is lost, that of the sibling tabs too;
  - the write watchdog of a closed tab ends after 60 s with the server heard: where the closed tab wrote nothing, a link that dies
    is noticed by the keepalive or by the next tab that types;
  - a stuck write that is no tab input (an upload on a tab's transport) has no watchdog, so with a quiet sibling left the transport
    stays until that one types;
  - a command without stdin that runs longer than 5 s on the old exec transport is still cut by a move, and so is the CRP connection,
    which then reconnects at once.

### Why a transport ended

Log only; nothing behaves differently. Every pooled jsch session gets a `TransportEnd` as its jsch `Logger`: jsch
reports why its main loop stopped (`Caught an exception, leaving main loop due to <message>`, the message only) to
nobody but a logger, and `TransportEnd` keeps that message. When WE close a transport (`teardownAll` on a network
change, a drained or idle transport, a write-timeout zombie pruned after `reportDead`, a handshake nobody waits for any
more) the cause is ours, `local: <why>`, and the first word wins. Lines:
`Transport to <host>:<port> role=... route=... ended after <ms>ms: cause=<reason>` (pool), and the tab's
`Connection lost cause=<reason>` (`SshManager` read loop): `cause=local: <why>` for our own close,
`cause=transport: <jsch's reason> (channel: <end>)` when the transport ended under the tab, else the channel's own end
(`EOF`, `<Exception>: <message>`, `channel closed`) with `transport=up|down exitStatus=<n>`. This is what tells the
`channel is not opened` failures with `exitStatus=-1` (a dead transport) apart by cause.

### Which transport is the terminal (B7)

`ConnectionRegistry.terminal(sessionId)` is the one place that knows the order: a live ET client, a live mosh client, the
tab's own live SSH shell; an ET carrier shell is never one. It returns a `TerminalLink` (text, bytes, resize), asked for at
every use and never kept. Input, resize, `hasLiveTransport` and the silence watch go through it; where they differ on
purpose (a registered but dead ET client is no live tab, a carrier's output still counts for the silence watch) the caller
says so, and `TerminalRouteOrderTest` pins every combination. The output side is `SessionOrchestrator.terminalEmitter`: one
per SSH connect, kept across `autoReconnect`.

### A tab without a shell (B7)

A tab whose terminal goes over crd has no `SshManager`: `ConnectionRegistry.ssh(id)` is null for its whole life, and that is
neither an error nor "not connected". What the app does for such a tab beside typing goes over the server's exec transport
(crd implies `comm_exec`): git status, the slash commands, the status line, the transcript and its uuid probe, scroll, upload, download, file
checks, CLAUDE.md. `ssh(id)` in those services is only the way of a server without exec routing. Two rules:

- "Is this tab connected" is never `containsSsh(id)` alone; the server's latency also goes to a tab with a `terminal(id)`.
- Early-death strikes and the `TS pre-attach RTT` (`TransportResolver.recordConnectSuccess`) are about a tab's own
  transport. A crd terminal rides the exec transport, whose deaths and stable runs are reported by its manager
  (`noteServerEarlyDeath`, `noteServerTransportStable`), so its attach reports none.

A download on a server with `crd-term` keeps 4 SFTP reads (128 KB) under way instead of JSch's 16 (512 KB), because a key's
answer waits behind them on the same transport. Measured with JSch 0.2.21 and a local sshd behind a rate-limited proxy, echo of
one byte beside a download, reads 16 / 4 / 2: at 250 KB/s and 80 ms RTT p50 2.2 / 0.5 / 0.2 s at the same speed; at 1 MB/s and
50 ms 507 / 114 / 66 ms, the download 925 / 924 / 730 KB/s; at 5 MB/s and 50 ms 147–280 / 58–67 / 53–57 ms, 1.6–2.3 / 1.5–1.6 /
0.85–0.9 MB/s. Not measured over Cloudflare.

`TabWithoutShellTest` runs each of these with no `SshManager`.

### Channel meter (B7)

Every SSH session channel the server confirmed writes one line, tag `SshChannel`:
`opened exec|shell|sftp why=<reason> at=<Class.function:line> host=<host>[ late]`. `why` is the tag of a tagged exec, else
its kind (`exec-short`, `exec-poll`, ...) or the site's fixed word; `at` is read off the stack where the call was made. The
command never gets in: a `why` that is not a plain word is written as `?`. `late` = confirmed after its caller had given up.
A refused or unanswered open writes nothing here (see `ChannelBudget`, `ChannelOpen`). The log shipper's own channels get no
line, or each line would cause the next flush; they are counted into the next one (`(and N by logship)`). Not covered:
channels inside a port forward and the ssh of the desktop's `mosh` client. A new channel site uses `ChannelMeter.connect`
or `ChannelOpen.connect(ch, ms, ChannelUse("..."))`; `ChannelMeterSitesTest` fails otherwise, also on `ch?.connect` and on a
`connect` inside `apply`/`run`/`also`/`let`/`with` of a channel.

### Channel budget

`GatedExecChannels` (the real `ExecChannels`) enforces the per-server budget so the exec
transport never reaches the sshd's `MaxSessions` (default 10): SHORT 6 permits (SFTP shares
them), LONG 2, 8 channels in total. Permits belong to a transport generation: when the transport
dies the old permits are void and waiters re-evaluate against the new transport. Waiting longer
than `acquireTimeoutMs` is `GATE_TIMEOUT`. **Priority class (C1):** a periodic poll (transcript tick, status poll,
and the redraw kick's refresh-client) asks for `ExecKind.POLL`: a SHORT permit taken only while more than 2 are free
(pending opens count, `Limits.interactiveReserve`), never waited for; without one — or while the exec transport is
`Connecting` (the tick does not go onto the shell transports then), or when what is left is below the route's floor
of an open — the tick is skipped quietly, no error line, no backoff, and counted into one line per server and minute
(`ExecChannel: poll skipped (no poll permit) server=… transcript=N status=M probe=K in 60s`, `PollSkipLog`); a
skipped transcript tick leaves the view's status as it was. The refresh-client kick has 2.5 s, so after the permit more
than Cloudflare's floor of 1.5 s is left. Heavy transfers (below) and file downloads leave the reserve alone too, but
wait for their permit. Everything else stays SHORT and may use the reserve: attach, the tmux probe
that decides launch/attach and what an ended attach means (`probeTmuxSession`), the Connect screen's listing, launch
and cleanup, a reply (`ClaudeControlService`), `pollNow` of the Stop path, the restore-service install, the manifest
push and the `sessions.json` sync. LONG (watcher, streamd) is unchanged.
With no exec transport, SHORT/SFTP fail with `NOT_UP`
after a short wait (the caller falls back to its tab session); LONG waits 3 s and then opens on a
live shell transport under its own limit of 2, so the notify watcher and the transcript daemon do
not go dark while the exec transport reconnects. A fallback stream is counted against the shell
transport it borrowed (`reserveChannel`, so a shell lease cannot fill the transport behind its
back) and is ended with EOF when the exec transport comes `Up` again, so its owner reopens it
there. With the exec transport in `Down` or `Closed` a SHORT call answers `NOT_UP` at once instead
of waiting; only `Connecting` is waited for (by a SHORT call; a POLL skips its tick).

**Channel opens and the health of the exec transport (dávka C, C1).** JSch 0.2.21 gives up an OPEN whose
confirmation is late without sending CLOSE (`Channel.connect` sets `connected=false` before `disconnect()`) and drops
the late confirmation, so sshd kept that session for the life of the transport (P-1: 11 stalls of 6 s, then 3 of 3
channels refused). `ChannelOpen.connect(ch, budgetMs)` is now the one way the exec layer (`PooledRemoteExec`,
`execReadWithWatchdog`), the transcript and status polls and the tmux probes open a channel:
- below the route's floor no OPEN is sent at all: `TIMEOUT` (`cf` 1 500 ms, `lan` 300 ms). The floor is checked
  against what is LEFT of the caller's bound after its wait for a permit, so a caller's bound must cover the floor plus
  that wait plus the read: the probe that decides launch/attach (`probeTmuxSession` by server) has Cloudflare's floor
  + 2 s (`probeBudgetMs`, dávka D5; its fixed 2 s left 1.4 s after a 0.6 s permit wait in the phone's first sweep after
  a start — 28 fail-open probes in one second, v1.0.563);
- the open runs detached: the caller waits its budget, the open goes on up to 20 s (`cf`) / 10 s (`lan`), or the
  caller's budget if longer. An open the caller gave up on runs `true` instead of its command (the swap can lose a
  race with an answer arriving in that very instant) and is closed with CLOSE once confirmed — no orphan. Its slot
  stays taken in the gate (`GatedExecChannels.pendingOpens`) until it resolves; `ChannelOpen.disconnect` leaves such a
  channel to its open;
- the transport is reported dead (`ChannelOpen.Watch`, registered by the exec transport manager only) after 3 opens
  IN A ROW unanswered within a full budget (waited >= 5 s, `exitStatus = -1`; each started after the transport last
  answered and after the previous counted open was given up — opens in flight together during one pause count once),
  or one open unanswered until its dead limit, or 2 refusals (exit status 1/2: sshd refuses a session it cannot open
  — `MaxSessions` — with 2, CONNECT_FAILED, probe P1, and 1 is ADMINISTRATIVELY_PROHIBITED; 3/4, an unknown channel type
  and resource shortage, are not what sshd sends for a session, so the rule and `full` leave them out — kolo 2, RT-8)
  while the session channels JSch has on
  the transport (pending opens included, port forwards not) stay below sshd's `MaxSessions` (assumed 10; unreadable =
  no claim): orphans we do not know of — unless the channels we closed ourselves explain it (dávka F, H17/A-EK2/A-EK3):
  a refusal is evidence of orphans only while `sessionChannels + suspects < MaxSessions`. A suspect is a channel sshd
  confirmed (what `ChannelOpen.connect` saw; for a channel a block opened itself, JSch's flags) that we close, or count
  as settled, before sshd closed it — for any channel, without its exit status (`exitStatus < 0`; a refused open has
  sshd's reason code there — JSch writes whatever code sshd sent, RFC 4254 defines 1–4 — so it is none): the watchdog
  over a running command, an exec whose reap outlasts `closeWaitMs`, the settle cap of a stuck closer, a block that
  closed its channel with a bare `disconnect()` before
  `use` called `ChannelOpen.disconnect`. Judged once per channel, from values our own close does not change; kept as
  time stamps per transport apart from the lingering channels (so no release is deferred by them) for
  `Tuning.suspectMs` (30 s, the spacing of the health swaps: no swap would come sooner anyway). A refusal they explain
  logs `channel refused on <route> (exitStatus=N), not counted: K channel(s) we closed may still run on the server (M
  since the last line)`, at most one line a minute. A sum, not "any suspect": one suspect beside real orphans explains
  one session, not the refusals, and the swap comes as before (`ChannelBudgetIntegrationTest.f5d`). The rule exists on
  the exec transport only (`Watch` and `Slots` are registered there); a shell transport is never replaced for orphans.
  Not counted: probes with a small budget, an interrupted wait, `channel request: timeout` (the OPEN was answered),
  refusals at the limit. A confirmed open (also a late one) resets the count. The
  refusal line is aggregated (the first ones, then one per minute). Limit (kolo 3, review LOW): on the exec transport
  the gate lets at most 8 channels open, against the assumed `MaxSessions` 10, so the refusal rule practically always
  has "room left": a server with `MaxSessions` below 9 refuses legitimately and two such refusals replace the transport
  (at most once per spacing, 30 s; a confirmed open between replacements keeps the spacing at 30 s). The dev box has 30;
- the manager then marks the transport unusable in the pool (`reportDead`); its watch logs `down`, releases it (the
  last lessee disconnects it) and leases a new one — never the same (`!==`). Between two such replacements at least
  30 s (`HEALTH_SWAP_SPACING_MS`), whatever the backoff says, doubling up to 300 s while a replacement brought no
  confirmed open before the next (`nextHealthSwapSpacingMs`); a refused one is logged once per spacing (`not replaced,
  the last replacement was …`). For 60 s after it the shells keep the cap of 8 (`keepsShellCap`, H7), so a reconnect
  wave in that window does not open a transport per 3 tabs.
Measured (`ChannelHealthIntegrationTest`, loopback sshd, LAN route, 4 pollers with 5 s open budgets): a black hole on
the exec transport (data stop, socket open) is `down` after ~10.1 s — the open's dead limit on a LAN route — and one
pause of 6 s that the pollers wait out together replaces nothing. Expected in production, not measured: LAN ~10 s;
Cloudflare ~15 s (3 counted opens in a row of the 5 s exec budget; the transcript's 10 s and the status' 8 s opens
count too) or at the latest the open's 20 s dead limit; with no channel traffic at all only the keepalive notices it,
interval x 3 (~30 s at 10 s). Limits: a pending open on a SHELL transport (a fallback channel) holds no slot in the
pool's count (bounded by its 10 s / 20 s); and the half-dead detection exists for the exec transport only (a tab's
shell transport relies on the keepalive).

**When a counted slot comes back (dávka E, H1).** sshd counts a channel's session against `MaxSessions` until it has
REAPED the command (`session_close_by_channel`: "has child … delay detach"), not until our CLOSE arrives; JSch forgets
the channel at our `disconnect()`. A slot given back at our CLOSE could therefore be handed to the next open while sshd
still held the old session: on a loaded box (slow reaping) the open was refused. Reproduced with the fixture's
`SshdFixture.start(reapDelayMs = 400)` (each exec closes its output when the command ends and exits 400 ms later): on
1bdcbd5 `ChannelBudgetIntegrationTest.n3r` (exec transport down, 12 tabs on 8 + 4) was refused 4-16 channels (9 runs of
the author, the critic and the test review, every one red), and `n6` (exec transport up, five waves of six one-offs
through `withSession`) 2-10 — the refusal rule took those for orphans (JSch had forgotten the channels, so "room
left") and replaced the exec transport. The same race explains the GHA failure of `n3` without the delay (sshd held 2
sessions whose slots the client had freed). Now:
- `ChannelOpen.disconnect` leaves an exec whose output ended (`isEOF`) and that sshd has not closed yet to sshd's own
  CLOSE, which sshd sends after the exit status, i.e. after the reap (our own CLOSE first would make sshd answer at once,
  child alive or not, so JSch's `isClosed()` alone proves nothing). A closer on IO waits for it (polled every 10 ms;
  JSch answers sshd's CLOSE itself and forgets the channel) at most `Tuning.closeWaitMs` (3 s), then closes the channel
  itself (`exec channel closed by us after Nms without sshd's CLOSE`, at most one line a minute). No write on the
  caller's thread. Any other channel (its command still runs: a watchdog, a reader that stopped early, an SFTP channel)
  is closed at once as before. A channel sshd never answered lingers not at all; one sshd REFUSED lingers the grace
  (JSch marks a refused open closed, so it looks like a channel that was open; harmless).
- Every channel of a transport lingers from that `disconnect` until it settled (sshd's CLOSE, or ours) plus
  `Tuning.settleGraceMs` (200 ms: sshd frees the session in its next loop, and over Cloudflare our CLOSE and the next
  OPEN can arrive in one read). A linger that never settles (its closer stuck in a write to a full socket) counts as
  settled `closeWaitMs` after it began, with one log line, so it cannot slow its transport down for good. The late
  confirmation of an open its caller gave up on (it ran the no-op `true`) is left to sshd's own CLOSE like an exec whose
  output ended (N2-4), and the slot the gate held for it comes back after it — also when the open ended in the instant
  between the gate's hold and the hand-over of the slot (`Open.abandon`). The map of lingering channels holds a channel only weakly and drops a transport's
  entry once nothing lingers there, so no transport is kept alive by it; the channel budget the gate registers for an
  exec transport (`ChannelOpen.slots`) holds its transport weakly too (both kept every transport ever used alive
  before, review A-EK1).
- A counted slot comes back through `ChannelOpen.afterSettled(session)`: at once when nothing lingers on the transport,
  else once every channel lingering THERE AT THAT MOMENT (its siblings too) has settled and the grace passed — on IO,
  never waited for by the caller, at the latest `settleBoundMs()` = closeWait + grace + 1 s after. A failure inside the
  closer is logged (`closer failed: …`) and ends nothing else; the release runs in a `finally`. Two places give a slot
  back and both go through it: `ServerTransportPool.releaseChannel` (every counted channel of a tab transport: the
  `TabChannel` tokens of the pollers, `withTabChannel`/`withTransferChannel`, `onServerTabChannel`, the fallbacks of
  `execRun`/`execRead`/`useChannel`/`withSession`, the bootstrap, the LONG fallback stream) and the exec-transport
  permits of `GatedExecChannels` (`release`; a fallback permit's local count comes back at once, the pool waits for
  its own).
- **Who waits for a settling slot, who skips (N-EK1, round 2; N2-1..N2-3, round 3).** The pool counts the slots given
  back whose release still waits (`settling`). A one-off of the user or the app that falls back to a tab transport while
  the exec transport is down or switched off and finds no room ONLY because of such slots waits for them: `execRun`,
  `execRead`, `useChannel` (the SFTP stat, a transfer: upload, SFTP download), the bootstrap's `execOnTab`,
  `onServerTabChannel` (the notify watcher, the accounts screen) — e.g. close facts, restore, launch, a reply, the usage
  page's refresh, the tmux probes that decide launch/attach (`probeTmuxSession`, `probeTranscriptExists`: one per
  reconnect, never in an interval, and fail-open, so not a turn that may be skipped). The wait
  (`ServerTransportPool.awaitSettlingRoomAndClaim`) suspends, never blocks a thread, and TAKES the slot under the same
  lock that sees it free, so a poll cannot take it in between; when a poll or another one-off was first it waits again,
  for any slot given back, until its deadline. The deadline is the caller's own budget: what is left of `totalMs` minus
  the floor of an open on the route of the transport it waits on (Cloudflare 1.5 s, LAN 0.3 s: N3-1, round 4; the
  command then runs with the rest) for `execRun`/`execRead`/`execOnTab`, the
  acquire timeout for `useChannel`, and `settleBoundMs()` (4.2 s) only for `onServerTabChannel`, which has none. It
  starts only when the settling slots would make room: with nothing settling (the slot held by a channel still running,
  8 shells and a LONG channel, a transfer that never fits) "no room" comes at once, as on 1bdcbd5. A periodic caller
  skips its turn and never waits: `ExecKind.POLL` (transcript tick, status, refresh-client), `periodic = true` on
  `execRead`/`execRun` (`ServerHealthService` ping, `UsageService` rate-limit polls, `GitStatusService`),
  the Jarvis switch polls (`jarvisRun(periodic = true)`: F5d's `switch-request.json` on the device with Jarvis' tab,
  F5f's `session-switch/` read — one exec per server this device has a tab on, every 30 s / 4 min in the background,
  and once before each manifest push, `SessionSwitchAgent` — and its process probe of a session another device moved
  (`SessionSwitch.probeCommand`, at most 3 answered per result, 1 min then 2 min apart; a skipped one is no try and
  runs next tick, settled 30 min after the first at the latest; never `AccountService`'s SHORT read
  with its fresh-handshake fallback; also once after an unknown switch); its claim, give-back and result are one-off
  SHORT execs; a periodic Jarvis read that fails is logged once per server per 10 min),
  the tab pollers' `reserveTabChannel`/`withTabChannel`, `withSession`'s pooled fallback (`ConnectionRegistry.run`), and
  the reconcile loop's round (`ExecServerReconciler` passes `periodic` to its `run`: true for the loop, false for the
  rounds asked for — `checkClosed`, `checkUuid`, `capability`; dávka F, N3-2). `periodic` means only that the fallback
  does not wait for a settling slot: over the exec transport the round still runs as `SHORT` and waits for a permit
  like any one-off. A skipped loop round stores nothing and logs `reconcile round skipped (no transport, or none with
  room) server=<id> n=<k>` (the first at once, then one line a minute; `run`'s null does not tell the two apart).
  When several tab transports of the server have slots that would make room, the one-off waits on the transport that
  leaves it the longest wait — its budget minus the floor
  of that transport's route, each transport once (dávka F, N4-1: the first in tab order was a Cloudflare transport whose
  1.5 s floor ate a 1.5 s budget while a LAN transport could still have been waited for). It prefers the lower floor
  whichever slot settles first; with the budgets callers really have (>= 3 s) that changes only which transport it
  waits on, never the result; waiting on all candidates at once is not done. On the exec transport a SHORT caller of the gate waits for a
  permit (up to its acquire timeout) as it always did, a POLL skips. (Without the wait, two `ExecWiringIntegrationTest`
  cases failed: a second one-off right after a first on a packed transport got "no room"; `ChannelBudgetIntegrationTest.n7`:
  six one-offs at once behind a settling slot on 8 packed shells with the polls running all ran, one after another,
  0.6-3.7 s, refused 0.)
- The price, measured on the loopback fixture: a counted slot is held ~the grace longer than its channel (plus the
  reap when it lags). With 8 packed shells and the one reserve slot the transcript polls of `n3` in 12 s were 38-48
  with the fix, without the delay and with it (≈ 10 runs of the author and the test review); one run of 1bdcbd5 polled
  67 times, then with the refusals above.
- Limits: a channel closed while its command still runs (a watchdog firing on a stuck tmux, a `tail -f`) gets only the
  grace — sshd keeps its session until the command dies, and nothing tells us when; so does a reap slower than
  `closeWaitMs` (probe: 3.8 s). What is left of that since dávka F: a one-off that opens in that window may be REFUSED
  (one retry after 200 ms, `PooledRemoteExec`), and shell transports degrade to fewer polls. The exec transport is no
  longer replaced for it: those channels are suspects, and their refusals are not counted as orphans
  (`ChannelBudgetIntegrationTest.f5a`: reap 3.8 s, refused 4, no swap; `f5b`: `sleep 20` under a 1.5 s watchdog, refused
  6, no swap; on e5351d8 both swapped). The price: real orphans that coincide with enough suspects to explain the
  refusals stay hidden for at most `suspectMs` (30 s) after the last suspect (`f5e`); with `MaxSessions` 30 (the dev box)
  the sum is still taken against the assumed 10, so up to 20 orphans beside 10 suspects go unseen for that window; the
  window counts awake time only (`System.nanoTime`, an Android in deep sleep stops it). Falsely suspect, both (kolo 2,
  RA-6; the same in `ChannelOpen`'s class doc): an exec whose command sshd ended with a signal (`exit-signal`, no exit
  status) even when sshd closed it itself, and every SFTP channel we close (a subsystem has no exit status) — on the
  exec transport each transfer adds a suspect for 30 s. Harmless under the sum: they hide at most as many orphans as
  there are false suspects, for that window. Signalling the command (`sendSignal("KILL")`) is not
  done (it changes what a watchdog does). The grace itself is not observable on the loopback fixture (sshd's next loop always comes before our next OPEN there;
  only `ChannelSettleTest` holds it), and it was not measured over Cloudflare. A slot given back by `afterSettled` waits
  for every channel lingering on the transport at that moment, never less than its own (bounded as above).
  Channels closed with a bare `disconnect()` instead of `ChannelOpen.disconnect` linger not at all (one closed that way
  inside `use`, whose `finally` then calls `ChannelOpen.disconnect`, is still a suspect by its exit status, see the
  orphan rule above). Counted ones (their
  slot comes back too early under slow reaping): `SessionPersistenceService:1586,1628,1689,1824` (session-id tick,
  install, push), `RemoteOpsService:70,119,266,281,384,395` (scroll, the session/folder check, SFTP download and stat),
  `NotificationService:688,778` (Stop hook, the watcher's tail). Streams ended on purpose, whose `use` then lingers
  them the grace: `NotificationService:897,1268`, `TranscriptService:597` (watchdogs and teardown). Not counted
  (the reserve covers them): `TmuxManager:115,226` (the second one is the shared `execCommand`: the legacy
  `which tmux`, list, kill, rename, `ls`, `mkdir` with exec routing off),
  `SessionOrchestrator:1052`, `FolderBrowser:31`,
  `CommandFetcher:35`, `ClaudeHistoryScanner.exec`, `LogShipper:132`, `SshKeyManager:153`, `SshManager:325,385` (the
  shell and its probe), `MoshManager:47`, `App.kt:1459,1778,1796`; on purpose:
  `RemoteExec.kt` `endWhenExecIsUp` (ends a stream). An open that runs detached on a SHELL transport still holds no
  slot (see the limits of the health rule above).

`PooledRemoteExec.run` runs one command on a gated channel, bounded by a wall-clock watchdog that
is independent of the caller. The bound `totalMs` is an absolute deadline: waiting for a permit
and for the transport spends it (`acquireTimeoutMs = min(5 s, what is left)`). It never returns a partial result: if the transport died before the
command reported an exit status the call is `ExecUnavailable(IO)`; `channel is not opened.` with
exit status 1 or 2 is retried once inside the same bound before it surfaces as `REFUSED`; the
connect never waits longer than what is left of the bound; paced stdin stops once the remote side
has closed.

### Heavy transfers

An upload, a picture read out of a transcript and a page of its history go through `withHeavyTransfer(serverId)`
(`HeavyTransfers.kt`): at most two per server at once, the next one waits its turn and the screen says so. Inside it the
coroutine context carries `KeepsReserve`, and `GatedExecChannels` gives such work a SHORT permit only while more than
`interactiveReserve` (2) are free, as it does a poll; unlike a poll it waits for one. File downloads keep the reserve too
but are not counted among the two. A time limit belongs inside the block, and blocks must not be nested. On the tab
fallback only the tab budget's one reserve slot applies. `execHeavy` is the read used inside `withHeavyTransfer` (tool
pictures, history): untagged, so never over CRP, and tried again within its time while only a permit or room is missing.

### Transcript polls

A pushed batch the stream had to drop (a gap, a backlog not loaded yet, the sink's 5 s bound) asks for one poll soon
(`TranscriptStream.requestPoll`, at most one a second) instead of waiting for the 60 s safety poll. A tick that read
nothing (no permit, no room, no link) comes again after 1.5 s; in the background the retries thin out to 30 s. A session
with nothing to show polls every 1.5 s only while it is the watched tab in the foreground, otherwise at the usual
15 s / 30 s.

## Communication redesign: flags and seams

Experimental groups of the communication redesign. `comm_pool` acts on the
transport pool (previous section). The exec layer (exec transport manager, channel gate,
bootstrap, reconcile, hook sink) is wired by the orchestrator in one step, see "Wiring in
the orchestrator" below: with `comm_exec` on for a server everything that is not a tab's
terminal runs on that server's exec transport, with it off every lookup behaves as before.
Settings -> *Connection (experimental)* edits the flags (each label says what the switch
does; every switch shows when an implication turned its group off). `CommFlags.deviceDefaults`
(`StateFlow<Effective>`) is published by the Android `Application`, desktop `Main`
and Settings on every change; code that acts for one server uses
`CommFlags.effectiveFor(serverId)` / `effectiveFlow(serverId)`, never
`deviceDefaults`.

| Flag | Covers | Default |
|------|--------|---------|
| `comm_pool` | pool shell/exec role split, single-flight leases, spill on a refused channel, exec transport manager | on |
| `comm_exec` | exec routing, per-server reconcile, bootstrap, exec channel gate | on |
| `comm_hooks` | background state from hooks | on |
| `comm_lazy` | lazy attach | **off** |
| `comm_fg_deadlink` | fast foreground dead-link detection | **off** |
| `comm_warm_tabs` | warm tab count, clamped to 5-8 (a clamp is logged) | 6 |
| `comm_bg_park_grace_s` | background park grace (how long tab shells stay attached in the background, see "Background park"), clamped to 10-3600 s (a clamp is logged) | 120 |

**Implications** (an invalid combination is downgraded and logged as
`CommFlags: <x> forced off because <y>`): `exec => pool`; `hooks => pool and exec`;
`lazy => pool and exec and hooks`; `fg_deadlink => pool`. Shell channels per
transport: 8 only with `pool and exec`, otherwise today's 3.

**Precedence** (what wins when they disagree), strongest first:
1. the legacy set (`comm_legacy_servers`, server ids in the app preferences, no UI
   yet): every group is off for those servers, whatever anything else says;
2. server-side force-off for that server (below);
3. the Settings switches, then the implications above.

**Rollback ladder** (what to try, first resort first):
1. Turn the group off in Settings on the device.
2. On the server, `~/.claude-remote/client-flags.json`, e.g.
   `{"off":["lazy","hooks"]}` (group names `pool exec hooks lazy fg_deadlink`),
   turns groups off for every device talking to that server. The bootstrap applies
   it per server through `CommFlags.applyServerOff(serverId, set)`; it can only turn
   groups off. Whatever is forced off for a server is logged once per change as
   `[<serverId>] CommFlags: <x> forced off because ...`.
3. Put the server in the legacy set on a device (all groups off, no matter what).
4. Revert the commit.

**Hook installation is an explicit action**: nothing is written to a server's
Claude settings unless the user asks, per server. The request is a one-shot event
(`CommFlags.hookInstallRequests: SharedFlow<serverId>`, raised with
`CommFlags.requestHooksInstall(serverId)`, which returns `false` and drops the
request when nobody listens); nothing is stored, so a request made while nobody
listens is gone and cannot turn into a later install. Settings -> *Connection
(experimental)* has an *Install hooks on server* / *Remove* pair per server (see
"Per-server bootstrap and background hooks" below). Removal is an event too
(`HookInstallControl.requestRemove`). The emergency stop that needs no settings
rewrite is the file `~/.claude-remote/hookev.off` on the server.

**Log formats** (`CommLogFormat`): the `data/60s:` line gets
` | attached=<n> warm=<n> parked=<n> exec=<n>` appended at the END (prefix
unchanged; parse `key=value` tolerantly; `attached` counts the connected SSH shells and the terminals attached over crd, B7; `warm` is 0 until lazy attach exists, `parked` counts the
tabs of the background park; `exec` is the number of reconcile execs issued in the minute just ended, the
load of the per-server reconcile, summed over ALL servers: with several servers expect about 6 per server,
not 6 in all). The attach line is
`Attach <sid> kind=cold|warm ms=<n> phase=shell=<ms>,prompt=<ms>,decide=<ms>,attach=<ms>,firstByte=<ms>`
(the phase value is a list of `name=<ms>` items; absent phases are omitted, no
phases at all is `phase=-`).
The remote per-device log (`~/.claude-remote/logs/<install>.log`) is capped at 40 MB
and cut back to its last 36 MB on a line boundary (at the measured 3.75 MB/day that
is about 9.6 days of history after a cut).

**Contract details the implementations rely on** (`RemoteExec.kt`, `HookCapContract.kt`):
- `RemoteExec.run` returns a complete result or throws the typed
  `ExecUnavailable(reason)`, never null and never a partial result: `NOT_UP`,
  `GATE_TIMEOUT` (no permit in time), `TIMEOUT` (the wall-clock bound, enforced
  independently of the caller, so cancelling the caller does not lift it), `REFUSED`
  (the server refused the channel) and `IO` (stdin/stdout broke). `kind` must be
  SHORT or LONG.
- `ExecChannels.use` is scoped: the channel is disconnected and the permit released
  on exit, permits reset with the transport generation. `withPermit` holds one permit
  for a block that opens its own channels and gets the live session.
- CAP (hooks active for a pane) = the shallowest claude process in the pane's process
  subtree (the pane's own process included) runs with a config dir
  (`CLAUDE_CONFIG_DIR` from `/proc/<pid>/environ`, default `~/.claude`) whose
  `settings.json` carries the marker `claude-remote-ev v`, and neither that
  `settings.json` nor the `settings.local.json` next to it sets `disableAllHooks`.
  Claude Code reloads settings while it runs (an added or removed hook is live in every
  running session within about a second), so the start time of the process does not
  matter. A claude process has comm `claude`, or a bare version number (`2.1.316`, the
  name of the versioned binary) whose `/proc/<pid>/exe` lies under `.../claude/versions/`
  (the bundled `rg` has the same comm and another exe). The per-config-dir
  `claude-remote-hookev.installed` file is an audit record of the install time, not a
  condition. The file `~/.claude-remote/hookev.off` (the owner's switch that silences the
  hook script) makes CAP "no" on that host. CAP says what the host does; whoever trusts the
  hook stream must also multiply it by `CommFlags.effectiveFor(serverId).hooks`. Unknown
  inputs give "unknown", never "no". Limits: project-level and managed
  settings are not examined.

### Wiring in the orchestrator

`SessionOrchestrator` fills the registry's slots in ONE step (`wireExecLayer`, last in the class
body): `PoolExecTransportManager` (`execSessions`), `GatedExecChannels` (`execChannels`),
`PooledRemoteExec` over the gate (`remoteExec`), `DefaultServerBootstrap` (`bootstrap`, built on
first use: it listens to the process-wide install / remove requests of Settings from the moment it
exists, and a request nobody can serve is dropped), `SessionPersistenceService.newExecReconciler()`
(`reconciler`), `SshSessionHelper.execChannelsProvider`, the `HookEventSink` and
`PersistenceClosures` of the notification service. A half-wired layer would route callers to an
exec transport nobody keeps alive, so there is no partial state. The shell cap of a server's pool is
8 only while its exec transport is UP (`ConnectionRegistry.execUp` is the pool's `execWired`).

Lifecycle:
- `ensureExecTransport(serverId)` (idempotent, free to repeat; `ensure` is single flight, so 20 tabs
  cost one handshake) runs before the first connect of a tab of the server: `launchSession`,
  `reconnectSession`, every `autoReconnect` attempt, `restoreAndReconnect` (once per server, before the
  tabs start), and `ensureExecTransports()` for every server that has a tab (Android `onResume`,
  desktop window focus, `onNetworkAvailable`).
- `onNetworkLost()` tells the exec manager BEFORE it tears the pooled transports down: the exec
  transports park in `DownNetwork` (no strike, no backoff climb) instead of reading the teardown as a
  death. `onNetworkAvailable()` (Android `onAvailable`) wakes them and ensures every server's, before the
  dead tabs reconnect.
- **The first reconnects of a wave wait for the exec transport.** The shell cap is 8 only while the exec
  transport is UP, so a lease made while it is still `Connecting` / `DownNetwork` gets 3: 49 tabs would open
  17 transports where 7 do. `restoreAndReconnect`, `onNetworkLost` and `onNetworkAvailable` open a window of
  3 s (`EXEC_WAVE_WAIT_MS`, together, not per tab); `reconnectSession` and `autoReconnect` wait inside it for
  `execManager.await(serverId)` when the exec transport is `Connecting` or `DownNetwork` (not when it is
  Down in a backoff, closed or switched off). Whatever is not up by then starts at cap 3; a lease still waiting in
  the pool when the exec transport comes up reads the cap of 8 on its next pass. Measured with 2 s handshakes and 49
  tabs (`ExecRerouteIntegrationTest`): exec transport up after 3 s = at most 8 transports (17 on c2915d1, which read
  the cap once per lease); up after 9 s, when the wave is over, = 17, as expected.
- `setBackgroundMode` sets `PoolExecTransportManager.background` (slower reconnect pace) next to the
  keepalive. The desktop never reports a background mode.
- `close(serverId)` runs in `disconnectSession` once the LAST tab of the server is gone (after `removeTab`;
  a tab that is being closed is in `closingIds` and no longer counts as a reason to start the transport, so a
  reconnect of it that is still in flight cannot revive it behind the close), and in `releaseExecLayer()`.
  `disconnectAll()` calls the latter; no platform calls `disconnectAll` today. `ensureExecTransport` and every
  close (the last tab gone, the `exec` flag switched off, `releaseExecLayer`) decide and act under one
  per-server lock (`execLock`), so a tab opened while the last one closes keeps (or restarts) the transport and
  a kill switch or a release is never undone by an ensure that was already past its checks (`releaseExecLayer` visits
  every server that has a lock, not only the ones ensured so far, so the very first ensure of a server that is past
  its checks is waited for and closed too). The Android
  `MainActivity` calls `shutdown()` on the orchestrator it replaces: a recreated activity builds a new
  orchestrator with its own `TabManager`, so the old one is unreachable from the UI. `shutdown()` sets
  `released` (from then on `ensureExecTransports`, `ensureExecTransport`, the bootstrap kick, `reconnectSession`,
  `autoReconnect`, the reconnect sweep and the network events do nothing), closes its exec transports, cancels its
  background scope (transcript, status and git pollers, notify watcher, reconcile and retry loops, which would
  otherwise go on polling through the process-wide `SshSessionHelper`, now wired to the new orchestrator), stops the
  native mosh / ET clients of its tabs (each would stay attached to tmux as a stale client) and detaches its shells.
  A mosh / ET connect still running at that moment registers its client after the snapshot; it sees `released` there
  (`adoptMosh`/`adoptEt`: put first, then the check) and stops the client itself.
  The tmux sessions stay; the new orchestrator attaches its own.
- **Network callback.** One default-network callback per PROCESS (`NetworkCallbackHub`, registered by the first
  activity on the application's `ConnectivityManager`), delivered to the current `OrchestratorHolder.orchestrator`:
  `onLost` → `onNetworkLost`, `onAvailable` → `onNetworkAvailable` and the orchestrator's `reconnectDeadTabs`
  sweep (DISCONNECTED and ERROR tabs and ACTIVE ones without a live transport, one sweep at a time, in the orchestrator's scope). It is never unregistered:
  the process (KeepAliveService) must keep reacting to the network while no activity exists.
- **Kill switch at run time.** The orchestrator watches `CommFlags.effectiveFlow(serverId).exec` of every
  server that has a tab. `exec` going off (Settings, the legacy set, a server-side force-off) closes the
  server's exec transport (its supervisor would otherwise revive it and feed the Tailscale strike rule),
  hands its port forwards to a live shell transport and puts every tab back on its per-tab session-id loop;
  `exec` coming back starts the transport, takes the forwards back from the shells, runs the bootstrap and
  puts the tabs back on the reconcile. Exactly one of the per-tab loop and the reconcile runs for a tab
  (`register` stops the loop, the legacy start unregisters). While shells are still packed 8 to a transport,
  the paths that went back to the legacy lookups are counted and need room too (`ConnectionRegistry.needsRoom`:
  routing on, or some shell transport carries more than 3 shells).
- Per tab: with routing on, `attachSessionRuntime` registers the tab with the reconciler (one reconcile
  per server) instead of starting the per-tab session-id loop; `disconnectSession` unregisters it. The
  attach-exit path asks `reconciler.checkClosed` first (it forgets a tab under the tightened rule).
- Connect: with routing on, `ensureServerSetup` runs the per-server bootstrap (one exec, memoized) and
  waits for it at most 3 s before the tmux command, so the order hooks -> tmux holds when the server
  answers quickly and the attach is never held hostage when it does not; the per-tab Stop-hook and
  streamd ensures stay for the legacy path. `tmuxExists` / `hasTranscript` of the launch decision and the
  restore-service install, tombstone clear and manifest push of `launchSession` use the by-server-id
  overloads (exec transport); with routing off they run on the tab's own session as before.
- `refreshFlags` of every server that has a tab and runs exec routing, or has it forced off by the server's
  `client-flags.json` (not by this device), every 10 minutes while the app is in the foreground: a server-side
  force-off takes effect without a reconnect, and deleting the file lifts it the same way (the read goes over
  a tab transport with room while the exec transport is closed). The bootstrap itself is kicked (resume, focus,
  network back, exec transport up) only when something can answer it: the exec transport is up or a tab of the
  server is connected; a bootstrap that fails with "no transport" backs off for 10 s and would suppress the
  ones of the connects.
- One-off server-side steps of `launchSession` (restore-service install, tombstone clear, manifest push) that
  find no usable transport wait for the exec transport once (60 s) instead of being dropped; the install is
  remembered only after it succeeded, and a tombstone that could not be cleared is logged and does not stop the
  push. Every coroutine the exec paths launch catches and logs its failure (`launchGuarded`), and the
  orchestrator's scope has a `CoroutineExceptionHandler` as a net: on Android an exception nobody caught ends
  the process. `ExecServerReconciler.round` / `checkClosed` / `checkUuid` never throw (a failed exec is "no answer").
- Hook sink: `work` re-arms the notify latch of the tab (the statusline does it only for a tab without hook events), `start` asks the
  reconciler for the tab's uuid, a forget.log line asks it to check whether the tab is closed
  (`checkClosed` after the delay). Tabs are found by `(serverId, tmux name)`.
- FIX 4 (leaving a tab resets its APPROVAL to ready): a hook-reported approval (the pane's own claude said
  so; `NotificationService.hookApprovalSince`) younger than 10 minutes, on a server with hooks on, stays;
  the next hook event of the pane ends it. Anything else is reset as before.
- The log shipper flushes through `execRun` (SHORT, 10 s) on the server with the most tabs.
- `data/60s exec=` is the reconcile execs of the minute, summed over all servers. Each attach logs
  `Attach <sid> kind=cold ms=<n> phase=shell=..,prompt=..,decide=..,attach=..,firstByte=..` when the first
  tmux output after the attach command arrives: `shell` (lease and shell channel), `prompt` (shell prompt, startup
  command), `decide` (server setup, tmux probes and the decision up to sending the command), `attach`
  (sending it), `firstByte` (until the first output that is not the pty's echo of the command: the echo comes
  about one round trip after the send and is skipped; tmux's switch to the alternate screen also counts).
  `warm` attaches do not exist yet.

Limits of the wiring that are known and accepted (they are not bugs to fix next):
- FIX 4: a hook-reported approval lasts until the next hook event of the pane. PostToolUse is not one of them, so
  after the user answered on the screen and a long tool runs, a later screen guess of APPROVAL can survive a tab
  switch for up to the 10 minutes of the rule. `approvalSince` is not cleared by the answer on screen.
- The desktop reports no background mode and has no network callbacks (`onNetworkLost` / `onNetworkAvailable`
  are Android's): it relies on the keepalive (10 s x 2: down after ~30 s, over Cloudflare too since C1), the channel
  health of the exec transport (C1) and its 5 s supervision poll.
- A network change (Android) still tears every transport down at once (V1 = b, dávka C): every `Default network
  lost` in the phone's log was followed by `available` within 0-2 s, and the storm 30 s after a switch was Android's
  linger killing the old network's sockets, which no debounce prevents. The log now names the network
  (`default network available: netId=… type=wifi|cellular|vpn|…`, `losing … in Xms`) for the next measurement.
- The close-state and peer probes of a tab's connect run on the tab's own shell session (see "Fallback with headroom").
- Tests: `aDamagedHookScriptWithAValidHeaderIsRewrittenAndAnIntactOneIsKept` (lane H) failed once in a run and
  passed on repeat (watch it); the hang test of the capped hook script checks only the time bound, not that the
  process is gone.

### Fallback with headroom

The shell cap of 8 is decided when a tab leases (read again on every pass while it waits), but the fallbacks happen later: when the exec
transport is down, short execs, the bootstrap, the watcher and the stream daemon fall back to a tab
transport, and tabs sit 8 to a transport (sshd's default `MaxSessions` is 10). A fallback must not land on
a transport without room, so while exec routing is on a fallback only uses a shell transport where
`shells + reserved slots + borrowed channels + 1 + 2 <= 10` (`ServerTransportPool.fallbackHeadroom`, 2 =
channels left for the channels that are still uncounted, `FALLBACK_RESERVE`: the close-state and peer probes of a
tab's connect, the script
install and the `sessions.json` push of `SessionPersistenceService`). A SHORT channel (a poll, a one-off command, the
redraw kick, an SFTP stat, `withSession`) may take ONE slot of that reserve (`SHORT_RESERVE_SLOTS`, V9 of dávka B):
the rule is counted by occupancy (`... + 1 + 2 - 1 <= 10`), so two short channels never sit in the reserve at once
and a LONG one (the watcher, the stream daemon's fallback) never fits once a short one sits there. A transport packed
with 8 shells therefore has room for one short channel at a time (8 + 1, which leaves one slot of the 10 to the
uncounted channels above) and none for a long one: the long fallback gets `NOT_UP` (the watcher retries) until the exec
transport is back, which the manager retries with its backoff (at most 30 s in the foreground). A transfer (the upload
and the SFTP download: `withTransferChannel` on the tab's own session, `transfer = true` in the fallback of
`execRun`/`useChannel`) keeps off the reserve like a LONG channel (V12): one 3 MB upload held the one slot for 15.7 s and not one poll of the 8
tabs ran meanwhile (adversarial review, round 2). A transfer without room waits for it, holding nothing meanwhile (no
reserve slot, no channel; R3-1, round 4): it looks again every 300-1000 ms (jittered) until its deadline (upload 20 s,
download its own time limit, else 20 s), so a poll in flight on 7 shells, another transfer, or an exec transport that is
briefly down (a backoff, an early death) no longer fail it. It gives up at once only when no room can come
(`ConnectionRegistry.transferMayFindRoom`): the exec transport is switched off (kill switch) or `Closed`, and no tab
transport of the server (for the tab's own session: that one) can ever fit a transfer, i.e. 8 shells
(8 + 1 + 2 > 10), or 7 shells and a LONG channel held there (the notify watcher's tail through
`onServerTabChannel`, counted per tab session by the registry; K4-3, round 5). Then the upload fails at once with `No free SSH channel ... the exec transport is off, reconnect the
tab` and the download returns null; after the deadline the upload says `... stayed full for 20 s, try again`. The
shells of a transport are counted as the tabs whose session it is. A 7-shell transport has room for ONE transfer at a
time: a 1 MB upload on a tab's session took ~5.2 s in the integration fixture, so twelve of them at once are ~62 s of
that slot and some end at their deadline (a limit of the budget; `ChannelBudgetIntegrationTest.r31a` moves 64 KB up and
1 MB down). An inline image whose download ends null is still cached as "could not be loaded" until a tap
(`InlineImageView`, not changed here); with the wait this needs the room to stay away for its whole 30 s limit.
A failed transfer is visible and can be repeated, a frozen chat is not. The SFTP stat (link check of the paths in a
chat) and the short execs still take the slot. Before V9 the whole
reserve stayed free, so with the kill switch and 8 packed shells not one poll of any tab ran (0 polls in 20 s, review
round 1; `ChannelBudgetIntegrationTest.n4`). The price: the polls of the 8 tabs serialize on that one channel
(measured with 8 tabs, their session-id loops and a status poller: 2-3 transcript polls per tab in 30 s, 18 for one
tab, instead of one every 1.5-15 s), until the tabs re-lease at cap 3. The slot is not handed out in turn: whoever
asks while it is free gets it (measured 2-19 polls per tab in 30 s), so a tab may wait well beyond one poll period; the
soak measures the largest gap between two polls of one tab for this. Two uncounted channels at once on top of a short
channel in the reserve exceed `MaxSessions` 10 (8 + 1 + 2: 35-46 refused polls in 20 s, adversarial review round 2,
N3); only on an sshd with the default 10 (the dev box has 30) and two of the uncounted one-offs above at the same
moment. The polls of a
tab (`TranscriptStream`, `SessionStatusPoller`) and the redraw kick, which used to fall back to the tab's own
session without any check, take a counted channel through `ConnectionRegistry.reserveTabChannel` and skip the
tick (the kick: use the geometry fallback) when there is no room. The same holds whenever the server needs a room
check (`needsRoom`: exec routing on, or a shell transport packed beyond the legacy 3, i.e. the kill switch with 8
shells still on a transport) for every channel a service opens on a tab's own session: both legacy branches of the
two pollers, the git probe, scroll, upload, the SFTP download and stat of a tab, `refresh-client`, the Stop-hook
setup, the notify watcher's LONG channel and the accounts screen (`onServerTabChannel`, SHORT), the per-tab session-id
loop (one token per tick) and the uuid pid probe when a transcript opens. An upload without room says so
(`No free SSH channel ...`, see the transfer wait above), not `SSH not ready`. `reserveTabChannel` returns a token (`TabChannel`): its `release()` is
atomic and idempotent and gives back exactly what that reservation took (nothing when the server needed no room
check at the moment of the reservation), so a double release or a race with another reservation of the same
session can no longer leak or steal a slot. A skipped tick logs `poll skipped (no room) src=<who> server=<id> n=<k>`
(the first at once, then at most one line a minute per source and server, with the count; the skips counted after the
last line are written by the next skip or at the next tab channel the server grants (`reserveTabChannel`) once the
minute is over; a streak after which neither comes, e.g. the last tab closed, keeps its count unwritten); a channel
that fails to
open logs `channel open failed src=<who> exitStatus=<n|n/a> route=… usable=… shells=… headroom=…` (tag
`ChannelBudget`; -1 = the server never answered, a dying transport; 1/2 = refused by sshd). Short
fallbacks, `useChannel` fallbacks and the bootstrap's hold ONE counted channel for the whole call
(`reserveFallbackChannel`, decided under the pool mutex so two callers cannot take the last slot; on a transport
sshd refused a channel on, `full`, only the one short probe every 15 s, see "Spill") and give
it back in `finally` (the slot itself is free again only once sshd freed the channel's session: see "When a counted
slot comes back" under the exec channel budget); the LONG fallback of `GatedExecChannels` counts its channel the same way through the
gate's `reserveFallback` hooks. Chosen over "back to cap 3 after exec has been down for X s" because it
needs no migration of live shells and costs nothing while the exec transport is up. `SshSessionHelper.withSession`'s
pooled step runs through `ConnectionRegistry` as its `FallbackRunner`: with a room check the block holds one counted
channel for its whole run (claimed and released in `finally` under `NonCancellable`), without room it does not run
there; a legacy server keeps the uncounted pooled session (a legacy lease would otherwise lose a slot). The block's
own `null` is wrapped (`Fallback<T>`) and never mistaken for "no room". `fallbackPooledSession` (the
`liveSessionProvider`) is kept as a look-only view for diagnostics; nothing runs on it. The LONG fallback of `GatedExecChannels` claims
its channel with a check-and-reserve under the pool mutex: when the room went to someone else between the look
and the claim the stream does not start (`NOT_UP`). The close-state and peer probes of a tab's connect
(`fetchCloseState`, `serverHasOtherLiveSession`) still run on the tab's own shell session (no by-server-id
overload): in a wave of reconnects on a transport packed with 8 shells they can be refused by `MaxSessions`
(they fail open); a limit of this wiring, accepted.

### Handshake gate

`connectGate(serverId)` was a `Semaphore(3)` in front of `SshManager.connect`. With the pool's single flight
(`comm_pool` on) it is harmful: a tab holds its permit while it waits for the handshake it joined, so at most
three tabs are inside `connect` and the handshakes of a wave run one at a time. Measured against a real sshd
with 20 tabs and the exec transport up (`ExecWiringIntegrationTest`): behind the gate of 3 the wave took
382 ms with at most 1 handshake in flight; with the pooled gate 85 ms with 3 in flight (both 3 handshakes in
total). So with `comm_pool` on the gate is practically open (256 permits); with it off the gate of 3 stays.

That gate was also what kept a wave at cap 3 (exec transport not up yet: 49 tabs = 17 handshakes) from
opening them all at once. The bound now lives in the pool, where it holds whatever stands in front of it: at
most 3 handshakes of a transport key at once. Measured against a real sshd with `MaxStartups 10:30:100`, 49
leases and no exec transport: peak 3 in flight, 17 handshakes, nothing dropped (without the bound: peak 17 and
`drop connection ... past MaxStartups`).

### Exec routing

When the exec seam is wired (the orchestrator sets the `execSessions`/`remoteExec` slots
in its constructor) and the `exec` group is on for a server, everything that is not the attached terminal talks to that
server through the server's exec transport instead of borrowing a tab's shell:

- `execRun` / `execRead` / `useChannel` run a command, a read-only command or a scoped
  channel through `RemoteExec` / `ExecChannels`. When the exec transport is not UP
  (`NOT_UP`) they fall back to a live tab session of the server that still has channel
  headroom (see "Fallback with headroom"); any other
  `ExecUnavailable` (timeout, refused channel, io, permit wait) is thrown, never retried
  on another transport. `ConnectionRegistry.liveServerSession` / `anyLiveSession` never
  hand out the exec session, because it would be used without a permit: they return a
  connected tab session only (with routing on, `liveServerSession` only one with channel headroom). A permanent stream (notify watcher, stream daemon) takes
  its channel from `useChannel` with the long kind; a one-off operation (usage poll,
  upload, log shipping) uses the short kind with a total time limit, so the two long
  permits are never used up by work that ends. A script over 4 KB goes on stdin behind the short
  `StdinScript.EXEC` (dávka D3: the close and its fallback, the close facts, the restore, the `cr-session`
  install), paced like every upload; `execRead` takes the `stdin` too, and its fallbacks then run on
  `PooledRemoteExec` (`execReadWithWatchdog` has no stdin). These sends are never `transfer = true`, and never wrap a
  command that reads its own stdin (`pushMerge`). Bootstrap, hooks v2, streamd, reconcile and the ET server install
  stay arguments (`ExecArgumentSizeTest` caps them, and every request it renders at 12 KB after deflate; a request
  it does not render is not covered).
- With routing off the behavior is the one from before, except for these exact items:
  keepalive also reaches the pooled and exec transports; the log shipper trims with
  `tail -n +2`; the stream daemon forgets its bootstrap memo when it ends without a
  `hello`; the new by-server-id overloads exist (nothing calls them).
- `SshSessionHelper.withSession` runs its block on the exec session under ONE short permit
  (so every one-off user is inside the per-server channel budget), then on a pooled
  transport (a counted channel where the server needs a room check, see "Fallback with headroom"), and only
  then on a fresh connection, unless `allowFresh = false`, where it
  throws `ExecUnavailable(NOT_UP)` instead. Only `NOT_UP` falls through to those
  transports; a permit wait that timed out is thrown to the caller. The transcript and status pollers use
  `allowFresh = false` under exec routing, and also in their legacy branch for a tab without a live session
  whenever `comm_pool` is on (a fresh handshake per poll per tab would bypass the pool's limit of 3 handshakes):
  a tick without a usable transport is skipped.
- Moved over: usage and rate-limit polls, server latency, git status, upload / download /
  stat / scroll, tmux refresh-client, the stream daemon channel (long permit), log
  shipping (optional `execFlush`, short permit), rename and close of a tab (a parked tab can be renamed
  and closed), restore-service install and manifest push by server id, the priority-session writes
  (`ManifestCommands.favoriteWrite`, short permit, on IO).
  **Rename** has one route (davka-fav): every UI entry (the rename dialog, the side panel's ✎, the terminal's
  dialog) calls `SessionOrchestrator.renameTmuxSession` → `SessionPersistenceService.renameTmuxSession` →
  `ManifestCommands.renameSession`, one exec (limit 10 s, `RENAME_EXEC_MS`): `tmux rename-session -t '=<old>'`
  (exact target), then, only when tmux renamed it, the line `__CR_RENAMED__` and the move of the priority mark from
  the old name to the new one under `favorites.lock` (waiting at most 1 s for it, so the move cannot push the
  rename past its limit); the exit status is tmux's, a failed move never fails the rename (an unanswered move of a
  marked name is redone by the device, `FavoriteSessionsStore.afterRename`). The rename counts as done
  only on proof: exit 0 of the exec or `__CR_RENAMED__` in its output. An exec without an answer (TIMEOUT, IO, no
  route) may still have renamed it: ONE short exec over the same `execRun` (`ManifestCommands.renameCheck`, 10 s, `RENAME_CHECK_MS`)
  completes it, idempotently — the new name there and the old one not: renamed (and the ★ move again); the old one
  there and the new one not: the check renames itself, and when its own `rename-session` fails it looks again (the
  original may have landed in between: then renamed too); both or neither: not renamed. Only the line
  `__CR_NOT_RENAMED__` means "not renamed" — output without either marker is no answer (kolo 5, W2). The check names
  each name once and works over `$O`/`$N`; an alias is at most 64 characters (`TmuxNameParser.ALIAS_MAX`, the rename
  inputs and `build`), so the rename and its check stay under 4 KB with the longest name `build` makes
  (`ExecArgumentSizeTest`, worst bytes ~2.9 KB). Once the check answered, an original rename still on its way can
  only fail (the old name is gone or the new one taken).
  **The old name's tombstone (kolo 5, W1; kolo 6, X1–X3).** Drift's manifest is a union that keeps an entry whose
  session is not live, and the app's push reaches only `sessions.json`: the next tick's self-heal relaunched the OLD
  name with the same claude session id — a second claude after every rename. The rename and its tombstones are ONE
  step under `sessions.lock` (waited for at most 4 s, `ManifestCommands.RENAME_LOCK_WAIT_S`): tmux renames it, then
  the NEW name's tombstones go (its `forgotten` line — a rename back O→N→O within a tick left one — and its
  `forgotten.d` marker of a recent close, as a launch clears them), then a transient tombstone of the old name (once,
  no `forgotten.d` marker, a `forget.log` line), and only then `__CR_RENAMED__`. Without the lock in time tmux is not
  asked: the exec says `__CR_RENAME_LOCKED__` and ends 75 — never a rename without its tombstone; the app reports it
  (`RenameOutcome.LOCK_BUSY`, said to the user, the tab keeps its name). The check does the same under the same hold;
  its lock-busy answer is "not known" (asked again). Every `has-session` under the hold is `timeout 3 tmux …`, spelled
  out (kolo 7, Y2); a run-out (exit 124) is "not known" — the check gives no answer — never "not there".
  `rename-session` has NO timeout (kolo 7, Z1, ver6-adv i7): a timeout kills only the tmux client, while a stalled
  server renames after all once it wakes up — the exec gone, no tombstone, the lock free, and drift relaunched the old
  name. A stuck tmux holds the lock instead (drift and every push hang on such a tmux anyway); the rename exec then
  runs out of its budget, which is "not known" and goes to the check. A 124 of the rename exec is still read as "not
  known" (defensive). The
  tombstones and the `forget.log` line are best effort (kolo 7, Y1): the step ends `true`, so a write that fails never
  turns a rename tmux did into a failed one. Drift drops the old name from its manifest, does not relaunch it,
  and its tombstone self-clean removes the line in the same tick (`RenameDriftIntegrationTest`, real tmux and drift
  v20: one rename, a rename by the check, the rename back, a rename onto a recently closed name, a busy lock). The
  rename exec and the check have 10 s each (`RENAME_EXEC_MS`, `RENAME_CHECK_MS`: open floor 1.5 s + lock ≤ 4 s +
  one `has-session` run-out ≤ 3 s or the rename itself + the ★ lock ≤ 1 s; 4 s let a busy lock run out a check that did
  its work).
  Limits, all drift's own: more than 2 transient tombstones in one tick (three renames, or renames and closes, within
  a minute) trip the mass-forget guard, which sets the file aside — those old names are then relaunched as before
  (measured); another device whose tab holds the old name reads it as closed elsewhere (tombstoned, then untracked
  with a live peer) and forgets that tab — no Rebuild. This device's own tab is never forgotten for it: not while its
  rename is not settled (`forgetClosedElsewhere` refuses; the reconciler tries again a period later), not for a name
  it no longer holds (a verdict about the old name), and the legacy per-tab loop (exec routing off) reads the tab's
  name at every tick instead of the name of the attach. The alias the user typed goes with the new name only (kolo 6,
  X4): a rename that did not happen keeps the tab's alias; a rename not known carries it in its record to the settle.
  **Not known (kolo 4, V5; kolo 5, W3/W4).** The rename is remembered as uncertain (`UncertainRename`, this device's
  `SessionStorage` under its own key `claude_uncertain_renames`, written synchronously; never in the server's
  `sessions.json`) from BEFORE its exec goes out until a sure answer: renamed, tmux refused (its exit status), the
  exec never started, or the check's "not renamed". So a shell lost while the rename is on its way settles it on the
  reconnect's first attempt. A second rename of the tab while one is not known settles that one first, then renames
  from the name the tab holds; with no answer it is refused and said to the user (the record stays). A late answer
  drops only its own record, never a newer one. Before ANY launch decision of that tab the check runs again
  (`SessionOrchestrator.settledForLaunch` → `SessionPersistenceService.settleUncertainRename`): in every
  `autoReconnect` attempt, in `connectSsh` (the reconnect button, the first connect after a start, the background
  retry, the network sweep, an attach that exited, an ET tab) and in `connectMosh`. Renamed → the tab takes the new
  name (row, ★, manifest push); not renamed → it keeps the old one; still no answer → the attempt fails and backs off
  like any failed attempt — never an attach, a `Rebuild` or a launch under the old name, whose probe finds nothing
  (the decision would start a second `claude --resume` next to the renamed session). A close of the tab drops the
  record. Then the
  tab's name in memory follows (`TabManager.updateTab`, only while it still holds the old name), that row is stored
  and the manifest pushed. The side panel's inline rename used to open its own exec channel on the tab's session (a
  bare `ch.connect(5000)`, uncounted) and renamed only tmux. With exec routing off the same command runs over
  `TmuxManager.renameSession` on the tab's session; that exec reads stdout only and has no exit status, so there
  `__CR_RENAMED__` is the only proof — a rename tmux refused (the name is taken) prints nothing and changes nothing
  here (it used to point the tab at the other session). A reconnect after a rename attaches the new name — the
  button re-reads the tab, and `autoReconnect` takes the tab's current tmux name over the lost shell's snapshot at
  its start AND before every attempt, so a rename that lands between two attempts is seen by the next one (under
  the old name the probe found nothing: the tab was forgotten as closed elsewhere, or relaunched next to the renamed
  session). Only the name is taken from the tab; the rest is the lost shell's row.
  A server whose tabs are all parked reads as ONLINE while its exec transport is UP.
- Still on the tab's own shell: terminal input and resize, `kickRedraw`'s resize, attach
  and reconnect code.

### CRP: probes over the crd relay (Stage B, B2a)

With "Use crd" switched on for a server (Settings, only while a status read at this opening says crd is installed
and active) seven read-only probes may ride the relay daemon `crd` (`docs/crd.md`) instead of opening an exec
channel each: `reconcile`, `git.status`, `health`, `redraw`, `probe.has-session`, `probe.transcript`, `remote.scroll`
(`crp/layer/TaggedExec.kt`). With `crd-cmd` on as well, eleven more reads and four writes do ("Small commands over crd"
below). Everything else — rename, tombstones, close, launch, restore, `cr-session` install, uploads — stays on the
exec transport ("Stage A"; the chat's messages have their own way, "Chat messages over crd" below), and
`ExecPortTableTest` keeps a generated table of every exec site so a new site or a moved tag fails a test.

- **Permit.** A server with crd on keeps the same 8 channels it had: SHORT 5 + LONG 2 + CRP 1
  (`GatedExecChannels.Limits.caps`; without crd SHORT 6 + LONG 2). Spec §2.1 said 9; 8 is deliberate: bare `connect`
  opens outside `ChannelOpen` (watcher, streamd, SFTP) can leave orphans sshd still counts, and a ninth permit would
  halve the two slots of reserve below `MaxSessions 10` (`CrdIntegrationTest.theFullBudgetWithCrdNeverMakesSshdRefuse`,
  `twoOrphansOutsideTheGateAndTheFullBudgetStayWithinMaxSessions`: two bare orphans + the full 8 = sshd's 10, none
  refused). With crd on, SHORT stays 5 even while CRP is Off or the binary is absent — a predictable sum of 8 over a
  sixth SHORT that would come and go with the connection (a deliberate limit, review B2a-1 RA-5).
  The CRP permit is a lease (`leaseCrp` → `ExecLease`), on the exec transport only (never a tab's), it never waits
  for the transport to come up, and it comes back like every other exec permit: after the transport's channels
  settled, within its own generation, once however often it is closed. The pipe sends EOF and waits up to
  `closeWaitMs` for the shim to end (its output's EOF, its exit status or sshd's CLOSE), then leaves the channel to
  sshd's CLOSE (`ChannelOpen`, at most another `closeWaitMs`; without it our own CLOSE, as for every counted channel)
  + 200 ms grace — at most 2 × `closeWaitMs` + 200 ms for a shim that ended (`JschCrpPipe.close`). A shim that has
  not ended `closeWaitMs` after our EOF — a daemon that stopped reading: the shim hangs in its write to the socket and
  sshd keeps its session whatever we send — keeps the permit until the shim ended after all (its output's end, its
  exit status or sshd's CLOSE, then the 200 ms grace) or its transport's generation is gone; it is never given back
  while sshd may still count the session (review B2a-1 VA-1). The exec transport is NOT replaced for it (dodatek
  B2a-4 R1): a stuck shim is the daemon's fault, a new transport would not fix it, only drop the watcher, streamd and
  the SHORT channels of the old one, and a new attempt against a daemon that does not read would leave the next stuck
  shim. Meanwhile the server is `down` with cause `shim-held` ("Relay channel: down, the previous crd channel has not
  ended yet; probes use the exec channel (shim-held)", lines `CRP <server> held|released cause=shim-held`): no
  attempt opens, no strike counts, no `E_DENIED`, the probes take Stage A; once the permit went back the connection
  goes on as usual — `down` (`idle`) while it waits for its transport, never `shim-held` any more (dodatek B2a-5 S5) (`CrpLayerTest.aStuckShimHoldsTheLeaseWithoutCloseStuckOrANewAttemptUntilItEnds`,
  `CrdIntegrationTest.aShimBehindAStoppedDaemonGivesUpAndThePermitNeverComesBackBeforeSshdLetsGo`: SIGSTOP of the
  test's own daemon, sshd refuses nothing, the transport is the same throughout). When the transport goes while
  the shim still runs, the permit goes back at once and the channel's disconnect runs on its own: it may wait for JSch's
  lock behind a write stuck in the dead socket, and sshd's session belongs to the dead connection (dodatek B2a-5 S3,
  `JschCrpPipeTest.aHeldShimsLeaseGoesBackWithItsTransportEvenWhileTheDisconnectBlocks`). The hold has no time limit
  of its own (a decided limit, verification B2a-2 V2-4): a daemon that stays alive but never reads again keeps the
  server `shim-held` until the app restarts or the transport's generation ends — no functional loss, the probes take
  Stage A. The shim of crd 0.2.1 and later has that write deadline (30 s without progress, `docs/crd.md`): behind a
  daemon that stopped reading it ends, sshd lets its session go and the attempt ends as `eof` after ~35 s, before the
  client's own stall limit; the permit comes back the usual way and the next attempts back off as after any `eof`.
  `shim-held` is then left for a shim that hangs elsewhere. An attempt cancelled while its channel opens (crd
  switched off, the layer released) lets the open finish, then closes the pipe and only so gives the lease back
  (`JschCrpTransport.open`; `crdOffAndOnWhileTheChannelOpensNeverMakesSshdRefuse`). A switch of the flag changes the
  caps of new requests only.
- **Routing.** Only `ConnectionRegistry.execRun`/`execRead` with a `tag` offer a call to the layer (`CrpLayer.route`),
  and only while exec routing is active. A call CRP did not run (not up yet — the first call starts the connection
  and never waits for it —, a pre-scan refusal such as a hostile session name, `E_DENIED`, `E_BUSY` of a one-off, the
  flag off, a parity switch, a tag that is not in `TaggedExec` — one line `CRP <server> untagged tag=<t>`) takes the
  exec transport with its budget minus the time CRP took — and, when the exec transport is not up, the tab fallback
  with that same budget minus CRP's time: never a new budget behind CRP's time, and never less for Stage A's own wait
  for its transport (`upWaitMs` while it connects; the tab fallback of an untagged call does not lose it either, N2-3).
  CRP that did not run (crd off — today every server —, no layer, not up yet) took nothing, so such a tagged call
  keeps the whole budget, exactly as an untagged one (dodatek B2a-5 S1,
  `FallbackSettleWaitTest.withCrdOffForTheServerATaggedCallsTabFallbackKeepsTheWholeBudgetAsAnUntaggedOne`,
  `…withCrdOnTheTabFallbackLosesOnlyCrpsTimeNotStageAsWait`); the worst total of a tagged call is that of an untagged
  one. The client's own six RPC slots work like `E_BUSY`: a
  one-off waits for a slot at most half of what its budget has above the floor of Stage A's route (Cloudflare 1.5 s,
  LAN 0.3 s, read from the attempt's lease: `CrpLayerTest.aOneOffWaitsForASlotHalfOfWhatItsBudgetHasAboveTheFloorOfTheLeasesRoute`)
  and then takes Stage A with the rest — never less than that floor (or the whole budget when that is smaller) —, a
  periodic call or a poll skips its tick. A call that may have run
  (timeout, a connection lost under it) fails and is never repeated elsewhere; `E_BUSY` or a missing exit status of
  a periodic call is a skipped tick (`GATE_TIMEOUT`), like a poll without a permit. A stdin over 32 KiB goes to Stage
  A. `health` over CRP measures the daemon's round trip, not a channel open.
- **Parity.** A negative probe answer over CRP (`probe.has-session` / `probe.transcript` "NO") is asked again on Stage
  A before launch or attach act on it, and only Stage A's answer is ever acted on. Only a clear positive answer of
  Stage A contradicts the daemon: its answer counts. The second contradiction in a row (within 30 min, over the same connection,
  no answer in between that stood on its own) puts the tag on Stage A for that server for 30 min or until the next connection,
  whichever comes first (`CRP <server> parity tag=<t>`). A confirmation that cannot run (no slot, a timeout below the route's
  floor, IO, no transport) or that answers empty or cut off is no answer: the daemon's negative stays unconfirmed and
  the call ends exactly as it would without CRP — its exception (a has-session probe then fails open: alive) or the
  tab fallback — and counts no parity. The tab fallback is Stage A by another route: its clear positive answer
  counts for parity like the exec transport's; an empty, cut-off or missing one counts none. There is no own minimum
  budget for the confirmation: below the floor it is unknown. The daemon's children never take `TMUX_TMPDIR` (or any variable outside `PreludeEnv`) from the exec side
  (`crd/internal/client/client.go`): a daemon started in another environment answers "NO" for a live session, and
  parity is what catches it (`CrdIntegrationTest.aDaemonInAnotherTmuxEnvironmentIsCaughtByParity`). A real change
  that races a CRP "NO" (the session appears between the two reads) is one contradiction and changes nothing.
- **Fallback causes and Off.** `absent` (exit 127 before the magic), `version`, `off` (`~/.claude-remote/crd.off`)
  park the connection until the next bootstrap or app start; `hung`, `proto` are strikes (3 in 10 min ⇒ Off until the
  app restarts, as a repeated `superseded` is); `eof`, `daemon-down`, `timeout` back off (a new exec transport ends some of
  these waits, "Coming back sooner"); `shim-held` waits for the
  stuck shim's permit (Permit above) without an attempt or a strike. Strike-Off, the `E_DENIED`
  counts and the parity switches live as long as the process (`CrpProcessState`), not the orchestrator an activity
  recreation replaces; switching crd off and on again does not lift them. Without the JSch window field (below), or
  when reading it fails while a connection runs, CRP is Off for the server until the app restarts
  (`cause=jsch-window`, one line): the pipe never writes without the limit. Settings shows the state per server ("Relay channel: …").
- **In flight (ZA-1 contract, E1a).** The pipe hands bytes to JSch and then waits until at most 128 KiB of its own
  data is unacknowledged by sshd (peak remote window − JSch's `Channel.rwsize`, read by reflection; JSch 0.2.21 is
  pinned by `JschCrpPipeTest`). sshd sends WINDOW_ADJUST only after more than 96 KiB consumed, so a smaller limit
  would wait forever; 128 KiB at 7 KB/s is 18.7 s, below the 35 s dead limit. The window is end to end, so this holds
  over Cloudflare as well. A PING "goes out" only once at most 128 KiB lies in front of it.
- **An RPC behind a transcript catch-up (P5).** The other direction has no bound in the transport: the CRP channel opens
  with JSch's default local window (1 MiB), and crd puts an answer in front of TX only in its own queue, so an RPC waits
  behind the TX bytes already under way. crd bounds those itself: from 0.2.2 a connection has at most 144 KiB of TX
  unacknowledged (`docs/crd.md`, limits). Over 1 Mbit/s a `probe.has-session` during a catch-up of 51 MiB has p95 ~1 s
  and max ~1.4 s (`TxBurstMeasureTest`, outside CI); an outage of 14 s during a catch-up and a link of 40 kB/s keep the
  connection. With crd 0.2.0/0.2.1 (16 MiB, plus a piece per watch) the same probe had p95 11–13 s with incompressible
  data and ~12 s with ordinary text, and crd closed the connection (`write-timeout`) after an outage of 6 s or on a link
  below ~50 kB/s: `crd-tx` stays off on a server whose crd is older than 0.2.2. A smaller channel window was no way out
  (measured: 64 KiB still p95 5.3 s, and at most 665 kB/s at an RTT of 80 ms).
- **Silence (W-02).** CRP silence counts from the last frame received (or the grace of a return to the foreground)
  without the time the first PING since then waited in the writer behind a frame that was moving; a further PING
  waiting behind a PING that already went out unanswered counts as silence. A connection is therefore `hung` at the
  latest `2 × pingMs + 5 s` (plus one tick) after the oldest unanswered PING went out; a frame stuck before the PING is
  caught by the stall limit `2 × pingMs`. A foreground/background switch runs the liveness check itself, so even
  quick switching never postpones it.
- **Busy transport (E1d).** While other channels of the same transport pump stdin or SFTP (`TransportBusy`) or its
  Cloudflare WebSocket queue holds more than 64 KiB (`CloudflareProxy.queuedBytes`), silence and the stall are no
  verdict — PINGs still go out — for at most 300 s in one piece; then the dead limit and the stall count from the end
  of the busy stretch (`CrpBusyUplinkTest`: a live daemon behind a 1 MiB upload at 7 KB/s stays up).
- **Stuck write (E3).** `hung` by silence closes only the CRP channel, and so does a stall while the write waits for
  the channel's window (sshd or the daemon does not read: `window-stall`, a strike) — usually the transport is fine;
  a dead one is caught by its keepalive, and a shim that does not end after the close holds the permit (`shim-held`,
  Permit above) without closing it. A
  wait for the window is ours (`awaitRoom`) or JSch's own inside its write (`rwsize` below the piece — a small window
  such as dropbear's 24 KiB — while the writing thread waits in JSch's `Object.wait`). The writing thread's state tells
  the two apart (dodatek B2a-5 S2): JSch 0.2.21 sends a partial packet when `0 < rwsize < length` and sets `rwsize` to 0
  before that socket write, so a thread writing to the socket (RUNNABLE) or waiting for the session's lock behind
  another write (BLOCKED) is the transport's even with the window at 0
  (`JschCrpPipeTest.aPartialPacketStuckInTheSocketOnASmallWindowCountsAsTheTransports`). Over Cloudflare the socket
  write only queues (`WebSocket.send` never blocks), so the proxy's queue is never a write-stall; it is the busy seam
  above. Only the whole stall limit spent inside the write to the transport (`write-stall`,
  `JschCrpPipe.stuckInTransportMs`; a long window wait followed by a short write is `window-stall`) closes the exec transport of that attempt's generation (`ExecTransportManager.closeStuck`, at most
  once a minute): first its
  socket/proxy (`JschForceClose` — `Session.disconnect` would wait for the lock the stuck write holds), then the
  pool's dead mark.
- **Switch off.** Turning "Use crd" off stops that server's connection at once (the layer watches
  `CommFlags.effectiveFlow`) and every tagged call takes Stage A from the next call on.
- **Log.** `CRP <server> up|down|fallback cause=|held cause=shim-held|released cause=shim-held|rpc <tag> ms= rc=|prescan=|parity tag=|close-stuck` and one line
  `exec stats server=<id> route=<crp|exec|tab> tag=<t> n= p50= p95= opens=` per server and minute for both ways —
  never a command, its stdin or stdout (`CrpLogTest` reads every string argument of every log call in `crp/`;
  `CrdIntegrationTest.theSevenTagsAnswerOverCrpExactlyAsOverExec` checks the client's log after the parity run).
- **Limits (decided, not done).** The `att`/`ie` store (`CrpAtomicFileStore`, desktop) is atomic per write and never
  leaves its temporary file behind, but two desktop processes of one install may interleave their read-modify-write
  and hand out an `att` twice; the daemon then answers `STALE` and the client counts past it (review B2a-1 RA-6).
  The workflow gate of the crd pin checks only the workflow text — a safety net against a mistake, not a security
  boundary; checking the pin compiled into the app against `needs.build-crd.outputs` belongs to B2b (RA-3).

### The direct path to crd (`crd-net`, off by default)

`crp/path`. A device paired with a server (`crp/pair`) can reach crd's network entry (`docs/crd.md`) without SSH.

- **Two switches, both needed:** `crd-net` in the server's `client-flags.json` (`CommFlags.CRD_NET`; only while crd is on there) and `on`
  in the pairing's record on this device. Without the flag, or on a server this device was never paired with, `CrpLayer.transportFor`
  hands `CrpConnection` the plain `JschCrpTransport` and nothing of `crp/path` runs. `CrpSshTraceTest` is a trace of that way (order
  of the waits, `att`, the bytes of HELLO, the times of the attempts, the log) written before there was a direct path.
- **Way back:** remove `crd-net` from `client-flags.json` (read at the bootstrap and every 10 min in the foreground), switch the pairing
  off in the app, or `~/.claude-remote/crd-net.off` on the server, which acts at once and without SSH. `crd.off` ends all of crd.
- **What a switch-off ends** (the flag, `on`, forgetting, the server's refusal) is only a running direct connection. The connection
  to crd comes back over SSH after its first backoff step, and the tab heals meanwhile as after any lost connection; it does not get a shell for it.
- **When it is taken:** at a natural connect or reconnect only. A connection that runs over SSH stays there: `PathCrpTransport.probe`
  is called only after a pairing and when the user switches it on (`reconnect`, below). The app needs the first bootstrap of the process over SSH, for the flag is not saved; from then
  on the direct path connects, falls and comes back without SSH. A start of the app without SSH is not supported.
- **The name.** `HELLO.dev` is the pairing's `dev` over both ways (`PairingStore.dev`, also after the pairing was forgotten), the one made of the install id without
  a pairing. It is read after the pipe opened, at each attempt. A new name first waits until input sent under the old one can no
  longer be written (`InputFence.leftOfOthersMs`): crd ends an old connection at once only for the same name.
- **One source of the name.** The direct path takes `dev` from the pairing's record, SSH from the entry around that record. An entry where the
  two differ is not read as a pairing, and `NetPathControl.reconnect` reads the same store, so the two ways cannot go by different names.
- **What an end counts.** Nothing on the direct path is a strike, a flap or a loss of a terminal (`CrpRetryPolicy.decideDirect`,
  `CrpLink.blameless`), so it can never switch off crd over SSH. The next attempt comes after the first backoff step (at once with a
  terminal on the display), over SSH where the path rests. Only `SUPERSEDED` waits 60 s, and the limit of three such ends, which
  switches crd over SSH off, does not hold here: two devices under one name can go on taking turns. `E_PROTO`, `E_VERSION`, `ABSENT`, `E_BUSY` and `E_DAEMON_DOWN` there let only
  the direct path rest. `E_OFF`, `E_SHUTDOWN` and `E_GAP` are the daemon's own word and hold for both ways.
- **What wakes a connection that waits for a way** (SSH down and the direct path resting): SSH up, the flag, `userDecided`, another
  network, the foreground, the end of a rest (`PathPolicy.changes`, `waitMs`, a question without side effects).
- **The network.** `onNetworkLost` closes a direct connection without counting a fall, `onNetworkAvailable` ends the rests. The desktop
  has no source of these events: there a changed network shows as silence, and the rests end only by time or by the user.
- **Both ways lost** after an app that has run only directly: the return of SSH does not cut the backoff, for there is no earlier SSH transport to
  compare the new one with (`JschCrpTransport.awaitReplaced`). crd comes back up to 60 s later; terminals go to SSH meanwhile.
- **SSH's own matters stay SSH's.** `busy()` (which slows the transport's keepalive for crd's work) is false on the direct path; an unreadable
  window of JSch (`jsch-window`) forbids only the way over SSH; the wait for a shim that holds the lease (`awaitReleased`) stands
  right before the opening over SSH, at most 5 s, and never holds back a direct attempt.
- **For the pairing screen:** `CrpLayer.paths` (`NetPathControl`) and `CrpLayer.net` (`CrpNet`: the `records` and `keys` to pair with, never a
  second `PairingStore`; null before the app is attached).
  - `state`: one flow per server. `recheck` after every change of the record: a new address ends the rest after `unreachable`, no other
    one; `denied` makes the path rest 30 min, with or without a connection.
  - `userDecided` lifts the refusal, the rests and the 60 s between two looks. For the next 60 s the first two `unreachable` cost 3 s each instead of the rest
    of 5 min, and a move under way waits for them (`PathPolicy.supply`); a direct connection or any other failure ends that. It throws before the app is attached, as when it cannot be saved.
  - `reconnect` ends a connection under another name. Under the same name (the first pairing) it moves a running SSH connection over:
    once nothing hangs it probes the direct path, and only when that answers and there is still quiet does the SSH connection end. Work
    under way is never cut: without quiet it looks again, ever less often (up to every 5 s), with at least 60 s between two attempts (but see `userDecided`). In the background it
    waits for the return, and for a connection being made up to 60 s. It gives up when nobody answers and beyond the 2 moves in 24 h;
    then the next connect decides. A direct pipe that died while it waited for its turn is noticed, and SSH goes on.
- **Log.** Up, down and fallback end with `path=direct` or `path=ssh` while the direct path is on for the server, else the lines are
  as before. An attempt that failed says `direct failed cause=`. Never an address, a key or a name of the device.

How the path is chosen:

- **`PathCrpTransport`** is a `CrpTransport` around the one over SSH. `open()` tries the direct path when `PairingStore.paired` has a
  record that is switched on and `PathPolicy` agrees, otherwise it opens SSH. TCP has 1.5 s, TLS 3 s, the daemon's magic 2 s.
  Direct counts only once the whole magic is here: in TLS 1.3 a refused device learns of it only after its own handshake. Every
  failure before that, `closed-before-magic` too, ends on SSH within the same `open()`, with the attempt's socket closed. The bytes read
  on the way (the magic and what came with it) are what the first `read()` returns.
- **One path at a time.** The last direct pipe is closed before anything else opens. Only a probe has a second connection beside the running
  one, for at most 8 s from its magic (plus the time to get there), and that one has not said HELLO. A probe that comes during an
  `open()` opens nothing.
- **After the magic nothing is repeated.** A command lost with the direct path ends as it does over SSH: `IO` when its frame went out,
  `NOT_UP` when it did not, and only then does the caller take SSH (`PathCrdIntegrationTest`: 1 000 falls, no command ran twice).
- **`PathPolicy`** (no IO, no clock of its own) says when:
  - nothing direct in the background. A connection that is needed tries directly first, at most 4 times a minute;
  - while SSH carries the connection, one probe after a change of the network or a return to the foreground, at least 60 s after
    the last attempt (an event that came sooner is kept for that moment). There is no periodic probe;
  - after a failed attempt a rest: 5 min when nobody answered, 30 min when somebody did but not as crd does (a foreign network
    where the address belongs to another machine). A change of the network or a return to the foreground ends it;
  - two losses within 10 min: SSH only for 30 min or until the network changes. **Silence** (`hung`, `term-silent`, no WELCOME)
    is found by `CrpConnection`, which closes the pipe itself and tells the transport why (`CrpTransport.ended`, once per attempt).
    It is a loss and a failed attempt at once: already after the first one the next `open()` takes SSH. Two silent losses keep
    their 30 min over a change of the network as well. A silence on the direct path is no strike (`CrpPipe.direct`),
    so it never switches CRP off; over SSH strikes count as before. A write stuck on the direct path is the same `hung`; it
    never closes the SSH exec transport (`DirectPipe.stuckInTransportMs` = 0);
  - the user's decision (`userDecided`) and a new pairing end every rest, that of two losses too;
  - at most 2 changes of the path in 24 h without a change of the network. A lost direct path leads to SSH also beyond that;
  - **another server key closes the direct path until the user decides** (`userDecided`, or a new pairing). Neither time, another
    network nor a restart of the app opens it (`RefusedPairings`). The key of this device is not used against such a server.
- **Moving from SSH** (`probe`): the direct connection is made up to the magic, then it waits until 5 s after it for full quiet
  (`PathPolicy.quiet`: no RPC and no send on its way, no unacknowledged or waiting terminal input, no open dialog, 3 s since the last
  key). Without quiet it is closed. With it the next `open()` takes it, until 8 s after the magic: crd hangs up on a client that has
  not said HELLO within 10 s. Before `open()` uses it, the pairing, the refusal of the key and the foreground are looked at again.
- **A direct connection ends** with its pairing (`recheck` after a switch-off, `forget`, a new pairing), on `endDirect` (the server's
  list no longer has this device; the direct path then rests like after a refusal) and when another SSH host key is accepted
  (above). All three also end a pipe nobody has got yet: a probe's, one that waits to be taken, an attempt under way. So does going
  to the background, which leaves a direct connection that already runs alone.
- **`SshNetExec`** runs `crd net` for pairing: over SSH on the way of an untagged `execRun`, never through crd. Before a channel opens it
  compares the host key of the very Session it belongs to with the one the user compared; on another key nothing is sent and the
  answer is `OtherHostKey`, not "unknown". `settle` keeps all its commands on one such Session.
- Limits: the policy's times come from the caller's monotonic clock, which on Android stands still in deep sleep if it is
  `nanoTime` (rests last longer, never shorter). Rests and counters live in memory only; the refusal of a key is saved.

### The screen "Direct connection" (`ui/NetDevicesScreen.kt`)

Pairs this device with a server's crd. The ways in: the button in the server's dialog, and "Direct connection" beside the crd buttons in Settings.
Both are there only with an effective `crd-net` for the server, or while a pairing with it is saved here (`directOffered`).
Without both the screen is not offered, so an open entry has to be closed before "Forget", or on the server (`crd net off`, `~/.claude-remote/crd-net.off`).

**What the user does, once per server and then on every device:**

1. Open a session on the server, so that its SSH key is saved. Put `crd-net` into `on` of `~/.claude-remote/client-flags.json` there and switch
   "Use crd" on in Settings (the app notices the file within 10 minutes). Without the two the screen does not open a port.
2. "Check the server": read the fingerprint on the server's own screen or console, compare, and say where it was read.
3. "Open the entry": an address of the home network with a port. A firewall on the server has to let the port in.
4. "Pair this device". The next connection goes directly; a running one moves over when nothing is in progress.
5. On every other device only steps 1, 2 and 4.

A lost device: "Remove" in the list ends its direct connections, its SSH login has to be cancelled apart. Switching everything off without the app:
`~/.claude-remote/crd-net.off` on the server.

**How it is made:**

- **Wiring.** `SessionOrchestrator.attachCrp` makes one `NetPairingService` and one `NetCommands` per orchestrator, over the `records` and `keys`
  of its own CRP layer. Never one of the process: an activity made again has another registry and another layer.
- **`NetCommands`** runs what goes to the server (open, close, remove, reset) in the orchestrator's scope, so it goes on and keeps its outcome when the
  screen is left. It does not outlive the orchestrator: a recreated activity ends it, the server may have done it all the same, nobody is told what came of it, and the
  new screen reads the list. An exception is an unknown outcome. One command per server at a time, and after every one the list is read again; of two lists
  on their way the one asked for later counts. Only a close does not wait for an opening under way: whichever reaches crd first, the entry ends closed
  (`on` names the switch it saw), and the close's outcome stays. A close that is not certainly done gives way to the opening again: that is still shown as under way,
  can be closed again, and its outcome is shown when it comes.
- **How long an outcome is shown:** until something newer is known: the next command, a comparison, a pairing, or a list read later. One nobody has seen yet
  (the screen was left, the app in the background) waits for the user, but not beside a list that says the opposite. A list that cannot be read takes
  nothing away. What was seen is gone when the screen is left.
  A **pairing** is the other way round: it runs in the screen's scope and ends when the screen is left, for its questions have nobody to
  answer them. Going to another app does not leave the screen; the app lock on Android does, for it takes the whole UI away.
- **After a pairing** the service waits 1.5 s before it tells the path to `reconnect`: crd opens its port for the first device only once it has looked at its
  list again, and a probe before that would put the direct path to rest for 5 min. If the first try finds nobody all the same, the path
  itself asks again after seconds (`userDecided`, above). Switching the pairing on and "Try again" are the same `userDecided` + `reconnect`.
- **Cancel** is there until the pairing is saved (`pair(…, saved)`); after that there is nothing left to cancel.
- **A pairing can open the port:** an entry that is set up and waits for its first device opens with it. The screen says so at the button, and without `crd-net` such a
  pairing is not offered.
- **What is shown comes from `state()` and the list**, never from the result of a call alone. A pairing the list has not confirmed since the start of the app
  is "not checked"; one the list denies has no switch, only "Pair again", "Switch off" and "Forget". An outcome that is not
  known is told as such and never repeated. A list that cannot be read is not an empty one.
- **A list is "last known"** while a newer one is on its way and after a read that failed: the entry, the devices and "the server lists this device" are marked so,
  "Close the entry" is always there then, "Open the entry" cannot be pressed.
- **The server's list is read when the screen opens**, and when the app comes back to it from the background. That is also how a device learns of a new address of the entry: after the address was changed on one
  device the others stay on SSH until this screen was opened on each of them.
- **Asked about first:** opening (with the address and what it means), removing, reset. Closing and forgetting are not: both only take access away.
  `crd net on` gets the list that was on the screen when the question came up, so whoever switched off since then wins.
- **Addresses** (`EntryAddr`): private IPv4 only. Loopback, which crd itself takes, is refused here, for no other device could
  connect. `100.64.0.0/10` (Tailscale) needs a tick of its own. `crd-net` off for the server disables opening, also under an open question; what ends access always works.
- **Outside the screen** the orchestrator tells the path of an accepted SSH key (`reconnectAfterHostKey`) and of a saved server (`recheckPairing`), and
  forgets the pairing of a deleted one (`forgetPairing`). The server goes on listing that device; the question before the delete says so.
- **The name of the device** (`deviceName`: the model of the phone, the host name of the computer) is only offered; the user may change it. Neither it nor an address,
  a fingerprint or a key goes to the log.
- **Limits.** The switch on the server is one for all its devices. A server saved twice in the app is two pairings with one key: removing the device ends both, and
  the second one learns of it from its next list. Two windows of the desktop app running as two processes do not know of each other's pairings under way; the
  server's own checks (`crd net pair`, the switch in `on`) decide then. Nobody is told of a device paired elsewhere; it is in the list with its date. After "Forget"
  the fingerprint has to be compared again before the list is read.
- **Pictures** of all states: `CR_SHOTS=<folder> CR_SHOTS_ONLY='^prime-'` with `ScreenGalleryTest`. Tests: `NetDevicesScreenTest` (the screen over the real service),
  `NetPairingWholeAppIntegrationTest` (the same calls in the whole app against the real crd).

### Chat messages over crd (`in.once`, batch B6)

Off by default. It is on for a server only while crd is on there and its `~/.claude-remote/client-flags.json` lists it:
`{"on":["crd-in"]}` (`CommFlags.CRD_IN`, `Effective.crdIn`, independent of `STREAMS_DEFAULT_ON`). `{"off":["crd-in"]}` wins over
it. The file is read at the bootstrap and at the flags refresh (every 10 min in the foreground), so removing the opt-in is
not instant; the instant brake is `~/.claude-remote/crd.off` on the server. With crd-in off every write into the terminal
is what it was before (`ChatThroughCrdTest.withCrdInOffEveryWriteIsTodays`).

- **What goes there.** Only the chat's own controls: a message of the input field, a slash-command
  chip, a snippet and the Esc button while the chat view is shown. Everything else stays on its way: model and effort switches,
  `/login` and its code, `/limit-reset`, terminal keys, an empty Enter (only the terminal view sends one), the "y"/"n"
  buttons, the dialog card (its own script over exec, [architecture.md](architecture.md#dialog-cards)), the command palette,
  Jarvis, the watch and the notifications.
- **Not beside an old shell.** While a closed shell of the session may still deliver what was typed into it, the message is
  refused, never put off or typed into the terminal instead ("Coming back sooner").
- **The frame.** One IN = one whole message (`<text>\r`) or one Escape byte, at most 32 768 bytes with the Enter
  (`CrpInputText`; a longer message takes the terminal). Line ends become `\n`, other control characters go. `iseq` counts per
  connection across all sessions and is allocated and written under one lock (`CrpLink.input`); `exp` is the daemon's clock
  when the user pressed send + 10 s (Escape 4 s); that clock = `WELCOME.now` + the time since, the greater of the monotonic and the
  wall one (`Stopwatch`: a sleeping computer stops the first). The daemon types it and answers with one INACK (`docs/crd.md`). The layer always offers the feature
  `in.once`, so switching crd-in never reconnects, and an IN goes out only when the daemon took it: without it IN is `E_PROTO`,
  a strike for the whole server.
- **The way** (`ClaudeControlService.deliver`). crd-in on, the connection up and `in.once` negotiated ⇒ crd, else the terminal; a
  message never waits for a connection. After crd the terminal is used only when not one byte of the frame left
  (`CrpNotSent`) or for the refusals of `CrpInOnce.REFUSED_STAGE_A` (`E_BUSY`, `E_TMUX_SOCKET`, `E_OFF`, `E_SHUTDOWN`: the daemon did
  not look at the pane), and only in an ACTIVE tab — never after a code read from the screen (`E_DIALOG`, `E_NO_PROMPT`, which may
  be a dialog nobody recognised, `E_DRAFT`, `E_PANE_MODE`), `E_PANE_CMD`, `E_IN_EXPIRED`, an unclear answer or none. No
  answer = unknown: at once when the connection ends, after 25 s at the latest.
- **One queue per tab, with or without crd** (`Lane.turn`): messages, chips, model, effort, `/login` and its code, `/limit-reset`, keys
  of the bars and checked replies never type at once. Only the terminal's own keys go past it. Model, effort and `/login` take crd too.
- **A dialog gets no Enter.** What the app types itself looks for a dialog (`APPROVAL_NEEDED`, or an announced permission or
  question) before every write and again before the Enter, and says "Nedošlo: Claude čeká na odpověď v dialogu"; a text already in
  the field holds the next ones back. Shift+Tab from the chat follows the same rule (it approves an edit). "Všem" leaves such
  tabs out and says how many. A dialog denied on another terminal leaves no hook
  event, so before the first write a pending one is looked up on the screen by an exec (`ReplyGuard.inputBoxCommand`; unreadable = it
  still waits). Known limit: the app may learn of a dialog late; crd reads the screen itself. The user's own Enter ("y"), the terminal and `ReplyGuard` stay.
- **A crd tab under the chat** (`sendChatKey`) has no terminal to type into: text and Escape go by `in.once`, Enter as a checked answer
  (`sendReply`), any other key and the login code are told unsent in the chat. The login card stays until its code was sent.
- **Nothing blind after "Možná došlo".** While such a message of a tab is not settled, its text may still wait in Claude's field and
  the next Enter would send both. So no text of that tab is typed into the terminal (crd checks the field itself and may go on)
  until the user takes the message back or throws it away, or crd delivers another text (`ChatOutbound.unclear`).
- **Age.** A message lives 10 s from the press, an Escape 4 s, in the queue and on either way, a suspend of the device included; then
  it is "Nedošlo: vypršel čas na doručení" and only the user can send it again.
- **A tab that is not ACTIVE** may use crd when it was ACTIVE since the app started or the last reconcile round listed its
  session, unless its rename is uncertain, its close waits out the undo window, claude is being restarted, an account switch is
  pending, or a dialog is open (`SessionOrchestrator.reachableWhileDown`). An ACTIVE tab with an uncertain rename uses its terminal:
  its name may belong to nobody.
- **One queue per tab.** One message at a time; a message sent after the connection went away waits for the one still running
  in crd, and an IN waits for a message still being typed. A checked reply (`sendCheckedReply`) takes the same turn and gives up
  after 8 s ("cannot be verified", nothing sent).
- **What the chat shows** (`ChatOutbound`, in memory; `OutgoingStrip` above the field): "Odesílá se" after 500 ms, "Nedošlo: …" or
  "Možná došlo, zkontroluj v přepisu" with "Vrátit do pole" (joins the draft) and "Zahodit". Refusals of the terminal's way
  are shown there too, with crd-in off as well. The activity goes to WORKING at `applied`, unless a hook event came since.
- **Known limits.** Keys typed into the terminal and other devices may mix with a message between its paste and its Enter (the
  daemon looks again before the Enter). The daemon recognises Claude's screen by its version; an unknown one is refused. The
  terminal's way is not changed by this: a short message plus Enter typed into an ACTIVE tab whose dialog has just opened still
  answers that dialog (finding N7, open).

### Terminals over crd (`term.pty`, batch B7)

Off by default. On for a server only while crd is on there and `client-flags.json` lists `crd-term` (every app) or
`crd-term-desktop` (the desktop app alone); `off` wins. Off: `touch ~/.claude-remote/crd-term.off` on the server ends the
terminals within a second and leaves the rest of crd; `crd.off` ends all. A server without tmux 3.5a refuses (`docs/crd.md` "term.pty").

- **Who does what.** `CrpTermLink` (`crp/term`) is one tab's terminal on the wire: SUB, the image lock, one TIN after another, ACKs,
  healing. `CrdTabs` (`service/term/TerminalPath.kt`) decides which path a tab has, under the tab's own lock: crd or SSH, never
  both. `CrdTerminals.kt` is the contract between them. The sink is called in order and without the link's locks;
  what is known of lost keys is told before `ended`.
- **One terminal on the display.** Only the tab the user sees has a SUB. Under the chat, in the background and behind another tab it
  ends, and the tab stays ACTIVE. A key for such a tab is dropped and said so above the terminal. Each way back brings
  a whole new image, so no tail is replayed.
- **Leaving the display under a key.** An answer to a dialog hides the terminal that showed itself (WORKING ends the switch), so a
  key taken while LIVE keeps its gen: the UNSUB waits until the daemon has answered every such key, at most 1 s
  (`CrpTermLink.LEAVE_MS`). Nothing new is taken, shown or ACKed meanwhile, and a new size waits for the way back. Shown again within
  the second (chat, tab switch, kick), the same gen goes on: the keys, then a `renew` image, then new keys; behind a refusal that came
  before the return a new gen starts. One that comes after it (`E_BUSY`, `E_TIMEOUT` …) does not hold the image back, for the emulator
  is empty: the image comes by itself and the keys go on behind it, but after a key that may have arrived only with "Pokračovat". After the second, on a lost connection, when crd-term is switched off or the session is gone, what never went out is told as
  "neodesláno" and what has no answer as "možná nedošlo". Nothing is ever sent again. Closing the tab ends the gen at once: there is
  nobody left to tell.
- **Only a key that was taken changes the tab.** `CrdTermLink.text`/`bytes` say whether the link took the keys. Refused at once (no image
  yet, behind a lost key, halted, healing, a key the daemon has no name for), the send sets no WORKING and does not re-arm the prompt
  detector: the dialog waits on, and its terminal stays with the reason above it. Taken, but told "neodesláno" later (`lost`), the state
  from before the key comes back with its prompt, unless the activity, the prompt or a hook event has changed since; the hold of the
  notification does not, so the dialog may alert again. After "možná nedošlo" WORKING stays.
- **Typing at once.** Until the first image is ACKed nothing goes in. Printable text the user types into the emulator meanwhile waits
  (`CrpTermLink.early`; also from the switch until the platform's kick brings the SUB), at most 2 s from its first key (`HOLD_MS`) and
  1 KiB, and only while the app knows of no dialog. Once the image is worked in, the emulator's screen is read (`ClaudeInputBox`, the rules
  of `crd/internal/input/screen.go`): Claude's input box, at most 3 rows high, with the cursor in it, and no dialog
  below it or put aside above it = all of it goes in, in order and once, and what is typed on goes behind it. The cursor tells the box
  from one in printed text, below which another program may wait for a single key. Last the app is asked again: a dialog it has heard of
  meanwhile (a hook event, the transcript) is a no. In the box text without an Enter confirms nothing. An answer about an older screen
  or gen does not count.
  - Anything else drops all that waits, itself included, and says how many: Enter, Escape, Tab, Backspace, an arrow, a paste, Alt+a key,
    what the app types itself; no box (bash, vim, Claude's `!` mode, a dialog); 2 s over; the tab left,
    the connection lost, a new gen. Ctrl-C drops it too and goes by its own rule; the mouse and the focus drop nothing.
  - A lost key is a hole: what follows is refused until 1 s has passed without a key (`QUIET_MS`), so no Enter sends the rest of a
    cut text. Every refused key is in the count of the line above the terminal ("Neodesláno (20×)").
  - Known limit: a dialog that opens between the look and the daemon's write gets the text, as it gets any live key. The look is at
    an image the daemon took half a round trip before, and the keys take the other half: a whole round trip and the emulator's work.
    With `term.see` (crd 0.5.0) the text says that it belongs into the box, and the daemon looks again as it writes ("What the
    user saw"). Without it text with a digit of any script is not held at all: in the dialogs of Claude 2.1.358 only digits answer without
    an Enter (Bash 1-4, Edit 1-3, a plan and a question 1-2), and a held "1" approved a tool the user had not seen. The digit takes all the
    text around it with it, as in "ab1" or "mam 2 body". Letters that get into such a dialog may move the choice (j, k), tick a box (a
    space), go into its free field, or put the dialog aside and stand in the input box; the app does not tell of a key a dialog swallowed.
- **What the user saw** (`term.see`, `docs/crd.md`). What the user types into the emulator says what the display showed at the press
  (`ClaudeInputBox.seen`, `TIN.see`), and the daemon writes it only while the screen still shows that. The display is read behind the
  emulator's work, at most every 100 ms, and no key waits for it.
  - `box`: Claude's input box with the cursor in it (any height, clipped, `!` mode, below a dialog put aside). `none`: no dialog
    the user could answer: a shell, an editor, a screen it does not know, or a display not read yet. So the first key behind a new image, which
    comes before the first look, answers no dialog. Keys and pastes say both; a click, a drag and the wheel say nothing (crd ends the
    connection for it, `docs/crd.md`).
  - `dialog` with the sum of its rows and options, `part` when its top edge is not on the display (`docs/crd.md`): only what may approve says it (`CrpTermRun.answers`): a digit 1 to 9 (also of full width) outside of an escape sequence, an Enter, Ctrl+Enter,
    Shift+Tab, and a paste with a digit or an Enter. Shift+Tab approves an edit and a plan. Every key was tried on every kind of dialog of Claude 2.1.358, the table is in
    `docs/crd.md` ("What answers a dialog"); a click of the mouse can approve too and is not covered. `j`, `k` and the arrows move the choice and a space ticks one, so those may still reach a dialog that came meanwhile.
  - A dialog counts as seen 300 ms after it came on the display (`SEE_MS`); a key before that names what was there before it. So the box
    counts that long after it has gone. The box itself, or that a dialog is gone, counts at once.
  - The keys of the bar and the palette say the same as the keyboard: the mode button (Shift+Tab), "y" and Enter, and so does the text of a message with its Enter
    (`ClaudeControlService.sendClaudeCommand`, `typeKey`), a command typed key by key (`sendSlashCommand`) and the code of a login (`submitLoginCode`). Ctrl-C alone and an Escape or an arrow
    from outside the terminal say nothing.
  - `E_TERM_SEEN`: "obrazovka se mezitím změnila", counted and handled like any refused key: a new image by itself, 1 s without a key,
    nothing sent again. So an answer within 300 to 400 ms of a dialog's appearance is refused.
  - An answer to a `part` is one: a further digit or Enter is not sent ("dialog není vidět celý a jednu klávesu už dostal…", `CrdTabs.CUT`) until the display
    changes or 1 s has passed without a key. The next dialog may look the same down there, and a second press, or a key held down,
    would approve it. Another size of the display shows another part of the same dialog, so around the answer it does not count as a change.
    Where the pointer is on an option with the user's own words (`CrpSee.words`), digits belong to them and all of the text goes in; the Enter behind it is an answer.
  - A second Enter for the very same dialog within 1 s of the first, with no other key between them, is not sent either ("Enter už tu odpověděl…", `CrdTabs.TWICE`):
    the next question may be the same to the letter, with the pointer back on its first option.
  - Two such refusals in a row that nothing explains let keys in without `see` (`see off cause=mismatch` in the log), or a screen the emulator shows otherwise than
    tmux would lock the tab. One counts only when the key named the box or no dialog, the display still shows that as the refusal comes, and
    the key was sent after the refusal before it. What may approve never goes without, and neither does anything for a dialog: a dialog
    the two do not agree on is answered by Escape or by the card in the chat. It ends with the first key let in and with every change of the display.
  - Not covered: SSH and an older crd (at a round trip of 300 ms a live "1" pressed up to 0.15-0.18 s before the dialog was drawn approved it:
    crd 0.4.0 18 of 38 tries, SSH 17 of 50), a dialog whose options have no numbers (the question about a folder, a very narrow pane), the
    next dialog when it is the same to the letter and more than 1 s or another key later, or answered by a digit, or differs only in what Claude itself cuts off ("↑ 3 more lines").
- **Where lost keys are told.** Above the terminal while it is on the display. Else where the user is: in the chat of the active tab
  (`OutgoingStrip`), or above the terminal of the active tab, naming the other one. The line above their own terminal stays until
  that is shown.
- **Known limit (N2).** A dialog that ended elsewhere without a hook event, and the crd terminal is off the display: the button "y",
  Shift+Tab and single keys from the chat do not go in and say so ("Nedošlo: …"); a message such as "1" does. Over SSH all of them
  arrive. Opening the terminal is the way on.
- **Keys.** Nothing goes in before the emulator has worked in the whole image, or behind an answer that is missing or bad; the bar
  says so and "Pokračovat" goes on. A key whose fate is unknown is never sent again; "Zobrazit" shows such keys, from memory only.
- **crd is lost.** The link tries to heal for 10 s of a usable network, then the shown tab goes on over SSH; a tab off the display is decided when it is
  shown. For 30 s crd is not tried again.
- **Back to crd.** By a quiet terminal that gets its whole first image behind the SSH one and only then takes its place and closes the
  shell: at once on a switch to the tab, or while the user only looks (crd up for 30 s, no key for 10 s; a tab that is on SSH only because crd came after its shell does not wait the 30 s: within a second of its shell having taken all input); at most once in 2 min.
  An image that comes just while the shell takes an answer of the emulator, or when the view got another size, is refused, and the next
  one is asked for 250 ms later, up to 4 times in a visit (the first switch to a tab attached off the display does both: tmux asks for
  the colours when its client gets another size). Input is still waited for.
  After `E_TERM_TMUX` or `E_TERM_FAULT` the tab does not try until the server's next `onReady`, or for 30 min.
  Not while input the shell took has not landed in it (`SshManager.inputLanded`), and the end of its input is one step with that
  check (`endInput`), so the way back drops none. Written is not landed: a shell closed within 50 ms of the last write lost the end of
  100 kB, the Enter too. Once all is written the server is asked on the same transport (a `direct-tcpip` open to port 1, no session
  channel): its answer comes behind the input. sshd still has to pass that through the pty to tmux (measured 2 MB in 0.9-1.8 s, 4 s
  on a loaded box, and a close cuts the last ~18 kB), so the input counts as landed 1 s and 5 ms per kB after the answer.
  The emulator's answers (`SshManager.sendReply`) are written first but not waited for: only the shell's own tmux client asks, and it
  goes with the shell; one that asks without end would keep the tab on SSH.
  A move of the mouse without a button (`SshManager.sendHover`) is no typing either: a pointer over a pane that reads the mouse would
  keep the tab on SSH for good. Once the image is asked for no such move goes to the shell, and the shell closes only when the ones it
  took are written, so none is cut. Every other report of the mouse is input like a key.
  Input taken meanwhile starts that anew; no answer in 10 s = asked again at the next look, and the shell stays. It is asked only when
  somebody wants to close the shell: when the tab leaves the display, and at a look for the way back. An attempt does not wait: the
  tab stays on SSH and looks again every 5 s, over a slow link as long as the input takes. That ends either way: a piece not written
  in 5 s, or a dead link, loses the shell as any lost connection. Closing the tab drops the queue.
  The background park asks the same and lets such a shell go 5 s later; a replaced orchestrator (`shutdown`) waits for it up to 10 s,
  then closes all the same. The other closes without the user's word (`autoReconnect`,
  the sweeps, the ET carrier) only take a shell that is dead already or never was the terminal.
- **The label** ("Tailscale · crd") names what the exec transport rides (`ConnectionRegistry.execVia`), set at the attach, on the way
  back from SSH and at every `onReady` (the exec transport may have moved).
- **The log says where a tab went** at every switch: `goes through crd`, `goes through crd now, …` or `stays on SSH: <word>`, the same
  word once in a visit and at most once a minute: `own-path` (ET, mosh, a forced SSH shell), `crd-not-ready`, `crd-refused` (for 30 min),
  `crd-<code>`, `returned-lately` (2 min), `shell` (being built), `input` (it has not landed yet), `reply`, `typing` (a key in the last
  10 s), `hidden` (the chat), `no-link`. `image-<word>`: crd was free to go, but the image on its way was not taken, for `input`, a
  `reply` or a `mouse` report the shell was just taking, a key (`typing`), another `size`, the user who `left`, a session `renamed`,
  or any word above.
- **The mouse without a button** (SGR 35, JediTerm 3.64 says 3) is sent only to a crd with `term.see`: one at a time, at most every
  100 ms, the last one wins, none is told. crd 0.4.0 refuses it, and with modifiers every crd does. Drags and the wheel always go.
- **An answer of the emulator** belongs to the tab whose output asked (`SessionOrchestrator.emulatorReplied`). That output may wait in the
  emulator's queue while the user goes to another tab; then the answer is dropped, or the program there would get it as keys.
- **Unknown keys** are refused here (`CrpTermKeys.KNOWN`, the daemon's table), for a refusal of the daemon would stop the input.
- **The start of the app.** Tabs connect before crd is up, so they get SSH shells. When crd is ready (`CrdTerminals.onReady`: the
  connection came up or the switch went on) they go over in the same two ways. A forced SSH shell, ET and mosh stay.
- **Numbers.** `attached` in `data/60s` counts also the tab whose output comes over crd now.

Tests: `CrpTermLinkTest`, `CrpTermHealingTest`, `CrdTabsTest`, `CrdTabWiringTest` against fakes, `TermCrdIntegrationTest` with the
real daemon and tmux (`CRD_OLD_BIN` = a crd 0.3.0 for the daemon without `term.pty`; skipped without it).

### Small commands over crd (`rpc.cmd`, batch B7)

Off by default. On for a server only while crd is on there and `client-flags.json` lists `crd-cmd` (`Effective.crdCmd`); `off` wins,
at the bootstrap or within 10 min. The instant brake is `crd.off`. It needs a daemon that offers `rpc.cmd` (0.5.0); an older one is
sent none of these tags, `logship` included. The app always asks for the feature, so the switch never reconnects.

- **What goes there.** `TaggedExec.CMD`: the reads `manifest.read`, `close.state`, `closed.list`, `sess.list`, `pane.probe`, `dir.list`,
  `cmds.list`, `history.list`, `accounts.list`, `omc.status`, `claudemd.read`, and the writes `fav.write`, `fav.move`, `claudemd.save`,
  `logship`. Limits, templates and `exp`: `docs/crd.md` "rpc.cmd". `ExecPortTableTest` has every site.
- **What never does.** `pruneStaleTabs` (it forgets tabs by what it reads), the full account list, usage, and everything that makes,
  renames, closes or restores a session.
- **One way.** `CrpLayer.route` asks for the switch, `CrpRemoteExec` asks the connection for the feature, and `crpNext` alone decides what
  follows an answer, for `ConnectionRegistry.execRun`/`execRead`, `crpWriteOnly` (the log) and `CrpFirst.read` (the places with a session
  of their own). Stage A gets the caller's time minus what crd took. The seven older tags keep the rules above.
- **Time for Stage A.** A one-off read gives crd its time minus twice the floor of an open on the route (Cloudflare 3 s, LAN 0.6 s: to
  open and to answer), but at least half of it. So a crd that goes silent never turns a read into "no answer" while SSH works;
  for `close.state` that would make a session again that another device closed. A periodic read gives crd all of its time.

| crd said | one-off read | periodic read | `claudemd.save` | `fav.*` | `logship` |
|---|---|---|---|---|---|
| it did not run | Stage A | Stage A, skipped when crd is full | Stage A | Stage A | fail |
| `E_EXPIRED` | – | – | Stage A | Stage A | fail |
| unknown: lost, timed out, `E_OUTPUT`, `rc < 0` | Stage A once | skipped | Stage A once, the same save | fail | fail |
| a negative answer | confirmed on Stage A | confirmed on Stage A | – | – | – |

- **A negative answer** (no such session, a tombstone, an open tab missing from a listing, no CLAUDE.md) is never acted on until Stage A
  says the same. A confirmation that cannot run is "unknown", never "not there". A clear positive one is a parity mismatch;
  the second in a row puts the tag on Stage A for a while ("Parity" above).
- **A write whose answer was lost** may run until its `exp` (at most 15 s). `WriteFence` holds back every other write of its group (`fav`,
  `claudemd`, `logship`) on that server, over either way, until 2 s after it; a rename waits for `fav`, for it moves the mark. The same save
  of CLAUDE.md goes to Stage A at once. The fence is in memory: an app that ends forgets it, and another device does not know of it.
- **Priority marks.** A write without an answer is not repeated; the store takes the wish back and says so, and the next tap for that name is
  always sent.
- **The log** (`LogShipper`). Over crd a flush goes in pieces of whole lines of at most 16 KiB; every other way it is one call, as before. The
  first piece that fails ends the flush, the rest goes back to the front of the buffer, and the next flush goes whole over Stage A, after the
  fence. A lost piece can be in the file twice. `logship` never starts a crd connection and never writes a line of its own:
  ` | logship fail=<n>` at the end of the next `exec stats` line is all.
- **Clocks.** `exp` is the monotonic end of the call plus the smallest measured distance to the daemon's clock, so a jump of the wall clock
  does not move it. After a sleep the monotonic clock did not count (a phone, a desktop) a write expires early: it certainly did not run
  and goes to Stage A with the rest of its time. After the second one in a row all writes of that connection do, for 30 min.
- **A history that is not whole.** `ClaudeHistoryScanner.buildCommand` ends with `__CR_HISTORY_END__` only when no program behind the list (`find`,
  `grep`, `sort`, `head`, `cut`, `tail`, `jq`) was killed, ran out of memory or failed to start (status 126 and more; not SIGPIPE), and
  an empty list only when `find` read every directory. A transcript `jq` cannot read costs its own row or preview only. The scan has
  30 s (crd 27 s of them on Cloudflare, 7.5 s measured over 366 transcripts at load 39). Without the
  line crd's answer is asked for once on Stage A (no parity mismatch); when that has none either, or nobody answered, the history shows
  what came and says "Seznam je neúplný" with the server's name. The same holds without crd
  (`TestCmdHistoryListsUnderMemoryPressure`, `ClaudeHistoryScannerShellTest`).

Tests: `CrpFirstStateTest`, `CrpFirstTest`, `WriteFenceTest`, `CmdTagSitesTest`, `CmdOverCrdSitesTest` against fakes, `CmdCrdIntegrationTest`
with the real daemon, `TestCmd*` in `crd/internal/itest`.

### Reconcile

One `ServerReconciler` loop per server (every 15 s, foreground only; on-demand rounds
for `checkClosed` / `checkUuid` / `capability`) runs ONE exec for all tabs of the server
(`ManifestCommands.reconcileAll`). The loop's round is periodic (its fallback to a tab transport skips a slot that
still settles, see "Who waits for a settling slot"); the on-demand rounds are one-offs and wait for it. The output is a list of sections, each closed by
`__END_<section>__ rc=<status>`; a section that is missing (output cut off) or failed is
UNKNOWN and unknown never forgets anything. Sections: the tombstones and manifest under
the shared lock, `tmux list-sessions`, ONE `list-panes -a` (restricted to the tabs' names
by whole-name match), ONE `ps` table, and per claude-named process its exe, the CAP
facts and (when it has a `sessions/<pid>.json`) the session id if its transcript exists,
the young `opened.d` markers, and `fav`: one `FAV <tmux name>` line per line of
`~/.claude-remote/favorites` (the priority sessions, see `docs/architecture.md`), read
without a lock (every write replaces the file by `mv`), a `\r` dropped; a missing file is
the known empty set, an unreadable one or anything but a regular file (a symlink; a FIFO,
which would hang the round on its `open`) fails the section (unknown: this device keeps its
copy). `onRound` hands every complete round to the app with the time its exec was SENT,
read from a monotonic clock shared with `FavoriteSessionsStore` (`MONOTONIC_MS`; a wall
clock set back made every round look older than the last answer), and the store drops a
round started before the server's last answer to this device's own write. The section adds
no exec and no channel.
Per tab the result decides:

- **forget**: tombstoned AND absent from `list-sessions` AND at least one other live
  session of ours exists — one starting with the box's own prefix `claude-<server>-` or the default
  `claude-server-` (`TmuxNameParser.livePrefixes`, compared as fixed strings; dávka D6-K, the same set for the
  remote scan's prune and the manifest push's guard) — a dead tmux server never counts as proof. Before D6-K
  only `claude-server-*` counted, so on a box named otherwise forget and prune never ran. drift.sh (marker v19,
  D6-S) adopts, counts and relaunches the sessions of `claude-server-` and, with proof that they are the app's
  (claude runs in the pane, or the app's `sessions.json` has the name — kolo 3, B1), those of each valid line of
  `~/.claude-remote/prefixes`, which the restore installer writes for a box with another name (see
  `docs/architecture.md`, "Server-side scripts"); `cr-session` and Jarvis still know only `claude-server-`;
- **adopt the real session id**: the shallowest process of the pane's subtree that has a
  session file wins (the manifest is the weaker fallback); an id already owned by another
  tab is refused;
- **CAP**: per the contract above.

`checkClosed` waits, looks, and when the session is still present looks once more 5 s
later. This replaces the per-tab 15 s loop (two execs per tab) when the reconciler is
wired. A tab is forgotten only while it is registered, the forget runs to the end even
when it unregisters the last tab of the server (which stops the loop), and a forget that
throws leaves the tab registered for the next round. `checkUuid` only adopts an id; it
never forgets. Names that tmux no longer lists are dropped from the pane filter.
`PersistenceClosures.recentlyClosedLocally(serverId, name, withinMs)` answers
whether THIS device closed the tmux session (recorded by `forgetSession`).

## Per-server bootstrap and background hooks

### Bootstrap (`ServerBootstrap.kt`)

`DefaultServerBootstrap` brings one server to the state the app expects with **one
exec** and remembers the result. In order, the script runs: (1) read
`~/.claude-remote/client-flags.json` (bounded, delimited); (2) the legacy Stop-hook
ensure, unchanged; (3) hooks v2: **read their state**, or install them when this run
carries an explicit request; (4) the streamd script. Output sections are delimited
(`===CRB ...===`), and the run counts as complete only with its end marker.

- `ensure(serverId)` is single-flight per server in the bootstrap's own scope (a
  cancelled caller does not cancel the work) and memoized for 6 h; `invalidate`
  forgets the memo (the notify watcher does it after a reconnect and then ensures
  again, which repairs a settings file rewritten meanwhile).
- A failed run (no exec, timeout, truncated output) backs off 10 s, 20 s, ... up to
  5 min; `ensure` inside the backoff returns at once and never throws. A step that
  reports its own failure (`HOOK_FAILED`, `HOOKS_V2_FAILED`) is logged, not retried
  on a timer.
- Transport: the exec channel first; when it is not usable (any reason but a
  timeout) a fallback over a tab's session.
- `refreshFlags(serverId)` re-reads only the flags (meant for every 10 min in the
  foreground).
- **Force-off is decided on the server**: the same script reads `client-flags.json`
  with python and skips the hooks v2 install when `hooks`, `pool` or `exec` is in
  `off` (`HOOKS_V2_SKIPPED_OFF`); the client applies the same list through
  `CommFlags.applyServerOff`. A file that is not valid JSON, or has the wrong shape,
  switches **nothing** off and is logged as `CommFlags: client-flags.json
  unparseable`. An absent file lifts an earlier force-off. A truncated output never
  changes the flags.
- Log: `Server bootstrap <name>: flags=<off|none|unparseable> hooks=<HOOK_*>
  hooksV2=<state>[/<result>] streamd=<STREAMD_*> (<ms>ms)`.

### Hooks v2

Installed only on request. One settings.json entry per event, each command carrying
the marker `claude-remote-ev v<N>` (`N` = `HookCommands.ENTRY_VERSION`):

| Hook | Matcher | `hook-ev.sh` argument |
|------|---------|-----------------------|
| UserPromptSubmit | - | `work` |
| PreToolUse | AskUserQuestion | `ask` |
| PostToolUse | AskUserQuestion | `askdone` |
| PermissionRequest | - | `perm` |
| Stop | - | `stop` |
| SessionStart | - | `start` |
| SessionEnd | - | `end` |

The legacy `Stop` entry (`claude-remote-notify`) is never modified: old app builds
rewrite it on any difference. The v2 `Stop` entry is a separate item with another
marker, so the legacy ensure leaves it alone (mixed fleets stay byte-stable).

The command in settings.json is
`: claude-remote-ev v1; H="$HOME/.claude-remote/hook-ev.sh"; [ -f "$HOME/.claude-remote/hookev.off" ] || { [ -x "$H" ] && "$H" <EV> >/dev/null 2>&1; }; exit 0`:
nothing can reach stdout (stdout of UserPromptSubmit and SessionStart is added to the
model's context), the status is always 0 (2 would block a prompt or a tool), and
`hookev.off` stops everything immediately without touching settings. Claude reloads
settings while running (measured with Claude Code 2.1.316: a hook added to the file
fired in an already running session within about a second; another version may behave
differently), so an install or removal reaches every live session of every account on
the server within about a second.

**Install respects the effective flags.** Settings keeps the install button disabled
(with the reason shown) while hooks are off for the server - by this device's
`comm_hooks`, by the legacy set, by a server-side force-off, or because `comm_pool` or
`comm_exec` is off (hooks need both). The Kotlin side drops a request made anyway and
logs it; the shell side skips the install (`HOOKS_V2_SKIPPED_OFF`) when `hooks`, `pool`
or `exec` is in `off` of `client-flags.json`. Both sides read only the first 4096 bytes
of that file, so a longer file is judged by the same prefix.

**Merge rules** (python on the server): the target is the real path of each
settings.json (`~/.claude` and each `~/.claude-remote/accounts/<a>/`; account files
are symlinks to the main one today and are never replaced by a regular file); one
flock, the same lock file as the legacy ensure; unparseable JSON or an unexpected
shape is `FAILED` and nothing is written; an entry of a newer version is `NEWER` and
nothing is written (builds never flap); per event list the non-canonical marked
items are taken out of their entries and the canonical entry appended; a foreign hook
that shares an entry with ours stays (only our items are removed, in install and in
remove), other entries are never touched. An item is ours only when its command
STARTS with `: claude-remote-ev v<N>;` (the shape the installer writes); a foreign hook
that merely mentions the name, say in a path, is left alone and does not count as a
version, and a `null` or non-object item in a hook list stays; before a write a backup `settings.json.claude-remote.bak.<epoch>` is made
(newest 5 kept); compare-and-swap on inode and mtime right before the replace (Claude
and OMC do not take our lock), up to 3 rounds; after the write the file is re-read
and every other top-level key and every hook that is not ours (also inside an entry that
carries our marker) must be unchanged, otherwise the backup is put back and the result
is `FAILED`. The backup is put back only while the file is still exactly what the merge
wrote; if Claude or OMC rewrote it meanwhile, the result is `FAILED` and their newer
write is left alone, unless what is in the file then already is our canonical state
(install) or holds none of ours (remove): that is reported as `EXISTS` and the marker
is written, so hooks that run are not reported as not installed. The CAP marker
`<config dir>/claude-remote-hookev.installed` is written after the replace (and on
`EXISTS` when missing). Output tokens: `HOOKS_V2_FIXED|EXISTS|NEWER|FAILED`,
`ACCOUNTS_MERGED=<n>`; removal prints `HOOKS_V2_REMOVE_FIXED|EXISTS|FAILED`; the
read-only probe prints `HOOKS_V2_STATE=INSTALLED|PARTIAL|ABSENT|NEWER|UNREADABLE`
and `HOOKEV_OFF=0|1`.

### `hook-ev.sh` contract

`~/.claude-remote/hook-ev.sh` (POSIX sh, rewritten only when it carries no version
>= its own: `# claude-remote-hookev-v1` plus a `marker-compat` line within the first
300 bytes; a file of this version is kept only when its size and, where `sha256sum`
exists, its SHA-256 match, so a damaged file with a valid header is rewritten):

1. Always exits 0; stdout and stderr are closed first thing. Linux only. Off switch
   `~/.claude-remote/hookev.off`.
2. Reads the first N bytes of stdin (4 KB; 16 KB for `ask`, 8 KB for `perm`, 256 KB
   for `stop`) and drains the rest, so Claude's writer never sees a broken pipe.
3. **Attribution.** `C` = `$CLAUDE_PID` (fallback: the nearest claude ancestor of
   `$PPID`; a process counts as claude when its comm is `claude`, or a version
   number and `/proc/<pid>/exe` points into `.../claude/versions/`). `P` = `pane_pid`
   of `$TMUX_PANE` (one `timeout -k 1 1 tmux -u list-panes -s`, answered into a file, not a
   pipe, so a hung tmux ends the hook within about two seconds). Emit only when `C == P`
   (`exec claude`) or `C` is a descendant of `P` with no other claude in between and
   `P` is not itself a claude (that `C` would be nested). Intermediate shells are
   fine: `bash -l -> bash -lc -> claude`, `sh -c "...; exec bash -l"`,
   `start-claude-*.sh`. The `session_id` on stdin must equal
   `$CLAUDE_CODE_SESSION_ID` when both are known (whitespace around `:` in the JSON is
   fine). **Main pane only:** the hook's pane must be the first pane of the session's
   first window (the one the app attaches to). With agent teams in tmux mode a
   teammate is a split pane of the same session; its hooks are dropped. Known limit:
   the hook compares with the first pane of the session's first window, while the app
   attaches to `=name:` (the active pane of the current window); today the two coincide
   (one window, one pane; teammates are created with `split-window -d` behind the lead),
   so a layout with a second window or a moved lead pane would need the comparison revisited.
4. No python on the path of `work`, `askdone`, `stop`, `start`, `end`. `ask` and
   `perm` use python only to shorten the questions or the tool, and still emit
   without it (empty detail).
5. Writes one line `claude-remote-ev <EV> <name_b64> <epoch_ms> <C> <extra_b64>`
   (under 1 KB, one append, file mode 600) to `~/.cache/claude-remote/events`; above
   20 MB nothing is appended. `extra` is UTF-8 capped at 600 bytes: `ask` = the
   questions with option labels, `perm` = `<tool>: <description|command|path>`,
   `stop` = `bg` when background tasks are pending, `start` = `source=<s>
   exe=<claude version>`. The script needs `mktemp` (its tmux answer goes to a temp
   file): with `/tmp` full or not writable every event is silently dropped, and a hook
   killed by SIGKILL leaves its temp file behind (the exit trap does not run).
6. Subagents and in-process teammates share the pid, pane and session id of the lead,
   so their `ask`/`perm` are emitted for the lead's tab; a teammate in its own tmux
   pane is dropped (see 3). A `PermissionRequest` for
   `AskUserQuestion` is dropped (the `ask` event covers it).

Limits: deny and Escape on a permission dialog emit no event at all, so a hook
approval ends only with the next event of that session or with the screen
classifier after attach (`NotificationService.hookApprovalSince` gives its age); an
account whose own settings file is a regular file (not today's symlink to the main
one) has hooks but no legacy Stop marker, so a live v2 `stop` leaves it in WORKING
after an approval was answered (known limit, accounts are symlinks today);
`background_tasks` is looked for in the first 256 KB of a Stop payload; managed and
project-level settings are not examined.

### Watcher and reducer

With `comm_hooks` on for the server, the per-server watcher channel also follows the
events file and `~/.claude-remote/forget.log`:
`tail -q -n 25 -F <notify> /tmp/claude-notify <events> <forget.log>` (`-n` is per
file; the `/tmp` path stays because claude-local sessions still write it). The
events file is rotated (over 1000 lines, keep 200) at most once per 24 h and before
`tail` starts; an append that lands between the rotation's `tail` and its `mv` is
lost, at most once per 24 h (events are hints, the screen classifier is the
fallback). The watcher holds its channel as a LONG permit of the server's exec
transport when exec routing is on for the server, otherwise a channel on a live tab
session, as before. With the flag off the command is the legacy one, character for
character.

`HookEventReducer` (pure, per server): dedup on `(tmux, event, ms)` (LRU of 2000);
order comes from the events file only, so an event older than the newest one seen
for that session changes nothing; `work` -> WORKING (and re-arms the prompt latch),
`perm`/`ask` -> approval needed with a start time, `askdone` -> WORKING, `end` ->
IDLE, `start` -> UUID re-check (nothing is adopted from a hook; it leaves a pending
approval alone, and a `start` right after an `end`, i.e. `/clear`, leaves the session
ready, not idle). A `stop` that finds the session still in APPROVAL leaves it for
WORKING (the legacy Stop marker then makes it ready); a live `stop` never overwrites
a session that is no longer in APPROVAL, because the legacy marker of the same turn
normally lands first and has already made it ready (`NotificationService.dispatchHookEvent`
asks the status service for the current activity). Without an approval a `stop`
flips to ready only when the event is old (a replay), because live the legacy marker
does it after the notification body is resolved. "Old" is 5 s plus the uncertainty of the measured
clock skew. A notification
for `perm`/`ask` is raised only for a session not in the foreground, only when the
event is younger than 10 min (60 s for an event stamped before the watcher's first
event, i.e. the replayed backlog of a cold start, whichever session it belongs to) and
only if no later event superseded it within a short settle time. One dialog is one
notification (`PromptDialogDedup`): while the announced hook approval is still pending in
the reducer (`approvalSince`), the screen detector's APPROVAL for that session is held back
even when it comes late (the phone log had it 35 s after the hook); the next hook event of
the pane (`work`, `stop`, `askdone`, `end`, or a new `perm`/`ask`) ends the pending approval
and the hold. A pending approval nobody announced (the active tab in the foreground, an old
replayed event) holds nothing back. In the opposite order (screen first) the hook event is
held back for 15 s, and the dialog counts as announced all the same, so a later screen
re-sighting of it is held as above; repeats from the same source pass. Allow and deny emit no
hook, so the reducer keeps an answered approval pending until the next hook event, and the hold
must never silence a real new request: it applies only while the hooks are live (the watcher's
tail is connected and the bootstrap has not reported `hookev.off`), it lasts at most 120 s after
the announcement (`HOLD_MAX_MS`: a dialog still up then alerts once more), and it ends when a
key sent from this app answers the dialog (also for a session that is CAP=0 by then) or when the
screen classifier reads the input box or the spinner on a screen that can show the dialog's fate:
the classifier saw the dialog (APPROVAL) since the announcement, or terminal output arrived 5 s or
more after it. A screen whose newest output is older is ignored: the hook may beat the drawing of
the dialog, and a tab's stream can lag the hook by seconds, so its spinner predates the dialog and
taking it for an answer let the late sighting of the same dialog alert twice. An unreadable screen
ends nothing. Known limit: the time is the time output reached this device, not the time it was
drawn, so a stream that lags the hook by 5 s or more and delivers the spinner from before the
dialog then still ends the hold, and the late sighting of the same dialog alerts a second time
(a duplicate, never a lost alert). Each screen detection logs
`detection APPROVAL source=SCREEN seq=<n> for <session>`.

**Working / ready of a session with hooks (CAP=1).** A session counts as CAP=1 once a
v2 event of its pane has been applied by the reducer since it was attached in this process
and was at most 60 s old (`InputPromptDetector.markHookEvents` from
`NotificationService.dispatchHookEvent`; a replayed duplicate or the hour-old backlog of a
cold start proves nothing about the hooks now). It ends when the session is removed, when the
bootstrap of its server reports `hookev.off`, and when the legacy Stop marker of a live turn
end arrives and no v2 event of the session (its own `stop` included, given 5 s to arrive from
the other file) came for 2 min: the Stop hook runs but the v2 hooks are silent. The check runs
only at a turn end because an idle session emits nothing for hours. For it:
the OMC statusline no longer drives working/ready (`parseClaudeWorking` returns null:
its `thinking` segment only means a thinking block within 30 s of a render the HUD
cache shows one frame late, so it froze "● Working" after a turn); the optimistic
WORKING of a send is set only for a submitted prompt (a CR outside a bracketed paste; a paste split
across sends counts to the end of its part, so a CR that ends such a part is no submit; a LF and
Shift+Enter's `ESC CR` are newlines in the draft), not for Escape, arrows, digits or
typing, except at APPROVAL: there a printable key or a lone Escape answers the dialog (a digit,
`y`, Escape = deny; an escape sequence such as an arrow or a terminal reply does not) and no
hook reports the answer, so it sets WORKING too and ends the hold of the screen alert; and
because an interrupt emits no hook, a WORKING session whose terminal stays silent for 10 s (the
spinner and the elapsed-time counter repaint continuously while Claude works) drops to ready,
logged as `No terminal output from <session> for <n>ms while WORKING and no hook stop: ready`.
The drop is armed whenever the session is set WORKING by an Enter from this app, by an answer
to an APPROVAL from this app, or by a hook event (`work`, `askdone`, and a `stop` that leaves an
approval). The silence counts only from the moment output can reach this device again: no
transport of the session connected (the watch then backs off up to 30 s between checks instead
of waking every second), or a check that comes far later than asked (the process was frozen),
restarts it, so a reconnect or a wake does not read the outage as silence. It never ends an
APPROVAL (a dialog is a silent screen). Sessions without hook events are unchanged
(statusline, every send sets WORKING, the UI's 45 s stale-WORKING decay). Known limits: after
an answer given in another client's terminal or on another device APPROVAL lasts until the
next hook event (no hook fires on an answer); a session whose last fresh event predates this
process (idle since before a cold start, or only in the replay) stays CAP=0 until its next
event; a pause of the spinner output of 10 s or more while the transport stays connected shows
ready early, and nothing but the next hook event or Enter brings back WORKING.

**Watch.** The routine snapshot push to the watch (`WearSync`, 400 ms debounce) is not
urgent (battery), except where the watch will announce something: a session ENTERS
APPROVAL_NEEDED from another known state, or ENTERS WAITING_FOR_INPUT with a `lastMessageAt`
other than the one it had when it was last seen waiting (a flip without a new message, e.g. the
silence drop, is dropped by the watch as a "stale flip"). Then the DataItem goes out urgent, at
most one urgent push per 10 s in all outside `pushNow()` (`WatchPushUrgency`,
`WatchUrgencyTracker`; logged as `Urgent push: <ids> entered WAITING/APPROVAL`). An edge stays
pending until a written snapshot that still shows the session waiting claims it (inside the
write lock, after the stale-sequence check), so a push that `collectLatest` cancels loses
nothing. A write the budget holds an edge back from puts nothing and schedules one write for when
the budget allows the next urgent push (`WatchUrgencyTracker.write`, logged as `Urgent push
deferred by the budget: write held back, another in <n> ms`); that write carries the change,
urgent. A write held back while that scheduled write waits or runs (its own write, or another
push's while it waits on a summary) makes it write once more when it is done
(`WatchDeferredWrite`), so a held back change never waits for the next unrelated push.
Putting the held back write routine would make the scheduled one carry the same bytes,
and Data Layer drops a DataItem identical to the last one, urgent flag and all. The tracker runs
on the monotonic clock (`SystemClock.elapsedRealtime`), so a wall clock step cannot hold writes
back. As a routine item the
"done" after a Stop hook reached the wrist 91 s late. The reducer and the "body before the
flip" order of the Stop path are unchanged.
`forget.log` lines (`[<utc>] forget: <name> (durable=N...)`, free text after
`durable=` tolerated) for one of our tabs that this device did not just close ask the
reconciler to check, after 3 s and once more 5 s later; a line is acted on once and
only while fresh, so the 25-line replay of every reconnect does nothing.

## Port Forwarding

Configured per server in `SshServer.portForwards`:

```kotlin
// Local forwarding (access remote service locally)
PortForward(type = "L", localPort = 8080, remoteHost = "127.0.0.1", remotePort = 3000)
// Result: localhost:8080 → remote:3000

// Remote forwarding (expose local service to remote)
PortForward(type = "R", localPort = 5000, remoteHost = "127.0.0.1", remotePort = 5000)
// Result: remote:5000 → localhost:5000
```

Set up during SSH connection, before the shell channel opens. With `comm_pool` on and an exec transport manager owning the server, the forwards live on the exec transport instead (registered once, again after every reconnect, and a forward whose bind failed is tried again on every 5 s watch pass), so they survive with no tab open.

## Security

- **Credentials** are stored in platform-specific encrypted storage (SharedPreferences / Properties file)
- **SSH keys** support PEM format private keys
- **Host keys** use TOFU (Trust On First Use) — one saved key per server, checked before authentication ("Host Key Verification")
- **No external servers** — all traffic goes directly to user's SSH server
- **Keepalive** — jsch `serverAliveInterval` (10 s, 2 misses by default; the app lengthens it in the background via `setKeepAlive`) prevents idle disconnections and detects dead links within interval x 3, over Cloudflare too (`TunnelKeepAlive`, C1)
