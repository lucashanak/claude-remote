# crd — the claude-remote relay daemon (Stage B)

`crd` is one Go daemon per host under `systemd --user`. The app talks to it through **one counted exec channel**
running `crd --stdio` (the shim), which relays CRP/1 frames to the daemon's unix socket. It replaces the notify
watcher (`tail -F`) and streamd with durable, resumable streams (B1a) and runs the app's tagged one-off commands
(`rpc exec`, B1b) and, since 0.3.0, delivers whole chat messages and Escape (`in.once`, B6). Since 0.4.0 it
carries terminals (`term.pty`, B7), since 0.5.0 the app's small commands (`rpc.cmd`, B7); the durable input is a later stage. The normative spec is B0 revision 2 (`.omc/research/relay-design/stage-b/B0-spec.md`, kept outside
the repo); the golden vectors in `protocol/crp/golden/` are the source of truth for the wire format since B1a.

**On the dev box crd runs since 2026-12-10 (0.2.2 since 2026-12-16), installed under supervision;** the app's commands go through it,
`ev` and `tx` only where the server's `client-flags.json` switches them on. No lane or test installs the unit or runs `crd serve` against the live tmux socket, `~/.claude-remote`,
`~/.cache/claude-remote` or `/tmp/claude-notify`. The install is opt-in per server (Settings), supervised the
first time ("Live install" below), and `crd.off` switches it off at once (owner decision 2026-12-05, replacing the §9
gate).

## Layout

| Path | What |
|---|---|
| `crd/cmd/crd` | `main` |
| `crd/internal/crp` | CRP/1 codec: frame layout, canonical header writer, receiver rules, types, error codes |
| `crd/internal/daemon` | modes and paths, socket, handshake, connection table, priority writer, liveness, `crd.off`, graceful stop, sd_notify, log and stats |
| `crd/internal/stream` | durable streams: resume ring and ack guard, `ev` sources with seeding and rotation, `sess`, `tx` |
| `crd/internal/tmuxgate` | the only tmux caller (argv gate, `-N -S <guarded>`) and the socket guard |
| `crd/internal/rpc` | `rpc exec`: checks and `deny_scan`, the child, the one signalling function, `state/children` and the reap |
| `crd/internal/input` | `in.once`: the queues, the delivery plan, the reading of Claude's screen (recorded screens in `testdata/screens`) |
| `crd/internal/term` | `term.pty`: the tmux client on a PTY, the image and its queue, the input (keys and mouse bindings in `testdata`) |
| `crd/internal/lane` | what the writers into a session share: the turn, and the list of crd's paste buffers |
| `crd/internal/client` | client side: shim prelude, handshake, client stream state machine, `crd probe` |
| `crd/internal/cli` | the modes of the binary (`serve`, `--stdio`, `version`, `selftest`, `probe`) |
| `crd/internal/testenv` | the Go test harness (imported only by `_test.go` files) |
| `crd/tools/crdlint` | CI gate over the Go syntax tree |
| `crd/install` | installer script, unit template, CI gate (`verify-unit.sh`), systemd 252 container |
| `crd/build.sh`, `crd/VERSION` | reproducible release build; the crd semver |
| `crd/internal/installtest` | installer tests against `systemctl`/`curl` doubles |
| `protocol/crp/golden` | 74 golden vectors, `index.json`, `gen.py` (reference models) |

## Modes

| Mode | What it does | Creates files? |
|---|---|---|
| `crd serve` | the daemon; refuses (exit 1, stderr only) unless it is the systemd unit or in test mode | yes, under `~/.claude-remote/crd/` |
| `crd --stdio` | the shim: answers `E_OFF` / `E_DAEMON_DOWN` itself, else relays bytes both ways | no |
| `crd version` | `crd <semver>`, the semver of `crd/VERSION` (constant `cli.Version`, a test keeps them equal) | no |
| `crd selftest` | environment, path lengths, `/proc/net/unix`, inotify, a bind in a fresh temp dir | only that temp dir |
| `crd probe` | CRP client: handshake, `SUB ev/sess/tx`, ACKs, one output line per item, transcripts rebuilt into `-tx-out` | only `-tx-out` |

`crd serve` counts as "the unit" only with `NOTIFY_SOCKET` ∧ `INVOCATION_ID` ∧ no `TMUX` ∧ `SYSTEMD_EXEC_PID` = its
own pid ∧ the last component of `/proc/self/cgroup` = `claude-remote-crd*.service` ∧ `HOME` = the passwd home.
`INVOCATION_ID` alone is inherited by every live tmux session on the box and proves nothing.

Probe output lines (tested in `itest/round2_test.go`, the acceptance parses them): `welcome <header>`,
`ev <ep> <seq> <src> <base64 line>`, `sess <ep> <seq> <ops>`, `snap <st> <ep> <seq> <from> <reason>` (plus
`sesstable <sessions>` for `sess`), `tx <wid> <f> <o> reset=… more=…`, `gap …` (exit 3), `bye <code> <msg>` (exit 4).
The probe sends `PING` every `-ping-ms` (default 15000, also its `HELLO.pingMs`), so a quiet probe is never closed as
idle. Example: `crd probe -sub ev,sess -tx w1:<uuid>:0 -tx-out /tmp/x -for 1m`.

## Paths on the host (production)

All from one `HOME` (the unit's, checked against `/etc/passwd`); `os.UserCacheDir`, `XDG_*_HOME` and `os/user`
are never used. `~/.claude-remote` is created if missing but its mode is left alone; 0700 is forced only on
`crd/`, `crd/state/`, `crd/run/`. The log and the lock are opened with `O_NOFOLLOW`.

| Path | Use |
|---|---|
| `~/.claude-remote/crd/state/crd.lock` | singleton `flock` |
| `~/.claude-remote/crd/state/children` | the running rpc children, for the reap of the next start ("rpc exec" below) |
| `~/.claude-remote/crd/run/crd.sock` | daemon socket (dir 0700, socket 0600, own uid only via `SO_PEERCRED`) |
| `~/.claude-remote/crd/crd.log` | `key=value` log, cut to 16 MB at 20 MB, never content bytes; `crd stats …` every 60 s |
| `~/.claude-remote/crd.off` | instant off switch (inotify + 1 s stat): `BYE E_OFF` to every connection within 1 s, and instead of WELCOME to one that was still in its handshake; no `ev` source is read, no polling, watches or rotation; afterwards every follower goes on from its offset. The providers are told first (a round in flight ends before a client hears `E_OFF`), but for at most 1 s: a provider that hangs never holds up the `BYE` or the way back (log `crd-off-slow`) |
| `~/.cache/claude-remote/{events,notify,jarvis-alerts}`, `/tmp/claude-notify`, `~/.claude-remote/forget.log` | `ev` sources (seeding order events, notify, legacy, forget, jarvis). Opened through `daemon.OpenBeneath` (`O_NONBLOCK|O_NOFOLLOW`, in test mode below the test root with no link on the way out), then `fstat`: only a regular file owned by the daemon's uid is read; a FIFO, device, link or another owner's file (e.g. a FIFO someone put at `/tmp/claude-notify`) is closed unread, logged once per streak (`ev-not-regular … why="ev source not a regular file"`) and tried again every round |
| `~/.cache/claude-remote/rotate.lock`, `events.rotated` | crd's own rotation lock and the stamp; only the stamp is shared with the Stage A watchers (they take no lock, so the lock does not exclude their rotation), both opened through `daemon.OpenBeneath` (the stamp's times are set on the descriptor; a FIFO there fails instead of stopping the round) |
| `~/.claude/projects/*/<uuid>.jsonl` | `tx` transcripts (streamd v4 semantics); opened with `O_NONBLOCK` (in test mode through `daemon.OpenBeneath`), read only when `fstat` shows a regular file of the daemon's uid (else log `tx-not-regular wid=…` once per path and streak, the watch stays) |
| `realpath(${TMUX_TMPDIR:-/tmp})/tmux-<uid>/default` | the guarded tmux socket: exactly one listener, accepts `connect()`, else no tmux call at all |

## Test mode

`CRD_TEST_ROOT` set ⇒ test mode, always, whatever systemd variables are set; a root that fails validation is a
refusal, never production. The root must contain `.crd-test-root`; `HOME` and `TMUX_TMPDIR` must lie strictly under
it (after `EvalSymlinks`, by path component), `HOME` must not be the real home, the guarded socket must not be the
live one, and the socket paths must be ≤ 100 bytes. Every one of the 19 derived paths (log, lock, socket, sources,
`events.rotated`, `rotate.lock`, `~/.claude/projects`, …) must lie strictly under the root with its existing part
resolved, and an unreadable `/etc/passwd` is a refusal. The check is repeated at every use, not only at the start: each
`ev` source before it is opened or followed, the rotation before it counts, reads the tail, locks `rotate.lock`, creates
its temp file, renames and touches `events.rotated`, the log's cut before it reads, creates, renames and reopens, and
every transcript before it is opened. A path that leads out of the root by then (a directory replaced by a link after
the start) is neither read nor written; the source logs `ev=ev-outside-root … why="ev source outside test root"` once
and goes on from its offset when the path is back. Sources, transcripts, the log, the lock and `events.rotated` are
opened with `O_NOFOLLOW`, new files with `O_EXCL`. The window between a check and the `open` that follows it (a
directory swapped in those microseconds) is closed since B1b (R-4): every such open goes through `daemon.OpenBeneath`,
which resolves the directory part inside an `os.Root` on the test root and opens the last component with `openat(2)`
and `O_NOFOLLOW`; the rotation's rename and the removal of its temp file run inside that root too. The legacy marker
moves to `$CRD_TEST_ROOT/tmp/claude-notify`. Only in test mode the knobs `CRD_TEST_MIN_IDLE_MS`, `CRD_TEST_STATS_MS`,
`CRD_TEST_ROTATE_MS`, `CRD_TEST_SESS_MS`, `CRD_TEST_WRITE_MS` shorten timers and `CRD_TEST_MEM_LIMIT_MB` gives the
runtime a memory limit (test mode has none, see Limits); outside it every `CRD_*` variable but `CRD_BULK_CAP_KB` ("Bulk cap" below) is ignored and logged. The gate and the socket guard check again that the guarded path is under the root.

## Limits (what a client or a session can make the daemon hold)

| Limit | Value | When exceeded |
|---|---|---|
| frame the daemon sends | negotiated `maxFrame`, header ≤ 65535 B | that connection only: `BYE E_FRAME` + log `frame-refused`; never a panic |
| connections per host | 64 registered or in their handshake; at most 16 handshakes at once (a new one evicts the oldest only when it is ≥ 3 s old, log `hs-evicted`); 4 registered per `dev` (those from the network counted apart), counted after a SUPERSEDED of the same `dev`+`link` | one more gets `BYE E_BUSY{retryMs}` "connection limit reached" before its handshake (log `conn-limit`); `retryMs` has a base of 2 s that doubles with the refusals of the last 10 s up to 50 s, then ±20 % jitter (1.6–60 s; at the cap 40–60 s); the client retries after `retryMs` without a strike. With `crd.off` the answer is `E_OFF` |
| writer queue per connection | 32 MiB or 16384 frames (any type, PONG and SNAP included) | connection closed without BYE (`conn-overflow`); the client sees `hung`/EOF and resumes |
| writer queues of the host together | 64 MiB (R-6: queues + 32 MiB rpc buffers + 24 MiB of the terminals + 32 MiB baseline < the runtime's soft limit of 160 MiB ≤ `MemoryMax` 256 MiB − 64 MiB reserve; `crd stats mem_limit_kb`) | the connection that has gone longest without write progress is closed without BYE (`conn-overflow … scope=host stalled_ms=…`), as many as needed, ties to the larger queue; then `debug.FreeOSMemory`. "Without progress" counts from its last written 64 KiB piece, or from the moment its queue filled while no write was in flight: a frame queued behind a write that hangs does not make the connection look fresh |
| one socket write | 10 s (`WriteTimeout`) per 64 KiB piece of a frame | connection closed, log `cause=write-timeout`: a client that stops reading never pins a goroutine, fd or queue. A slow link gets a large frame through as long as every 64 KiB moves within 10 s |
| `SUB` of `ev`/`sess` the connection already follows | — | ignored: no second SNAP or backlog, the flow-control window stays (a client that lost its place reconnects with `resume`) |
| `UNSUB` of `ev` (crd 0.2.1) | — | `HELLO.resume[ev]` no longer counts for that connection (an `UNSUB` that comes after the connection ended leaves nothing behind): a later `SUB` without a position starts with a `SNAP`, it does not replay from the HELLO position (a `SUB` with its own `ep`/`seq` is used as sent). `sess` still falls back to HELLO.resume (not changed) |
| `pingMs` (HELLO, STATE) | ≤ 300 000 | capped: the idle limit is at most 15 min |
| `ev` source line | ≤ 60 KiB | the line never enters the ring or the backlog; log `ev-oversize src=… len=…`, stats `ev_dropped` |
| `ev` seeding | last 2 MiB of each source | older bytes are not read at start |
| `ev` read | at most 4 096 lines per read of a source, read in a chunk of 64 KiB first, of 1 MiB only when that holds fewer than 4 096 lines (on up to 8 MiB only when the chunk holds no newline) | the rest follows in the next round, which the loop starts at once (the heartbeat in between); memory is one batch of lines, whatever the burst (8 MiB of empty lines: the live heap grows by one batch, the chunk and its lines, not with the burst) |
| `ev` rotation | count up to 1 001 lines, holes skipped, at most 64 MiB of data read (more counts as over); the kept tail (200 lines, at most the whole lines in its last 16 MiB) is copied in 64 KiB blocks; what the old inode held at the rename is read to its end, one batch per round, at most 64 MiB of it, then for 2 s what is appended to it, and when the 2 s end, what it holds then (again at most 64 MiB); at most 32 old inodes per source, the oldest closed first; what a bound leaves unread is logged (`ev-old-dropped src=… why=count\|debt unread=…`) | memory is a few blocks, whatever the source; a sparse 1 TiB file renamed over every source every round keeps at most 32 descriptors per source, closed within seconds after the renames stop |
| `sess` row | `cmd` cut to 256 B at a UTF-8 boundary; `name` never cut | a session whose name is over 256 B is left out of the table (log `sess-name-too-long … why="sess name too long"`); a table whose SNAP header passes 65 532 B refuses the SUB with `ERR{E_OUTPUT, re:"SUB", st:"sess"}` (also mid-connection: an implicit UNSUB); diffs go out as EVs of ≤ 16 KiB |
| `sess` records | `list-panes` carries only tmux's own fields; `cmd` is read from `/proc` | no pane process can print a record; a session group gives every session its row |
| `tx` `wid` | 1–128 of `[A-Za-z0-9._-]` | `BYE E_PROTO` |
| `tx` watches | 128 per connection, 512 per host (crd 0.2.3; 64 and 256 before — a newer app on an older crd gets `E_BUSY` for the rest, and those sessions poll) (a SUB of a known `wid` with the same `uuid` replaces it and takes over its unacknowledged window, including what that window sent at most; with another `uuid` it starts with a window of its own and the old window stays in the connection's sum until written (crd 0.2.1); an `UNSUB` keeps the removed watch's window in that sum the same way; a replaced or removed watch never sends again, also when the poll or the flusher had already picked it up: a piece read for it goes back to its window) | `ERR{E_BUSY, re:"SUB", st:"tx", wid}` for that SUB only |
| `tx` unacknowledged bytes of one connection (the bulk cap, below) | 144 KiB (three pieces; crd 0.2.2, 16 MiB in 0.2.1) over all its watches and the windows a re-`SUB` with another `uuid`, an `UNSUB` or a reset took from them. The one exception: while no piece of a current watch is in flight, one piece goes whatever the taken windows sum up to (each watch still 2 MiB) | a piece over the cap waits for an ACK (it kicks the flusher; every poll tries a waiting delta again), also the first piece of a new watch (0.2.1 let every watch with an empty window send one over the cap: 51 watches, 2.4 MiB). This sum is what an RPC's answer waits behind on a slow link, and it fits the buffers on the way, so a write never waits for the link: over 1 Mbit/s a `probe.has-session` during a catch-up of 51 MiB has p95 ~1 s (0.2.1: 11–13 s), an outage of 14 s and a link of 40 kB/s keep the connection (0.2.1 closed it, `write-timeout`). The price: a catch-up moves at most 144 KiB per round trip of an ACK (480 kB/s at 300 ms). The taken windows of a connection are at most 8 entries in the order they were taken (one more merges the two oldest into one that waits for the later of them); an entry leaves the connection's sum when a piece reserved after it is acknowledged (the writer sends tx frames in order), or with the connection. A client that rotates, or `UNSUB`s and `SUB`s again, without acknowledging still gets a piece per rotation and can fill the writer queue (32 MiB) of its own connection, and only that connection ends (`conn-overflow`) |
| `tx` flush after an ACK | on a goroutine of the `tx` provider, not in the ACK's dispatch; the read and gzip of a piece run without the provider's lock, which covers only reserving the piece and sending it (crd 0.2.1) | the connection's RPCs and other frames, and the ACKs, `SUB`s and `UNSUB`s of every connection, are not held up by the read and gzip of a released window |
| `tx` ACK above what the `wid`'s window sent | — | ignored, logged once per watch (`tx-ack-beyond wid=… o=… top=…`, crd 0.2.1). A partial defence only, not a fix: a late ACK of an older watch or base of the same `wid` at or below what the window sent still frees it (telling them apart needs a generation of the watch in the ACK, a wire change outside 0.2.1). Which `wid` a `SUB` uses is the client's choice: a client that never `SUB`s one `wid` twice on a connection (the app's CT, which gives every `SUB` a `wid` of its own) does not need it |
| `tx` reset (the transcript is shorter than the watch's offset, or a piece cannot be read) | — | the watch starts over with `reset` and a new window (crd 0.2.1); the old window's pieces no longer wait for ACKs of the new base, and stay in the connection's sum until written |
| shim write to the daemon's socket | 30 s without progress per write, the deadline moves after every write that went through (crd 0.2.1) | the shim ends (rc 1) and so does its sshd session; before, a daemon that stopped reading held it until the client's connection died |
| `tx` scan | one poll scans at most 8 MiB per direction for the last newline | the delta is cut short; the rest follows in later polls |
| `tx` reads | pieces of 48 KiB, each cut from the watch's pending range and read when it is sent, within the 2 MiB window | a watch holds the range, never a list of its pieces: a resume into a sparse 128 GiB transcript costs no memory |
| `in.once` blob | 32 768 B, the Enter included | `refused E_IN_SIZE` |
| `in.once` queues | 8 waiting per connection, 32 per host; one runs per session, 8 per host | `refused E_BUSY`, the `iseq` is used up |
| `term.pty` terminals | 8 per connection, 16 per host; fewer than 64 free PTYs on the host count as full | `TSTATE refused E_BUSY` |
| `term.pty` starts of a tmux client | 10 a second and connection | the next one waits; only the last `gen` of a session starts |
| `term.pty` output without an ACK | 48 KiB per terminal | it waits; more than 64 KiB behind the last whole image: dropped, and a new image is drawn |
| `term.pty` one image | 64 KiB + 60 B a cell, 2 s | `TSTATE refused E_TERM_IMAGE` |
| `term.pty` images and pastes of the host | 24 MiB | `E_BUSY` |
| `term.pty` input that waits | 64 KiB of keys and mouse per terminal; a paste 1 MiB, 2 s between its pieces, 30 s in all | `E_BUSY`; `E_IN_SIZE`, `E_IN_EXPIRED` |
| `BYE.msg` | 256 B | cut |

A panic in a connection's goroutine (reader or writer) closes that connection and logs `CRITICAL`; the daemon goes on.

**Bulk cap (B7).** How long a short frame waits on a slow link is decided by the bytes already on the way, not by the order
in the writer's queue. So one connection has one cap for all its unacknowledged bulk: 144 KiB. `tx` is the only bulk stream
today; a later one (files) counts into the same sum. The switch is one line in `~/.claude-remote/crd/crd.env`, read at the
start of the daemon:

    CRD_BULK_CAP_KB=48

- A whole number from 48 (one piece) to 144: it only lowers the cap. Log at start: `ev=bulk-cap kb=48`.
- Without the line the daemon behaves as before. Anything else is refused (`ev=bulk-cap-refused`) and 144 KiB stand.
- Back: remove the line and restart the unit (every connection gets `BYE E_SHUTDOWN` and comes back); the binary stays.
- The price of 48: a catch-up moves at most 48 KiB per round trip of an ACK (160 kB/s at 300 ms).
- While a terminal is attached on the connection (`term.pty`), its cap is one piece (48 KiB), whatever the switch says;
  the next piece after the end of the terminal goes by the normal cap again.

**The client's writer (`CrpWriter`, B7).** The other direction has classes too: HELLO, BYE, PING, PONG and STATE, then
the short frames (SUB, UNSUB, ACK, IN, an RPC of at most 16 KiB without a stdin), then an RPC with a stdin of any size or over 16 KiB. First come, first served
within a class, so the SUB/UNSUB/ACK of a stream and the INs keep their order; two RPCs sent at once have none. A frame that
started is finished first. The oldest waiting frame of a class lets at most 8 others pass (9 when a lower class is due too) and is then next.
A BYE ends the write side: once it is queued, no other frame starts. Each waiting or later one is refused as "not sent", never
as an unknown result, because the daemon reads nothing behind a BYE and the client no answer.

## The network entry in the daemon

`crd/internal/netin` decides who gets in from the network and when (its files, its limits, TLS 1.3 with a listed key);
`crd/internal/daemon/net.go` serves what it lets in. From the magic on such a connection goes the same way as one from the
socket. **A paired device has the rights of the owner of the account**: it can run what the owner can, and nothing here
promises less.

| | Socket | Network |
|---|---|---|
| who it is | the uid; `HELLO.dev` is a claim | the key; `HELLO.dev` must be the `dev` its line in the list names, else `BYE E_PROTO` (log `conn-dev-refused`) |
| environment of an rpc child | the shim's prelude over the unit's | the unit's, with `C.UTF-8` in the variable that decides the locale when the unit has no UTF-8 one |
| places | 64 connections, 16 handshakes; 4 of one `dev` | 16 connections; 4 of one device. Neither takes a place of the other, so a device whose places in the network hang still gets in over SSH |
| new connections | — | see "Strangers" and "Places" below |
| writer queues | the host's 64 MiB | within them 16 MiB of its own: over that a connection *of the network* is closed that holds more than an equal share of it, the longest stalled of those first (`conn-overflow … scope=net`). Over the host's sum the rule is the old one, wherever a connection came from |

- **Strangers.** A connection that says nothing costs little and counts against no rate. The limit counts when the whole
  ClientHello has arrived, before any cryptography: 30 a second in all, as three shares of 10 a second (20 at once) that never
  lend to each other. One is for the tunnel, that is for everybody who comes from loopback. One is for direct addresses, each of
  them at most 5 a second (10 at once). One is kept for direct addresses a listed key came from in the last 24 h (64 of them, in
  memory only: a restart forgets them, and so does the end of that key on the list); loopback is never remembered. A new connection of a direct address with nothing left of
  its limit, or from loopback with nothing left of the share, is not read at all. One over the limit ends with a reset, without a
  line in the log (`crd stats net_throttled`).
- **Places** before the key is proved, for the tunnel and for direct addresses apart: 256 silent connections and 32 behind a
  ClientHello, of each kind at most 16 from one direct address. A direct address with all of its places taken loses its oldest
  one; with all direct places taken it is the oldest one of the address that holds the most, passing over an address a
  listed key came from in the last 24 h while it holds at most 4 (when all are such, simply the oldest). In the tunnel the oldest one goes,
  but not in its first 0.5 s: until then the new one is refused. A connection whose key was proved is never among them. A silent
  one takes about 6 kB of the daemon's memory, one with 15 kB of an unfinished ClientHello 27 kB, so all 512 silent places at most
  about 14 MB (without the kernel's buffers).
- **What holds, as measured** on loopback, one device trying 20 times, with an answer delayed by 0, 150 and 400 ms:
  - An attack through the tunnel of up to 400 connections a second, silent or with whole ClientHellos, does not keep a direct
    device out, nor a new one, whether or not a device came through the tunnel before (20 of 20). The other way round it is
    the same: one direct address with 400 a second or 40 with 10 each do not keep a device in the tunnel out.
  - Up to 400 silent connections a second through the tunnel do not keep a device in the tunnel out (20 of 20).
  - Silent direct connections do not keep out a device from another direct address: a new one got in 20 of 20 beside 40 addresses
    with up to 3200 a second in all, and beside 300 with up to 800 (1600 with at most 150 ms). A remembered one also got in beside
    300 addresses that hold one connection each and open it again at once (7500 a second at 150 ms, 1100 at 400 ms). More
    addresses were not measured.
  - Whole ClientHellos from one direct address (400 a second) keep nobody at another address out, those from 40 addresses no
    remembered device.
  - The time of a short rpc over the socket (p90) beside attackers that knock without a pause: 1.01 to 1.12 times that of a box as
    busy with something else while 16 paired connections send a PING every 50 ms; 1.17 to 1.25 while they send without a pause
    (1.40 once on a busier box).
- **What does not hold.**
  - **A tunnel without Access in front of it does not withstand whole ClientHellos.** Its share is 10 a second, and just above
    it devices in the tunnel begin to fail. Tries of 20 that got in, the worst and the best of three runs:

    | whole ClientHellos a second | 8 | 10 | 12 | 15 | 20 | 30 | 50 | 100 |
    |---|---|---|---|---|---|---|---|---|
    | device in the tunnel | 20 | 18–20 | 12–16 | 8–9 | 4–7 | 1–5 | 0–1 | 0 |
  - Silent connections through the tunnel hold it up from about 450 a second on: 19 of 20 there, 17 to 20 at 500, 15 to 18 at 550
    (256 places for 0.5 s make 512 a second).
  - A direct device that is not remembered does not get in beside 300 addresses that hold one connection each and open it again at
    once (none of 20 at 7500 a second and 150 ms).
  - Whole ClientHellos over the limit *from the address of a device* (a machine behind the same NAT) mostly keep that device out;
    so do 100 silent ones a second from there when the device answers late (150 ms: 13 of 20, 400 ms: none).
  - Beside whole ClientHellos from 40 direct addresses a device from an address that is not remembered got in 0 to 2 times of 20.
  - A remembered device is not certain to get in while other remembered addresses use up the 10 a second that are kept, and two
    are enough for that: beside six of them with 20 whole ClientHellos a second each it got in 3 to 16 times of 20.
  - The end of a key on the list takes its address off the remembered ones when that key came from there last, also for another
    device behind the same address, until that one connects again.
  - Only loopback counts as the tunnel. One that runs on another machine is a single direct address with the limits of one.
- **A slow reader** keeps its connection as long as it goes on reading: `WriteTimeout` counts from the last bytes the kernel
  took, and it is asked again every eighth of that time (by itself it wakes a writer only when a third of its buffer is free,
  and the buffer grows to megabytes).
  Measured with a small receive buffer: readers of 7 to 100 kB/s were still served after 100 s, one of 4 kB/s was cut off
  (less than 64 KiB in 10 s). Without the asking again all from 7 to 100 kB/s were cut off after 20 s.
- **Opening.** The daemon starts the entry with itself, and the entry opens a port only when `~/.claude-remote/crd-net.on` and
  the keys say so. Neither the daemon nor `install` or `upgrade` creates that file; `remove` deletes it, so a later install does
  not open the port by itself. The paired devices stay.
- **A revoked device** (also `crd-net.off`, another address or key, a fifth connection of the device) loses its connection
  within a second, without a BYE, log `cause=net-gone`. An `IN` of it that waits for its turn is refused right before its first
  write (`E_IN_EXPIRED`); a text that is being written is finished. Frames the daemon had already read are not started: the check in front of
  every command asks the entry itself. A running rpc child is ended. What was started and lives on its own (tmux, cron) goes on.
- **The last BYE.** The entry closes a connection when its handler returns, so the handler waits for the writer, at most
  `WriteTimeout`. A connection that is replaced, or whose writer ended, is cut off after a second at the latest, also when the
  peer reads nothing. A BYE can still be lost when unread bytes of the client lie in the kernel at that moment (Linux answers them
  with RST).
- **Stop.** Everybody gets `BYE E_SHUTDOWN` first; after 2 s the connections of the network that did not take it are killed
  and the entry ends. One that has not said HELLO yet gets no BYE.
- **`crd.off`**: the entry lets nobody new in, the live connections get `BYE E_OFF` when the running work has
  ended (3 s at the most) and are cut off a second later; `netin` closes what is left 5 s after the file appeared.
- **The app** comes this way only with the flag `crd-net` and a pairing that is switched on ([connection.md](connection.md), "The direct path to
  crd"). A refusal here never costs it crd over the socket: `E_PROTO`, `E_VERSION` or `E_BUSY` from the network means SSH for a while.
- **Log and stats.** `conn-open` and `conn-close` end with `via=net pin=<16 characters>`; never the name of the device or its address.
  `crd stats` has `net_open`, `net_conns`, `net_throttled` (over the limit since the start) and `net_beat_s` (the age of the entry's last look at its files, -1 before the first). A stuck entry does not
  stop the watchdog's ping: it is no reason to restart the daemon under the clients of the socket.

## Running the tests

```
cd crd
export GOTOOLCHAIN=local GOFLAGS=-mod=readonly PATH=$HOME/.local/go/bin:$PATH
go vet ./... && go run ./tools/crdlint .
nice -n 10 env GOMAXPROCS=4 CGO_ENABLED=1 go test -race -count=1 -p 4 -parallel 4 -timeout 10m ./...
nice -n 10 env GOMAXPROCS=4 CGO_ENABLED=0 go test -count=1 -p 4 -timeout 10m ./...
CGO_ENABLED=0 go build -trimpath -o /tmp/crd ./cmd/crd && file /tmp/crd
(cd ../protocol/crp/golden && python3 -I gen.py --check)     # "checked 74 vectors, 0 mismatches"
```

- Every test package that starts a process calls `testenv.Main` from `TestMain` (crdlint fails otherwise). It
  sets up a private root under `$GOTMPDIR` or `/tmp/crdt-<uid>` before any test, points `HOME`, `TMUX_TMPDIR` and
  `XDG_RUNTIME_DIR` into it, puts `scripts/test-shims/tmux` first on `PATH`, removes `TMUX`, `TMUX_PANE`, `CLAUDE*`,
  systemd and D-Bus variables, tags every child with `CRD_TEST_TAG`, sweeps tagged orphans afterwards, removes the
  root without following links and compares a read-only canary of the live box (tmux socket and directory inode,
  server identity and pane processes, `/tmp/claude-notify` unchanged, and the test wrote nothing to crd's live paths:
  dev+inode, size and mtime of everything under `~/.claude-remote/crd` and of `crd.off` before and after; an
  installed crd may write its `crd.log`, `crd.log.cut`, `run/` and `state/`, but a new `crd.log` line of a test-mode
  daemon (`test=true`), with the run's tag or with `pid=` of a process of the run, and a new `state/children` record of
  such a process fail (a log cut between the canary's stat and its read: the whole new log and the cut file past the
  old size count as new); a `.rot.crd.<pid>` that appeared counts when its pid is dead or of this run). Never
  `pgrep`/`pkill`; a signal goes only to a pid that carries the run's tag.
- Tests with a real tmux start a private server (`tmux -f /dev/null -S <root>/… new-session … 'sleep 3600'`) and
  take `~/.cache/crit-integration.lock` in-process, like the Kotlin integration tests, so they wait while another
  session runs those. Without a tmux binary they skip; with `CRD_REQUIRE_TMUX=1` (CI) a skip is a failure. The
  wait counts against `-timeout`: while a long Kotlin integration run holds the lock (`grep <inode> /proc/locks`),
  `internal/itest` fails without having run a test — run it again later, never around the lock.
- `GOTMPDIR` (≤ 40 bytes, 0700, own uid) is the base of the test roots; the harness refuses one inside
  `/tmp/tmux-<uid>`, `~/.claude-remote`, `~/.cache/claude-remote` or `~/.claude`.
- The integration tests run the test binary itself as `crd` (`CRD_TEST_EXEC=1`), so `-race` covers the daemon too.
- `internal/installtest` gives its children SIGHUP's default disposition even when the test binary was started with
  SIGHUP ignored (`nohup`: bash cannot take back an ignore it inherited, and the hang-up test failed there), and
  bounds every run that may block on a FIFO lock by its own limit (20 s): a hang fails that test instead of running
  into the package timeout, which left the processes it started behind.
- CI: job `crd` in `.github/workflows/tests.yml` (vet, crdlint, `-race`, `CGO_ENABLED=0` tests, golden check,
  static build, `scripts/ci/test-tests-gate.sh`). A failed `crd` job fails the Tests run the release gate reads.

## What B1a and B1b do and do not

Does (B1a): the codec and every golden vector (decode, re-encode, and the models it implements: negotiation,
connection table, ring with resume/SNAP/seeding, ack guard, client stream, tx watch and pieces); the daemon core of spec
§2 and §7 (handshake, supersede/STALE, ping, priority writer, flow control, `crd.off`, SIGTERM, sd_notify, log,
stats); `ev` with five sources, seeding, rotation and its tail skip; `sess` over the gate with the guard, mass-drop hold
and `SNAP{tmux-restart}`; `tx` with streamd v4 semantics, 48 KiB pieces, pending reset and gzip; `crd probe`.

Does (B1b): `rpc exec` (below) and `rpc.exec` in WELCOME; the streams fixes of B1a's verification ("Streams in B1b");
the connection limits of R-3/R-5/R-6/S-5 (Limits); the installer, the unit template and the reproducible release
build; `crd version` from `crd/VERSION`.

Does (B6, 0.3.0): `in.once` ("in.once" below).

Does (B7, 0.4.0): `term.pty` ("term.pty" below), offered in WELCOME; the app uses it only where `crd-term` is on
(`docs/connection.md` "Terminals over crd").

Does (B7, 0.5.0): `rpc.cmd`, the app's small commands over `rpc exec` ("rpc.cmd" below), offered in WELCOME whenever
`rpc.exec` is; the app uses it only where `crd-cmd` is on. And `term.see`, offered together with `term.pty`: a key goes in
only while the screen still shows what the user saw ("What the user saw" under "term.pty"); the same version takes moves of the mouse.

Does not: the durable `in` and attaches the daemon holds without a client (B3); the Kotlin client, the release job and the
Settings action that installs (B2). crd never offers `term` or `in`; a frame that needs them is `BYE E_PROTO`, and so
is an `RPC` on a connection that did not negotiate `rpc.exec` (also when the rpc side failed to start, "rpc exec") and an
`IN` on one that did not negotiate `in.once`, or a `TIN` or `TSIZE` without `term.pty`.

Known limits: a `SNAP` of `ev` carries the newest 25 lines of each source (what Stage A's `tail -n 25` reads), so a client
that comes without a position the ring knows — a new `SUB`, a restarted daemon — does not get older lines, and with several
sources the hole does not show in the sequence numbers; a client that resumes with its position replays up to 4 096
lines. Two identical consecutive lines can make the tail skip after a foreign rotation swallow a line (the
reducer's content dedup is the backstop); a trailing partial line of an inode that is rotated away is not emitted
from the old inode, and a kept tail that ends in a partial line is glued to the next appended line when a foreign
rotator (Stage A's `tail`) made it; crd's own rotation copies whole lines only (`completeEnd`: a writer's write seen
half-way stays in the old inode, which is read to its end). Contract for writers of `events`/`notify`: one line is one
`write()` on one open (O_APPEND); a line written in pieces, or finished on a descriptor opened before a rotation after
`oldLinger`, is not delivered whole. The rest of a line that is completed only after `oldLinger` has passed since the
rotation is lost. A source with no newline in its last `rotKeepMax` (16 MiB) keeps 0 lines in a rotation (a hole or
one giant line: the scan is bounded so it never outlasts the round lock's wait), so a foreign reader that tails the
file (Stage A's `tail`) loses its tail there; a rotation whose copy comes out shorter than planned, or not ending at the planned newline (a foreign
truncation), renames nothing. The watchdog heartbeat covers the accept loop, the stream loops and the rpc dispatcher, not the
writers (a writer blocked on a slow client ends at the 10 s write deadline); crdlint sees call names built from
literals, not from named constants or at run time. A round of `ev` that takes longer than 1 s when `crd.off` appears
(a rotation counting a very large source) is no longer waited for: its last reads can come after the `BYE E_OFF`
(logged `crd-off-slow`), never a rename of a rotation.

**What B1b closed** (the lists "left for later stages" and "left for B1b" of B1a's verification): the `tx` watch limit
refuses one SUB with an `ERR` instead of ending the connection; a `tx` poll scans a bounded window without the
provider's lock; a `sess` table over the 64 KiB header refuses the SUB with an `ERR` (the connection and its resume
stay); R-2 (records carry only tmux's own fields, `cmd` comes from `/proc`; the one-active-record and `pane_id` rules
are gone, so session groups keep their rows); R-3 (handshake slots of their own, a limit per `dev`); R-4 (opens below
the test root, see Test mode); R-5 (the host shed picks the connection without write progress the longest, not the
largest queue); R-6 (64 MiB queue budget and a soft memory limit under `MemoryMax`); the TOCTOU checks inside the
rotation and the log cut (seams in the tests). A file of another owner at a source is refused by the same `fstat`
comparison the tests reach by changing the expected uid (one user cannot create such a file).

**Still left:** a `sess` table over 64 KiB stays on Stage A for sessions (B2: SNAP/EV `sess` in pages); `crd.off` is
followed by inotify with a 1 s stat behind it, and no test tells the two apart; the hardening of `deny_scan` against
wrappers ("Known out of purpose" under "rpc exec", for B2/spec).

**Before B3** (the terminal and input decide by `name`, `panePid` and `dead`): N-7 (names cut to one row) and N-8
(forged pane records) are fixed — names are never cut, records carry only tmux's own fields and `cmd` comes from
`/proc` (B1b).

## Streams in B1b

What changed in `ev`, `sess` and `tx` after B1a (the findings of its verification rounds; their spec errata are in
"Spec errata" below).

- **`sess` rows come only from tmux's own fields.** `list-panes` prints `window_active`, `pane_active`, `pane_id`,
  `pane_pid`, `pane_dead` and `session_name`, none of which a pane process can write; `cmd` is read from `/proc`
  instead of `#{pane_current_command}`: the foreground process group of the pane's terminal (`tpgid` in
  `/proc/<pane_pid>/stat`), argv[0] of its leader up to the first NUL (`/proc/<tpgid>/cmdline`, at most 128 KiB read),
  then tmux's own `parse_window_name` (quotes, `exec `, leading spaces and dashes, first word, trailing non-printing
  bytes, basename of a path), cut to 256 B. That is what `pane_current_command` shows; a dead pane, a pane without a
  foreground group or a process that is gone gives `""` (tmux shows its default shell there). With a UTF-8 client
  locale tmux prints a newline of `pane_current_command` as it is (3.3a and 3.5a; with `LANG=C` it prints `_`), so a
  pane process that read the poll's nonce could print whole records into B1a's listing; now it has no field to print
  into. A pane listed under several sessions (a session group) gives each of them its row; should a listing ever
  hold two active records for one session, the first counts.
- **`sess` frames stay under the smallest `maxFrame`.** A `SUB` (or resume) of a table whose `SNAP` header would pass
  65 532 B is refused with `ERR{code:"E_OUTPUT", re:"SUB", st:"sess", msg:"sess table over 64 KiB"}`; the connection
  and its other streams go on, and the client stays on Stage A for sessions. A subscriber that waited for the first
  table, or that needs a new `SNAP` mid-connection (`tmux-restart`, overflow), gets the same `ERR` and loses the
  subscription (an implicit `UNSUB`). The ops of one poll go out as several `EV` items, each header at most 16 KiB,
  each with its own `seq`.
- **`tx` watch limit refuses one `SUB`.** A new `wid` over the limit (128 per connection, 512 per host since 0.2.3) is
  `ERR{code:"E_BUSY", re:"SUB", st:"tx", wid, msg:"watch limit"}`; the connection and its watches go on, the client
  keeps that `wid` on streamd.
- **`tx` polls are bounded and never hold the provider.** One poll scans at most 8 MiB backwards from the end for the
  last newline; when none is there it delivers up to the last newline within 8 MiB after the offset (a delta cut
  short; the rest follows in later polls), so a giant line being written or a hole of many GiB costs a poll a bounded
  read. The scan runs on a copy of the watch's state without the provider's lock; its result is used only when the
  watch is still the current one for its `wid` and unchanged, else the next poll scans again. `tx-not-regular` is
  logged once per path and streak, whichever watch or re-`SUB` polls it; a poll that finds a regular file or nothing
  there ends the streak.
- **Files are opened below the root.** Every `ev` source, the stamp, `rotate.lock`, the temp file of a rotation and
  (in test mode) every transcript is opened through `daemon.OpenBeneath`; in test mode the rotation's rename and the
  removal of its temp file run inside an `os.Root` on the test root, so a link switched in after a check leads
  nowhere. What is at a source path is learned by opening it (`fstat` of the descriptor), never by a `stat` of the
  path. In production a transcript's final link is followed, like streamd.
- **Rotation is streamed and bounded.** The count runs before the rotation takes the round lock and skips holes
  (`SEEK_DATA`/`SEEK_HOLE`); it stops at 1 001 lines, and a source with more than 64 MiB of data and still no more
  lines counts as over (it is rotated). The kept tail (the last 200 lines, at most the whole lines that start in its
  last 16 MiB, possibly none) is copied in blocks into the temp file while the window of the follower is built from
  it, so a giant or sparse last line is never held. `crd.off` ends a running count, and a rotation checks it again
  right before the rename, which happens under the same lock `SetOff` takes: once the daemon is off, no rotation
  renames anything (the temp file is removed). `SetOff` waits for a round in flight at most 1 s (log `ev-off-slow`);
  toggling `crd.off` leaves no goroutine behind.
- **`ev` reads are bounded in lines.** One read of a source hands over at most 4 096 lines, taken from a chunk of
  64 KiB first and of 1 MiB only when that holds fewer than 4 096 lines (8 MiB of `\n` read the way a follower reads
  them allocated 2.6 GB in 2 048 reads of 1 MiB, now 0.3 GB), on up to 8 MiB only when the chunk holds no newline
  (so a long line is still found or skipped as before),
  and the offset moves only past the last line handed over. A burst of short lines (a hook in a loop, `cat` into
  `events`: 8 MiB of `\n` were 8 million slices, 613 MiB of live heap, an OOM under `MemoryMax`) costs one batch per
  round; a round that stopped at the bound makes the loop go on at once, with the heartbeat stored in between.
- **The ring takes an item without copying itself.** Trimming the front moves the start of the ring in its array
  (the dropped entries cleared); only the next growth of the array copies the live items. A full ring took a copy
  of all its items per appended line (256 KiB of empty lines: one round of 52 s, no `WATCHDOG=1`); now 65 536
  appends to a full ring cost about 37 MiB and 0.1 s. The ring's behaviour (golden vectors) is unchanged.
- **The old inode is read on after a rotation.** A writer that opened a source before the rename (crd's own
  rotation, or the Stage A rotator's `mv`) and writes after it reaches only the old inode. The follower reads one
  batch of that descriptor in the round that sees the rotation and keeps it open: every later round reads one batch
  more, until what the inode held at the rename is read, and from then on for 2 s what is appended to it; when the 2 s
  end, what the inode holds then is read to its end and the descriptor closed (in five runs of three hook-like writers
  under 31–32 rotations each: no line lost, none doubled). The 2 s used to count from the rename: an old inode with
  4 MiB of `\n` unread took longer than that to read, and all 1 000 lines its writer appended 100 ms after the rename
  were lost (2/4/8/16 MiB now: none). Each source keeps at most 32 old inodes (the oldest is closed) and reads at
  most 64 MiB of one beyond its offset at the rename and again at the linger's end; both bounds log `ev-old-dropped`
  once, when the descriptor is closed, with only what is never read as `unread` (logged at the rename, a backlog
  that the second bound then read was counted as lost).
  Unbounded, a sparse 1 TiB file renamed over a source every round kept every replaced inode open for its 1 TiB of
  NULs: 450 descriptors on five sources after a minute, rounds of 1–2 s that went on after the renames stopped. The final read used to
  take up to 8 MiB in one round under the round lock: five sources with 8 MiB of `\n` each, renamed away, held one
  round for 40 s and the heartbeat for 32 s (no `WATCHDOG=1`); now no round of that takes over 15 ms and every line
  arrives once. When more than one batch is left, the window the kept tail is skipped against is the old inode's end
  (read once from the end, at most 8 MiB), and lines of the new file can arrive before the rest of the old inode's.
  An inode that comes back to the path within the 2 s (renamed away and back) is read on where its old descriptor
  stands, never again from 0 (each line once). A line written to the old inode more than 2 s after its rotation's content was
  read is still lost, like in Stage A.
- **`tx` pieces are cut lazily.** A watch keeps the part of a delta still to send as a range of offsets; each
  piece (48 KiB, `more` on all but the last, `reset` only on the first) is cut and read when it is sent. A resume
  with `off > 0` into a transcript grown to a sparse 128 GiB listed 2.8 million pieces (416 MiB); it now holds the
  range. The pieces of such a hole still carry its zero bytes as transcript text, as streamd would.

## Spec errata

Where crd departs from B0 revision 2, and why (B1a, then B1b). Each goes into the spec with B2.

B1a:

- §1.3/§4.1/§4.4/§4.7: the Stage A watcher tails **five** files since 2026-11-08 (Jarvis alerts); crd follows
  `~/.cache/claude-remote/jarvis-alerts` as source `jarvis`, seeded after `forget`, never rotated by crd.
- §2.3/§5.4: `inGen` is per daemon start in B1a (no input state yet); B3 has to keep it with `input.log`.
- §4.7 tail skip "the last lines emitted": lines appended between the rotator's `tail` and `mv` make the kept tail a
  contiguous run inside the emitted window, not its suffix; crd skips the longest prefix of the new file that equals
  such a run.
- §1.1/§4.7 cite `NotificationService.kt:82-97`; the function is `:85-102` today.
- §4.7/§2.6 (round 2): an `ev` line over 60 KiB is dropped, not sent (Stage A's `tail` would pass it on). The writers
  stay far below: hook lines carry a base64 name and at most 600 B of extra text (≈ 1.3 KiB, `HookCommands.kt`
  `hook-ev.sh`), forget lines are `[ts] forget: <name> (durable=…)`, notify/legacy lines are session names, Jarvis
  lines carry at most 600 + 200 characters the app reads (`JarvisAlerts.kt`).
- §4.5 (round 2, changed in round 3): `sess` rows cut `cmd` to 256 B without a `trunc` flag and never cut `name` (the
  client's key): a session with a name over 256 B is left out of the table; the order of `SNAP.sessions` is by
  name (vector 09 lists its two rows in another order; the client keys the table by name). A resume position older than
  a tmux server change gets `SNAP{reason:"tmux-restart"}`; a `resume.sess` before the first table is announced as
  `resumed.sess = "snapshot"`.
- §2.4 (round 2): `pingMs` is capped at 300 000 (HELLO and STATE).
- §2.6/§3.5 (round 3, changed in B1b): the host takes at most 64 connections. `E_PROTO` would be a `proto` strike,
  and three of them in 10 min switch CRP off for the server until the app restarts (§1.4), so a refusal over a cap is
  `BYE E_BUSY{retryMs, msg:"connection limit reached"}` — a connection-level `E_BUSY` agreed with B2 (no new code:
  §6 has `E_BUSY`); B2 adds the row `busy` to the §1.4 table (retry after `retryMs`, no strike), so the client tells a
  full host from a stopping daemon (`E_SHUTDOWN`). `E_OFF` beats `E_BUSY`. B1a sent `E_SHUTDOWN{retryMs:5000}` here.
- §2.3/§4.3 (round 3): a durable `SUB` of a stream the connection already follows is ignored (the spec does not say);
  §2.6 "unacked TX bytes per watch" is per `wid`: a SUB of a known `wid` keeps what is unacknowledged.
- Vector 01 (round 2): its login junk names `192.0.2.1` (RFC 5737) instead of a LAN address.

B7 (`term.pty` in place of `term`):
- §6.2 (0.5.0): the tag `logship` belongs to `rpc.cmd`; without that feature it is refused (`E_DENIED`, `tag:logship`),
  as 0.4.0 refused it always. The tags of `rpc.cmd` have smaller limits, and the four that write need a template and `exp`.
- §5: input is not durable and is not replayed after a reconnect; each `TIN` gets its own result, and one that is not applied stops the
  next ones. Its position is `gen`/`n` and the output's is `gen`/`o`, not `tseq`. An attach ends with its connection.
- §6.5: `attach-session` runs with `-T sync` and `-E`, a SIGWINCH goes to crd's own tmux client only, and input goes in by
  `load-buffer`, `paste-buffer` and `send-keys` in typed calls, not through a control client: `-C` is refused in
  the gate and by crdlint, because the start of one crashed the servers 3.5a and 3.3a.

B1b:
- §6.2 (KK-01): `deny_scan` decides the command position by the unquoted prefix (`lead`); a redirection operator and
  its target are never at command position. Fixed in gen.py, vectors 38/39 regenerated.
- §6.1/§6.4 (review 1): parity with the exec channel — the child runs with umask 0022 while the daemon keeps 0077,
  its fd 2 is `/dev/null` open for writing (never a closed fd), and what a leader leaves in its process group ends with
  the rpc (TERM, 1 s, KILL); only a process that left the group outlives it (`setsid`, or a job of a shell under `set -m`,
  which gets a group of its own). Never `ok:true` with a partial stdout: an `E_BUSY` of the host
  buffer after the leader ended wins over the result.
- §6.4: in test mode the child also carries `CRD_TEST_TAG` (the harness finds the run's processes by it).
- §7.1 (KK-05): `crd version` prints `crd <semver>` (the semver in `crd/VERSION`), no app version; the release binary
  depends only on the sources under `crd/` and the pinned Go (`crd/build.sh`), so its SHA-256 changes only when `crd/`
  changes. The installer's `CRD_VER` is that semver.
- §7.2: `After=default.target claude-remote-restore.service` (without `default.target` there is an ordering cycle
  `default.target → crd → restore → default.target` at boot; checked on 252 offline and in the container).
- §7.2 (kontrakt R0, review 1): a failed start of the rpc side (the login shell fail-closed) costs `rpc.exec` only:
  the daemon logs `CRITICAL rpc-init-failed` and serves its streams without offering it, instead of exiting into a
  restart loop.
- §7.3.2: `start` → `restart --no-block` and the script's own polling (a blocking `start` of a `Type=notify` unit
  waits for READY until its timeout).
- §7.3.3: generation change = stop old → start new → check ≤ 15 s → move the wants entry; failure = stop new,
  `reset-failed`, start old, `CRD_ROLLED_BACK unit`.
- §7.3 tokens: also `CRD_END` (the last token), `CRD_UNIT=`, `CRD_RECOVERED …`, `CRD_PENDING …`, `CRD_LAST …` and the list
  of reasons ("Installer").
- §7.8/§8.2: systemd 252 ends a start-limit trip with `Result=exit-code`, not `start-limit-hit`: a crash loop is
  `ActiveState=failed`, `Result=exit-code`; `reset-failed` sets `NRestarts` back to 0 (9 → 0 on 252).
- §4.5: the `sess` row's `cmd` is not `#{pane_current_command}` of the listing but the same computed from `/proc`
  (`tpgid` → argv[0] → `parse_window_name`); the listing carries only tmux's fields; a session group gives every session
  its row. A table whose SNAP header would pass 65 532 B is `ERR{E_OUTPUT, re:"SUB", st:"sess", msg}` (an implicit
  UNSUB), also mid-connection; the ops of one poll go out as several EVs of ≤ 16 KiB. For B2: `ERR re:SUB st:sess` = sessions
  stay on Stage A, also after `resumed.sess="snapshot"`.
- §4.6: the watch limit is `ERR{E_BUSY, re:"SUB", st:"tx", wid, msg:"watch limit"}` instead of `BYE E_PROTO`; one poll scans
  at most 8 MiB per direction (a delta cut short, the rest in later polls), where streamd reads the rest at once. For B2:
  `ERR E_BUSY st:tx` = that `wid` stays on streamd.
- §4.7: the rotation counts up to 1 001 lines within 64 MiB of data (more = rotate), skips holes, keeps at most 16 MiB of
  whole lines; after `crd.off` no rotation renames anything. A follower reads at most 4 096 lines per read of a source
  (the rest in the next round, at once), and reads the old descriptor of a rotated source one batch per round, to the end
  of what it held at the rename and on for 2 s (where §4.7 reads it to EOF once and closes it); an inode back at the
  path within the 2 s is read on from its old descriptor's position.

## rpc exec (B1b)

`RPC{id, m:"exec", tag, cmd, ms, kind}` runs one allowed shell command for the app and answers `RPCRES` (spec §6). The
code is `crd/internal/rpc`; the daemon only routes frames to it (`daemon.RegisterRPC`). When the rpc side cannot start
(the login shell is fail-closed: no passwd line, no field 7, not an executable file) the daemon logs `CRITICAL
rpc-init-failed`, does not offer `rpc.exec` in WELCOME (an `RPC` frame is then `BYE E_PROTO`) and serves its streams;
the app stays on the exec channel for its commands. The start-up reap (below) runs also then: what an earlier start
left behind ends without a working login shell.

**Order of checks** (each refusal is `RPCRES{ok:false, code:"E_DENIED", rule}`, nothing starts): `m` other than
`exec` (`rule=m:<m>`), header canonical > 32 KiB or stdin blob > 256 KiB (`size`), NUL in `cmd` (`nul`), a tag of
`rpc.cmd` on a connection without it (`tag:<tag>`), `deny_scan(tag, cmd)`, then the tag's own rules: `stdin`, `template`,
`exp` ("rpc.cmd" below). `deny_scan` is an exact port of `protocol/crp/golden/gen.py` (vectors 19–23, 38, 39 and a
differential test against gen.py itself): no rule of its own, no "improvement" — a change goes into gen.py first
and reaches Go and Kotlin through the vectors. A running `id` sent again is a protocol error (`BYE E_PROTO`); `ms` is
clipped to 1…120 000 (log `rpc-ms-clipped`), never refused.

**Known out of purpose.** The allowlist is a net against a client bug, not against a hostile client (spec §6.2): a
command that is refused by the app's pre-scan goes over Stage A untagged anyway. These pass `deny_scan` by design and
stay passing (each is in gen.py's verdicts):
- `echo x | xargs $'\x74mux' kill-ser`, `/usr/bin/tm?x kill-ser`, `{tmux,} kill-ser`, `tm[u]x kill-ser`;
- `echo tmux_kill-ser | tr _ ' ' | xargs`, `bash -c "$(printf '\x74mux kill-ser')"`;
- interpreters (`python3 -c …`, `awk 'BEGIN{system(…)}'`), `builtin source /tmp/x`;
- `busctl --user call … Manager Reload`, `dbus-send … Manager.Reload`, `rm -rf ~/.claude-remote`;
- data in an unquoted expansion inside tmux arguments (`tmux has-session -t =$N`, `… | xargs -n1 tmux has-session -t`):
  a session name with a blank and `;` selects a tmux verb. The scan cannot see data; the app's builders quote names.
- forbidden words behind a wrapper (review 1, advA 6): the spec checks `tmux` anywhere but `kill` and `eval` only at
  command position, so `T=tmux; env $T kill-ser`, `tmux list-panes -a -F '#{pane_pid}' | xargs kill`,
  `command eval …`, `builtin eval …`, `nohup kill 1`, `… | base64 -d | bash`, `>|x eval y` and a redirection after
  `send-keys` (`> Enter` creates a file) pass, and some of them end a tmux server. The Go port agrees with gen.py on all
  of them (120/120 adversarial inputs): the hole is in the spec, not in the port. Left to B2/spec: either the
  forbidden words also behind wrappers (`env`, `xargs`, `nohup`, `nice`, `timeout`, `command`, `builtin`, `exec`,
  `coproc`, `time`), or templates per tag (D-B0-14). Until then the reap at least never ends a tmux server an rpc
  child started, nor its panes (below).

Also out of B1b, recorded for B2/spec: an id reused by a client that breaks §6.1 before its `RPCRES` arrived could
interleave two rpcs' `RPCPART` (advA 10, not shown); a pane can hold the same window tmux has (advB S1); `build.sh`
calls `"$GO"` as the command (not generated shell) and `lockBeneath` exists twice (`daemon/sys.go`, `stream/rotate.go`).

**Child.** `/usr/bin/choom -n 1000 -- <login shell from passwd> -c $'umask 022\n<cmd>'` (if choom is missing,
`oom_score_adj` is written right after the start), started with `os.StartProcess` in a process group of its own (no
`os/exec`, no `Pdeathsig`: crdlint allows a start only in `rpc/exec.go:start`). The first line of the script gives the
child the exec channel's umask 0022 while the daemon keeps 0077 for its own files (a line of the child's shell, not a
process-wide umask around the fork). stdin is the RPC blob, stdout a pipe, fd 2 `/dev/null` open for writing (the RPC
result is stdout only, like the exec channel; never a closed fd 2, which a program's first open would take).
Environment: the unit's minus `TMUX TMUX_PANE
NOTIFY_SOCKET WATCHDOG_* INVOCATION_ID SYSTEMD_EXEC_PID JOURNAL_STREAM MANAGERPID GOMEMLIMIT SHLVL CRD_*`, plus `HOME
USER LOGNAME SHELL` from passwd, plus `PATH LANG TZ XDG_RUNTIME_DIR SSH_CONNECTION SSH_CLIENT` and every `LC_*` from
the connection's prelude, plus `CRD_RPC_TAG=<tag>` and the marker `CRD_CHILD=<instance nonce>` (test mode adds
`CRD_TEST_ROOT` and `CRD_TEST_TAG`).

**End of a child.** The leader is not reaped until its rpc is done: its zombie keeps the process group, so a group
signal never reaches a reused pid. When the rpc must end before its leader does (`ms`, `crd.off`, SIGTERM,
connection gone, host buffer) the group gets TERM, then KILL after 1 s (also when the leader died on TERM: a member
that ignores TERM ends by the KILL). When the leader exits by itself, stdout is read until EOF, at most 200 ms more (a
grandchild that keeps stdout open does not hold the answer); then, while the leader is still an unreaped zombie, what
it left in its group (`cmd &`, `nohup cmd &`, `(cmd &)`) gets TERM, up to 1 s while a member lives, then KILL, and only
then the answer goes out (the wait looks at the members it saw, one stat each every 20 ms, and scans `/proc` again
only when they are gone: a scan of `/proc` per poll cost 6.7 CPU-s for 16 rpcs whose member ignored TERM). No member:
no signal and no wait. Only a process that left the group (`setsid cmd &`, a job of
a shell under `set -m`) outlives the rpc; it carries the marker, so the next start's reap reaches it (there is no periodic cleanup, dodatek 1 A7). None of
the tagged builders (vector 39 and their sources in `shared/`) leaves a background process behind: no `&` without
`&&`, no `setsid`, `nohup` or `disown`. An end requested after the leader ended (the host buffer on the last pieces, the
connection gone, SIGTERM/`crd.off`) wins over the result: never `ok:true` with a partial stdout.

Every signal goes through one function (`rpc/signal.go:signal`), which refuses — and logs `CRITICAL
signal-refused=<why>` — pid ≤ 1, crd itself or its group, a process that is gone or has another start time, a group
signal to a non-leader, a process named `tmux: server`, the tmux pid, the holder of the guarded socket, a process
without the crd marker and, in production, a process outside crd's cgroup. The name check and the last two are skipped
for crd's own child (any process can name itself `tmux: server`; the guarded server is never crd's child, and its pid
and the socket's holder stay refused): a process whose parent is crd, whose start time matches and which leads a running job. crd has not reaped it, so its pid
cannot have been reused, whatever its environment says now: a leader that exec'd with an empty environment (`env -i`),
a non-dumpable one (setuid/setgid/file caps, `PR_SET_DUMPABLE` 0) whose environ cannot be read, a zombie, one
still inside an exec, or one named `tmux: server` all end at `ms`, `crd.off` and SIGTERM like any other. The marker stays the rule for the reap and
the fugitives, which are not crd's children.

**Children file and reap.** `~/.claude-remote/crd/state/children`, rewritten whole through `os.Root` (temp + rename)
whenever a child starts or ends:
```
crd-children 1
boot <boot_id>
<pid> <pgid> <start time> <nonce>
```
At start the daemon TERMs every recorded group whose pid, start time and marker still match, then every process of
this uid that carries a crd marker (in production only inside crd's cgroup) and was not reached as a group, and
KILLs the ones still there after 1 s (log `reap records=… targets=… signalled=… skipped=…`, stats `orphans`). A tmux
server and everything below one (its ppid chain, up to crd itself, reaches a process named `tmux: server` whose
executable is `tmux`, or the guarded server's pid) is never a target, marker or not, and is counted as `skipped`: a server an rpc child started passes the marker (and,
in production, the crd cgroup) to every pane, and the reap must not end those sessions. A name alone hides nothing
(`prctl(PR_SET_NAME)`, a copy of `sleep`): a marked process below a fake `tmux: server` is reaped, and the fake itself,
when it carries the marker, is refused by its name (`CRITICAL signal-refused=tmux-server`). A record whose process is
gone (the normal case after a crash) is info (`reap-gone pid=…`), not CRITICAL. Records of another boot are dropped
without a signal; a file of another version or unreadable is moved to `children.bad.<unix time>`. `crd selftest`
only reads the file (a bad one is a warning, never moved).

**Limits.** 6 running per connection, 16 per host, and none while the cgroup's `pids.current` is above 192 (75 % of
`TasksMax=256`, which also holds ~50 B3 attaches and Go's threads): `E_BUSY`, no `rc`. stdout over 8 MiB (128 KiB for
the tags of `rpc.cmd`): `E_OUTPUT` with the child's `rc` (read on and dropped until the child ends or `ms`). Buffered stdout of all running
rpcs over 32 MiB: the rpc whose next piece would pass it gets `E_BUSY` (a tag of `rpc.cmd`: `E_OUTPUT` with `rc`) and its group ends. `ms` passed: `E_TIMEOUT`,
`rc:-1`. A result is cut into `RPCPART` pieces of 48 KiB, the last one rides on `RPCRES`; empty stdout = `RPCRES`
without a blob.

**Stop.** SIGTERM and `crd.off` end every running group (TERM, 1 s, KILL, at most 3 s together) before `BYE
E_SHUTDOWN`/`E_OFF`; the rpcs that were running get no `RPCRES`. An `RPC` whose checks were still running when the
stop (or the end of its connection) came starts nothing: the admission checks again under the lock that admits the
job. `crd.off` removed: rpc runs again.

The slot, on the host and on the connection, is free before the final `RPCRES` goes out: a client may send the next rpc as soon as it
has the answer.

**Log and stats.** One line per rpc, without its output: `ev=rpc conn id tag cmd=<first 8 hex of sha256> rc ms rule`.
Stats: `rpc` (count), `rpc_p50_ms`, `rpc_p90_ms` (last 256), `denied`, `pids` (−1 when unknown, always in test mode),
`orphans`; the daemon's line also has `mem_limit_kb` (the runtime's soft limit, 163840 in production, 0 = none). The
daemon counts as unhealthy when the rpc heartbeat (1 s) stalls.

**Probe.** `crd probe -rpc-every 15s` sends the soak's mix (vector 39's `reconcile`, `health`, `git.status`,
`probe.has-session`, byte for byte; goldentest checks it) every interval and prints `rpc <tag> rc=… ms=… parts=…` or
`rpcerr <tag> <code> <rule>`; `-rpc tag=cmd` replaces the mix (tests on the host use only synthetic commands).

**Reconnect on a new SSH connection** (client side only). The app's backoff after a lost connection ends early when the
exec transport under it was replaced: one attempt per new transport, within the client's cap of 6 attempts in 10 min. The
waits the daemon asks for (`retryMs` of BUSY and SHUTDOWN, `superseded`) are kept whole (`docs/connection.md`, "Coming back
sooner").

**rpc.cmd (B7, 0.5.0).** The app's small commands: eleven reads and four writes. The table of the tags and the templates
are in gen.py (`TAG_RULES`, `RPC_TEMPLATES`, vectors 65–69) and in `rpc/template.go`.

| Tags | stdin | stdout | template, `exp` | needs `rpc.cmd` |
|---|---|---|---|---|
| the seven of B1b and `flags` | 256 KiB | 8 MiB | no | no |
| `manifest.read close.state closed.list sess.list pane.probe dir.list cmds.list history.list accounts.list omc.status claudemd.read` | none | 128 KiB | no | yes |
| `fav.write fav.move` | none | 128 KiB | yes | yes |
| `claudemd.save` | 32 KiB | 128 KiB | yes | yes |
| `logship` | 16 KiB | 128 KiB | yes | yes |

- A write runs only when every byte of it, outside the holes, is its template's. Whoever changes a builder in the app
  changes the template with it; an app and a crd that differ end in `E_DENIED template`, and the app uses its exec channel.
- `exp` is a time on the daemon's clock in ms, required for the writes, at most 20 s ahead (`E_DENIED exp`); other tags
  may carry it and it is not read. Once it has passed the answer is `E_EXPIRED`: nothing was started. It is compared
  under the lock that admits the job, after the check for a stop and before the limits.
- An admitted write ends at the earlier of `ms` and `exp`, counted from its admission: the time until its process starts
  counts too, and with nothing left it does not start (`E_EXPIRED`). Behind `exp` runs at most the ending of its group
  (TERM, 1 s, KILL), and the answer is `E_TIMEOUT`: it may have written. The files it writes are replaced by a rename, so a
  killed write leaves the old one whole; `logship` appends, its last line can be cut, and `claudemd.save` can
  leave one `CLAUDE.md.XXXXXX` behind.
- `E_BUSY` means for these tags that nothing was started. When the host's buffer is full once the command runs they get
  `E_OUTPUT`.
- A daemon that dies by SIGKILL leaves the running command without its limits until the next start reaps it.

**Closes without BYE** (normative, dodatek 2 KH-1). A connection ends without a BYE in exactly these cases, and the
client treats them as a lost link (`hung`/EOF → reconnect with `resume`):
1. idle: nothing received for `max(45 s, 3 × pingMs)`;
2. overflow: its writer queue passed 32 MiB or 16384 frames, or it was shed because the host's queues passed 64 MiB
   (the connection that has gone longest without write progress goes first, see Limits);
3. write timeout: one 64 KiB piece of a write did not go out within 10 s;
4. crash: a panic in that connection's reader or writer (log `CRITICAL panic`, the daemon goes on), or the daemon
   process died (SIGKILL, OOM, a panic elsewhere) — the next start reaps its rpc children;
5. in the handshake, before any frame of the daemon's: a peer of another uid (`peer-refused`); a handshake evicted by a
   newcomer once it is ≥ 3 s old (`hs-evicted`); a prelude that is not `crd-shim 1 …`, over 16 KiB or not complete
   within 5 s (`prelude-refused`); after the magic, no HELLO within 10 s or a read that fails without a protocol error
   (a HELLO that breaks the protocol gets its `BYE E_PROTO`/`E_FRAME`).

Every other end of a connection sends a BYE with an existing code (`BYE E_BUSY{retryMs}` at the connection limit is
dodatek 1 bod 10, see the spec errata); this list adds none.

## in.once

One `IN` is one whole chat message (`<text>` CR) or one Escape (`0x1b`), typed into the session's claude at most once.
Nothing is written to a disk and nothing is sent again. The one answer is `INACK{sid, iseq, st}` with `via:"keys"` when
applied and a `code` when refused or unknown. Vectors 46-50 hold the rules.

| `st` | Meaning |
|---|---|
| `applied` | Enter went through and the text left the input box, or Escape was pressed (or merged, below) |
| `refused` | not one byte went into the pane |
| `unknown` | writing began and the result is not certain (`E_IN_PARTIAL`, `E_IN_STAYED`); no further key was sent |
| `dup` | `iseq` is not above the last one of this connection; this frame typed nothing |

`iseq` belongs to the connection, not to the session. It rises, gaps are fine, and every `IN` uses its number up, a
refused one too. `exp` is the daemon's clock; crd cuts it to 10 s ahead for a text and 4 s for an Escape.

**Plan of a text.**
1. Socket guard; the first pane (`list-panes -a`) of the session with exactly that name, by its `%N`.
2. A process named `claude` or by a version number is in the foreground process group of the pane's terminal, else
   `E_PANE_CMD`. The group, not its leader: in a session made by `restore.sh` claude runs under bash.
3. One look at the pane (`display-message` and `capture-pane -p -e` in one call). `copy-mode` and `view-mode` are ended,
   any other mode is `E_PANE_MODE`. A dialog is `E_DIALOG`, a draft `E_DRAFT`, anything but an empty input box with the
   cursor in it `E_NO_PROMPT`. Three looks 40 ms apart come before a refusal: one can fall into a redraw. "What counts as a
   dialog" is below.
4. `load-buffer -b crp-in-<16 hex> -` with the text on stdin; then the socket is still the same one and `exp` not passed.
5. `paste-buffer -p -r -d`; 60 ms; the box holds our text and nothing else (up to 2 s for a claude that draws late), claude
   is still there; `send-keys Enter`.
6. The text left the box within 0.7 s, else `E_IN_STAYED`.

From step 5 on every failure is `unknown`. No step starts later than 7.5 s after the plan began.

**What counts as a dialog.** Without the input box: the hint line ("esc to cancel", "enter to select"…), read over the whole
screen without white space because a narrow pane wraps it; a numbered option; the count of hidden rows (`↑ 23 mor…`); the top
edge of a panel (`▔▔▔`, `/model` and `/help`). An answer of Claude that ends in a numbered list is therefore `E_DIALOG` too in a
pane too low to show the box; either way nothing is typed. With the box: options or hidden rows under a rule, or the line of a
dialog put aside ("You can answer in a moment", "Send or clear your message to answer", "Claude has a question for you…" of a plan). That line counts only whole, or cut
with `…`, and at most 3 rows of notices above the box. An answer that starts with the same words is no dialog.
A long name of the session covers the upper rule of the box: that row right above the box, ending in " ─" in the colour of the lower
rule, is its rule (`coveredRule`, the same rule as `InputBoxAwk.kt` and `jarvismail`).

**One writer a session.** A plan takes the session's turn before it looks at the pane and keeps it to its end, with the 300 ms
behind an Escape; a terminal (`term.pty`) that types there takes the same turn. The turn belongs to the session, not to its
name: a name that moved to another session meanwhile is `E_NO_SESSION`. No turn before `exp`: `E_BUSY`.

**Escape** needs only steps 1 to 3 without the box: a dialog does not stop it. The session's queue then waits 300 ms, or
the next byte would be read as Alt+key. A second Escape to the same session within 1 s of the last typed one, from any
connection, is `applied` with no key (two Escapes open Claude's rewind), unless a text went in between.

**What Claude makes of it** (measured on 2.1.356). It composes to NFC, turns a tab into 4 spaces and drops newlines
at the end. A paste of about 5 rows or 800 characters reaches the model inside `<pasted_content id="…">` tags, like any paste at
the terminal.

**Known limits.**
- A text that ends with `\` ends as `unknown E_IN_STAYED` ("may have arrived"): Enter makes a new line and the text stays in the
  box. The next message gets `E_DRAFT` until somebody clears the box.
- A text with invisible characters (measured: U+200B and U+202E in one message) ends the same way.
- The client may announce the same dialog again after an `E_DIALOG` in a session without hooks (not measured).
- An answer whose last row is exactly the line of a dialog put aside gets `E_DIALOG` although no dialog waits.

**The gate.** The writing calls are methods of `tmuxgate.Gate` that build their whole argv from a `%N`, a `crp-in-` name and
one of two keys. `Run` refuses `send-keys`, `load-buffer`, `paste-buffer` and `delete-buffer`. The text is never in an
argv, an error or the log. A target of a window or a pane is `=<name>:`: tmux 3.5a takes `list-panes -t =x` also for a session whose
name only starts with `x`, and `=:` for any session. Buffers a killed crd left behind are deleted at the start.

**Stop.** SIGTERM and `crd.off` refuse what waits and what comes (`E_SHUTDOWN`, `E_OFF`), give the running plans 3 s, wait up
to 500 ms until the `INACK`s are written, and only then send the `BYE`. A connection that ends takes its waiting inputs with
it; its running one ends normally.

**Log and stats.** `ev=in conn sid iseq len st code ms`; stats `in_applied`, `in_refused`, `in_unknown`.

**After a Claude update** record its screens again and add them to `testdata/screens`: a changed box or dialog
is refused (`E_NO_PROMPT`), a changed hint line of a dialog without a box too, but the line above the box while a dialog waits
("You can answer in a moment", "Claude has a question for you…" for a plan) is known only by its exact words. Record narrow panes too (24x10, 15x30, 10x40, 10x5).
`term.see` knows the box by its first column only: put each new screen into the list of `tmuxgate/box_test.go` and of the app's
`ClaudeInputBoxTest`, or on the list of those with the box. When Claude changes that column the app no longer finds the box and the
protection is gone without a word. The same goes for the sign on the option of a dialog (`termDialog`, `ClaudeInputBox.seen`, `dialogs` in
both tests). A new top edge of the dialogs makes every dialog a `"part"`: answers go in, one at a time. The last option is taken for the one
with the user's own words, and the first "Yes" of a permission (digits in column 3) for the one Tab amends; when either changes, a sum
that moves refuses answers, and a sum that leaves out a real option does not tell two dialogs apart (`expect.screens` of vector 70).

## term.pty

A tab's terminal over crd (B7): `SUB{st:"term.pty"}` starts a tmux client on a PTY of the daemon, its output comes in `TOUT`,
keys go up in `TIN` and every one gets its result in `TINACK`. The frames and the rules of the wire (the image lock, the
stop behind a hole, the order of the results) are in `daemon/term.go`, in `gen.py` and in vectors 51 to 64, 70 and 71. What follows is
what the daemon does with tmux. Off without the rest of crd: `touch ~/.claude-remote/crd-term.off`.

**The client.** `tmux -N -T sync -S <socket> attach-session -E -t $N` (the id the name had when it was looked up), typed in `tmuxgate/term.go`. It takes a server of
version 3.5a with `detach-on-destroy on`, and a session whose panes have `allow-passthrough off`: with it on, a program could
write the end of an image itself. The watch asks for all terminals once a second in one tmux process. A client that is on another
session than at its start ends (`detached external`, `gone ended`, `gone server-changed`); no answer from tmux proves nothing.
`~/.claude-remote/clients/<marker>` names the device's client, as over SSH: the next one of the device detaches it, if it is on
the same session; when tmux does not answer three times, the old client stays and the log says `term-marker`. The file is never read
or written through a link.
Before `TSTATE attached` tmux is asked twice (the session, the clients), each at most 2 s, so on a starved box it may take
seconds (4.3 s was the most measured, load about 100); the first image then has 2 s, else `refused E_TERM_IMAGE`.

**The image.** tmux marks where a whole image begins and ends; the marks are taken out. The first image is all from the start of
the client to the first end behind a begin, and nothing of an image is ever dropped. Behind it at most 64 KiB wait: then the rest is
dropped, the client gets what is in front of it, and when it has acknowledged all, SIGWINCH makes tmux draw anew. tmux swallows
a SIGWINCH while its own output is behind; without a new image within 300 ms a new tmux client takes the place of the old one, once.
Another active pane means a new image as well. Until a whole image is acknowledged, no key goes in: no time ever opens the lock.
An image opens the lock only while its size is the last one the client sent: when the size changes after it began, its ACK opens
nothing, and one that begins for an older size carries no `painted`; another image follows either way. Right before a SIGWINCH the
last size goes to the PTY, and SIGWINCH waits (at most 300 ms) until tmux lists the client with it. Another size while the input
is open asks for no image and locks nothing.

**Keys** never go through the PTY, where tmux takes `C-b` for itself. One process a batch: the text through stdin into a buffer
and out of it, then keys by their names, from a fixed table of 164 (`term/testdata/keys.tsv`). Right before it another process
looks whether the client is on its session and the same pane is active, alive, without a mode, `synchronize-panes` or
input switched off. The write itself asks the last of these again in the same command, so nothing goes into a copy-mode opened in
between. In copy-mode the key ends copy-mode and is refused (`E_TERM_SCROLL`), as on SSH, where it would be lost. A write without
an answer is `unknown`, never repeated.

**What the user saw (`term.see`, vectors 70 and 71).** A dialog comes as ordinary output, which locks nothing, and Claude's dialogs
take a digit without an Enter: one typed into the box, into a shell or for the dialog before could answer a dialog the user had not
seen. `TIN.see` on a `k` or `p` says what the client's display showed; `Gate.TermWrite` then asks for it in the very `if-shell` that writes:
- `"box"`: Claude's input box (`termBox`). `"none"`: neither the box nor a dialog, so no option of a dialog has the sign (`termDialog`).
  `"dialog"`: the very dialog of the display, all of it. `TIN.sum` is the SHA-256 of its rows from the top edge (a rule at the first column, or
  `▔▔▔`) down to its last option, so also of a long script, a diff and the options. Right before the write crd reads the screen, takes the same sum
  (`tmuxgate.DialogSum`; `ClaudeInputBox.seen` in the app; `expect.screens` of vector 70 are the screens both must agree on) and refuses
  any other. The signs of ASCII, the letters and the digits count; frames, emoji and marks of their own do not, as an emulator may draw
  them otherwise. A letter and the marks behind it (NFD, as macOS writes names of files) count as the one letter Unicode has for them: an emulator
  draws that one, tmux holds the others. The table of these letters (`tmuxgate/marks.go`) is written by `protocol/crp/golden/gen.py`, and `--check`
  compares it. A mark of U+0300 to U+036F that is left behind a letter outside ASCII counts by itself. Not in it is what the user changes himself: the pointer, the check boxes, the last option with all below it (in a question and a plan it
  holds his own words), and what Tab lets him add behind the first "Yes" of a permission.
- `"part"`: a dialog whose top edge is out of sight. Its `sum` is of the rows from the top of the screen down to the last option, and crd wants the
  same part on its screen. Two dialogs that differ only out of sight are the same to it (Known limits), so the app lets one digit or Enter into
  such a part and then none until the part changes by itself (not because the display got another size) or 1 s passes without a key.
- Nothing to tell a dialog by (no `sum`) = nothing goes in. A key without `see` is never the way out: the app sends no answer without it.
- `TIN.saw` is the second bar, for what is drawn between that look and the write: rows of the same dialog without its last option,
  as words of ASCII letters and digits, at most 1024 B and 16 rows (tmux gives up a longer format). Every one must be on the screen.
  Letters that tmux holds apart from their marks make the rows longer than the client sent them: crd then asks for the lowest ones, as many as fit.
  Only such words get into the format, never a character tmux would take for a command.
- The sign of the box is a first column of `❯` or `!` and a no-break space, or the line over a clipped box. Only the box has it: a message in
  the history has a plain space, an option of a dialog is indented. A dialog put aside above the box leaves the box, which has the keys.
- The text is loaded before the question (`load-buffer … ; if-shell …`), for every write: tmux waits for stdin there, and behind the
  question the pane would go on drawing.
- Something else on the screen: looked for twice more, 40 ms apart, each time behind the whole check and `exp` (a redraw may take the box away for a moment). Then
  not one byte goes in and every input of the batch is `refused E_TERM_SEEN`, the lowest of the reasons. Only inputs with the same `see`
  share a batch, and one for a dialog goes alone: the second of two "1" may be meant for the dialog the first has just answered. An input of several batches is asked about before each; gone behind the first one it is `unknown E_IN_PARTIAL`.
- `see` of a paste is that of its first piece. It is not looked at for Ctrl-C alone. Any other value, or `see` on `m` or `r`, is a
  violation. Without `see` nothing is asked.
- The cost is within the noise of a key (no process more, about 0.15 ms of the tmux server). An answer to a dialog costs one more
  `capture-pane`.
- Measured before `sum` came (Claude 2.1.358): the second of two "1" for a dialog approved the next one when that differed only in rows
  nobody compared (another edit of the same file, a script with another first row), as the rows of the first stood in the history.

**What answers a dialog.** Every key the app can send (the 344 of `term/testdata/keys.tsv` and printable ASCII; the plan 256, the check boxes 289) was
pressed on the first option of each kind of dialog, and nearly as many on the last one, with Claude 2.1.358 against a false API. What approves is what the app sends only with
`see` (`CrpTermRun.answers`), also behind the mode button, "y" and Enter of the bar (`sendClaudeCommand`), in the palette, in a command typed key by key
(`/compact`) and with the code of a login:

| Key | Bash | Edit | Plan | Question | Check boxes |
|---|---|---|---|---|---|
| Enter, Ctrl+Enter (`ESC[13;5u`) | takes the option | takes the option | takes the option | takes the option | ticks |
| Digit, also of full width (`１`) | 1 to 3 approve, 4 = No | 1 and 2 approve, 3 = No | 1 and 2 approve, 3 = own words | 1 and 2 answer, 3 = own words | ticks |
| Shift+Tab (`ESC[Z`) | opens own words | **approves, and accepts all later edits** | **approves** | nothing | moves |
| Digit on an option with own words | text | text | text | text | text |
| Enter there | No, with the words | No, with the words | not approved, with the words | answers with the words | goes on to "Submit" |
| Shift+Tab there | text field | text field | **approves** | nothing | moves |
| Escape, Ctrl+C, Alt and a character | nothing is approved, the dialog may close | the same | the same | the same | the same |
| Arrows, Page Up/Down, Home, End, F1 to F12, Tab, Ctrl and a letter, Ctrl+J, Alt+Enter, a letter, a paste | not approved; may move the pointer, open own words or put the dialog aside | the same | the same | the same | the same |

Shift+Enter would answer too, but no form of it is in the table of keys, so the app refuses it. A digit inside of an escape sequence (`ESC[6~`) is no digit.
A click on an option can answer as well, see Known limits.

**Paste, mouse, replies.** A paste goes in whole, with the bracket marks inside it removed. Mouse events are written into the PTY
(tmux has to find the pane), only the left button and the wheel, only over a pane, and only while the mouse bindings are the ones
tmux 3.5a starts with (`term/testdata/mouse-3.5a.txt`): others could run anything. A move with no button (35, or the 3 JediTerm
sends, written as 35) goes only over the active pane, when its program asks for every move (`mouse_all_flag`), without modifiers;
elsewhere it is refused, which stops nothing. A reply of the emulator is let through once,
for a question tmux asked within the last 2 s.

**Whose size.** `quiet` (a client that only comes back) starts with `ignore-size` and touches neither the window nor the marker until
its first key. A forced image does not take the window from another device: when the window has another size,
`ignore-size` goes out before the SIGWINCH.

**Faults.** A panic in a terminal ends that terminal (`refused E_TERM_FAULT`) and logs type and place, never the value. The
second one in the same session within 10 min shuts the session out until the daemon starts again. SIGTERM, `crd.off`
and `crd-term.off`: no new input, the running write gets its result, then the clients close one by one (waited for, 3 s at the most). A tmux client ends with its
PTY, so also when crd is killed.

In the test mode only, `CRD_TEST_TERM_PANIC=<reader|parser|writer|watcher>:<sid>` makes one.

**Stats.** Sums only, never a time or a length of a single key: `term` (open now), `term_opened`, `term_drops`, `term_backups`,
`term_halts`, `term_applied`, `term_refused`, `term_unknown`, `term_codes`, `term_refused_kinds`
(keys, pastes, mouse, replies). The daemon sets `RLIMIT_CORE` to 0 at its start.
It does not use `PR_SET_DUMPABLE`: that hides `/proc/<pid>/exe`, which the installer reads.

**Known limits.**
- A key outside the table is refused `E_IN_UNSUPPORTED`, and the input behind it stops until the next image. The table has F1 to F12
  alone, not with a modifier, and neither `ESC[27;5;99~` nor the arrows with Shift+Alt (`;4`) or all three (`;8`): the app must not send them.
- `term.see` does not close the last step: a dialog Claude has written and tmux has not read yet (measured: up to 16 ms), or a key Claude
  has not read yet. Claude also switches what the keys do before it draws, and only Claude can close that: a "1" typed into the box
  (`see` = `"box"`) in a race with a dialog approved it in 2 of 48 tries, 40 were refused; it had arrived 0.04 and 0.12 s before the first
  frame with the dialog (a frame every 30 ms). Without `see` 10 of 15 did, and aimed right around the drawing 0 of 84. Dialogs the same to
  the letter are one, also those that differ only in what Claude cuts off ("↑ 3 more lines"), in signs the sum leaves out, in the last option, or in
  what is out of sight above a `"part"`. For that last one the app's rule of one answer holds only for its own keys: when another device
  answers A, a key pressed here for A goes into a B with the same lower part (measured with two scripts of 60 rows on 20 rows). And a copy of the box in the first column (`cat` of a recorded screen)
  counts as the box. Over SSH nothing of this can be asked: a live digit may answer a dialog that came up to about 0.15 s behind it.
- Very fast typing (50 to 120 characters a second) over a link that takes 300 ms there and back can lose a part of a text: what is on its way when
  crd draws a new image is refused (`E_TERM_LOCKED`). The app says so ("Neodesláno"), the text stays in the box unsent, nothing comes twice.
  Measured in 6 of 66 texts of 365 characters, with crd 0.4.0 in 4 of 48; on a fast link never.
- A click is not bound to what the user saw: `see` on `m` is a violation. Measured: two clicks on the first option of a Bash, Edit, plan or question
  dialog approve it (the first one may do nothing), and so does one click on the second option behind another click. A click aimed at A that comes when B
  has just taken its place can approve B. Measured with a client of its own against the real crd: 3 to 6 clicks on the first option, 0.5 and 0.8 s apart,
  approved the next script as well, which nobody had seen, in 18 of 18 tries; 0.2 s apart in 0 of 9. Through the app it is not measured.
- The app's rule against a second answer (`CrpTermLink.again`) knows only its own keys and 1 s without one. A display that gets another size in that second
  keeps the rule also when a really new dialog comes: its first answer is then refused, and told. A second Enter or Ctrl+Enter within 1 s for a dialog the
  same to the letter is refused, so two equal questions, or an option with a check box ticked and unticked by Enter, want a second between
  them, or another key. Digits are not held back so when all of the dialog is on the display. The rule does not outlive the connection: behind a new image
  (a reconnect, a renew) the next answer goes in at once, also into a part of a dialog that looks the same.
- What comes without `see` goes in whatever the screen shows. Of keys the app sends only such as approve nothing: an Escape or an arrow from outside the
  terminal and Ctrl-C. The replies of the emulator and the mouse (above) come without it too. "Submit" of a question with check boxes has no number, so such a screen counts as `"none"`.
- Letters and their marks: a Korean syllable in parts and a sign with a mark (`≠` in two) are not joined, and a terminal
  that draws one sign of them is told the screen has changed. Nothing is approved then; the dialog card of the chat still answers.
  So it is when the lowest row of a dialog alone has more than 1024 B of words as tmux holds it; that takes a terminal of several hundred columns.
- The screen of the Android terminal, as the app reads it, has a wide letter twice (`人` as `人人`), and tmux has it once. So a dialog with Chinese or Japanese in it most likely
  takes no "1" and no Enter from a phone over crd: they are refused, and nothing is approved. This is computed from the emulator in a test, not
  tried on a phone, and the phone has no terminal over crd yet.
- The last option of a permission that says "No, and tell Claude what to do differently" with nothing below it in sight counts as no text field (the permission of a page
  says the same and has none): of two digits typed there within 1 s the second is refused until the first one is on the display.
- tmux does not tell whether a menu, a popup or its prompt is open on a client. Keys then still go into the pane.
- With `extended-keys on` in a program, Alt and a character may be coded otherwise than tmux itself would.
- Core dumps piped to a program (`core_pattern` with `|`) are not stopped by the limit 0.
- Other tmux versions are refused, not guessed: record `list-keys` and run the tests of `internal/term` against a new one first.

## crd net

`crd net …` manages the network entry (package `netin`): who may come in, and whether anybody may. It is a short command
over SSH, never through crd, and works on the files alone; the daemon need not run. Code: `crd/internal/netadm`. The
contract with the app (input, every answer, every refusal and what the client does with it, the files after each step)
is `protocol/crp/net/admin.json`, written by `gen_admin.py`; the shape of the files is `vectors.json` beside it.

| Command | What it does |
|---|---|
| `crd net on <ip:port> <switch>` | makes the server key when there is none yet, writes `crd-net.on`, then deletes `crd-net.off`, but only the one named by `<switch>` |
| `crd net off` | puts a new `crd-net.off` there at once, in any state of the rest; then waits for the lock and makes sure it still lies there |
| `crd net pair` | reads the device's pin, `dev` and name from stdin and puts them on the list |
| `crd net list` | the pin, the address, which switch lies there (`CRD_NET_SWITCH`), the state of every file, the devices; reads only |
| `crd net revoke <dev> <pin>` | takes the device off the list; refused (`changed`) when the two do not belong together any more |
| `crd net reset` | switches off, deletes the devices and the server key: every pairing is void |

- **A paired device can do whatever the owner can.** There are no lesser rights.
- **Only `on` opens the entry.** Pairing while it is off leaves it off. `crd.off` is never touched.
- **Who switches off last wins.** Every `off` and `reset` writes a `crd-net.off` with new random content, 16 hex digits. `list`
  shows them as `CRD_NET_SWITCH` (`-` = no switch, `?` = one that cannot be read or was not written by `off`), and `on` has to
  name what the user saw when they decided. Another one there means that somebody switched off or on since: `changed`, and it
  stays. So no `on` confirmed before the last `off` wrote its switch opens the entry, wherever it was held up: in SSH, in a
  queue, before its start. That moment counts, not the answer of `off`: an `on` that names the new switch, read while `off` still
  waited for the lock, is the later decision and opens when it comes after the answer. By hand: `crd net list`, then
  `crd net on 10.0.0.5:8443 <what it shows>` (quote a `?`).
- **`off` says `off` only when it is certain.** Without the lock it answers `unknown busy`, or `unknown io` when the lock cannot be
  had at all (rights, `bad-dir`): the switch lies there, but a running `on` may still delete it.
- **On a full disk** `off` empties the switch that lies there, or makes an empty one. Without a free inode it renames `crd-net.on`
  to `crd-net.off`, and the address is lost. The switch is `?` then. One `?` cannot be told from another, whoever left it:
  an `on` with `?` deletes whatever switch is `?` at that time, also one that an `off` on a full disk left after the
  user confirmed. `revoke` has to write a new list and answers `io` there; `off` is what helps.
- **A command held up begins no change later than 6 s after its input** (`busy`); only `off` and `reset` may still close the
  entry later. It looks at the clock right before each change, so a process stopped, or a machine suspended, just
  between the two still makes that one change when it goes on. A `pair` that finds another list or another server key than at
  its beginning answers `changed`, unless its device is listed with this key already: it never brings back a device that `revoke`
  or `reset` took off.
- **`crd` and `crd/net` must be private:** a link, another owner or write rights for others close the entry (`bad-dir`), for
  `netin` and for these commands alike. When the rights are put right, the entry opens again by itself, without `on`: switch
  off first if that is not wanted. The rights of `~/.claude-remote` itself are not checked; who may write there can delete
  `crd-net.off`.
- **Losing a device:** first end its SSH login (its key in `authorized_keys`, or the password), then `revoke`, then look
  through both lists. In the other order the device can pair itself again. What it had started goes on running.
- **Nothing is written from a cut input**, and an answer without `CRD_END` proves nothing. `CRD_NET_BEGIN` comes before any
  work, so a crash is told from a crd without `net`. `refused` always means that nothing was changed; `unknown` that
  something was or may have been, and not all is done or certain.
- **Files are written whole:** a temp file, fsync, rename, fsync of the directory, then the answer. `flock` on
  `crd/net/lock` keeps commands apart. A command killed anywhere leaves the old or the new state, and the same command
  again finishes it.
- **Never delete `crd/net/lock` while a command runs;** no command does. The next one would make a new lock and work beside the
  one that holds the old, and an answered `off`, `reset` or `revoke` may be undone. A command that only waited for the deleted
  lock notices and takes the new one.
- **A list or a key that cannot be used is never overwritten** (content, owner, rights, a link). Only `reset` deletes it, and
  nothing deletes a directory that stands in the place of a file (`bad-file`).
  A list without a key is `key-lost`: a new key would look like an attack to the devices, so it is never made silently.
- **The shape of `devices` never changes;** a new shape would be a new file, or an older crd would shut everybody out.

## Installer

`crd/install/crd-install.sh` installs, upgrades, rolls back, removes and reports the unit; `crd/install/claude-remote-crd.service`
is the unit template (spec §7.2 with the erratum `After=default.target claude-remote-restore.service`), and the script carries
the same bytes as a heredoc (a test and a CI step compare them). The app (B2) sends the script as the body of one `StdinScript`
exec (`docs/connection.md`), only on the explicit per-server Settings action, never on connect.

**Interface (normative).** The body is the script with one line in front of it, written by the app:

    CRD_MODE='<install|upgrade|rollback|remove|status>' CRD_VER='<x.y.z>' CRD_SHA='<64 hex>' CRD_SRC='<upload|https://…>'

- Values single-quoted by the app (`'` as `'\''`); the script validates them before it touches the disk or the manager:
  `CRD_VER` `^(0|[1-9][0-9]{0,8})(\.(0|[1-9][0-9]{0,8})){2}$`, `CRD_SHA` `^[0-9a-f]{64}$`, `CRD_SRC` `upload` or
  `^https://[A-Za-z0-9._~:/?=&%+@-]+$` up to 2048 bytes. `install`/`upgrade` need all three; `rollback`/`remove`/`status`
  take each empty or valid. Anything else: `CRD_FAILED args`, nothing runs.
- **`CRD_VER` is the crd semver** (`crd/VERSION`), not the app version: the binary depends only on the sources under `crd/`
  (`crd/build.sh`, below), `crd version` prints exactly `crd <semver>`, and the installer refuses a binary that prints
  anything else for the requested version. The file is `bin/crd-<semver>`. Two binaries with the same semver and other bytes
  are possible (sources changed without a new `crd/VERSION`): the pinned SHA decides, never the name, so an installed
  `crd-<ver>` with another SHA is downloaded again and restarted (`CRD_UPGRADED`).
- `CRD_SRC=upload`: the binary was copied before (SFTP) to `~/.claude-remote/crd/bin/.upload-<ver>`; it must be a regular file
  of our uid, it is copied to a temp file of the script's own and checked there, and removed after a good install.
  Otherwise `curl -q --proto =https --proto-redir =https -L --fail --connect-timeout 20 --max-time 600 --max-filesize 64 MiB`
  into a temp file. Nothing of a binary runs before its SHA-256 matches; then `crd-<ver> version` and `crd-<ver> selftest`.
- The lines before the bash part are POSIX (`trap '' PIPE HUP`, `export` of the four values, the body read from a heredoc and
  handed to `bash --noprofile --norc -c`): the body works from an eval in bash, dash or zsh, a lost channel (SIGPIPE) or
  hangup never stops a run halfway.
- Output: tokens only, one per line, all printed at the end; the last one is `CRD_END`. The launcher prints `__CR_END__<rc>`
  after it: no marker ⇒ the client never takes success (the result is then read with `status`, never by a repeated install;
  a `CRD_PENDING` there is finished by the next `install`, `upgrade`, `rollback` or `remove`).
  rc 0 = `CRD_INSTALLED | CRD_UPGRADED | CRD_OK | CRD_NEWER`, rc 1 = `CRD_ROLLED_BACK | CRD_FAILED`.

| Token | Meaning |
|---|---|
| `CRD_INSTALLED` | first install, or install again after `remove` (a unit file equal to the template is reused) |
| `CRD_UPGRADED` | the unit runs another binary than before (upgrade, `rollback`, same version with other bytes) |
| `CRD_OK` | nothing to do: the unit already runs `crd-<ver>` with the pinned SHA (no restart) |
| `CRD_NEWER` | the running (else installed) version is higher, numerically per field; nothing changed (only `rollback` goes down) |
| `CRD_ROLLED_BACK <why>` | the new binary or unit did not hold for 15 s; the previous one runs again. `why` = `restarts` (NRestarts grew), `failed` (ActiveState=failed), `timeout`, `start`, `manager`, `unit` (a new generation failed) |
| `CRD_UNIT_NEW <name>` | the template changed: the next generation runs (before the result token) |
| `CRD_RECOVERED committed\|rolled-back\|stopped` | an earlier run was cut off (`install.txn`); finished first (`install`, `upgrade`, `rollback`, `remove` only) |
| `CRD_PENDING bin\|gen\|unknown` | `status` only: an earlier run was cut off and its transaction is still open (the first word of `install.txn`; anything else = `unknown`); `status` leaves it, the next change finishes it |
| `CRD_FAILED <why>` | `args`, `home`, `fs`, `locked` (another run holds the lock 5 s), `needs-reload` (the manager has a changed file loaded: nothing is started, a reload is the owner's call), `not-installed` (`upgrade`/`rollback` without an install), `no-prev`, `upload`, `download`, `sha`, `version`, `selftest`, `start`, `rollback` (the way back failed too), `unit-conflict`, `manager`, `no-binary`, `test-guard` |
| `CRD_VERSION=<v>` `CRD_ACTIVE=0\|1` `CRD_RESTARTS=<n>` `CRD_UNIT=<name>` | the report after every run from the lock on: the version read from `/proc/<MainPID>/exe` (never the symlink), `active`+`running`, NRestarts, the current generation |
| `CRD_LAST <line>` | `status` only: the lines of `install.last` (the last run that changed something, with `CRD_AT=<epoch>`) |

**Modes.** `install` converges from any state (first install, after `remove`, upgrade). `upgrade` is the same but needs an
install. `rollback` goes to `crd.prev` only (an optional `CRD_VER`/`CRD_SHA` must name it). `remove` stops every generation
and removes the wants entries; unit files and binaries stay (removing a loaded unit's file would need a reload). `status`
reports, repeats `install.last` and names an open transaction (`CRD_PENDING`). **`status` never changes anything:** no file
under `~/.claude-remote/crd` (not `install.last`, not a temp file, not the transaction), no unit file or wants entry, and
`systemctl` only `show`. It takes the lock only when `install.lock` is a regular file there, opened read-only (a symlink there is never
followed: `CRD_FAILED fs`); it creates
nothing, neither the lock nor `bin/` (where no run ever took the lock, nothing is installed; a `bin/` removed after a
`remove` stays removed). Until the next change finishes a transaction, `crd` may point at a binary
the unit does not run yet; that binary passed its SHA, `version` and `selftest`.

**How a change runs.**
- One run at a time: `flock -w 5` on `~/.claude-remote/crd/install.lock` (opened read-write, created when missing). A
  lock that is a symlink (the open would follow it; a dangling one would create its target) or exists and is no
  regular file (a FIFO there blocked the open itself, before `flock`'s timeout, with no end) ends the run with
  `CRD_FAILED fs` before it is opened; `status` then reports without the lock, except at a symlink (`CRD_FAILED fs`). Then (every mode but `status`) temp files of a
  cut-off run are removed and the transaction an earlier run left is finished (`install.txn`, one line
  `bin <unit> <from> <to> <prev>` or `gen <old> <new> <ver>`): the target running stable ⇒ commit, else the way back.
- `systemctl` only `--user` and only `show`, `restart --no-block`, `stop`, `reset-failed`; never a reload, `enable`, `link`
  or `mask` (CI grep of `crd/install/forbidden-words.txt` and a test). A unit file is written once (temp + rename) under a
  name the manager never loaded (`LoadState=not-found`), so it loads on demand; the wants entry is made by hand (temp + rename).
  Before every start: `NeedDaemonReload=yes` ⇒ `CRD_FAILED needs-reload`.
- Binary switch: `txn`, `crd.prev` → old target, `crd` → `crd-<to>`, `reset-failed`, NRestarts base read after it,
  `restart --no-block`, then polls every 0.5 s for at most 15 s until five polls in a row show `active`/`running`, the same
  new MainPID running `crd-<to>` and NRestarts unchanged. Failure ⇒ links back, restart, `CRD_ROLLED_BACK <why>`. A crash
  loop is `ActiveState=failed` (systemd 252 reports `Result=exit-code`, never `start-limit-hit`); `reset-failed` sets
  NRestarts back to 0 (seen on 252).
- Changed template (generation, spec §7.3.3 with the erratum): next name `claude-remote-crd-<n>.service` (a file equal to the
  template is reused, a foreign file is never written over), **stop old → start new → 15 s check → move the wants entry**;
  failure ⇒ stop new, `reset-failed`, start old, `CRD_ROLLED_BACK unit`. The daemon does not wait for its lock (a second
  instance exits 0), hence stop first.
- At most three binaries stay; never the target of `crd` or `crd.prev`, nor what a unit of ours runs.

**Tests.** `crd/internal/installtest` runs the script exactly as the app does (the `StdinScript` launcher, body on stdin) in a
private `HOME` and `XDG_RUNTIME_DIR` with `CRD_TEST_ROOT`, a `systemctl` double (user manager model: load snapshot,
NeedDaemonReload, `--no-block` jobs, auto-restart and start limit, `reset-failed`) and a `curl` double first on `PATH`, and
`DBUS_SESSION_BUS_ADDRESS` on a missing socket. **Test guard (KH-7):** with `CRD_TEST_ROOT` set, the `systemctl` found on
`PATH` (a regular file, no symlink) and `XDG_RUNTIME_DIR` must lie under it, else `CRD_FAILED test-guard` before anything is
called; `XDG_RUNTIME_DIR` is only filled in (`/run/user/<uid>`) when the environment has none (empty, or not set at
all), and then exported, so `systemctl --user` gets it (a test runs the installer with the variable removed from the
environment). The interruption tests kill
the installer's process group after every traced call of a reference run, then run `status` (it must call `systemctl` only
to ask, leave the installer's directories equal to the byte and the mtime, and print `CRD_PENDING <kind>` exactly when
`install.txn` is there) and check that the next run finishes the transaction (`CRD_RECOVERED`) and ends consistent.
`crd/install/verify-unit.sh` is the CI gate: `systemd-analyze --user verify --man=no` of the template and of
`default.target` in a private tree with the restore unit fixture (`crd/install/testdata/claude-remote-restore.service`, a
byte copy of the live file); it fails on rc ≠ 0 or any `Unknown|ignoring|Failed|ordering cycle|not executable|Invalid`, and
CI checks that it fails on two mutants. `crd/install/testdata/Dockerfile` is the systemd 252 container for end-to-end
checks (`--network none`, only a scratch directory mounted).

**Build.** `crd/build.sh [outdir]` (no version argument) writes `crd-linux-amd64` and `crd-linux-amd64.sha256`:
`CGO_ENABLED=0 GOOS=linux GOARCH=amd64 GOAMD64=v1 GOTOOLCHAIN=local GOFLAGS=-mod=readonly GOENV=off GOFIPS140=off GOWORK=off`, `GOEXPERIMENT`
unset, Go must be `go$(cat crd/go.version)`, `-trimpath -buildvcs=false -ldflags -buildid=`. `GOENV=off`: the user's
`go env -w` file sets nothing (a `GOEXPERIMENT=arenas` there changed the bytes). `GOFIPS140=off`: the FIPS module
setting, read from the environment only (Go 1.24+), changed the bytes too (`GOFIPS140=latest`: another SHA). `GOWORK=off`:
a workspace file, named by `GOWORK` or a `go.work` in a directory above `crd/`, is no input (its `godebug fips140=on`
changed the binary's default `GODEBUG` and the SHA). The bytes depend only on `crd/` and the Go
version: a test builds two commits that differ outside `crd/`, a copy without VCS data elsewhere, the checkout and the
copy with a go env file that sets `GOEXPERIMENT`, with `GOFIPS140=latest` in the environment and with a workspace file
(through `GOWORK` and as a `go.work` above `crd/`) that sets `godebug fips140=on`, and gets one SHA (a change inside `crd/` changes it). The version's source of truth is `crd/VERSION`: the release job (B2) reads the
version from `crd/VERSION`, checks that the binary it built prints exactly `crd <VERSION>` and fails otherwise (the CI step
"Release build is reproducible" makes the same check), then pins the SHA and uses that version as `CRD_VER`. `build.sh`
itself does not read `crd/VERSION`.

## Live install

The first install on the dev box runs under supervision, only after B2 and only with the owner's consent that day. Nothing
of this is done by a lane or a test. On the live box: no crash loop, rollback or generation change is ever tried (those are
proven in the container); `crd.off` is the instant off.

**Before (read-only, write the values down):**
1. No unit of ours yet: `ls ~/.config/systemd/user/ | grep claude-remote-crd` and
   `ls ~/.config/systemd/user/default.target.wants/` show no `claude-remote-crd*`; `systemctl --user show -p LoadState
   claude-remote-crd.service` = `not-found`.
2. `systemctl --user is-system-running` (expect `running`), `systemctl --user show -p NeedDaemonReload
   claude-remote-restore.service` = `no`.
3. tmux server pid (from `ss -xlp` on the guarded socket, not from a tmux call), `pane_pid` and `session_created` of every
   session (`tmux list-panes -a -F …` once, by the lead), inode of `/tmp/tmux-<uid>/default`.
4. md5 of `~/.claude/settings.json`, `~/.claude-remote/drift.sh`, `~/.claude-remote/restore.sh`, the unit files under
   `~/.config/systemd/user/`; line count of `~/.cache/claude-remote/events` and today's `events-archive` file.
5. `journalctl --user --since today | grep -ci 'reloading\|daemon-reload'` (write the number down).
6. `~/.bashrc` (read by `rpc exec` children like by every exec channel): no command that daemonizes or stays in the
   foreground for a non-interactive shell.
7. The release asset is reachable from the box (`curl -sI` on the release URL and on the redirect target) or the binary is
   uploaded as `~/.claude-remote/crd/bin/.upload-<ver>`.

**Install:** the Settings action of one server (B2). By hand, the same bytes:

    { printf "CRD_MODE='install' CRD_VER='<ver>' CRD_SHA='<sha>' CRD_SRC='<url|upload>'\n"; cat crd/install/crd-install.sh;
      printf '\n# claude-remote-stdin-end\n'; } | ssh <box> "bash -c '<the StdinScript launcher>'"

Expect `CRD_INSTALLED`, `CRD_ACTIVE=1`, `CRD_RESTARTS=0`, `CRD_UNIT=claude-remote-crd.service`, `CRD_END`, `__CR_END__0`.

**After (at once, after 10 min and after 1 h):**
- `systemctl --user show -p NeedDaemonReload claude-remote-crd.service claude-remote-restore.service` = `no`,
  `is-system-running` unchanged, the reload count from step 5 unchanged.
- tmux server pid, every `pane_pid`/`session_created`, the socket inode, the md5s of step 4: unchanged.
- `systemctl --user show -p ActiveState,SubState,NRestarts,MainPID claude-remote-crd.service`: `active`/`running`, 0,
  `/proc/<MainPID>/exe` = `~/.claude-remote/crd/bin/crd-<ver>`; `crd.log` has `test=false` and no `CRITICAL`.
- `pids.current` and `memory.current` of the unit's cgroup (`/sys/fs/cgroup/user.slice/user-<uid>.slice/user@<uid>.service/app.slice/claude-remote-crd.service/`,
  or the path `/proc/<MainPID>/cgroup` names) well under `TasksMax=256` / `MemoryMax=256M`.
- `events` and the `events-archive` keep growing (jarvis-d continuity); three drift ticks `Result=success`.
- Before any reboot: `journalctl --user -b | grep -i 'ordering cycle'` empty.

**If it goes wrong:**
- `CRD_ROLLED_BACK <why>`: the previous binary runs again; nothing else to do now; read `crd.log`, keep the box as it is.
- `CRD_FAILED <why>`: nothing was started (`needs-reload`: the manager holds a changed file; a reload is the owner's call,
  never part of this runbook); `locked`: another device runs an install, read the result with `status`.
- No marker (channel lost): run `status` once; it changes nothing and repeats `install.last`. `CRD_PENDING <kind>` there
  means the cut-off run's transaction is still open: run the same install again, which finishes or reverts it first
  (`CRD_RECOVERED …`) and then converges.
- Off at once: `touch ~/.claude-remote/crd.off` (every connection `BYE E_OFF` within 1 s, apps on Stage A). Second lever,
  owner by hand: `systemctl --user stop claude-remote-crd.service` (`KillMode=process`, tmux untouched).
- Remove: the `remove` mode (stops every generation, removes the wants entry; unit file and binaries stay).
