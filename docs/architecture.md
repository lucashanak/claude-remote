# Architecture

Claude Remote is built with Kotlin Multiplatform (KMM) and Compose Multiplatform, sharing the vast majority of code between Android and Desktop targets.

## Layered Architecture

```
┌──────────────────────────────────────────────────────────────┐
│                        UI Layer                               │
│  LauncherScreen  ConnectScreen  TerminalScreen  SettingsScreen│
├──────────────────────────────────────────────────────────────┤
│                     Session Layer                             │
│          SessionOrchestrator    TabManager                    │
│          ClaudeConfig           CommandFetcher                │
├──────────────────────────────────────────────────────────────┤
│                    Connection Layer                            │
│          SshManager    TmuxManager    MoshManager             │
├──────────────────────────────────────────────────────────────┤
│                     Storage Layer                             │
│          ServerStorage    AppSettings    PlatformPreferences   │
├──────────────────────────────────────────────────────────────┤
│                   WebView Terminal Layer                       │
│          xterm.js (shared HTML/JS) + platform JS bridge       │
└──────────────────────────────────────────────────────────────┘
         ↕ SSH/Mosh
┌──────────────────────────────────────────────────────────────┐
│   Remote Server:  sshd → shell → tmux → claude CLI            │
└──────────────────────────────────────────────────────────────┘
```

## Navigation

The app uses a state machine; its main screens, defined in `shared/src/commonMain/.../ui/App.kt`:

| Screen | Purpose |
|--------|---------|
| `LAUNCHER` | Server list, active sessions, add/edit/delete servers |
| `CONNECT` | Folder picker, Claude mode/model config, tmux session selector |
| `TERMINAL` | xterm.js terminal with session dropdown and controls |
| `SETTINGS` | Terminal, Claude defaults, connection, security preferences |
| `LOG_VIEWER` | Debug log viewer (FileLogger output) |
| `DIRECT_CONNECTION` | Pairing with a server's crd, its network entry and the paired devices (`docs/connection.md`, "The screen “Direct connection”") |

**Flow:** `LAUNCHER → CONNECT → TERMINAL` (main path), `LAUNCHER → SETTINGS`, `SETTINGS → LOG_VIEWER`

**New session** (`newSessionTarget`, `App.newSession`): from the terminal straight to Connect on the shown session's
server; from the Launcher's "+" to the only server, a choice of servers, or the new-server form when there is none.

**Back** (`ScreenNav`) returns where the user came from. On the Launcher it first clears a search or status filter
(`LauncherSearch`, held by App), then hides the app (`moveTaskToBack`): the activity, its orchestrator and connections
live on as after Home. `MainActivity` is `singleTop`, else the icon would start a second one over a task that a
notification had started.

## Data Models

### SshServer (`model/SshServer.kt`)

Represents a configured remote server with all connection and Claude defaults:

```kotlin
@Serializable
data class SshServer(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val authMethod: AuthMethod,          // PASSWORD or KEY
    val password: String? = null,
    val privateKey: String? = null,
    val preferMosh: Boolean = false,
    val defaultFolder: String = "~",
    val recentFolders: List<String>,     // Last 10 used folders
    val defaultClaudeMode: ClaudeMode,
    val defaultClaudeModel: ClaudeModel,
    val portForwards: List<PortForward>,
    val favorite: Boolean = false,
    val startupCommand: String = "",     // Executed after SSH login
    val snippets: List<String> = emptyList()
)

data class PortForward(
    val type: String,       // "L" (local) or "R" (remote)
    val localPort: Int,
    val remoteHost: String = "127.0.0.1",
    val remotePort: Int
)
```

### ClaudeSession (`model/ClaudeSession.kt`)

Represents an active terminal session:

```kotlin
data class ClaudeSession(
    val id: String,
    val server: SshServer,
    val folder: String,
    val mode: ClaudeMode,
    val model: ClaudeModel,
    val tmuxSessionName: String,
    val connectionType: ConnectionType,
    val status: SessionStatus = CONNECTING,
    val connectedAt: Long
)
```

Computed properties:
- `tabTitle` — `"serverName:folderName"` for display in session dropdown
- `durationText` — Human-readable age (`"5m"`, `"1h23m"`), shown in the launcher; the session drawer shows the time since tmux's last activity instead (`ui/LastActivity.kt`)

### Enums (`model/Enums.kt`)

```kotlin
enum class ClaudeMode(val displayName: String, val flag: String?) {
    NORMAL("Normal", null),
    PLAN("Plan", null),
    AUTO_ACCEPT("Auto-accept", "--auto-accept"),
    YOLO("YOLO", "--dangerously-skip-permissions")
}

enum class ClaudeModel(val displayName: String, val value: String?) {
    DEFAULT("Default", null),
    OPUS("Opus", "opus"),
    SONNET("Sonnet", "sonnet"),
    HAIKU("Haiku", "haiku")
}

enum class ConnectionType { SSH, MOSH }
enum class AuthMethod { PASSWORD, KEY }
enum class SessionStatus { CONNECTING, ACTIVE, DISCONNECTED, ERROR }
```

## Session Lifecycle

### Launch Sequence

```
User taps "Launch Claude"
  │
  ├─ SessionOrchestrator.launchSession()
  │    ├─ Create ClaudeSession object
  │    ├─ TabManager.addTab(session)
  │    │
  │    ├─ SshManager.connect(server, onOutput, onConnectionLost)
  │    │    ├─ JSch auth (password/key)
  │    │    ├─ Host key verification (TOFU, before authentication)
  │    │    ├─ Port forwarding setup
  │    │    ├─ Open shell channel (xterm-256color PTY)
  │    │    └─ Start streaming read loop
  │    │
  │    ├─ Wait 500ms for shell prompt
  │    ├─ Execute startupCommand (if set)
  │    ├─ Send tmux new-session command
  │    ├─ Send claude launch command (folder + mode + model flags)
  │    │
  │    └─ Session is ACTIVE
  │         ├─ Output → onTerminalOutput → WebView → xterm.js
  │         └─ Input → JS bridge → sendInput → SSH channel
  │
  └─ Navigate to TERMINAL screen
```

### Auto-Reconnect

When the SSH read loop detects connection loss:

1. Emit yellow warning message to terminal
2. Attempt reconnect with exponential backoff (2s, 4s, 6s — max 3 attempts)
3. On success: reattach to existing tmux session, replay 256KB output buffer
4. On failure: emit red error, set session status to `DISCONNECTED`

The tmux name it attaches is the tab's CURRENT one, read at the start and again before every attempt: the session a
lost shell hands over is the row its connect saw, and a rename since then (`renameTmuxSession`, also one that lands
between two attempts) changed the name in the tab, not in that snapshot. Only the name is taken from the tab.

### Server-side scripts and the tmux socket guard

`SessionPersistenceService.INSTALL_RESTORE_COMMAND` installs three scripts in `~/.claude-remote` (on the first
launch per server and app run, `persistLaunched`) whose marker (`claude-remote-restore-v<MARKER_VERSION>`) is missing, each
written to a temp file and renamed into place (never `cat >` over a script a running bash may be reading). Since v20
all three temp files are written first and the three renames follow back to back, the output lines only after them
(kritika E H10: an install cut short between two renames left a box on two versions until the next launch; now only
one killed within the window of the three renames can):

- `restore.sh` (boot unit, and drift's self-heal) recreates sessions from the manifest;
- `drift.sh` (user timer, every minute) reconciles the manifest with live tmux and relaunches what died;
- `tmux-sockheal.sh`, which the app's tmux anchor (`ClaudeConfig.buildTmuxRunCommand`) runs before any
  command that may create a tmux server.

The installer (~80 KB) is never the exec request itself: it goes on the stdin of the short `INSTALL_RESTORE_EXEC`,
paced 4 KB / 20 ms like every upload, and runs only once its end line arrived, so a transport lost midway runs
none of it; it counts as installed only when it exits 0. The restore unit counts as present when it runs our
`restore.sh` (an earlier check looked for a text the unit never had, so every install rewrote it and ran
`daemon-reload`). As one ~80 KB request (23 KB compressed) through the Cloudflare tunnel it was followed by an exec
transport that opened no more channels until it died (dávka C, K-1). The app's other big scripts go the same way
through one helper, `StdinScript` (dávka D3): the close (~6 KB, with its fallback on a connection of its own), the
close facts (~6.5 KB), the restore of a closed session (~10 KB) and the `cr-session` install (~40 KB; its fallback
without an exec transport still sends it as the argument). The request is `StdinScript.EXEC` (170 B), which reads
the whole stdin and runs it (`eval`, in a subshell with `</dev/null`) only when its end line `# claude-remote-stdin-end`
arrived, then prints `__CR_END__<status>` and exits with that status; a stdin cut anywhere runs nothing
(`__CR_TRUNCATED__`, exit 97). An answer without the marker is never a success: the close falls back (safe to repeat),
the close check reads it as unknown, the restore as Unknown, the install as failed. The script bytes are the builders'
unchanged (`cr-session`'s SHA-256 too). `ExecArgumentSizeTest` holds every exec request it renders (a hand-written
list; the four through their production callers) at 4 KB or under, with named exceptions (bootstrap, hooks v2,
streamd, the reconcile of many sessions, the ET server install) that may not grow, and each of them at 12 KB or under
after deflate (K-1 lost a packet of more than 16 KB compressed; the biggest today, the bootstrap with the hooks v2
install, is 9.4 KB).

All three carry the same **socket guard**. A tmux server whose socket file (or whole `/tmp/tmux-<uid>`
directory) was deleted keeps running but answers nobody; on 2026-11-02 drift then saw no sessions,
`restore.sh` started a second server and every session was relaunched into it as a duplicate. The guard
counts the servers *listening* on the exact path `realpath(${TMUX_TMPDIR:-/tmp})/tmux-<uid>/default` (`ss -xlpH`,
fallback `/proc/net/unix` listening rows; never by cmdline): none → the old behaviour; one that answers →
fine (it must answer through `-S` *and* to a plain `tmux`, which also checks the directory); one without its
socket file, or with a stale socket file nobody accepts on (a failed `tmux attach` starts a short-lived server
of its own when the path is empty and leaves exactly that, measured on tmux 3.5a) → `mkdir -m 700` of the
directory (an existing one is made 700 again), check `/proc/<pid>/comm` and uid, re-check under the lock that
it is still the only listener, `SIGUSR1` (tmux unlinks and recreates the socket), wait at most 2 s, and the
drift tick ends without relaunching or writing the manifest; one that answers only through `-S` because the
directory is not private → `chmod 700`; one that does not answer (a single 5 s wait), or two and more (split
brain) → no signal, no relaunch, no new server, a log line rate-limited per caller and kind (drift.log, restore.log
and sockheal.log each get it once per 15 minutes). Heals and `restore.sh`'s server creation share
`~/.claude-remote/tmux-server.lock`. Every tmux call of a drift tick has a time limit (`timeout -k 2 10`), with the
guard on or off (v20; v19 dropped it with `drift-heal.off`, and a hung server then wedged the timer unit).
`~/.claude-remote/drift-heal.off` switches the guard off in all three scripts, and only the guard: **it is no brake on
drift's relaunch** — self-heal then runs without the guard (kritika E H6, KK22). An install cut short removes its temp
files (`trap … EXIT`).

**Brakes for drift (v20).** `~/.claude-remote/drift.off` stops drift before it does anything at all: the tick exits 0
with no tmux call, no manifest or mirror write, no relaunch and no log line, until the file is removed. The other
brake, on every version, is `systemctl --user stop claude-remote-drift.timer` (no `daemon-reload` involved; the
installer does not start the timer again while its unit files exist, so it holds until a reboot). In an incident:
first one of the two brakes, then decide. Limits: the time limit ends a tmux client, but a pipe or `$(…)` that reads
from it waits as long as a stopped (SIGSTOP) server holds the client's stdout, which the client hands to the server;
with the guard on the tick ends within about 6 s (the guard sees the hung server first), with `drift-heal.off` it hangs
until the server goes on. With `drift-heal.off` and a slow server a `has-session` cut off after 10 s counts its entry as
missing and restore.sh runs; restore.sh asks tmux again itself and tmux refuses a name that exists, so no duplicate.

**Session prefixes (`~/.claude-remote/prefixes`, marker v19, dávka D6-S).** The sessions drift adopts into the
manifest, counts as "a session of ours is live" (which drops `__anchor__`) and so relaunches, are those starting with
`claude-server-` — always, with or without the file, by their name alone as in v18 — and those starting with a line of
`~/.claude-remote/prefixes` that prove they are the app's (kolo 3, B1: a stranger's tmux session of that name must not
become a YOLO relaunch): claude runs in the pane **with the app's signature** — one of the two flags the app
(`ClaudeConfig`) and restore.sh always start it with, `--dangerously-skip-permissions` or
`--allow-dangerously-skip-permissions` (kolo 4, B4: a bare `claude` typed by hand or a `claude -p` of somebody's script
is no proof). Since v20 (E2) the signature is an *argument* equal to one of the two flags: `/proc/<pid>/cmdline` is
read argument by argument (NUL-separated) up to the first `--`, so the flag's text inside a prompt, inside a path or
after `--` is no signature (v19 looked for it as a piece of the joined command line). A limit, as claude's own parser
reads it: a value of another option that equals a flag's text (`--append-system-prompt --dangerously-skip-permissions`)
counts as the flag. Model, mode and session id are read from the same arguments for every session (E2b): the argument
after `--model`, `--permission-mode` and `--resume`/`--session-id`, the first of each before `--`, and a session id only
when it is hex and dashes (v19 took the *last* `--resume`/`--session-id ` anywhere in the joined line, so a prompt
naming `--session-id deadbeef` behind the real one put `deadbeef` into the manifest whenever claude's per-pid state had
no transcript yet; the model from a prompt's `--model opus` reached only a first adoption). On every command line the
app and restore.sh build, the two readings agree byte for byte (`DriftV20Test`, the shapes of the live box). Then the
session's metadata come from claude's command line and environ like any session, a missing
`serverId` from the app's entry of the same name in `sessions.json`; or `sessions.json` has an entry of that name
(claude without the signature or no claude at all), which is then taken as the app wrote it (mode, model, connection
type, serverId, createdAt, account — never the YOLO default drift gives a command line without a flag). Neither: not
adopted, not written, not counted (`__anchor__` stays), never relaunched. The app's entries reach jq from a file
(`--slurpfile`), not as one argument, which stops at 128 KB; if that jq fails anyway only these sessions drop out of
the tick, `claude-server-*` are adopted as always. A foreign script that starts claude with one of the two flags in
a session of the box's prefix still looks like the app's (a limit). On a box other than `server` drift writes its first
manifest (`sessions.restore.json` does not exist yet, and the box has a `prefixes` line) from the app's entries of the
box's own prefixes in `sessions.json` (v20, E3): only objects with a string `tmuxSessionName`, never `claude-server-*`,
never a tombstoned name, one row per name, logged as one line with the count. It is a migration, done once — `server`
never had one, its manifest just has a longer history (kritika KK12) — and from then on the manifest is drift's own
and drift's mirror copies it over `sessions.json`, as on `server`. No client's push is an authority for self-heal: a
merge of `sessions.json` every tick would bring back, once its tombstone expired, any session an old client still
holds (kritika KK11, H11). The entries that came in this way and whose session is not alive are relaunched by
self-heal in the first tick (their folder there), like any entry whose session died. v19 wrote the live sessions alone
and its mirror dropped the rest from `sessions.json` (review D3 N12). In a tick whose overlay of the app's entries
failed (its jq), the manifest misses those names, so the mirror skips that tick. The mirror runs under the manifest
lock and is a temp file checked as a JSON array and renamed into place (v19: `cp` over the file the app reads, outside
the lock). The restore
installer adds the box's own prefix (`TmuxNameParser.prefixFor(server name)`, e.g. `claude-box-`) on every install,
outside the marker check, before its end line: under `flock -w 5` on `sessions.lock`, the file rewritten whole (tmp
+ `mv`, keeping only valid lines) because drift reads it without the lock; the default prefix gets no line, so the
box `server` keeps no file. A name drift cannot match is logged to install.log (`PREFIX_UNSUPPORTED`), and a prefix
that cannot be written (`PREFIX_NOT_WRITTEN`; a prefix already in the file is found before the lock, so a held lock
never says it) never fails the install — the client then does not remember the install
as done, so its next launch writes the prefix again (review D2 adv N5). Both the reader and the writer take only lines
`claude-<name>-` where `<name>` is ASCII letters, digits, `_` and `-` not starting with `-` (the class spelled out,
no locale): an empty, blank, CRLF or glob line, `claude-` alone or `__anchor__` is skipped without a word — an
empty line compared as a prefix would match every session, and drift would adopt `__anchor__` and foreign sessions,
kill the anchor every tick and relaunch them all. The comparison is a fixed string (`case "$s" in "$q"*)`), one pass
that stops at the first match (overlapping prefixes give one row), and the read is silent: a tick without a change
adds nothing to drift.log with the file or without it. On the box `server` v19 does byte for byte what v18 did
(`DriftPrefixesIntegrationTest` runs both over the same world), and v20 what v19 does (`DriftV20IdentityIntegrationTest`,
ticks as the unit runs them: no locale, the unit's PATH; the socket guard on and `drift-heal.off`; without and with a
`prefixes` line). A client older than v19 writes no prefix, so a box with another name has no adoption until a v19
client launched there once. A line of `prefixes` is never removed automatically (dávka E, volba D3): renaming a server
in the app leaves the names of its live sessions as they are, and any client that still knows the old name writes the
line again on its next install. By hand, only when no session of that prefix lives and none is in the manifest, and
never `claude-server-`.

**Names, folders and self-heal (v20).** Drift reads the live sessions one name per line (`while IFS= read -r … done < <(tmux
-u list-sessions …)`), so a name with a space or a glob character is one name (E1: v19's `for s in $(…)` made
`claude-server-My Project` into `claude-server-My`, whose pane tmux found by prefix, and self-heal started a duplicate
claude in its folder; a name like `claude-server-a*b` was expanded against the files of drift's cwd). Every tmux target
over a name is exact: `=name` for a session, `=name:` for a pane (`display-message` with `=name` alone prints nothing
and exits 0 on tmux 3.5a, which would give every new adoption an empty folder), `=__anchor__`. The B1 bookkeeping
separates names by newlines. An entry of the manifest whose folder is missing is left out of self-heal (E4b) and stays
in the manifest (a folder on a mount comes back, and is relaunched then): restore.sh skips it anyway, so relaunching it
only ran restore.sh and logged a line every minute. Drift reads the folder as restore.sh does, with one function in
both scripts (`cr_folder`: `~` and a relative path under HOME; an empty folder or JSON null is no folder — v19's
restore.sh started an empty folder in HOME and looked for a folder `null` as `$HOME/null`). Since round 2 the branch of
restore.sh without jq reads the folder the same way. The names left out are logged once per change, kept in
`~/.claude-remote/drift.skipped`, which decides only whether to log: missing or garbled it costs one more line, never
a relaunch decision.

**The way back (v18 … v21).** When the installer replaces a v18, v19, v20 or v21 `restore.sh` or `drift.sh` it first keeps
it next to it as `restore.sh.v<old>` / `drift.sh.v<old>` (one generator,
`SessionPersistenceService.rollbackCopy`: copied to a temp file, which must not carry a newer marker — a newer compat
line names every older marker, so a script a second installer has just replaced also "is v18" — then published with
`ln`, which never replaces a copy that is there; logged to install.log). A box that comes straight from v19 gets no
`.v18`, one straight from v18 no `.v19`. `tmux-sockheal.sh` gets none: its v20 differs from v19 only in the compat
line and the corrected comment on `drift-heal.off` (`DriftPrefixesTest` holds it to that). Moving the two copies back
is the rollback — an exception to "never edit drift/restore by hand" that only the lead may use, and only with Lukáš's
explicit consent that day. It holds only until a client of the newer marker launches a session on that box (its next
install rewrites both again and keeps a new copy, byte for byte the old one); a lasting way back is a hotfix with the next marker.
There is deliberately no pin file: a pin is state that can freeze old scripts on a box silently for good. For the way
back to work, v20 changes no format a v19 reads — `prefixes`, `sessions.json`, `sessions.restore.json`, `forgotten`,
`forgotten.d/`, `manifests/highwater.json` — and keeps its own state only in files v19 ignores (`drift.skipped`,
`drift.off`); v19 over the state v20 left rewrites nothing (`DriftV20IntegrationTest`).

**What comes from a client's file (v20, round 2).** The first manifest takes only names tmux holds as written: a name
with `.`, `:` or a control character (tmux makes `.`/`:` into `_` and escapes the rest; old clients wrote `.`) would be
"missing" for ever, and its relaunch starts a session of another name — on a box that came from v18 a session the user
had closed came back. Self-heal never counts such a name as missing, and restore.sh skips it ("tmux cannot hold this
name as written"; on `server` the manifest holds live names only). A session id from the app's file (the first manifest,
the app's entry of the B1 overlay) is kept only as a uuid, an account slug only as 1 to 64 letters, digits and
`@ . _ -` (what `accountSlugFromEmail` makes, at most 48; never `.` or `..`), each matched on the whole string, else
null (round 3: a 40 KB hex id made tmux refuse the command, and self-heal ran restore.sh every minute for good; `$`
let a value ending in a newline through). restore.sh starts an entry whose slug is a path (holds `/`, or is `.` or
`..`) without an account and logs it — whoever wrote the manifest — rather than not at all, which would be a session
"missing" every tick. restore.sh builds the pane's command from
words no shell reads specially (`cr_q`: the value itself when it is a plain word — every id, model, flag and slug the
app writes, so the command is v19's byte for byte — else single-quoted), so a value of the manifest is never code,
whoever put it there. The first manifest reads `sessions.json` under the manifest lock; a file jq cannot read whose mtime is now
(−2 min … +1 min: a write in progress) postpones it, with no manifest, mirror or tombstone change that tick, at most 5
ticks in a row (counted in `~/.claude-remote/drift.seedhold`; garbled counts from 0, a directory postpones nothing). One
line opens a series and one ends it. A file broken for longer, from the future, or past the cap: the first manifest is
written from the live sessions without the app's entries — a limit: that migration is then lost for good, as on v19.
The mirror never writes into a directory in place of `sessions.json`.
The union reads the old manifest and the live rows from files, so a manifest over 128 KB (one execve argument) is no
longer stuck. The installer removes its own temp files older than an hour (an install killed outright leaves them). Going back does not undo
adoptions: the sessions of another prefix a newer drift wrote into `sessions.restore.json` (and
`manifests/highwater.json`) stay there, and the older union reconcile and self-heal keep relaunching them (review D2
adv N3). On the box `server` this cannot happen — it has no `prefixes` file.

`tmux-sockheal.sh` exits 0 (nothing to do), 3 (it was unusable and is usable again) or 1 (refused). A heal that
failed (lock not taken within 2 s, listeners changed meanwhile, socket not back) mostly lost a race with another
tab, so the app's guard looks once more after 0.5 s before it refuses. A socket file that vanishes between the
guard's `[ -S ]` and its probe ("No such file or directory") counts as stale, not hung. On a refusal the tab gets
every cause line on stderr each time, while sockheal.log gets a line once per 15 minutes per kind (the rate-limit
stamp holds back only the log copy). The anchor fails with a non-zero exit on a refusal and creates nothing.

A session of that name that exists is never killed and created again. What happens instead is chosen by the
caller (`ClaudeConfig.OnExisting`, V14), who knows what it sends (`TmuxLaunchDecision`):
- a **relaunch** of a session that should exist (Rebuild, `attach || relaunch`, resume) attaches it, whatever
  the guard's exit: after a lost socket several tabs (and a drift tick) reconnect at once, only the first one
  heals (exit 3), every later one finds a socket that answers (exit 0) while the session ran in that server all
  along — `kill-session` + `new-session` restarted it (3 of 4 tabs, measured). The attach is the caller's
  single-client attach (`buildAttachCommand`: this device's old client is detached and the device marker names
  the new one); a bare attach left the old client attached and the anchor's client unknown to the marker;
- a **fresh launch** (V16) creates its session on the server **before its tab exists**, over an exec channel:
  `tmux new-session -d … -e CR_LAUNCH=<nonce>` (`ClaudeConfig.buildFreshCreateCommand`: the same anchored command,
  detached, with no `has-session` and no `kill-session` — `new-session` itself fails on a taken name, atomically), its
  exit status read, then the owner of the name (`show-environment … CR_LAUNCH`). The session is the tab's only when
  it carries the launch's nonce; a name another session holds is left exactly as it is and the next free name is
  tried (`-2`, `-3`, … after the requested one, at most 8 names). A lost answer is retried with the same nonce, and a
  retry that runs into the session the lost try created recognises it as its own (no second name). The server
  bounds the creation itself (K6-1: `timeout 10 sh -c …`, then 3 s for each check, together below the client's 20 s),
  so a hung tmux never keeps sshd's session after the client gave up; a creation or a check the server cut short
  (status 124, no owner line) reads as a lost answer. A launch that ends without its tab once a creation was sent —
  cancelled, or every answer of a name lost (3 tries) — removes the session that creation made, and only when it
  carries the launch's nonce (R6-2/R6-3, `ClaudeConfig.buildOwnSessionCleanupCommand`: compare and kill in one
  server command); a session of the name without that nonce is never touched. A second launch of the same requested
  name on the same server while the first one is creating (a second tap, quick connect twice, Launch re-armed on
  the Connect screen) joins it (R6-1): it waits for the first launch's tab and switches to it, or ends with the first
  one's error — never a second session; quick connect counts the names being created as this device's own
  (`SessionOrchestrator.ownTmuxNames`, read once its listing answered, N7-3), so it asks for that same name, and the
  Connect screen keeps the name its own launch is creating when a listing shows it (H16). Only
  then is the tab added; it attaches the session like any session of this device (`buildAttachCommand`,
  single-client), and a session gone again before that attach is rebuilt by the usual recovery, never launched fresh
  in the tab. Until the tab exists nothing can persist, push, probe, restart, rename or close it. The creation's
  channel costs no handshake of its own: the exec transport or a counted channel of a tab transport with room
  (`ConnectionRegistry.execRun`); a mosh launch with exec routing waits up to 15 s for the exec transport it starts
  anyway; otherwise it leases the pooled shell transport the tab's shell (SSH, ET carrier) leases next and holds
  that slot until the shell has the transport (given back at once when another holder keeps the transport). No
  channel at all, or a server that refuses the creation (socket guard), ends the launch with a readable error and
  no tab. Kolo 2 killed a session that held the name, kolo 3 adopted it, V15 read a verdict off the tab's output
  and needed guards wherever a not-yet-confirmed tab could be reached; V16 has no such tab. The in-tab launch
  (`OnExisting.Refuse`: non-zero exit, "already exists" on stderr, no `kill-session`) stays as the backstop.
  The app still picks a free name first (`ClaudeConfig.freshTmuxSessionName`), so a name only the restore manifest
  knows is avoided too. Taken names are the live listing (`TmuxManager.listForFreshName`: tmux sessions plus the
  names in the server's `sessions.json`, so a session of another device that is not back yet after a reboot keeps
  its name) ∪ the launcher's last scan of the server; the Connect screen adds this device's tabs. A listing that
  fails, is cut short or does not answer (quick connect waits 3 s, the Connect screen 6 s; the server ends the
  listing itself after 2 s) throws, and the other names stand in — never "nothing is taken". On the Connect screen
  such a listing is "list unavailable" with Retry, never "0 on server" (C2: `ConnectListing.state` is
  `Loading | Loaded | Failed`; "N on server" only for `Loaded`). Retry opens a connection of its own only when the
  server has no exec transport up (`allowFresh = !execUp`), and is off while a listing or a launch runs (the launch's
  8 s debounce; past it the launch's own name is kept and a second Launch joins it, R6-1). A new session waits for a
  running listing; after a failed one it can be launched, with a warning, since the server checks its name when it
  creates it (V16); an off Launch stays visible and says why. A kill re-lists only the screen of its own server, and
  an existing session that is no longer listed is no longer picked. Only the last opening writes the result, picking
  "New session" again after an existing one gives a free name again, and "Will run" shows the launch's own builder
  (`tmux new-session -d -s <name>` + `ClaudeConfig.buildLaunchCommand`; an existing session: `tmux attach-session`).
  A tab attached to an existing session from the Connect screen still carries the screen's folder field, not the
  session's folder (limit; the manifest's folder is not in the listing). Quick connect stays a fresh claude in
  the default folder: a session of another device or folder under that name gets a number, and a tab this device
  already has open under the name is switched to.
  Limits: a mosh launch on a server without exec routing and without a transport pays one handshake for the
  creation (mosh brings its own SSH, which cannot carry it); three or more launches at once with the cap of 3 (a cold
  server, the kill switch) can need one transport more while a creation still holds its slot (K6-3, measured with the
  kill switch in 4 of 8 runs; two creations through at the same moment no longer both give their slot back — that is
  decided under one lock). The cleanup of an own session needs a channel without a handshake (exec transport, a
  counted channel, the held transport) and a creation that is over on the server: with no such channel, or when a
  cancelled creation is still running there when the cleanup asks, the session stays — the launcher lists it like
  any session of the server. The first attach after the creation goes by the name, not the nonce: a created session
  that is gone in the second before the attach while another one of that name appears is attached (narrow window,
  not fixed). `new-session -e` needs tmux 3.2 or later (older tmux: every new session fails with tmux's usage text).
  The listing and the creation need coreutils `timeout` on the server (without it the listing always fails and the
  other names stand in; every creation fails with "timeout: not found"). A name with a backslash (a folder `a\b`):
  tmux stores it altered, the owner check finds no session of the requested name and reads status 0 as ours, so the
  created session stays under tmux's name and the tab's attach rebuilds another (R3, `sanitize` keeps `\`; not fixed).
  A name with a `#`: tmux reads the name of `new-session -s` and the new name of `rename-session` as a format, so every
  command of the app writes it through `TmuxNameParser.formatLiteral`, and a target (`-t`) as it is. restore.sh does not
  escape, therefore a name the app or Jarvis makes up goes through `newName` (`_` for a `#` that tmux would interpret:
  `C#Projects` → `C_Projects`; `C#` stays) and `cr-session` refuses the others. Not fixed until the next marker of
  restore.sh: it does not escape the start folder either, so a session of a folder with such a `#` comes back in another
  directory, and older or foreign names with it come back under another name.
The detached login pane keeps the usual path (`kill-session` + `new-session`: its point is a fresh login).

Limit: a drift tick captures tmux output (`$(tmux …)`); a server that freezes after the tick's guard holds the
captured pipe open (the client hands its stdout to the server), so the per-call `timeout` does not end the capture
and the oneshot drift unit waits until the server runs again. Not fixed (every capture would need a temp file).

### Tab Switching

`TabManager` maintains a `StateFlow<List<ClaudeSession>>` and `StateFlow<String?>` for the active tab. When switching tabs:

1. Current tab output continues buffering in the background
2. New tab's buffered output is replayed to the terminal via `onTabSwitched` callback
3. Terminal WebView is cleared and repopulated

A tab whose terminal goes over crd replays nothing: it gets a whole new image
([connection.md](connection.md#terminals-over-crd-termpty-batch-b7)).

## Session Orchestrator

`SessionOrchestrator` (`session/SessionOrchestrator.kt`) is the central coordinator:

- Maintains one `SshManager` instance per active session
- Per-session output ring buffer (256KB) for tab switching and reconnect replay
- Exposes callbacks for terminal output, tab switches, disconnections, and input prompts
- Handles file upload via SFTP through `SshManager.uploadFile()`

## Claude CLI Integration

`ClaudeConfig` (`session/ClaudeConfig.kt`) builds the launch command:

```bash
# Example output:
cd ~/myproject && claude --model opus --auto-accept
```

Runtime control is done by sending keystrokes/commands to stdin:

| Action | Sent to terminal |
|--------|------------------|
| Toggle mode | `Shift+Tab` (`\x1b[Z`) |
| Change model | `/model\n` |
| Enter plan mode | `/plan\n` |
| Clear context | `/clear\n` |
| Interrupt | `Escape` (`\x1b`) |

`CommandFetcher` (`session/CommandFetcher.kt`) provides slash command suggestions — fetched from the remote Claude installation or falling back to a hardcoded list of 70+ commands. An answer that names a command is kept for the run of the app (up to ten: the built-in list is shown and kept in its place); without one the next opening asks the server again.

## Multiple Claude accounts

A session can run under any of several Claude logins, bound **per session** — two
sessions on one server may use different accounts at the same time. Tokens live
only on the server; the client is given labels (`ClaudeAccount`) and never a
credential.

Isolation comes from `CLAUDE_CONFIG_DIR`. Each non-default account owns a config
dir under `~/.claude-remote/accounts/<slug>/`, holding its own
`.credentials.json` and `.claude.json` (which is where account identity lives —
credentials files contain none) while symlinking the shared parts back:

```
~/.claude-remote/accounts/<slug>/
├── .credentials.json     per account; Claude rotates it in place
├── .claude.json          per account — oauthAccount identity + project trust map
├── projects/     → ~/.claude/projects/      shared: transcripts
├── plugins/      → ~/.claude/plugins/       shared: OMC statusline the app scrapes
├── settings.json → ~/.claude/settings.json  shared: hooks
└── CLAUDE.md     → ~/.claude/CLAUDE.md
```

Sharing `projects/` is what keeps the rest of the app unchanged: transcripts stay
in one place, so `TranscriptService`, `streamd` and the `TmuxProbes` transcript
probe need no account awareness, and `claude --resume <uuid>` still finds a
conversation after its session switches accounts.

### Non-obvious constraints

These were established experimentally against Claude Code 2.1.220. Each one
fails silently if ignored.

- **`CLAUDE_CONFIG_DIR=$HOME/.claude` is not the same as leaving it unset.**
  Unset resolves the global config to `~/.claude.json`; setting it to
  `$HOME/.claude` resolves it to `~/.claude/.claude.json`, which does not exist,
  gets created empty, and takes the project trust map and MCP config with it. The
  default account must therefore receive *no* variable at all —
  `claudeConfigDirFor()` returns `null` for exactly that case, and that `null`
  must survive all the way to the launch command.
- **Provisioning order is mandatory**: `mkdir -m 700` → seed `.claude.json` →
  create symlinks → *then* first launch. Launch first and Claude creates real
  `settings.json`/`plugins/`/`cache/` entries that collide with the symlinks,
  costing the account its hooks and the OMC statusline.
- **A fresh config dir must have onboarding pre-seeded** (`hasCompletedOnboarding`,
  `lastOnboardingVersion`, `theme`). Otherwise the first interactive launch runs
  the onboarding wizard, which demands a *second* login even though the dir
  already holds valid credentials.
- **Never copy a credentials file between dirs.** Refresh tokens rotate; the
  losing copy gets `invalid_grant` and Claude Code then blanks it on disk — a
  silent logout. Each account is logged in separately; whole dirs may be moved.
- **`claude setup-token` is unusable here.** Its long-lived token is minted
  `user:inference`-only and it ignores `CLAUDE_CODE_OAUTH_SCOPES`, which would
  break MCP servers, file upload and the usage endpoint. A normal
  `claude auth login` grants all five scopes.
- **The restore script builds the launch command a second time.** `restore.sh`
  (generated by `SessionPersistenceService`) reconstructs `claude …` independently
  of `ClaudeConfig`, in both its `jq` and no-`jq` branches, and runs server-side
  with no app attached. An account not propagated there means drift self-heal
  quietly rebuilds sessions under the default account.

Per-folder policy (`FolderPolicyStorage`, `model/FolderPolicy`) records a default
account and an allowed set for a folder. Enforcement is deliberately **soft** —
the app narrows what it offers, the server refuses nothing — because it guards
against mis-taps, not against an adversary. An empty allowed set means
*unrestricted*, not *nothing*.

The account a tab believes in is checked against the process
(`SessionOrchestrator.resolveSessionAccount`, run when a tab becomes active): a
`Running` reading that disagrees corrects the tab's `accountSlug` through
`TabManager.updateTab`, only while the tab still holds the value read before the
probe (a switch made meanwhile wins), then persists that row and pushes
`sessions.json` (over the exec transport only, waiting for it once; without exec
routing the record carries it to the next push). `Unknown` changes nothing. A
switch (`switchSessionAccount`) stays *pending* until a probe reads its target,
the next switch of the session or the tab's close: while it is pending, a probe
that reads the old process does not correct the tab back (the respawn may not
have run yet, or never, without a live shell) — so a switch that never takes
effect disables the correction of that tab until the app restarts, by intent.
The pending switch lives only in memory: after an app restart it is gone, and
the first probe corrects the tab back to the account the process really runs
under and pushes that to `sessions.json` — the user's choice is lost then. A mosh
tab always ends there (it has no SSH shell for the respawn, so its switch never
reaches the process).
Writing the row read before the probe back with `addTab` put a tab that had gone
ACTIVE during the probe back to CONNECTING, so every key was dropped as "Not
connected — not sent" (2026-11-11). The launch's own record (`persistLaunched`)
is likewise taken from the current tab, not from the launch's snapshot; a tab
closed during the launch gets no bookkeeping at all (no record, tombstone clear
or push).

Three limits of that check matter to anyone who moves a session without the UI
(F5f, 2026-12-07):
- `resolveSessionAccount` runs **only when a tab becomes active** (`App.kt`,
  `LaunchedEffect(activeTabId)`). A background tab of another device keeps the old
  account until the user opens it; its push (`pushMerge`: the client's record wins
  whole, `accountSlug` included) puts the old account back into `sessions.json`,
  and its `restartClaude`/restart-all relaunches the session on the old login.
- **drift repairs the manifest every tick from the process** (`CLAUDE_CONFIG_DIR` in
  `/proc/<claude pid>/environ`). Up to v21 only for a target ≠ `default`: null meant
  both "default login" and "not known", so a move TO `default` never reached the
  manifest and a reboot started the session on its old account (seven sessions,
  2026-12-23). v22 (on the dev box since 2026-12-23 18:31 UTC) tells the two apart, see below.
- So there are two writers of `sessions.json` besides the UI's own switch: drift
  (above) and every device's push of its tabs. A switch made outside the UI must
  reach every device's tab model, not only the manifest.

**What drift writes as a session's account (v22, F5h).** The process decides, never the
login shown in a dialog of it. Read from the first `claude` below the session's pane:
- `…/accounts/<slug>`: that slug, as before.
- The default login: null, which clears an old slug, but only when it is certain
  (`acct_known`): the environ was read and is not empty (a process that ended or is
  inside `execve` reads as empty); after that read the pid is still a `claude` that runs
  (no zombie) with the parent of this tick's `ps` snapshot; it is the interactive claude:
  its first argument is an option or there is none, and none is `-p`, `-v`, `-h` or their
  long forms (`claude update`, `claude auth login` are not the session);
  and its config dir is `~/.claude` of drift's own HOME, either named by
  `CLAUDE_CONFIG_DIR` or because the variable is absent and the process has that HOME.
- Two claudes with different config dirs in the panes and windows of one session: not
  known. Which one is read changes with the active window, so nothing is written, a slug
  neither (v21 wrote the slug of the active window); a new adoption gets null.
- Everything else keeps the manifest's slug, as before: no claude in the pane, an
  unreadable or empty environ, a config dir that is neither (claude-local, a foreign
  path, an empty variable), another HOME. A new adoption gets null there.
- The app's entry of a session only a line of `prefixes` names is taken as before:
  its slug is written, its null clears nothing.

`acctKnown` lives only inside the tick and is removed from every row before the
manifest is written. `manifests/highwater.json` is rewritten only when the manifest
grows, so it (restore.sh's last resort) may still hold an old account. Limits, all only
in a pane whose own claude has ended: a command behind an option (`claude --verbose
doctor`) looks like a session with a one-word prompt, and an interactive claude started by
hand on the default login is taken as the session's; either clears the slug if a tick meets
it. The next tick over the session's own claude writes its account again. The other way
round, a session started by hand with its prompt first (`claude "fix it"`) is not known and
keeps the old slug.

### Jarvis moves another session to another account (F5f, kontrakt A)

Jarvis (the server) decides, the app executes — the F5d contract (`JarvisSwitch`,
Jarvis moving himself) generalised to any session (`session/service/SessionSwitch.kt`).
- **Directory** `~/.claude-remote/jarvis/session-switch/` (700, files 600, tmp +
  rename). A request `<id>.json`, id `sw-<UTC YYYYMMDDTHHMMSS>-<4hex>` (never F5d's
  `s-`, a wake's `w-`, a proposal's `x-`):
  `{"v":1,"id","at","expires":at+10min,"tmux","claudeSessionId","from","to","why","ops"}`;
  `ops` is the action's id in `jarvis/ops/ledger.jsonl`. Golden fixtures:
  `shared/src/commonTest/resources/session-switch/` (the server keeps the same in
  `tools/jarvis/fixtures/session-switch/`).
- **Poll** (`SessionSwitchAgent`, `startSessionSwitchWatch`): every device with at
  least one tab on a server reads the directory with ONE periodic exec per server
  and tick (30 s, 4 min in the background, a POLL permit) — the requests and the
  `ok:true` results of the last 24 h, cut at 16 KB. A request for a tmux this device
  has no tab of is another device's.
- **Before any claim** the device refuses (and leaves the request): Jarvis' own tab
  (`jarvis/self` or his fixed name, never a substring), a tab with the user's own
  pending switch, in the undo window of a close or with an unsettled rename, a
  `claudeSessionId` other than the tab's, 20 switches done today on this device,
  a request it gave back less than 60 s ago. The daily cap of 20 and the 60 s
  pause live in the device's memory only: an app restart resets both (a restart
  loop could take more than 20 a day; the server's own cap of 20 a day still holds).
- **Claim, in two steps.** First one shell: `now < expires` on the server's clock,
  the action approved or started in the ledger, then `mv <id>.json <id>.taken`
  (whoever's `mv` fails does nothing); the same shell prints `folder-policies.json`
  and the account dirs. Second, inside the switch's own shell as its last step
  before `respawn-pane` (after every check below): `mv -n <id>.taken <id>.running`,
  and `.running` must be there with `.taken` gone — else nothing runs (`REVOKED`:
  refused, no result, log "revoked (claim gone)"). Why: a device frozen (Doze, a
  slow exec) between the two steps may come back after jarvis-d deleted the
  `.taken` (expires + its verify time) and told the user the session stayed; the
  late run must not move it then. `.running` is never deleted by the app (jarvis-d
  removes it with the result or once it decided by the process); a `.running`
  without a result means the app started the respawn.
- **Bars in the app** (the second layer; `cr-sessions` in Python is the first):
  I7 names (`prod(?!ej|ukt(?!i[ov]))|db-|deploy|proxmox`, the rule of `jarvismail.HIGH_IMPACT`), a
  local-model tab, a target outside the folder's allowed accounts — final
  `ok:false notallowed`. The policy fails closed: a file that is there but empty
  or unreadable, not a JSON object, with a value that is not an object, or a rule
  the app's decoder refuses, and a folder whose allowed accounts none exists on the
  server (`default` always does), give the request back; no file = no policy.
  App-side only "no dialog announced" (never `voiceCheck`: a session on the limit
  is WORKING to the app).
- **The switch** is one shell on stdin (`StdinScript`, the exec transport, never the
  tab's shell — a mosh tab moves too): the target has a login; ReplyGuard's
  `IdleOrLimited` — `stop` (without `bg`) or `start`, or `work`/`stop bg` while the
  transcript's tail ends at an assistant record with `"error":"rate_limit"` and no
  user/assistant record after it (the Stop hook never fires on a limit) and whose
  `timestamp` is later than the session's newest `work` event (an older limit is
  answered: the session works again) — and an empty input box; `perm`/`ask`/`end`
  never. Then: exactly one pane (else `mismatch: panes`); claude's pid under it,
  its cwd and from `/proc/<pid>/cmdline` its permission flags, `--model` and
  conversation (`--resume`/`--session-id`): the tab's mode must give the same class
  (never NORMAL→YOLO or back), `--allow-dangerously-skip-permissions` exactly as
  the builder gives it for that mode, the conversation the request's — else
  `mismatch: mode|flags|model|conversation`; the transcript must be where the
  target loads it (`<config dir>/projects/*/<uuid>.jsonl`, `~/.claude` for
  `default`), else `transcript` — a switch never starts a new conversation; the
  hook event read again right before the respawn (changed = busy). Then
  `respawn-pane -k` and the launch line of the app's builder with `--resume`, `cd`
  into the process' cwd, the tab's mode and model, `unset CLAUDE_CONFIG_DIR` for
  `default`. Limit: `/clear` or `/resume` inside a running claude changes the
  conversation but not its cmdline, so the conversation check reads the one it was
  started with; the tab's `claudeSessionId` (from the registry) is the other half.
- **Busy is no result:** busy and every refusal before the respawn put the request
  back (`mv -n`, only before `expires`) and write no `<id>.result.json`; this device
  tries it again no sooner than in 60 s. So does a stdin that did not arrive whole
  (`__CR_TRUNCATED__`: nothing ran). Final are only `ok:true`, `ok:false` and
  `ok:null` (the run's end not seen). `error` is `<code>` or `<code>: <detail>`, the
  codes `nologin`, `mismatch` (`mode <class>`, `model <m>`, `conversation`, `panes`,
  `flags`), `notallowed`, `respawnfail`, `typefail`, `transcript`, `unknown`. After
  `ok:null` the device probes the process once (periodic): running on the target
  with this conversation, the tab follows as after `ok:true` (the result stays
  null). A `.taken` or `.running` without a result is jarvis-d's to decide from the
  process.
- **Known limit:** the user's own account switch in the UI started while the exec
  of a move runs is not seen by it (the check is before the claim): both respawn,
  the tab keeps the user's account (`updateTab` declines), the process ends on
  whichever ran last.
- **After `ok:true`** the claimer writes the tab's account on the current row
  (`updateTab`, only while it holds the account the switch started from), storage
  from that row, pushes `sessions.json` over exec only, starts the target's usage
  poller — and never writes `pendingAccountSwitches` (the process already runs on
  the target).
- **Every other device** aligns from the `ok:true` results (kept 24 h): its tab of
  that tmux takes the new account (account field only, no restart) once per newer
  id, and only when a process probe (`SessionSwitch.probeCommand`: the claude
  process' own `CLAUDE_CONFIG_DIR`, a periodic exec) reads it on the target — an
  old result after an app restart never overrides a later choice. A probe answered
  without the process on a slug (no claude, an answer that says nothing) is retried
  after 1 min, then 2 min; after 3 the result is settled and the tab stays. A probe
  with no answer at all (the periodic exec skipped for want of a POLL permit, no
  route) is no try and is asked again next tick; 30 min after the first wanted
  probe the result is settled all the same. An aligned tab is pushed at once (over exec only). Before every
  manifest push of a server the device reads the results once (no time window: a
  result written after its last read cannot be known otherwise), plus a probe only
  for a new result of a tab on another account. The pre-push checks are a composition
  (`SessionPersistenceService.addBeforePush`: F5d's `jarvis-account` and F5f's
  `session-switch`), never one slot.

### The account dialog after a switch (Claude Code 2.1.34x)

Claude Code 2.1.34x stops a resumed conversation that another login started at "This session belongs to another
account" (Exit Claude Code / Change login / ❯ Copy to <login> and continue). Every switch resumes under the new login,
so every switch — the user's own (`switchSessionAccount`), Jarvis' own pane (`switchJarvisAccountNow`) and F5f
(`applySessionSwitchOk`) — ended at that dialog until someone pressed Enter on a terminal (2026-12-09). The copy is a
new conversation (`forkedFrom` the old id, a `session-owner` record of the new login); the manifest follows its id.

After a switch that ran, `confirmOwnerAfterSwitch` sends one `OwnerDialog.confirmScript` over exec (StdinScript, a
SHORT permit — the two LONG ones belong to the notify watcher and streamd for good —, one check per server at a time,
a 60 s budget; like the switch calls it may hold a packed tab transport's reserve slot while the exec transport is
down). The pane is the one the restart typed into (`display-message -t '=name:'`). Since 2.1.355 the
dialog opens on "Exit Claude Code" and the copy asks a second time ("Copy this session to <login>?", opened on "Go
Back", because the new login's organization may read the history; the app's own switch dialog says that). The script
looks every 0.4 s until its own deadline (bash `$SECONDS`: 30 s, then ≤ 10 s after each Enter); NONE once Claude's
input box stood 4 s with no dialog, never before 12 s (the box is read as in "Reading Claude's input box" below). One look reads the whole capture, trims the rows and joins them
with one blank (Claude wraps long lines itself on a narrow pane). It moves the focus (Down / Up) and presses Enter once
per dialog, a key only when the look changed since the last one, and only when, from the last dialog title down:
- the dialog names the target: "Logged in as <e-mail>", then "Copy to <e-mail>"; the second one in its title;
- there is exactly one focus row (`❯` + an ASCII blank), on one of that dialog's known options (prompts in the
  conversation above the title have `❯` too and do not count);
- no input-box row (`❯` + NBSP at column 0) stands below the title (a dialog quoted in the conversation is no dialog).

The e-mail is the target login's own (the first `emailAddress` inside `oauthAccount` of the account's `.claude.json`,
`~/.claude.json` for the default login), compared as a fixed string followed by a blank. No e-mail, another login,
a focus that does not move, another dialog, or a Claude Code that drops the "Logged in as" row = nothing sent (MISMATCH); the
dialog stays for the user. The result (`CONFIRMED`, `SENT`, `MISMATCH`, `NONE`, `TIMEOUT`, `NOEMAIL`, `NOPANE`,
`FAILED`, `UNKNOWN`) is logged as "Account dialog after the switch of …". A switch that did not restart claude asks
nothing.

### Decisions and goals (F6b, `tools/jarvis`)

- **What waits for Lukáš** is one list, `jarvisdecide.decisions` (`cr-digest decisions`, `waiting` is the same): dialogs, open
  `need`s of goals, questions at the end of an answer (both at most 7 days old), limits whose reset is still ahead. A question
  elsewhere in the answer, or one a finished task, a peer or a push has followed, is marked "asi": only Lukáš's own word ends it.
  One that only asked for a push which git finds on the origin, and a `need` after which Lukáš wrote to its lead, go to the end as
  probably settled; the morning line only names them, and says so when an approved goal still stands on such a `need`. A `need` is closed by its lead (`cr-goal met`). The delta, the brief, the
  briefings and the one morning line (first sign of Lukáš after 5 h of quiet between 5:00 and 9:00 Prague time, else 9:00) read
  the same list. `cr-digest briefing --summary` starts its summary with the counts (waiting things, open tasks), said by the code;
  the local model only adds up to two sentences, waits at most 25 s, and a sentence of it with a number is dropped. Texts of sessions are data: hidden when they look like an order, at most 3 items per session
  (a `need` an approved goal stands on is never cut and does not count).
- **The morning line (F9)** counts and shows only what is at most 3 days old, certain before "asi". Older dialogs are only
  named; an old need that blocks something or holds a goal stays among the fresh. For the rest of the old ones it ends with a question (a `jask`, proposal kind `later`): his "ano" within 30 minutes
  puts their keys into `<state>/later.json` (30 days), and the morning line and briefing leave them out; `cr-digest decisions` still
  shows them, marked "odloženo", and a new answer of the session has another key, so it is back. After a "no" he is not asked
  for 7 days, the line only gives their number.
- **A goal** (`cr-goal`, `jarvisgoal.py`) belongs to one lead session: title, acceptance criteria, folder, `need`s. No steps, no
  members. State is the fold of the events in `<state>/goals.jsonl` (append under `goals.lock`, 0600, size caps); an unreadable
  line pauses every goal approved before it. Only the claude of the lead's own session (or its descendant) may write its status.
- **Approval** is Lukáš's yes to an `x-…` proposal of kind `goal`: "ano" in Jarvis's pane, or the card in the app
  (`JarvisProposalKind.GOAL`). It is bound to a fingerprint of title, criteria, lead name without `--u-<account>` and real
  folder, lasts 7 days, and is announced by jarvis-d in every mode; both jarvis-d and `cr-goal push` push nothing before that. `cr-goal approve|resume` always
  refuse, the gate does not let Jarvis call them.
- **A goal Jarvis proposes himself (F9)**: once a day, 10:00 to 18:00 Prague, when Lukáš wrote somewhere in the last 30 minutes and no
  other question is open, `jarvisalert._idea` wakes him with at most 2 sessions picked by `jarvisgoal.ideas` (a lead's draft
  nobody proposed, else a session without a goal where Lukáš spoke in the last day). `cr-goal` itself lets him open and propose one
  a day without Lukáš's word. The sentence says that the lead gets a message about it, and after the yes the code sends that
  fixed text (mail `auto: "goal"`). A draft of his that nobody touched is closed when its proposal was refused or expired;
  the session rests 7 days, and a "no" stops these wakes for 7 days.
- **Pushing** is decided by code (`jarvisgoal.check`), the same for jarvis-d and `cr-goal push`, and once more right before the
  paste and before a late Enter. The line is a fixed text with the approved title in it. It needs a sign the lead gave itself:
  `mandate` an open `need --reversible`, `unblocked` a `status --waits` that is over. That sign (for `mandate` every open `need`) must
  be newer than Lukáš's last word to the session (typed while it worked: from when it was handed over; approved mail still on its way: now), else the code is `standing`: nothing is sent, the digests only say "cíl stojí: …",
  and a lead that still needs a decision writes a new `need`. His word is a prompt typed there, an answer in a dialog
  (`toolUseResult.answers`), a rejected tool, an Esc (`jarvislib.lukas_word`), or any mail that is not automatic
  (`jarvisgoal.mail_words`); an unknown time is a no. The word lists are only the second layer. Refused when unsure: a question or a
  wait for consent anywhere since Lukáš's last word (a finished task or a push answers nothing; a `need --reversible` covers only
  the same question in the same words), a forbidden topic, for `mandate` also a condition or a next step in the end, a stop, a dialog, a draft, background work, Lukáš there in the last 30 min, unknown or high
  usage, a high-impact name, folder or title, dnd, `cr-mail off`, `<state>/push.off`, outside `mail-allow`. Once per 30 min per
  session, counted over all automatic lines (a nudge waits like a push, a resume is put off; the line after an account switch
  Lukáš ordered goes at once), twice without a change of the goal, 6 per goal, 20 a day. `cr-goal push <id> --dry-run`
  says why not; every push is in `cr-mail audit`.
- **What Lukáš types while a session works** is an `attachment` (`queued_command`, `commandMode` `prompt`, origin `human`), never a
  `user` entry; `jarvislib.unqueued` reads it as his prompt (stop, `lastHumanMs`, the end of a question). A stop counts the same in a
  dialog's answer and in mail he approved (`cr-mail send|answer`). Transcripts are split at "\n" only: JSON keeps U+2028 inside a text.
- **An order in plain words** (F10, `jarvismail.send_orders`): a message goes out at once when Lukáš's own fresh one-line prompt names
  the session and says what it is to do ("zadej X a Y, ať …", "ať X …", "popožeň X"). Each sentence is judged and whole from its
  first word; a question, a condition, "mi/nám" or a quote in it makes it none, a taken-back order ("vlastně ne", "nepiš X") does too.
  A later sentence that names no other session belongs to the order: a condition, a delay, "ukaž mi to", a doubt or a correction there
  ("Ale až zítra.", "Co myslíš?", "Pardon, Y.") makes all of it a proposal (`_second_thought`); "X ne" leaves X out. Text in quotes, brackets or
  behind "X píše -" orders nothing. One order may reach up to 6 sessions (`PER_ORDER`); it ends the older proposals to them (`_supersede`).
  An exact name wins, blanks, dashes, case and diacritics aside; an inflected or partial one counts only when a single live session
  fits, one that is both never; an alias that is an everyday word (`COMMON_WORDS`) needs "session" before it. Whatever is not certain is a proposal.
- **"Ano"** counts for every kind only within 10 minutes of the sentence Jarvis's last turn ended with, and when exactly one
  proposal was said in that turn (`jarvisops.Hearing`; `jarvisops.SENTENCES`; a kind without a rule fails a test). Proposals of kind `approve` and answers stand
  12 h, goals 24 h; after the first 10 minutes they hold no wakes. F10: another message of his does not end a proposal: it waits
  ten minutes from when he last heard it (`until`; jarvis-d reads Jarvis's transcript, `<state>/last-transcript`), and the delta
  gives Jarvis its sentence to say again (`waits`). A short refusal right after the sentence ("ne", "radši ne", "stop"; `is_no`) ends it. Any newer alert takes the yes away. What Jarvis
  wrote after a wake counts as heard only when a `jask` carried it. Two or three messages, never another kind, go on one yes
  when that turn held all their sentences whole with no other question between. The same message proposed again is the one that waits.
- **A high-impact session** (`HIGH_IMPACT` in its tmux name) gets one thing only, a message (F10, `cr-mail send`), and only when Lukáš
  named it in his own fresh prompt (`mailNamed`): always a proposal with its exact text, approved alone, by the card when over 300
  characters, never right after a wake, never `--after`, never as `cr-mail answer`. Right before the paste `_sensitive_gone` checks the yes, the
  allowlist, the text's hash and that Claude there has not been started again since; a cancelled one is told to Lukáš.
- **One wake offers one kind of proposal**, picked by code in the order of `cr_digest.WAKE_OFFERS` (dialog, another account's
  dialog, question, move, goal). The entries that had to
  give way are named in `wakes/<id>.later`; jarvis-d keeps them in `later` and wakes Jarvis with them again once no proposal
  is hot. A question comes with the whole end of the answer (≤ 2000 characters) and, when `jarvismail.wake_question` allows it,
  the `cr-mail answer` to propose; `ANSWER_STOP` anywhere in the turn still sends it to the app, and so does, after a wake,
  `IRREVERSIBLE` in the words before the question, which his sentence does not say. The offered entry comes first; one that does
  not fit goes to `.later` too, and `.later` counts also when Jarvis gave no reply. The rules at the end of
  `cr-digest wake` have their room before the entries.

### Another account's dialog (F9, `jarvisapprove`)

A proposal of kind `approve` with `args.owner`; one sentence names at most 5 sessions, all of it within 400 characters, and
only those named are acted on.
- **Another account's dialog** (`cr-approve propose --owner-all`; the same two dialogs as `OwnerDialog.kt`).
  `jarvislib.owner_screen` reads it only whole and last on the screen; the registry says just `dialog open`, so the screen is
  read for it (30 s cache) and `waitingFor` becomes `OWNER_CZ`, told once even over a block told before. Offered only when the
  account the claude runs on is the manifest's, its e-mail is the one in the dialog and the folder policy allows it. After
  the yes: Down to Copy, Enter, Up to Continue, Enter, each key by `_press` over the screen just read, never on Exit, Change
  login or Go Back; done only when Claude's input box is back in the same process.
- What did not fit into a sentence (`args.rest`: over 5, or another account) is told again once that proposal is done, so the
  next wake offers it; after a "no" it is not, the next proposal would name the refused ones again.

### After a restart (`tools/jarvis/jarvisrestart.py`)

`restore.sh` brings the conversations back, but nothing in them works until somebody writes. jarvis-d does it (Lukáš 2026-12-31:
by itself, without asking).

- **A restart is another tmux server** (`#{start_time}-#{pid}`), so the death of the server alone counts too. Not the boot id or the uptime: in
  an LXC they are the host's or lie. A server older than the last look at the one before is no restart. A session that dies alone under a living server is not covered.
- **Who goes on**: the last hook event before the restart is `work`/`askdone`, or a `stop` with background work, or Claude itself notes an
  unfinished task after the resume; and the session or an agent's file moved within 2 h before the restart. The events come from the archive, a
  `start` is ignored (a compaction writes one in the middle of the work).
- **Who is only named to Lukáš**: a session that waited for him (open dialog, a question he has not answered, his Esc), one on its limit, a
  high-impact one. "Pokračuj" could pass for his consent there; the text says it is none.
- The line goes through the mail (`send_auto("restart")`, all its checks), 2 minutes after the server's start, 15 s apart, once per session and
  restart, for 2 h, outside the hourly limit of the mail. A `work` since the restart cancels it. What a second restart catches in the queue goes on with that one.
  While the session stands on another account's dialog the line waits with it (F10, `_hold_for_owner`), 24 h at most, and goes after the
  approved copy unless the session has worked since.
- **The folder trust** is confirmed at any time, for a session of the manifest whose own folder the dialog names, by the rules of
  `jarvisapprove` (under $HOME, no high-impact name or folder, nobody's hands on the pane). Other dialogs get no key.
  - Within seconds (a new session, a restart, an account switch: every account has its own trust map): in every tick, before the mail, and
    once more 2 s before the end of a run; in ~6 s at most, ~8 s over the turn of the minute. The screen of a claude younger than 2 minutes is read in every
    tick; the 30 s cache of `screen_state` and its second look are for the older ones.
  - Hands = a key of a tmux client in the last 20 s, but only since this claude started: what he typed before the switch went to the
    claude before, and the first 3 s of an attached client are its terminal's answers. Waiting for his hands uses up no try. Keys
    that reach the pane without a tmux client (the desktop's terminal over crd) show only in the focus: a dialog found on "Yes" waits 20 s too.
  - `Down End Enter` (`End Enter` from "Yes") go in one tmux command, only while tmux shows the dialog as it was read and
    `#{session_activity}` has not moved. The list goes round, so with a pause in between his own `Down` and `Enter` ended claude;
    `End` is the last option from anywhere. A fresh dialog drops all keys for ~0.12 s: they go only after two equal looks 0.45 s apart.
    Measured with 2.1.358, his `Down` -300 to +400 ms around ours and his `Enter` after it: 0 of 234 ended (9 of 30 before). His `Enter`
    after our confirmation goes to the next screen; nothing can stop that. **Check it again with every new Claude Code.**
  - One dialog gets one set of keys, ever (written down before they go, kept while that claude lives). Still there = left to him: a claude that
    hangs takes a second set later, and it accepted the next dialog, "Bypass Permissions mode" (3 of 3). A try that sent no key does
    not count and comes again in the next tick. Keys go only when "Yes, I trust …" is the last option. One tick spends ~8 s on trust at most and
    no wait goes past the end of the run by more than 1.5 s, or cron's next run would find the lock and a minute would be lost.
  - Below the top of a git repository Claude asks for the whole repository ("Trust this repository?"). Confirmed only when the folder
    shown is the nearest real git top above claude's folder, that folder is the session's in the manifest, and the top is not $HOME. A
    worktree or a submodule (`.git` is a file, the dialog names another folder) is left to him.
- Off: `~/.claude-remote/jarvis/restart.off`, `~/.claude-remote/jarvis/trust.off`; `cr-mail off` stops both.

### Voice assistant (server half, `tools/jarvis/cr_voice.py` + `jarvisvoice.py`)

A dictation goes from the app to `cr-voice submit` (JSON on stdin, one line of JSON back), is sorted by the local model and settled
in code; notes, todos and reminders are saved at once with 10 s to undo, a message for a session or Jarvis only waits: the
server never sends one. `act` changes an item, a todo or a reminder, `state` is all the tasks screen shows.

- **Nothing is lost, nothing is done twice.** `~/.claude-remote/voice/inbox.jsonl` gets the transcript (fsync) before the model is
  asked, and is the journal of the rest: a line that changes `todos.jsonl`, `outbox.jsonl` or Jarvis's `reminders.jsonl` carries
  the change (`fx`) and is written first; whoever takes `voice.lock` next finishes what a killed process left (`_repair`, by the
  effect's `x`). Never write a todo or a note past `Voice.commit`. The same dictation id gives the stored result, the same `op` of an
  `act` the present state of what it changed. An `ok:false` answer never names the id, so the device keeps its copy; `off` is
  not stored either (`stored:false`), `busy` is.
- **The model step** has 15 s on the wall clock for the list of sessions (at most 2.5 s) and the answer together (`post` joins a thread:
  a socket timeout starts again with every byte). No answer, or one that makes no sense = one `unsorted` item in the inbox and `retry`.
  A model unloaded after 15 idle minutes needs 10.5 s for its first answer, a loaded one 0.2 s: `cr-voice warm`, for the start of a
  dictation, answers at once (`warming`) and a detached child sends one tiny request, one child at a time (`warm.lock`), none when off.
- **The model is not believed** (`settle`): an unknown kind waits, a session counts only when a word of its name was really said and no
  other session fits as well (else `needs:"session"` with candidates), a past time is `needs:"when"`, a reminder without an hour is a
  todo with a date, "za dvě hodiny" is counted in code from when it was said (`at`), and more items than 12 end in one with the whole text.
  A bare "ano", "povol to", "ne" (`is_answer`) is caught before the model, in the parts it returns and in `change`; "Jarvisi, …" goes to
  Jarvis without it, but "Jarvisi, schval to" is caught too (`answers`); "schválit návrh pro klienta" is a todo. After a change of `PROMPT` measure it with `tools/jarvis/voice_eval.py <cases>`.
- **Words are Prague time, the box is UTC**: every date goes through `jarvislib.to_ms`/`local`, also what `cr-task`, `cr-digest`, `cr-mail
  --after` and `cr-jarvis --until` read and print. Never `time.localtime` for a time Lukáš reads or says. (jarvis-d's own daily counters
  and Claude's notices, `auto_continue_ms`, stay in the box's zone.) An hour the spring skips moves on, of the one the
  autumn repeats the first still ahead counts. A whole day is kept as its Prague midnight.
- **The wiki** (personal Outline) is written by `cr-voice flush` 13 s after the dictation: a detached child of the submit, else
  jarvis-d (`FlushTrigger`, a stat per tick), one flusher at a time under `flush.lock`. Up to 100 words go into the month's document,
  only with `editMode:"append"` (any other `documents.update` replaces what Lukáš wrote there); a longer note gets its own document.
  The ids of the documents are derived (uuid5 of month or note, marked as v4, else Outline answers 400), Outline refuses a second one with the same id. A note is claimed
  (`writing`) before it is sent, from then on it cannot be undone; when the answer is lost it is looked for in the document, after at
  least a minute, before it is sent again. A flusher never queues behind one the wiki holds up. A document in the trash is replaced by the next one. The key is read from
  `tokenFile` (`tokenKey`) for each call and follows no redirect.
- **Off**: `~/.claude-remote/voice.off` (submit and retry answer `off`, notes wait; todos can still be changed). Settings:
  `voice/config.json` (`modelUrl`, `model`, `wikiUrls`, `collectionId`, `tokenFile`, `tokenKey`, `timeoutMs`, `embedModel`, `runningUrl`; defaults
  `~/.config/outline.env`, `OUTLINE_TOKEN`). Nothing names a model or a wiki by itself: without `modelUrl` dictations stay unsorted,
  without `wikiUrls`/`collectionId` notes wait, without `wikiUrls` the search is off. `state.wiki.url`, else `state.wikiUrl` while there
  is no index (both the https one of `wikiUrls`), is the only host the app opens a link to. The model of `cr-digest briefing --summary`: `JARVIS_LLM_URL`, else `llmUrl` in
  `jarvis/config.json`, else none. `JARVIS_VOICE_SPAWN=0` starts no child (tests).
- Transcripts go 90 days after they came, with their results and the notes already written; todos and reminders stay. `_prune` rewrites
  the journal before the outbox: the other way round a kill in between would write old notes to the wiki again. The text of
  a dictation is in no log: stderr and `jarvis-d.log` get the type of an error only.
- Reminders are Lukáš's own (`by` = lukas): up to 400 days ahead and 200 open, also with `cr-task remind --at "YYYY-MM-DD HH:MM"`;
  Jarvis keeps 7 days and 50 of his own. At most 380 characters, so an alert tells it whole. One the filter for Jarvis would hide or shorten
  ("pošli příkaz…", 12/2026) wakes nobody and goes out as a line in Lukáš's own words (`say` in jarvisalert). The morning briefing counts the todos due today and overdue and shows the first five as data.

**Questions over the wiki** (`jarviswiki.py`): `cr-voice ask` searches a local index and answers at once with at most 5 documents, a
detached child (`wiki-answer`) then asks the model, `cr-voice answer` is polled; one id is one question and is never run again. The
index is `voice/wiki.sqlite` (chunks of 1200 characters with the title in front, `bge-m3` vectors, FTS5 on the first five letters
without diacritics, fused by rank; `config.json` `embedModel`), a cache that is built again when broken or for another model. `state` and
`ask` (not `warm`, the start of a dictation) start a refresh (`wiki-refresh`) when the last one is older than 10 minutes; only chunks without a vector are
embedded, kept batch by batch, and one the model rejects is found by its stems alone. A listing that failed or is shorter than
`pagination.total` changes nothing; a document is dropped after two listings in a row miss it (three when over a fifth are
missing). Another vector length, a damaged file or FTS table = built again. The model server swaps between `bge-m3` and the model
that sorts dictations (about 10 s back), so the refresh sends one batch of 16 at a time and none for 30 s after `warm` or a sort
wrote `voice/dictation`; it ends after 30 minutes or 5 minutes of waiting and goes on from the kept vectors. `state.wiki` is null until there is an index,
`state.wiki.problem` is the code of what went wrong in the last refresh. The wiki is only read. Excerpts are
data: the model has no tools, its cites are checked against the numbers it was given, urls are built from the wiki's own base.
Questions live in `voice/asks.jsonl` for 90 days, the excerpts only until answered; neither they nor the answers are logged.
`voice.off` stops all of it. numpy is needed (also from the user's own packages, which `-I` of a child leaves out).

**Reading the wiki** (`jarviswiki.py`, read only). `state.wikiRead` = true says that documents can be read here: the wiki's
address and key are set and the voice is on; it needs no index and no numpy. `state.wiki.read` says the same once there is an index; `state.wiki` stays null
before that, since to an older app it means that questions work. Errors are `off`, `no-wiki` (no
address or no key), `no-answer`, `gone`, `bad-request` (and `internal`), the Czech reason is in both `say` and `message`.
  Beside a session (`ui/WikiPanel.kt`): from `WIKI_SIDE_FROM` dp of window width, on every platform, the reader stands right
  of the session as a column of its own (`WikiBeside`; never over a raw terminal), under the limit it is the full screen
  (`wikiMove`; only when the panel was used last, else the session stays). The session's content keeps its place in the
  composition; a drag moves a line and resizes once at the release. The side clicked last has the keys (`SideKeys`, a line at
  its top): the panel swallows everything but the app's shortcuts, and the desktop's AWT dispatcher keeps them off the
  terminal. "Poslat do session" asks `wiki-file` and adds the title and the path to the draft of the session beside (chosen at
  the press, written when the answer arrives, never switching) or of one picked among the tabs of the wiki's server; nothing
  is sent.
- `wiki-find {q, limit}` (20, at most 50) -> `docs` of `id,title,url,updatedMs,heading,excerpt` and `words`. The search of `ask`, and
  the last word may be only begun (2 to 4 letters). An empty `q` = the documents changed last, as the index has them. Asking the model server for a model that is not loaded
  swaps it in, and giving up after 2 s does not stop that. So it is first asked what is loaded (`GET …/running` of llama-swap, no token), and the
  question gets a vector only while `embedModel` is `ready`, nothing was dictated in the last 2 minutes and no answer is being written; otherwise
  `words` is true. Between that answer and the request the model may still be swapped out, and the search then swaps it back (known, a few ms). The address is `runningUrl` of `config.json`, else `/running` beside the `/v1` of `modelUrl`; swapctl's `auto` server
  does not have it, so behind that one every search is by words until `runningUrl` names llama-swap itself.
  `"deep":true` is the search by meaning the user asked for with a tap: it has the model swapped in as `ask` does and waits up to 20 s for it,
  one call at a time (`wiki-deep.lock`), but not while a dictation (its last 2 minutes) or an answer needs the other one. Then, or when the model does not come, it
  gives what the words found with `words` and `busy` true; `busy` is only in answers to `deep`. Never send it while typing. The app gives it about 30 s.
  That is checked once, before the request: a dictation or an answer that starts while the model is being loaded waits for that load
  (up to about 20 s) and then for its own model. `ask` has the same limit.
- `wiki-doc {id}` or `{url}` -> `id,title,url,updatedMs,text,cut`, from `documents.info`, 12 s for all addresses of the wiki together (the app gives `wiki-doc` and `wiki-file` about 20 s). A `url` is never
  opened: only its host is compared with `wikiUrls` and the last part of `/doc/…` is asked for; a relative `/doc/…` is taken too. `gone` = deleted,
  or no address has it and one said so in Outline's own words (404 with `not_found`); any other 404 comes from something in front of the wiki and is
  `no-answer`, as is a key that is not accepted (401 or 403 in JSON, `say` tells it). `text` takes at most 512 KB of JSON
  (`DOC_MAX`; a Czech letter is 6 bytes), cut after a paragraph; an open block of code is closed.
- `wiki-file {id}` -> `path,title,url`: the whole document in `voice/wiki-docs/<title>-<id>.md` (0700/0600, atomic, no link followed),
  removed 30 days after it was last written, when another one is written.
- `heading` (also in the documents of `ask`) = the heading over the passage without its markdown, null = before the first one. It comes from the
  index, so the document may have lost it, and two headings may read the same: compare letters and digits only, else open at the top.

### Voice assistant (app half, `voice/assistant/` + `ui/Voice*.kt`)

`VoiceAssistant` holds the state, one per process (`VoiceHolder` on Android, `Main.kt` on the desktop); the screens only draw it.

- **The way to the server** is one exec of `cr-voice` where Jarvis runs (`SessionOrchestrator.voiceRun`). `VoiceCommand` sends the JSON as
  base64 in a `StdinScript`, so nothing dictated is in a command, an exec request or a log (ids, counts and lengths only).
  `VoiceParse` skips what it does not know; a server without the tool answers `Missing` ("Na serveru chybí cr-voice").
- **No dictation is lost** (`VoiceQueue`, a file per dictation, `noBackupFilesDir/voice` on Android, `~/.claude-remote/voice-queue` on the
  desktop): it is on the device's disk before the exec and goes only after an answer that names its id. Submits repeat by themselves
  with the same id, a lost answer to an action with the same `op`; the server does neither twice. The retry by itself, also of what was
  left from before a restart, is a background call (`voiceRun(background = true)`: a poller's permit, no connection of its own).
- **When a dictation starts**, `cr-voice warm` gets the model loaded and, once per process, `state` tells the server's clock (else "Vrátit"
  of the first note would be cut by the clocks' difference). Nothing waits for either, a failure is only in the log. A submit has 30 s
  (15 s of the model, up to 8 s behind another dictation); after 3 s the panel says that the model is loading, closing it loses nothing.
- **One owner of the microphone** (`Microphone`): this dictation, the button of the message field or the conversation with Jarvis. The
  second one is refused in words, the wake word waits. `VoiceCapture` uses the engine chosen in Settings → Voice. With every engine a dictation
  ends at "Hotovo", after the silence set there, or after 12 s in which nobody spoke, never at a breath: the own server and Whisper record the
  whole (`wholeSilenceMs`, `SpeechEnd`). On the phone it also ends 3 s after the app went to the background. A final that is only the
  beginning of what was already shown does not replace it.
- **Without the button** (`VoiceStarter`): the quick-settings tile "Diktovat" (`DictateTileService`) and Ctrl+Shift+S (`QuickTarget.DICTATE`).
  The tile only opens the app, which starts to listen once it is in the foreground (at most 5 s later, else never: Android gives no
  microphone to the background) and asks for the permission if it is missing. `MainActivity` is exported, so an intent that
  opens the microphone needs a one-time token of this process (`QuickAccess.authorize`). A held key counts once.
- **A text goes to a session only from a tap on "Odeslat"** (`VoiceAssistant.send`, `handOff` for "Předat session"), once for a tap, over the
  checked reply exec. A lost answer, or a tmux that did not answer after the first key, is `Unknown` ("nejisté"): it goes again only with
  `again = true`, from its own button. `Typed` = it stands in the input without its Enter: finished there, never offered again. Right before the paste
  the script takes the item's claim on the server (`ReplyGuard.Once`, an empty directory in `~/.claude-remote/voice/sends/`), so a second device that
  does not know of an uncertain send gets `CLAIMED` and shows "nejisté" too. A refusal takes no claim, or gives it back when tmux itself refused the paste
  ("A text from a notification, the watch or the Velín" below), so the item can still be sent. The claim is asked for before the session's state and
  again before the script refuses (the other device may have typed it in between), also when the app itself refuses (`typedBefore`):
  a busy session or a full input may be the work of that very text. "Vložit do konceptu" is offered only when the server said nobody took it. Without an
  empty input box on the screen (a dialog, the transcript, shell mode, a draft whose first row is scrolled away) the card says so and that nothing was sent. "Vložit do
  konceptu" (`VoiceDesk.draft`) writes behind what the message field holds and sends nothing; for Jarvis it keeps the `[diktát]` frame,
  else a dictated "ano" would approve his proposal.
- **The button** (`VoiceButton`) stands in the Launcher and over the chat and the raw terminal of a single pane, each with its own place. The
  desktop's raw terminal covers whatever is drawn over it, and split panes have no room for it: there the top bar has a microphone (`onDictateInBar`). What
  `App` draws over its screens needs a `Box` as the parent (`HostKeyBannerLayout`): in a column the button took the whole height and left
  every screen empty (v1.0.631; Android's snackbar did it since v1.0.612; `WholeAppTest`, `HostKeyUiTest`). Never over a question of
  Claude, over the Launcher with the keyboard up, or when it is off here or on the server (`voiceButtonShown`). In a session it stays above
  the keyboard; a tap closes the keyboard, and a strip too low for its place shows none. It is a tap or a long press or a drag,
  never two of them. The chat keeps an empty strip at its end for it (`voiceButtonRoom`) and the Launcher's list ends above it, so nothing stays under it.
- **The panel** (`VoicePanel`) is drawn in the window, except over a raw terminal on the desktop, which would cover it: there it is a window
  (`TerminalScreen.onTerminalCovers`). Closing it, also with Back, loses nothing; only "Zrušit" while listening throws words away.
- **"Úkoly a poznámky"** reads the server once for each look, the entry in the Launcher and the Velín at most once a minute. Never on a
  timer: a recurring read would have to be `periodic = true`. Times are shown in Prague time (`VoiceTime`).
- **Both halves together**: `VoiceServerEndToEndTest` installs the real `cr-voice` into a temp home and runs the app's commands against it with
  a made-up model and wiki. Run it after a change of either side of the format.
- Pictures of all states: `CR_SHOTS=<folder> CR_SHOTS_ONLY='^hlas'` with `ScreenGalleryTest`.
- **Text mode** (`VoicePhase.Writing`, `VoiceAssistant.draft`, `ui/VoiceWikiViews.kt`), for where one cannot speak. The keyboard
  icon while listening closes the microphone and opens the field with the words heard; the microphone icon ("Nadiktovat") goes back,
  and that dictation goes on from the written text. The device keeps the last way in (`AppSettings.voiceTextMode`): while it is
  text, the button, the tile, Ctrl+Shift+S and "Další" open the field and `VoiceCapture.start` is never called; only the icon or a
  dictation asked for by name ("Diktovat") changes it back. Ctrl+Shift+I opens the field directly. One field for notes and wiki
  questions: "Uložit" is the ordinary way of a dictation, "Zeptat se wiki" only where the server has `wiki`. The unsent text is in
  `voice-queue/draft.txt` (never a login code or a key, which are not sent either) until the dictation is in the queue or the
  server has the question. A link to a heading is not taken for a code (`secretIn`). A question over 2000 characters is
  refused, the text stays whole. Desktop: Enter does the highlighted button (a field opened for a wiki question with the wiki on offer asks,
  otherwise it saves), Shift+Enter = new line, Escape closes; Enter and Escape of a composition are left to the input method.
  That Enter is swallowed until its release (`VoiceEnter`), and over a raw terminal the panel keeps one window for Writing and
  Sorting, so no repeat reaches a Claude dialog. Phone: Enter is a new line.
- **Home screen (Android)**: static shortcuts "Diktovat" and "Napsat" first (a launcher shows about four), and a widget
  (`VoiceHomeWidget`, plain RemoteViews). What it says, what fits and when it redraws is shared code (`ui/VoiceHomeView.kt`,
  counted by the tasks screen's own `VoiceLists`). It draws from `noBackupFilesDir/voice-widget.json` (`VoiceHomeFeed`):
  the last state the app read, never a connection or poll of its own. The file goes when the switch goes off or its server is
  removed (preference listener in `App`), and holds no texts when the server says off. Redraw: a new state, boot, a clock
  change and one inexact non-waking alarm (midnight Prague, a task's hour, data three hours old). Buttons and the list go
  through `QuickAccessActivity` (not exported), which gives a listening target its one-time token; "Napsat" opens the field
  and never the microphone, "Diktovat" and "Wiki" follow the remembered way (`VoiceStarter.open`). Task texts are never
  logged. With the app lock on only counts are drawn. Labels give way to icons (`VoiceHome.labels`). One redraw at a time
  (`VoiceHomeRedraw`). A saved dictation, its undo and its correction read the state once (`readSaved`), so the lists
  follow. Not for the lock screen (`home_screen` only). A changed font size shows at the next redraw.
- **Questions for the wiki** (`ask`/`answer`, `VoiceAssistant.ask`, `ui/VoiceWikiViews.kt`). The entry is offered only while the last
  `state` had `wiki`; a dictation asks for a missing one again after 5 minutes at the earliest. "Zeptat se wiki" while listening turns
  that dictation into the question (never sorted, not kept in `VoiceQueue`; a dictation without that tap goes as ever). The field
  is the one of the text mode. One `ask` per tap; the same id only for "Zkusit znovu" after a lost answer to
  `ask`, everything else (a failed answer, the limit, a refusal) is "Zeptat se znovu" with a new one. The answer is polled every 2 s
  for at most 60 s and only while the panel shows that question; every poll is a background call (skipped when there is no room), and
  after a miss, at most once in 15 s, it may open a connection where there is none. Titles, excerpts and the answer are plain text,
  numbered by their place in `docs` as the answer's `[n]` marks are; a link opens only as `https://wiki.example.com/…` (`wikiLink`,
  the host is fixed in the app). `VoiceWikiUiTest` draws every state at 320 px and font 1.6 (`CR_SHOTS=<folder>` keeps the pictures).
- **It is seen to listen**: while the microphone records (`VoiceCaptureListener.onOpen` to the end of speech) the icon pulses and
  large bars move, also in power saving; before and after they stand. The bars show no level, the engines report none. Android's own
  voice dialog reports no open microphone, it covers the panel anyway.
- **Reading the wiki** (`wiki-find`/`wiki-doc`, `voice/assistant/WikiReader.kt`, `ui/WikiScreen.kt`, `ui/WikiMarkdown.kt`). Offered
  only while `state` has `wikiRead` (also without an index, when `wiki` is null); without it a document of an answer opens in the browser as before. Entry: the icon in the
  assistant's panel and on the tasks screen, or a document of an answer (at its `heading`; the answer waits behind the screen and
  Back returns to it). The search asks 400 ms after the last key and drops every answer but the newest question's; the server searches by words
  then (`words`), and only a tap on "Hledat i podle významu" sends `deep` (up to 30 s, the word results stay meanwhile, `busy`
  is said). The way back
  holds each document's text and list position in memory; the device keeps only the last 10 ids and titles (`wiki_recent`). A
  document is cut into the markdown parser's top blocks (long lists into pieces) for a lazy list, each drawn by the chat's
  `RichBody` without file links; images and reference links become inline links (rewritten from the parser's tree, code untouched), `:::` notices become
  quotes, long tables, quotes, nested lists and code are cut too (a cut table's pieces measure their columns from the same
  cells, each scrolls by itself), html stays text. Pieces are cut only between lines (code closed and reopened); a single line over 12 000 characters
  is cut short with a notice at that place: no text vanishes without one (`WikiSplitTest`). Only definitions a reference used are
  dropped, every other line that looks like one is shown. Links go through `wikiTarget`: `https` `/doc/…` of the
  configured wiki opens in the app, `#…` jumps, other web and mail links go to the browser, everything else (other schemes, a
  name before the host) is refused and said so. Only the panel of the answer that led there waits behind the screen. A selection stays inside one block. `WikiDocumentPane` is self-contained (own bar and
  contents sheet) so it can stand as a panel.

### Reading Claude's input box

Several places read the box from `tmux capture-pane -p -e` before a key goes in: `ReplyGuard` (a spoken prompt, the idle
check before a switch), the close facts, `OwnerDialog`, and on the server `jarvismail.screen_facts` (mail, wakes, guard).
They share one rule: `InputBoxAwk.kt` for the shells the app sends, `screen_facts` in Python, both tested on
`tools/jarvis/fixtures/input-box.json`. The box is the last row that starts with `❯` + NBSP, between two rules. Since
Claude Code 2.1.357 the session's name stands in the upper one (`──── name ─`) and covers all of it when it is long
(` a long na… ─`, no `─` at its start). Such a row counts only with several marks at once: the blank before the name, ` ─` at
the end in the colour of the lower rule, a lower rule of nothing but `─`, and its length. Dim text (a suggestion, with the
cursor on it) was not typed; the character under the cursor in other text was. When in doubt there is no box, and
nothing is typed. `cr-session` reads it so since v6, `zavri-session.sh` of the `poctiva` skill through `cr-session facts`.
`DialogScript` and `DialogScreen`, which read the box only to tell
whether a dialog is gone, know the covered upper rule in a plainer form (no colour check). In a session with a name
(`/rename`, `--name`) Claude draws a rule with it in the last row of the screen under a dialog too: `DialogScript`,
`DialogScreen` and `ReplyGuard` drop that row first (`below`), else nothing of the dialog would stand below the last rule.
In a pane made narrower than the name that rule begins with a blank and an empty row stands above it. No from a
notification leaves the same row out when it looks for the focus. crd (`coveredRule` in `crd/internal/input/screen.go`) has the whole
rule since 0.5.0, tested on the same screens; before, a numbered list in the answer above such a box was a false `E_DIALOG`. The app's
`ClaudeInputBox` has the plain form, with the cursor in the box as one more mark. Both take the covered rule only right above the sign of the
box: the rule that opens a panel above it must still be a whole one.
A dialog put aside is known by the line above the box: "Send or clear your message to answer", "You can answer in a moment", and
for a plan "Claude has a question for you. It shows once you send or clear what you're typing.", up to 11 rows in a pane of 10
columns.

In the box C-u takes out one row of the screen, not the whole wrapped line (Claude 2.1.358). The guard, which takes out the
line of a wake whose Enter got lost, repeats it and reads the box again before every key.

## The chat view

The chat (`ui/TranscriptView.kt`) draws the session's transcript, answers Claude's dialogs and keeps what is being
written. Its parts that reach the server or the disk are below. They are covered by tests on the desktop (and the dialog
rig); none of them has run on a phone, a watch or a Mac yet.

### Chat markdown

`RichBody` draws messages with multiplatform-markdown-renderer, which silently drops every token it has no case for.
`ChatMarkdownFlavour` (GFM without `$…$` math) and `ChatMarkdownAnnotator` put back `~`, `$`, tags, mail autolinks and
literal `*` / `_`; an HTML block is shown as its source. A new `Markdown()` call in the chat must pass both. A link
without a scheme is a file on the session's server (`serverPathOfLink`). A message with a paragraph of over 1000
unclosed `[` (the parser is quadratic in them) or with lists and quotes nested deeper than 30 (the drawing overflows the
stack; a quote counts twice) is shown as plain text (`tooCostlyForMarkdown`). `[a][b]` is a link only with its `[b]: …`
line in the same message, an unused `[X]: …` line is drawn as text, and list numbers come from the source. Under the
desktop's inverted colours `LocalColorsInverted` makes pictures invert once more; dialogs are layers of their own and
are not inverted.

### Transcript backlog

The first read of a transcript filters on the server: records the parser drops (every attachment but `queued_command`
and a `task_reminder` that lists something, `api-request*`, `file-history-*`, `mode`, …) go before the newest 2000 lines
are taken, the search goes 64 MB back and sends at most 6 MB. Hitting any of the three offers the part before (below).
The filter is `TranscriptReadCommand.DROPPED` and must not name a record the parser reads. The offset is the end of the
last complete line.

A queued prompt and its `user` twin are paired one to one within a turn (ended by the stop record, Escape or an API
error) by `PromptTwins`, one instance per file; a `user` record stamped before the queueing (beyond 1 s of clock slack)
is never a twin.

### Older history

A chat holds the end of its transcript: the first read brings the last 2000 records that matter, and the list is cut at
5000. The row at its top (`HistoryPhase`, null = the whole conversation is shown) loads the part before on a tap:
`HistoryLoader` runs `HistoryReadCommand` over exec, 400 records or 3 MB at a time, as one of the server's two heavy
transfers ([connection.md](connection.md#heavy-transfers)), and `TranscriptStream.applyHistory` puts the result before
what is held. A record over 1 MB is left out, and a row says so. Nothing the live reads go by (`byteOffset`, the context
figure, the prompt twins still waiting) moves, and the network read runs outside `pollMutex`. `HistoryCursor` holds the
byte everything after which was read; it is replaced whenever it stops holding (the head was cut, the file got shorter,
another conversation), and an answer asked for from another cursor is dropped. Without a byte the server looks for the
record of the oldest entry held, at its last place and only among the records the chat reads (the dropped ones repeat
tool call ids): a mistake then means an overlap, which the ids absorb, never a hole. New entries are compared with what
is held, not with `seenIds`, which still know what was cut. A backlog that does not touch what is held (a long time
away) replaces it, so the list has no hole in the middle. The head is cut, and loaded history let go, only between two
records of the file (`atRecord`): the older part is read up to the record of the oldest entry held, so a record cut in
half would keep a hole.

Loaded history is limited over all sessions together (`HistoryLoader.MAX_CHARS`, 24 M characters): over it, the session
off the screen the longest lets go. A session counts as on the screen while somebody collects its `history` flow, so
only the UI may. One conversation stops at 12 000 entries. A session told that there is no room (`LIMIT`) is offered the
tap again once what it and the other chats on the screen hold fits; `HistoryLoader` looks every 2 s, only while a
session is at the limit.

`TranscriptView` keeps the row that was on top where it was whenever the head of the list changes. A `LazyColumn` finds
its first row by its key about a hundred items around, and only beyond that, or when that row is gone or is the history
marker, is it asked for a place (`requestScrollToItem`): asking ends a scroll that runs, and at the entry limit every
new record cuts the head.

The reads of older history and of pictures need `tail`, `grep -b`, `awk`, `gzip` and `base64` as they are on the Linux
box; BSD and macOS tools were not tried, and a busybox `grep` ends as "Couldn't load".

### Pictures of tool results

The exec read of a transcript empties the base64 of pictures (`TranscriptReadCommand.CUT_IMAGES`) after `tail -n` and
before `tail -c`, so the records stay and the byte cap counts what is really sent; offsets still count the file. The
parser keeps each picture's type and place (`ToolResult.images`). `ToolImageFetch` reads one picture by tool use id and
index when the user opens the result: 4 MB of base64 at most, never from the path the tool was given, because that file
may have changed. Two are read at a time in the app, never two of one server, and decoded one at a time. The place for a
read is taken inside the server's heavy transfer, so neither a busy server nor one that stopped answering holds up the
pictures of the others; the pictures of one server queue before it, so they never take both of its turns. Only pictures
with a base64 source are numbered, in the parser and in the command alike. The live streams (streamd, crd) still carry
the base64.

### Task list

`taskBoard(entries)` folds `TaskCreate` / `TaskUpdate` / `TodoWrite` calls, each where its successful result stands, and
`task_reminder` attachments. A reminder is Claude's whole list and replaces everything before it: subagents change tasks
without a trace in this transcript. A new task after a list that is all done starts a new list. The reminder is a
`SystemNote` that is never drawn as a row.

### Dialog cards

The chat answers Claude's dialogs itself. While a session on the display waits, `DialogCards` reads its screen over exec
(`DialogScript`, sent on stdin; at once, then every 5 s as `ExecKind.POLL`) and `DialogScreen` turns the capture into a
permission, a question, a review or a plan. "No dialog" counts only when a second reading 1.5 s later says it too. What
either side does not know for certain is `Unknown`: the card then only leads to the terminal, or offers No. A message
half written in Claude's input box is such a case (`DRAFT`), never "no dialog". The kind of dialog comes from the screen,
never from the hook event: tools of one turn ask at once, and their hooks fire together, in any order.

A tap carries the token of the card it was made on: the pane's newest hook event, the pane with its pid, and the dialog's
text hash, place in the queue and pane size. The server takes a lock of the pane, leaves a mark and compares the token.
In the same tmux call that sends the key it compares every row of the dialog once more, whole and in its place, the
pointer included; the condition always goes to `tmux source-file -` on stdin, over 60 000 bytes there is no Yes
(`BIG`). tmux tells only the first row a text stands in, so of a row that repeats the later ones are compared just before
that call, not in it: such a Yes takes a hold. A changed dialog gets no key and is shown anew; the app never repeats a
step. The mark is taken back when no key went out (a `SIGKILL` leaves it: the card then says it was already sent, and the
way is the terminal, never a second key). The mark of a No also stops
a Yes, a choice and a tick; a No after them may still go. A No may go again once its mark is over 30 s old and the same
dialog still stands there: its key may never have left, and an `Escape` approves nothing. A step needs a hook event:
without the hooks the card only shows the dialog.

`SENT` needs a proof: the input box, another place in the queue, an answered question's event, another text at the same
pane size, or the dialog's own next event. A resize alone proves nothing. Without a proof the step is `MAYBE`, and the
card then holds its buttons until that dialog is provably gone, whatever new hooks or widths come meanwhile; after a No
of that kind, and after a key that provably changed nothing (`UNMOVED`, except a tick), only No stays. A text that was typed and not sent is said so and
is finished in the terminal.

Yes goes only to a permission shown whole, with its one pointer on exactly `1. Yes`. Options are reached with arrows,
never by their number, because `2` on a permission allows for good. A plan can be refused from the card and is approved
only in the terminal. No (Escape) needs less: the header, the question and the options. It goes also where a Yes does
not: a hidden part (`WITHHELD`: `[+N chars]`, `not all shown`, `places not shown`, `approval withheld`), a dialog cut off
by the pane (`CUT`), a second pointer in its text (`POINTER`), one too big to check (`BIG`). A dialog the script could not
read whole gets it only when a hook announced it (`perm` / `ask`). The trust dialog is announced by no hook and gets no
key: Escape there ends Claude. A permission too long for Jarvis's sentence, or one Claude hides a part of, is never
proposed by him (`jarvisapprove.go_to_app`): he sends Lukáš to this card, to refuse it when a part is hidden.

A Bash command takes a tap only when it is one row made of a short list of reading commands (`onlyReads`); every other
command, a risky or unknown tool, a warning by Claude, a repeated row and text not scrolled to its end take a hold. So
does a file that runs by itself (git and Claude hooks, `.husky`, autostart, shell profiles, `.gitconfig`, `.git/config`,
`.envrc`, `.mcp.json`, crontab, systemd units, SSH configuration and keys, `.claude/settings*.json`; the whole list is
`RUN_FILES`). That rule is the card's own;
`PermRisk` and the Velín are unchanged. It sees only the path the dialog shows: with Claude standing inside `.git/hooks`
or `.claude` that is a bare file name, and a tap is enough.

The terminal opens by itself only when the card cannot answer, and not while a message is being written. Shapes were
measured on Claude Code 2.1.358 (dialogs of MCP tools were not): run `tools/dialog-rig/check.py` for every new version.
A shape the script does not know ends as `Unknown`.

### "Yes" from a notification

`ReplyGuard.serverCommand` sends Enter only when the dialog on the screen is the one of the event the notification was
made from: its description or command, its file (after a `cd` the end of its path), or its question and first option, the
one Enter takes; the other options are not compared. After that proof it waits 0.3 s, reads the newest event and the rows
again and sends Enter in the same tmux call that checks the rows. A dialog is drawn before its own hook has run, so "the
newest event is still mine" is no proof. Another dialog is `STALE`; a text the hook cut (600 bytes), a dialog cut off and
a missing proof are `UNPROVEN`; several dialogs waiting are `QUEUED`. In a narrow pane, where an agent's header has no
room for `1 of 2`, a permission is `QUEUED` also when another event of the turn says the same, or is an edit of a file of
the same name (`namesake`: the path on the screen may be the end of either). The turn is searched back to a finished `stop`,
an `end` or the `start` of a new process; the `start` an agent writes when it compacts its context is no boundary, and a
log cut before any boundary refuses. The script goes on stdin (`StdinScript`):
without its end marker the result is never a success and is not repeated. Where the event names nothing to compare
(`offersYes`: web, skills, MCP, a cut text) the notification and the watch show no "Ano"; "Ne" stays.

### A text from a notification, the watch or the Velín

The same command types a free text, also Jarvis' spoken prompts and answers and the voice assistant's messages. The event log vouches for the state of the
session, but Claude draws a dialog before its hook has written, and there a typed `1` chose the first option and any text
approved the command with its Enter. So the text goes in as a bracketed paste (Claude takes `/`, `!` and `@` at its start
as when typed, and never an option), only while tmux sees the input box, in the call that pastes. Enter follows when the
text is seen in the box: from then on the box has the keys and Claude puts a dialog that comes aside until the text is
sent. The same look goes with the Enter. The box is a row that begins with `❯` or `!` and NBSP, or the rule
`─ ↑ 14 more ` of a draft taller than it (the rule goes on, or the name of the session follows); a dialog's pointer
above it is text of the conversation. A typed answer to a question goes only into a question (the pointer in the third
column, with `  Ask` or, in a pane too low for the header, ` ↑ 3 more lines`), where a paste moves to the own answer, a
digit too. Refused before the paste is `NOBOX`, nothing typed. After it, it is
`STALE_TYPED` and the text stays, but only when it is to be seen: in the box, or in the own answer of the question (the
footer says `enter to submit`, also when a long answer has pushed the pointer out). Else `SENDING` stays the last word
("possibly sent"): a Claude that stood still around the paste may draw a question first, and that swallows the text. The command goes
on stdin, like the "Yes", so a long text is no longer an exec argument.

Waiting for the text also replaces the pause a spoken one had (0.4 s): an Enter that Claude reads together with the text becomes a part
of it and leaves a draft. Measured with 2.1.358 stopped for 0.15 to 1 s right before the text: with the pause every long text
stayed a draft from 0.6 s on, with the wait none did (`w5` of the rig repeats it).

A tmux call that ran into its time limit is never repeated, `timeout` ends only the client. After the paste the script tries to delete the
buffer: if that works, it was not pasted and cannot be any more (`FAILED`, "not sent"). Otherwise, and after the Enter, `SENDING` stays the last word
("possibly sent"): a tmux server that stood still for 5 s did press the Enter afterwards.

The claim of a voice item (`Once`) is a `mkdir` right before the call that pastes, so of any number of devices one gets there. It is
given back only by the script that made it and only when nothing was pasted for certain. In that moment (under a second) another device hears
`CLAIMED` and shows "nejisté" for a text nobody typed: it can be sent again by hand. With `again` a claim may already be there; the script then puts a
directory of its own inside, so the first one's `rmdir` fails and the claim stays under the text just typed.

Known limits: a pane scrolled back (copy mode), the transcript view and a panel such as `/model` take no text (before, it was
lost there and called sent); an answer to a question with check boxes stands ticked and is submitted in the terminal, and
of several questions the text answers the one shown; five rows or 800 characters reach the model as pasted content.
A text with a row like `❯ 1. Yes` from its second row on looks like a dialog once it stands in the box: it stays there
typed and not sent (`STALE_TYPED`), and every further answer is refused (`NOBOX`) until the box is cleared in the terminal.
A long answer to a question in a low pane ends the same way: it pushes the pointer out of the pane (measured in 45x20 from 600
characters, in 60x18 from 790, in 80x24 at 2000).
A question cancelled in the terminal right before the paste leaves the answer in the input box: that is said to be "possibly sent", not typed.

Known limits, of the notification and the card:
- A notification shows no content. Its "Ano" passes also for an edit Claude shows only a part of and for a file that runs
  by itself, where the card wants a hold or offers only No.
- The event of a Bash call with a description carries the description, not the command: two commands with one description
  are told apart only by the second reading after 0.3 s.
- A change only in the second occurrence of a repeated row, made between the last check of the screen and the key, is not
  seen.
- A message being written that is longer than its box (its first row scrolled away) leaves the card without a known dialog.
- No has a short condition and may refuse the dialog that followed the one on the card. That is the safe direction.

### Drafts and the message field

What is written and not sent is kept per tab in `PromptDrafts` and, through `DraftStore`, in a file of its own
(`noBackupFilesDir/drafts.json` on Android, `~/.claude-remote/drafts.json` on the desktop; replaced as a whole, mode
0600). It is written 0.8 s after the last change and at the latest 3 s after the first, at once when the field is
emptied; a failed write is tried again every 15 s. A file that cannot be read is never replaced: the tries grow apart to
5 minutes, after the third the user is told once (`PromptDrafts.notice`, shown by `App`), and from then on only the timer
and `flush` try. A damaged file is copied to `drafts.json.bad` first, which goes at the first start after 7 days, and one
odd record does not take the others. A draft goes with its tab, but only when a tab list that held the tab loses it: an
empty list at start says nothing. A draft without a tab waits 7 days and is given to another tab only when server and
Claude conversation id match, never by the tmux name. Text shaped like a login code or an API key is never written; while
a login is open in the tab only its attachments are. Of a text over 200 000 characters the last version that fitted
stays.

An empty field sends nothing; only over the terminal view Send stays an Enter. Direction marks, escape sequences and control
characters (but new lines and tabs) are taken out of what is sent, and a trailing `\` gets a space behind it (`sendableText`).

### Attachments on the phone

"+" offers camera, gallery and files (`AttachMenu`). Each request (`AttachRequests`) has a directory in `cacheDir/capture`
and an activity-result launcher of its own, so the answer reaches the session it was asked for even when Android ended the
app under the camera. What an Activity does with its answers is decided in `AttachActivity` (shared, tested in Android's
call order); `PhoneAttach` only registers and opens. An answer counts once; what this process waits for is never cleaned
up by a second Activity. `AttachFlow` uploads one file per server at a time (it is read only when its turn comes), puts
the path into the draft and deletes the local file only when `PromptDrafts.stored` says that the draft on the disk has it;
what an ended process left is resumed by the next Activity, created anew or restored; an answered request older than 24
hours is not, and the user is told the names before its files are deleted. A full phone never fails the app: a new request
is refused with a message, one under way goes on from the memory. A file may have 50 MB, a picture 100 MB (double that for
one selection), and 200 MB of the phone stay free; what is over is refused, not cut. Pictures are always encoded anew
(2000 px, upright, no EXIF); "Soubor" sends the original. Never declare `android.permission.CAMERA`:
`ACTION_IMAGE_CAPTURE` would then require it.

On the server every upload, of the desktop too, gets a directory of its own under `/tmp/claude-uploads`, so a second
`image.png` does not replace one Claude may not have read yet.

## Priority sessions (★ „Prioritní“)

The user marks the sessions they work on first; the mark only orders and highlights rows. Notifications, the watch,
Jarvis, drift/restore and `sessions.json` never read it.

- **Key and file.** The tmux name (the one identity all devices and a restore share), per server, in
  `~/.claude-remote/favorites`: one name per line, at most 500 (`ManifestCommands.FAVORITES_MAX`; the oldest go first —
  orphans of sessions closed outside the app). Its own file, not a field of `sessions.json`: drift and restore read
  that, and a client that predates the field would drop it on its merge push.
- **Writes are operations** (`ManifestCommands.favoriteWrite`): add or remove ONE name, under `favorites.lock`
  (`flock -w 3 -x`; not `sessions.lock`, which drift, restore and the reconcile take), through a `mktemp` file
  `favorites.tmp.XXXXXX` + `mv`, idempotent, the name single-quoted (`sq`) and matched with `grep -axF --` (`-a`: a
  NUL byte in the file must not turn grep's output into "binary file matches" and empty the file on the next remove
  or move). Only a regular file is read or replaced: a symlink, a FIFO or anything else at `favorites` refuses the
  write (rc 1) and makes the reconcile section unknown. Every read drops `\r` (a file edited with CRLF line ends
  still removes and matches its names). The answer is the whole file as `FAV <name>` lines between the first
  `__CR_FAV_BEGIN__` and `__CR_FAV__ rc=0` (the prefix keeps a session named like a marker from cutting it short);
  anything else is "not written". The client refuses a blank name or one with a line break. Two devices toggling at
  once both land.
- **Spreading** rides on the reconcile round of each server (section `fav`, see `docs/connection.md` "Reconcile"):
  another device's mark shows within one round (15 s, foreground). Limits: the round runs only for a server with at
  least one registered tab and only with exec routing on — with routing off (legacy) or for a server whose sessions are
  all remote rows, the marks are read only by this device's own writes.
- **This device** (`FavoriteSessionsStore`, the orchestrator's `favorites`): the server's last answer per server, kept
  in `FavoriteSessionsStorage` (one JSON blob, for a cold start and offline), overlaid with its own toggles until the
  server answers them. A toggle shows at once; the write runs on IO, one at a time per server — taps made meanwhile
  coalesce into the last wish; a failed write puts the mark back and says so once ("Prioritní session"). A round that
  STARTED before the last answer of its server is not imported (it may have read the file before that write); both
  times come from one monotonic clock (`FavoriteSessionsStore.MONOTONIC_MS`), never the wall clock. With `crd-cmd` on
  the write goes over crd; one whose answer was lost holds the next one back until it can no longer run, and the last wish is
  picked only then ([connection.md](connection.md#small-commands-over-crd-rpccmd-batch-b7)). An unknown section
  never changes anything. Several server entries pointing at one box share its file; each sees a mark with its own
  round. Deleting a server drops its key here for good: a write's answer or a round still under way for it does not
  bring it back.
- **Rename** moves the mark in the same exec (`ManifestCommands.renameSession`, see `docs/connection.md`, which also
  says what counts as a done rename); the tab's name in memory follows. A toggle of the old name this device has not
  had answered yet follows the session to the new name (`FavoriteSessionsStore.afterRename`); one already on the wire
  that lands after the move would add the old name back, so a quiet removal of the old name follows it. A move
  without an answer (the lock busy over 1 s, or a rename confirmed only by its check) and no such toggle: when the
  server's last answer had the old name marked, the device moves it itself — quietly, as the server's conditional move
  (idempotent, so a move that did land unanswered changes nothing). A toggle of
  the old name from ANOTHER device that lands after the move still leaves an orphan (no protocol for that). A
  `tmux rename-session` by hand loses the mark (an orphan line stays). A rename whose outcome stays unknown (no answer
  to the rename nor to its check) is settled before the tab's next launch decision (`docs/connection.md`, Rename):
  its check carries the move too, and an answered settle hands the set to `FavoriteSessionsStore.afterRename`. A move
  that got no answer is redone as the server's conditional move (`ManifestCommands.favoriteMove`: only a marked old
  name moves; kolo 5, W6) — never a blind add, which brought back a ★ another device had taken off meanwhile.
- **Close**: after a real close in the app (the undo window is over, `PendingCloses`) the mark goes with a separate,
  quiet `remove` — tmux names are deterministic (folder + alias), so a new session in the same folder would inherit it.
  The same after a kill from the Connect screen. A close elsewhere (another device's prune, Jarvis, by hand) leaves an
  orphan line; a fresh launch that CREATED a session under that name drops it after the create
  (`FavoriteSessionsStore.dropForFreshSession`, its own quiet exec; the create command itself is unchanged). A restore
  or a drift relaunch re-creates the SAME session (its `claude --resume`) and keeps the mark — they do not go through
  `launchSession`. The 500-line cap bounds what is left.
- **UI.** Drawer and side panel: a "Prioritní · N" section per server, below "Needs attention" (a session that is both
  stays in attention), hoisted out of its folder like attention (the folder header counts it as hoisted); none in a
  filtered (flat) list. Launcher: one global section (its list has no server sections, `LauncherPriority`). Velín:
  within a project, waiting rows first, then priority ones, then the rest; a priority row is never folded into
  "nečinné". A ★ in `c.working` marks the rows and the terminal's title; tabs are toggled from the session's context
  menu ("Označit jako prioritní" / "Zrušit prioritu", long press or right click) and the terminal's "…" menu, a
  remote row (no tab, no menu) by its tappable ☆/★ (on a phone a 48 dp target, so the row's own tap — connect — is not
  hit instead; a button with the menu's words for a screen reader).

## Storage

### ServerStorage (`storage/ServerStorage.kt`)

Persists the server list as JSON via `PlatformPreferences`. Also binds the saved SSH host keys (`connection/HostKeys.kt`, one per server; `docs/connection.md` "Host Key Verification").

### AppSettings (`storage/AppSettings.kt`)

User preferences grouped by category:

| Category | Settings |
|----------|----------|
| Terminal | `fontSize` (8-32), `colorScheme`, `scrollback` (default 10000) |
| Claude | `defaultMode`, `defaultModel` |
| Connection | `defaultPort`, `connectionType`, `autoReconnect`, `connectTimeout` |
| Connection (experimental) | `comm_pool`, `comm_exec`, `comm_hooks`, `comm_lazy`, `comm_fg_deadlink`, `comm_warm_tabs` (5-8), `comm_bg_park_grace_s` (10-3600), `comm_legacy_servers` — see [connection.md](connection.md#communication-redesign-flags-and-seams) |
| UI (Android) | `suppressSystemKeyboard`, `hapticFeedback` (`themeMode` is still stored; nothing shows or reads it) |
| Security | `biometricLockEnabled` |

### PlatformPreferences (`expect/actual`)

| Platform | Implementation |
|----------|---------------|
| Android | `SharedPreferences` (`"claude_remote"` namespace) |
| Desktop | `~/.claude-remote/settings.properties` (Java Properties) |

### One desktop app per data folder (`desktop/SingleInstance.kt`)

`PlatformPreferences` on the desktop keeps the whole file in memory and writes it whole, so a second running app would put
back what the first one changed (and both would be the same device on crd). `main` therefore starts with
`SingleInstance.claimOrExit()`, before any setting is read: a second start shows the first one's window and ends.

- **Lock.** A `FileLock` on `~/.claude-remote/desktop/app.lock`, held by the kernel for the life of the process. Nothing
  releases it earlier, so the last writes of a closing app are under it, and a killed app leaves nothing behind. The file is
  never deleted. Another `user.home` is another app. Deleting the file or renaming the folder while the app runs lets a second
  app in: the lock stays with the old file. The file holds the process id, only for the message of a second start.
- **Call.** A Unix socket `show.sock` beside the lock (folder 0700, files 0600). A connection is the whole call; one that sends
  anything or has ended meanwhile raises nothing. The app answers from the AWT thread: the window is shown, "busy" (no window
  yet, nothing drawn yet, or closing), or "failed" (showing it threw). It raises the window at most once in 2 s.
- **Nothing drawn.** On native Wayland the window counts as shown only after its first frame (`FirstFrame`): an app that never
  drew must not send a second start away as if its window were there. A call asks the window to repaint, so a healthy one answers
  at the next try. When frames cannot be counted (no skiko layer found), the window counts as shown 15 s after the start.
- **Waiting.** The second start tries the lock and the call every 100 ms: up to 8 s with an app that says nothing, up to
  `PendingCloses.EXIT_WAIT_MS` + 5 s with one that is busy (an update, a quick restart). Then it says that the running app
  shows no window and how to end it, and ends without a write.
- **No lock** (permissions, a file system without locks): the app runs as if alone, logs `single instance: no lock` and says
  so in one notification per start. A
  home too long for a socket path keeps the lock; a second start then ends with that message.
- **In front.** The window is restored and raised; when no window of the app is active a second later (Wayland leaves that to the
  compositor), a notification says that the app is already running.
- **The first update to a version with the lock.** An older app holds none, so a new one started beside it does not notice it and
  both run: quit the old one first. macOS does that by itself (`relaunchScript`); on Linux the package is replaced under the
  running app, and the update banner says to quit it and start it again.

## Session Services

`SessionOrchestrator` used to be a ~4000-line god-class. It is now a thin
**session-lifecycle coordinator** (connect → tmux → claude, reconnect,
disconnect, the `emit()` output fan-out, transport resolution) that owns and
wires a set of single-responsibility collaborator services under
`session/service/` (plus the existing `session/status`, `session/transcript`,
and `session/notify` packages). The public API surface of `SessionOrchestrator`
(constructor, callback `var`s, `StateFlow` vals, methods) is unchanged — the
composition roots (`androidApp`, `desktopApp`, `ui/App.kt`) construct it exactly
as before and it delegates to the services.

| Service | Responsibility |
|---------|----------------|
| `ConnectionRegistry` | Per-session SSH/Mosh transports, per-server transport pools + connect gates, tab→server lookups. The seam every service uses to reach a live transport. |
| `TransportResolver` | Tailscale/Cloudflare/direct transport selection (TTL cache, cooldown/fail-streak, early-death accounting) + connection-label state. |
| `TmuxProbes` | Low-level tmux/shell primitives: `kickRedraw` + client refresh, pane-geometry probe, session/transcript existence probes, shell-prompt wait. |
| `RemoteExec` (fn) | `execReadWithWatchdog` — one-shot exec with a hard wall-clock bound. The same file also holds the new `RemoteExec` / `ExecChannels` interfaces (see *Communication seams* below). |
| `ServerHealthService` | Launcher reachability health + per-server latency polling. |
| `GitStatusService` | Per-session git working-dir status (branch + dirty/ahead/behind). |
| `UsageService` | 5h/week usage %, reset mins, usage tokens. The minutes to reset come from the usage endpoint (statusline as a fallback), never from ccusage. `ccusage` runs only for the open usage dashboard and its refresh button (`ccusageCmd`): one run per 10 min per server, a failed one included, one at a time, in a systemd scope with 1 GB and no swap, 30 s. Otherwise the server's last result with its age, or "nedostupné". No systemd-run, flock or timeout on the server = never run. |
| `TranscriptService` | Transcript streams (+ `transcriptLock`), context-token tracking, the shared streamd daemon. |
| `StatusService` | Per-session activity state (`updateActivity`) + OMC remote-status pollers. |
| `NotificationService` | Input-prompt detection, needs-input notifications, the Stop-hook watcher (and, with `comm_hooks`, the hook-event and forget.log lines), login flow. (No offline input queue since kolo 5 of batch C: input without a route is never sent later.) |
| `HookCommands` / `HookEventReducer` | Server-side text of the background hooks (`hook-ev.sh`, settings merge, remove, status) and the pure reducer of their events; see [connection.md](connection.md#per-server-bootstrap-and-background-hooks). |
| `CrdTabs` | Which path a tab's terminal has, crd or SSH, and the line above it (B7, off by default). |
| `TerminalIOService` | Per-session output ring buffer + pty size tracking. |
| `ClaudeControlService` | User input send path (only into an ACTIVE tab; without a route: "Not connected — not sent", no queue) + Claude slash-control (model/effort/login/escape). |
| `RemoteOpsService` | tmux copy-mode scroll + SFTP upload/download. |
| `SessionPersistenceService` | Shared `sessions.json`, restore-script install, real-session-id refresh, forget/rename. |

### Communication seams and their wiring

New interfaces under `session/service/`, each with a production stub that keeps
today's behaviour so the pieces behind them (transport pool, exec routing,
reconcile, hooks) could be built in parallel without touching each other's files. They are reached through nullable
`@Volatile` slots on `ConnectionRegistry` (`execSessions`, `execChannels`,
`remoteExec`, `reconciler`, `bootstrap`; null = legacy) and the process-wide
`CommFlags`. The transport pool (`ServerTransportPool`, `SingleFlight`) is live behind
`comm_pool`. `SessionOrchestrator.wireExecLayer()` fills ALL the slots in one step in its
constructor (the real classes: `PoolExecTransportManager`, `GatedExecChannels`,
`PooledRemoteExec`, `DefaultServerBootstrap`, `ExecServerReconciler`) and connects the
notification service's `HookEventSink` and `PersistenceClosures`; the flags decide per server
whether anything uses them (connection.md "Wiring in the orchestrator"); the orchestrator also watches
each server's `exec` flag, so the kill switch closes (or restarts) the exec transport at run time. The stubs stay for
tests and as the documented legacy behaviour. The services reach
exec through the routing helpers of `ConnectionRegistry` (`execRun`, `execRead`,
`useChannel`) and `SshSessionHelper.withSession` (see connection.md "Exec routing"), which
only deviate from legacy when the slots are wired and the `exec` group is on for the server, or when shells are
still packed beyond the legacy 3 per transport (the kill switch): then every channel on a tab transport is counted
(connection.md "Fallback with headroom").

| Interface (file) | Stub | To be implemented in |
|------------------|------|----------------|
| `RemoteExec.run(serverId, cmd, stdin, totalMs, kind, paceStdin): ExecResult` (`RemoteExec.kt`) | `PooledRemoteExec` (typed errors, spill retry, never a partial result; works over either channel implementation) | transport pool |
| `ExecChannels.use(serverId, kind, acquireTimeoutMs) { ch -> }` and `withPermit(...) { session -> }` (`RemoteExec.kt`) | `UngatedExecChannels` (no permits); real: `GatedExecChannels` (permits per kind, void with the transport generation, LONG fallback) | transport pool |
| `ExecTransportManager` / `ExecSessionProvider`, `LinkState` (`ExecTransportManager.kt`) | `PooledExecTransportManager`; real: `PoolExecTransportManager` (one EXEC transport per server, supervisor, backoff, forwards) | transport pool |
| `ServerTransportPool.setKeepAlive(ms)`, `ExecTransportManager.setKeepAlive(ms)` | pool: applies to every live transport and to later ones; manager stub: records it | transport pool |
| `ServerBootstrap` (`ServerBootstrap.kt`) | `NoopServerBootstrap`; implemented by `DefaultServerBootstrap`, wired (built on first use) by the orchestrator | wiring |
| `ServerReconciler` (`ServerReconciler.kt`) | `LegacyServerReconciler` (executes today's forget rule); real one: `ExecServerReconciler` (one `reconcileAll` exec per server, see connection.md "Reconcile") | reconcile |
| `PersistenceClosures.recentlyClosedLocally(serverId, name, withinMs)` | `None`; `SessionPersistenceService` implements it | reconcile |
| `HookEventSink` | `NoOp`; `NotificationService.hookSink` calls it; the orchestrator's sink re-arms the notify latch and asks the reconciler for `checkUuid` / `checkClosed` | hook-event reducer, wired in the orchestrator |
| `HookCapContract` (CAP: marker in the config dir's settings.json, no `disableAllHooks`; `claude-remote-hookev.installed` is audit only) | executable reference | reconcile reads, hooks install writes |
| `CommLogFormat` (`data/60s` tail, `Attach` line) | final | emitted by the orchestrator (`data/60s exec=` = reconcile execs of the minute; `Attach` per connect and reconnect) |

Services take their dependencies by constructor injection (the shared
`CoroutineScope`, `ConnectionRegistry`, `TabManager`, an `isBackground` getter,
and lambdas bridging to sibling services or facade callbacks). Each service
keeps its own lock private and exposes lock-holding methods — the raw
`ConcurrentHashMap`s and monitors are never shared across responsibilities.

## Module & file conventions

To keep the modular structure from decaying back into god-files, new code
should follow these rules:

- **Soft limit ~500 lines per file.** Past that, split — no god-classes, no
  2000-line Compose files. UI: one file = one screen or one contiguous area
  (top bar, control bar, side panel…); non-`@Composable` logic (parsing,
  render-model building) goes in its own `*Model.kt` / `*Parsing.kt`.
- **One class = one responsibility.** Stateful logic that coordinates the
  session lives behind a dedicated service in `session/service` (or
  `session/{status,transcript,notify}`), not inline in the orchestrator.
- **Shared mutable state stays behind its owning service, guarded by that
  service's private lock.** Never expose a raw shared `ConcurrentHashMap` /
  monitor across responsibilities; expose intent-revealing methods instead.
- **Package layout:** `model` / `connection` / `storage` / `util` (core),
  `session` + `session/{service,status,transcript,notify}` (domain),
  `ui` + `ui/{components,theme}` (UI). New code belongs in the existing package
  that matches its responsibility.
- **Wiring is manual, in the composition root** (`Main.kt` / `MainActivity` /
  `App.kt`); services receive their dependencies via the constructor. No DI
  framework.
- **Everything shared stays in `commonMain`;** platform specifics go behind
  `expect`/`actual`.

## Kotlin Multiplatform Structure

```
shared/src/
├── commonMain/    # all shared logic (ui/, session/ + session/service, …)
├── androidMain/   # 3 actual implementations
│   ├── MoshManager.kt          # ProcessBuilder with bundled binary
│   ├── PlatformPreferences.kt  # SharedPreferences wrapper
│   └── PlatformBackHandler.kt  # OnBackPressed callback
└── desktopMain/   # 3 actual implementations
    ├── MoshManager.kt          # System mosh command
    ├── PlatformPreferences.kt  # Properties file wrapper
    └── PlatformBackHandler.kt  # No-op
```
