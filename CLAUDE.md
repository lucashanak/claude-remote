# claude-remote — what a session must know before touching the code

KMP app (Android phone + Wear through the phone + desktop) that drives ~50 Claude sessions living in tmux on a dev box over SSH.
Details live in `docs/`; this file only points at the places of truth and at the traps.

## Places of truth
- **Connection layer** — `docs/connection.md` (pool, exec transport, flags, seams, reconcile, bootstrap, hooks). Flags and their
  implications: `shared/.../session/service/CommFlags.kt` (`effectiveFor(serverId)` for any per-server decision; `deviceDefaults` never).
- **Pool / handshakes** — `connection/ServerTransportPool.kt` + `SingleFlight.kt` (≤ 3 handshakes per transport key, shell cap 8 only
  while the server's exec transport is up, else 3).
- **Exec transport and channel budget** — `session/service/ExecTransportManager.kt`, `RemoteExec.kt` (`GatedExecChannels`, typed
  `ExecUnavailable`); routing helpers in `ConnectionRegistry` (`execRun`, `execRead`, `useChannel`). Fallbacks only onto a transport
  with channel headroom (sshd default `MaxSessions 10`; the dev box has 30). Every tab-side channel is counted against its transport
  (`withTabChannel`/`onServerTabChannel`, `TabChannels`); never let sshd refuse. No room = a poll (`ExecKind.POLL`) or a
  `periodic = true` caller skips its turn; a one-off waits only for a slot that is still settling, within its own budget minus the
  route's open floor, and gets "no room" at once when nothing settles (`docs/connection.md` "Who waits for a settling slot"); with
  several tab transports it waits on the one that leaves the longest wait. A new periodic caller must pass `periodic = true` (the
  reconcile loop does since dávka F). One reserve slot for short channels only; transfers never take it. A new channel
  site without a token is a budget leak.
- **Channel opening** — every SSH channel open goes through `connection/ChannelOpen.kt`: floor `MIN_OPEN_MS` (cf 1.5 s / lan 0.3 s),
  the open keeps running detached until confirmed or `OPEN_DEAD_MS`, a late confirmation is closed. The one exception is
  the write watchdog's probe in `SshManager` (`direct-tcpip` to 127.0.0.1:1, through `ChannelMeter.connect`): its refusal is
  the answer it wants and must never mark a transport `full`. JSch 0.2.21 never sends
  CHANNEL_CLOSE for an open that timed out, so a bare `ch.connect(t)` leaks an sshd slot. sshd counts a channel against
  MaxSessions until it reaped the command, so a counted slot comes back only once the channel settled (sshd's CLOSE, ≤ 3 s) plus
  a 200 ms grace (`afterSettled`, `ServerTransportPool.releaseChannel`); giving it back at our own CLOSE was the n3 refusal. A transport is replaced after 3
  serially-started unanswered full-budget opens or 2 refusals with headroom; health swaps are spaced 30 s → 300 s. A refusal the
  channels we closed ourselves can explain (suspects: closed before sshd's CLOSE, no exit status, kept 30 s) is not counted while
  `sessionChannels + suspects < MaxSessions` — a sum, not "any suspect". A shell transport sshd refused on is `full`: only one short
  counted probe per 15 s gets on it, `full` ends when a channel sshd confirmed after the latest refusal has settled, and new shells
  stay below the refused occupancy until proofs raise that limit one step each. Known limit: a probe taken by a token that opens
  no channel through `ChannelOpen` proves nothing (`full` ~1 min on average). `docs/connection.md` "Channel budget". Pollers take
  `ExecKind.POLL` permits (no wait, silent skip, counted in the `poll skipped` line); 2 of 6 SHORT permits stay for interactive work.
- **Keepalive over Cloudflare** — JSch's keepalive never fires through `CloudflareProxy` (no socket); `TunnelKeepAlive` sends
  `sendKeepAliveMsg` itself and counts unanswered keepalives, not idle time (the interval switches 60 s ↔ 10 s with foreground state).
- **Writes to JSch** — never from the Android main thread: a socket write that throws leaves the cipher one packet ahead and sshd
  drops the link (`Corrupted padlen`, `Invalid ssh2 packet type`). Resize, close and reconnect run on IO; `TransportWriteGuard` closes
  a direct transport whose write failed.
- **Input delivery** — one queue per SSH connection keeps the order of the sends (`SshManager.InputQueue`; a coroutine per key let
  Enter overtake its message). user input goes only to an ACTIVE tab; without a route it is dropped with "Not connected — not sent" and never
  sent later (the offline queue is gone: after a reconnect it could confirm a different dialog). Terminal-emulator replies go through
  `sendTerminalReply`; watch/notification replies through `ReplyGuard` over exec. A reconnect never ends ACTIVE over a dead shell, the
  SSH attach line ends with `|| exit 1`, and an early death after "success" counts as a failed attempt (backoff 4 s → 60 s).
  The one exception is the chat's own controls (input bar, slash chip, snippet, Escape in the chat view) while the server has
  `crd-in` on: one `IN` through crd (`in.once`), also for a tab without its terminal, never repeated and never sent later; crd looks
  at the screen first and writes nothing into a dialog, a draft or a screen it does not know. After a refusal the terminal's way
  is allowed only for the codes in `CrpInOnce.REFUSED_STAGE_A`, never after a lost answer. A new caller of `sendMessage` joins
  the tab's queue. `docs/connection.md` "Chat messages over crd".
- **Tab row writes** — never write back a whole `ClaudeSession` read before a suspend point (`addTab(tab.copy(…))`, an upsert of that
  snapshot): it reverts what changed meanwhile — an ACTIVE tab went back to CONNECTING and every key ended "Not connected — not sent"
  over a live link (2026-11-11). Change fields with `TabManager.updateTab(id) { … }` and persist its result; null (tab closed or
  transform declined) = write nothing. `resolveSessionAccount` corrects only while the tab holds the account read before its probe and
  never while a user's switch is pending (in memory only — lost on app restart); its manifest push goes only over exec (`whenExecUp`).
  Details: `docs/architecture.md` (account check).
- **Big exec requests** — nothing over 4 KB as an exec argument (`ExecArgumentSizeTest`); larger payloads go over stdin, paced (the
  80 KB restore installer through cloudflared left a transport that opened no channels). Close, close facts, restore and the
  `cr-session` install go through `StdinScript` (short launcher, body on stdin, runs only when the end marker arrived; no
  `__CR_END__` = never success: close → fallback, facts → null, restore → Unknown, install → SESSIONOPS_FAILED). Bootstrap,
  hooks v2, streamd, reconcile and the ET server install are still capped exceptions.
- **Fresh launch** — `SessionOrchestrator.launchSession` creates the session first over exec (`ClaudeConfig.buildFreshCreateCommand`:
  `new-session -d -e CR_LAUNCH=<nonce>`), only then adds the tab, which attaches. Never kill or adopt a session that holds the name;
  never let a tab exist before its name is ours. Socket heal: `tmux-sockheal.sh`/`sg_guard` generated in `SessionPersistenceService`.
- **Forget rules** — `session/service/ServerReconciler.kt` + `ManifestCommands.reconcileAll`: forget only if tombstoned ∧ absent from
  `list-sessions` ∧ another live session of the box's own prefix or of `claude-server-` exists; an unknown/truncated section never
  forgets.
- **Session-name prefix** — one place: `TmuxNameParser.prefixFor(serverName)` / `DEFAULT_PREFIX` (`claude-server-`); a literal
  elsewhere fails `TmuxPrefixGateTest` (named exceptions: Jarvis, `cr-session` bodies). Liveness for forget, prune and the push guard =
  own prefix ∪ `claude-server-`, compared as fixed strings. A box with another name gets its prefix in `~/.claude-remote/prefixes`
  (written by the installer; drift reads only lines that pass `cr_prefix_ok`). Drift adopts a session of a non-default prefix only
  when claude runs there with the app's `--dangerously-skip-permissions`/`--allow-dangerously-skip-permissions`, or when the app's
  `sessions.json` has the entry (then its metadata is kept, never a default YOLO).
- **Hooks** — `HookCommands.kt` (install/merge/`hook-ev.sh`), `HookEventReducer.kt`, `NotificationService` watcher. Claude 2.1.316
  hot-reloads `settings.json` within ~1 s, so installing hooks affects every live session at once: install only on the explicit
  per-server Settings action; `~/.claude-remote/hookev.off` is the instant off switch.
- **Wiring** — `session/SessionOrchestrator.kt` (`wireExecLayer`).
- **Chat dialog cards** — `session/service/{DialogScript,DialogCards}.kt`, `session/DialogScreen.kt`, `ui/DialogCard.kt`;
  "Yes" from a notification is `ReplyGuard.serverCommand`. After any change of either script and for every new Claude
  Code version run `python3 -B tools/dialog-rig/check.py` (real Claude, fake API, own tmux socket, about an hour).
  `docs/architecture.md` "Dialog cards".
- **Transcript and history** — the server filter (`TranscriptReadCommand.DROPPED`) must never name a record the parser
  reads; older history never moves what the live reads go by, and only the UI may collect a `history` flow.
  `docs/architecture.md` "Older history".
- **Heavy transfers** — a new upload-sized read or write goes through `withHeavyTransfer(serverId)` (2 per server, never
  nested, time limit inside), so the answer to a dialog keeps a channel. `docs/connection.md` "Heavy transfers".
- **Drafts and attachments** — `ui/PromptDrafts.kt`, `storage/DraftStore.kt`, `ui/AttachFlow.kt`: a local file goes only
  after `PromptDrafts.stored`; login codes and API keys are never written; no `CAMERA` permission.
  `docs/architecture.md` "Drafts and the message field".
- **Voice assistant** — app `voice/assistant/` + `ui/Voice*.kt`, server `tools/jarvis/{cr_voice,jarvisvoice}.py`: a dictated text goes
  into a session only from a tap on "Odeslat", is never sent again by itself, and never answers a dialog; the wiki is only
  appended to. Off: `~/.claude-remote/voice.off`. `docs/architecture.md` "Voice assistant".
- **Priority sessions (★)** — one file on the server, `~/.claude-remote/favorites` (a tmux name per line; add/remove/move
  in `ManifestCommands` under `favorites.lock`, `grep -a`), read by every reconcile round in its `fav` section; the client side is
  `FavoriteSessionsStore` (wishes queue, ack = server truth). Details: `docs/architecture.md` "Priority sessions".
- **Rename** — one builder, `ManifestCommands.renameSession`; under one hold of `sessions.lock` it runs `tmux rename-session`
  (never under `timeout`: a killed client still lets a stalled server rename later, without the tombstone), clears the new
  name's tombstones, writes a transient tombstone of the old name (else drift relaunches it: a second claude) and prints
  `__CR_RENAMED__` only then. A rename without a certain answer is stored as `UncertainRename` before the exec and settled by
  the idempotent `renameCheck` before ANY connect of that tab (`SessionOrchestrator.settledForLaunch`); no answer = backoff,
  never Rebuild. The alias changes only with the new name and is capped at 64 characters (exec stays under 4 KB).
  `docs/connection.md` "Rename".
- **Metrics** — `tools/relay-metrics/` (extractor + hourly `snapshot.sh` from the user crontab).
- **crd (Stage B relay daemon, Go)** — `crd/` + `docs/crd.md`; wire format CRP/1 with golden vectors in `protocol/crp/golden/` (the
  source of truth since B1a; `python3 -I protocol/crp/golden/gen.py --check`). **0.2.2 runs on the dev box** (`claude-remote-crd.service`, since 2026-12-16):
  never run `crd serve` by hand against the live socket, install or replace it only on Lukáš's word through
  `crd/install/crd-install.sh` (keeps `crd.prev`; `CRD_MODE=rollback`). The streams are off by default in the app; a server switches them on for
  every client in `~/.claude-remote/client-flags.json` (`{"on":["crd-ev","crd-tx"]}`, read at bootstrap and every 10 min in the
  foreground; `crd-tx` never on a crd older than 0.2.2). Way back: remove the key, or `~/.claude-remote/crd.off` for all of crd.
  Terminals (B7, crd 0.4.0): `crd-term` or `crd-term-desktop` in the same file, off by default, only over tmux 3.5a; off at once through
  `~/.claude-remote/crd-term.off`. Such a tab is ACTIVE with no `SshManager` (`docs/connection.md` "Terminals over crd").
  Small commands (B7, crd 0.5.0): `crd-cmd` in the same file, off by default (`docs/connection.md` "Small commands over crd"). A write runs only
  when it matches the daemon's template byte for byte: whoever changes `favoriteWrite`, `favoriteMove`, `saveFileCmd` or `remoteAppendCommand`
  changes `gen.py`, `rpc/template.go` and `CrpPrescan.kt` with it (`DenyScanTest`). A new write in one of the groups goes through `WriteFence`.
  Clients log `ev stats`/`tx stats … route=crp|watcher|streamd`; the daemon logs to `~/.claude-remote/crd/crd.log`. Go 1.27.3 in
  `~/.local/go`; CI job `crd` runs `go test -race` and `CGO_ENABLED=0`, crdlint and the static-binary check.

## Traps (each one has happened)
- Desktop undo snackbar for closes: a Compose `DialogWindow` is DOCUMENT_MODAL and blocked the Mac main window, and a hover
  pause that never got its exit event froze the countdown — `FloatingSnackbar` is MODELESS + `APPLICATION_EXCLUDE`, and a
  `PendingCloses` pause ends by itself after `MAX_PAUSE_MS` (30 s).
- **Tests run inside one of the user's live tmux sessions.** Every Test task gets a private `TMUX_TMPDIR`/`HOME` and a tmux shim
  (root `build.gradle.kts`, `scripts/test-shims/tmux`, keep its exec bit). Never call tmux on the default socket from a test.
  A tmux server a test starts (`SshdFixture`, `DriftWorld`) gets the shims first on its PATH, so a pane never runs the real
  `~/.local/bin/claude`; keep it that way in any new fixture.
  A `TMUX_TMPDIR` that does not exist (yet) = the LIVE socket: tmux silently takes `/tmp`. Create the directory first and check
  it (`[ -d "$TMUX_TMPDIR" ] || exit 1`), give every tmux call of your own script an explicit `-S <own path>`, and never run
  `kill-session` in a loop over `list-sessions`; clean up with `kill-server` on your own `-S`.
- **Never create a symlink in a test that points outside the test's own temp root, and never use `File.deleteRecursively()` in tests**
  — Kotlin follows directory symlinks. On 2026-11-02 a test with `dirlink -> /tmp` deleted the live tmux socket; drift then relaunched
  all 51 sessions as duplicates. Use `testsupport/safeDeleteTree`; a syntax test enforces it.
- `LiveFileCanary` guards live files and the live tmux socket identity; a canary failure is a real alarm unless its message names a file
  the live Claude processes rewrite (e.g. OAuth refresh of `.credentials.json`) — then rerun once and report it.
- Never `tmux kill-server`/`-g` options/`window-size manual` on the default socket, never `systemctl --user daemon-reload`, never edit
  `~/.claude-remote/{drift,restore}.sh` by hand, never read or copy `~/.claude/.credentials.json`.
  - The one exception (Lukáš, R3 = 3c): `~/.claude-remote/bin/cr-session` (`SessionOpsScript`) runs the launch builder's own
    `set-option -g` (`ClaudeConfig.optionsPreludeBody`/`createBody`: idempotent, the same every app launch sends, never
    `window-size`) on the live server. Keep it composed from those pieces; it never runs `kill-session` on a name it creates.
- Account dirs `~/.claude-remote/accounts/*/settings.json` are symlinks to `~/.claude/settings.json`: write through the realpath,
  never `mv` over the account path.
- Debug builds hide release-only compile errors: always also run `:shared:compileReleaseKotlinAndroid :androidApp:compileReleaseKotlin`.
- Other sessions work on `main` in this same checkout: unpushed work belongs on a branch, or it may be pushed by someone else.
- The restore installer is marker-driven (`MARKER` in `SessionPersistenceService`): a generator change without a marker bump never
  reaches a box that has the marker, and a bump rewrites the live scripts on the next launch of any client: only after Lukáš's
  consent that day and a supervised install with pre/post checks (marker via `sort -V`, `pane_pid`/`session_created` unchanged,
  3 ticks `Result=success`). Each installer keeps the scripts it replaces as `.v<old>` (`rollbackCopy`); moving them back is
  the second exception to "never edit drift/restore", only with Lukáš's explicit consent that day, and lasts until the next
  client launch of the newer marker (a lasting way back is a hotfix with the next marker).
  - The live box ran v19 from 2026-11-10, v20 (batch E) from 2026-11-12 v21 from 2026-12-06 and **runs v22 since 2026-12-23 18:31 UTC** (v21 was installed
    under supervision; OOMPolicy hotfix: restore.sh's tmux anchor asks for `OOMPolicy=continue`; drift.sh and
    tmux-sockheal.sh change only in their compat line); its installer kept the v20 scripts as `.v20`. The v20 → v21 diff is pinned in `golden/restore-installer-v20-to-v21.diff`
    (`DriftPrefixesTest`), the step itself in `DriftV20IntegrationTest.theStepFromV20…`. v21 changes no shared file format.
  - **v22** (F5h, installed under supervision, v21 scripts kept as `.v21`): drift clears `accountSlug` of a session whose claude certainly runs on the default
    login (`acct_known` in drift.sh; anything uncertain keeps the old slug). Diff in `golden/restore-installer-v21-to-v22.diff`, step
    and way back in `DriftV22IntegrationTest`, `.v21` copies kept; no shared file format changes. Until then the box has v21's fault.
- **OOM and the tmux scope**: systemd's default `OOMPolicy=stop` stops a whole scope when the kernel OOM-kills one process in it;
  for the tmux server's scope that is every session (2026-12-05 19:58). Every anchor (client prelude, `cr-session`, restore.sh)
  asks for `OOMPolicy=continue` and falls back to the plain scope only while there is still no server. A running scope cannot
  be changed (systemd 252 refuses it in `set-property`): a server created before that keeps `stop` until it is created again.
  The live server was created again after the OOM of 2026-12-08 02:00 and runs in a scope with `continue`.
- Drift before v20 (`for s in $(tmux list-sessions …)`) splits names with a space: `claude-server-My Project` is adopted as
  `claude-server-My` and self-heal starts a duplicate claude. v20 reads names with `while IFS= read -r` and targets a session as
  `-t "=$s"` but a pane or window as `-t "=$s:"` (`display-message -p -t "=$s"` prints nothing with rc 0) — keep it that way.
- Drift brakes (v20): `~/.claude-remote/drift.off` stops a tick before it does anything; `drift-heal.off` only switches the socket
  guard off and is **no relaunch brake** (`docs/architecture.md`).
- Claude 2.1.32x dialogs have NO `y`/`n` keys: Enter takes the focused option, Escape says no. `n` + Enter was ignored and
  then picked the focused "1. Yes" — every "Ne" button approved (fixed 2026-11-11, 1445d7a/4b0f2c4). Answer a dialog only
  with Enter while the screen shows the focus on the one-time "1. Yes" (never "always allow"/"auto mode"), or Escape while
  the dialog's numbered options are still on the screen (`ReplyGuard.serverCommand`, `tools/jarvis/jarvisapprove.py`).
  The newest hook event does not name the dialog on the screen (tools of one turn ask at once, a dialog is drawn before
  its hook ran): a Yes needs the event's text on the screen, and the key goes in the same tmux call that compares the
  exact rows (`#{C/r:^…$}`; a substring finds `rm a` inside `rm a b`). A free text goes in only as a bracketed paste (a typed
  digit picks an option), it and its Enter each in the tmux call that sees the input box; the Enter waits until the text is seen, no pause
  replaces that. A voice item's claim is taken right before the paste and given back only when nothing was pasted for certain.
- Generated shell: never a variable as the command (`$T tmux …`) — zsh does not word-split it; spell `timeout 3 tmux` in both branches.
- `~/.cache/davka-a/sockguard.py` calls `tmux display` on the default socket: do not hand it to agents; take the server pid from `ss`.
- Mutation runs: never a glob that matches your own runner (a recursion took the box to load 1400 on 2026-11-07); run mutants
  serially with `timeout`, and build with `--max-workers=2 -Pkotlin.daemon.jvmargs=-Xmx3g` while other sessions build.
- `LiveFileCanary` tolerates exactly `~/.claude-remote/jarvis/status.json` and `d-state.json` (rewritten every ~5 s by `jarvis-d`);
  `~/.cache/claude-remote/jarvis-alerts` and `events` are append-tier. The live app rotates `events` after 1000 lines
  (`events.rotated` appears): a "truncated" alarm on it during a run is that rotation — rerun the class once.
  That rotation keeps only the last 200 lines; the history lives in `~/.claude-remote/jarvis/events-archive/<UTC day>.ev`
  (jarvis-d appends every event line it reads, keeps 30 days; files 0600 — they hold permission texts such as Bash
  commands, so they never leave the box).
- crd tests: only through `crd/internal/testenv` (private root 0700 under a short `GOTMPDIR` base — `sun_path` is 108 bytes; the
  harness refuses a base inside `/tmp/tmux-1000`, `~/.claude-remote` or `~/.cache/claude-remote`). `itest` takes
  `~/.cache/crit-integration.lock` itself — never wrap `go test` in another `flock` (it deadlocks on its own lock). No
  `pgrep`/`pkill`/`killall`, not even to read: a test runner signals only processes whose `/proc/<pid>/environ` carries its own base.

## Build and test
See `docs/building.md` and `docs/TESTING.md` (gradle 8.11.1 in `~/.local/gradle/`, JDK `~/jdks/jdk-21.0.5+11`; integration tests
serially under `flock ~/.cache/crit-integration.lock`). Finished work: commit (no AI attribution lines) → push `main` → watch GHA
`Tests` and `Build and Release` to green.
