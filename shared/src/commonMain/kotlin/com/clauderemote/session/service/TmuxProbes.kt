package com.clauderemote.session.service

import com.clauderemote.connection.SshManager
import com.clauderemote.session.TabManager
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private const val TAG = "SessionOrchestrator"

/**
 * C1 round 2: `tmux [args]` bounded by `timeout 3` where coreutils `timeout` exists, else plain (N7-2: a probe must still
 * answer). Kolo 3 (adv N3): spelled out in both branches, never a command kept in a variable — an unquoted `$CR_T` is not
 * word-split by zsh (the exec's login shell is the server's choice), so `timeout 3` ran as one command name (127) and
 * every has-session read NO. Same rule as `ReplyGuard.TMUX_CAPPED`. [tmuxArgs] may carry redirections.
 */
private fun boundedTmux(tmuxArgs: String, env: String = ""): String =
    "if command -v timeout >/dev/null 2>&1; then ${env}timeout 3 tmux $tmuxArgs; else ${env}tmux $tmuxArgs; fi"

/**
 * Kolo 4 (adv N8): what tmux (3.x, `LC_ALL=C`) says on stderr, with status 1, when the session is really not there: no
 * such session, a socket without a server, or no socket at all (no server ever started / it is gone). Kolo 6 (adv H1):
 * also for a LIVE server whose socket file was deleted (the 2026-11-02 shape) — NO leads to Rebuild, whose launch line
 * goes through `tmux-sockheal.sh` (SIGUSR1 brings the socket back, then the existing session is attached; nothing is
 * killed). Kolo 5 read that case as fail-open, and the plain attach that followed left a bare login shell under an
 * ACTIVE tab.
 */
private const val NO_SESSION_RE = "can't find session|no server running|error connecting to .*\\(No such file or directory\\)"

/** The refresh-client kick's bound: after the permit more than Cloudflare's floor (1.5 s) must be left for the open. */
private const val REFRESH_MS = 2_500L

/**
 * D5: the decision probe's bound past the open's floor — the wait for a permit and the read. Its fixed 2 s bound left
 * 1.4 s after a 0.6 s permit wait in the reconnect sweep, below Cloudflare's 1.5 s floor: no open, a fail-open probe
 * (phone v1.0.563, 28 times in one sweep).
 */
private const val PROBE_SLACK_MS = 2_000L

/**
 * The bound of [TmuxProbes.probeTmuxSession] by server: Cloudflare's floor (the slowest route's, whichever transport
 * the exec ends up on) plus [PROBE_SLACK_MS] — so a permit wait of up to [PROBE_SLACK_MS] still leaves the open its floor.
 */
internal fun probeBudgetMs(): Long = com.clauderemote.connection.ChannelOpen.tuning.minOpenCfMs + PROBE_SLACK_MS

/**
 * Trailing-edge window for coalescing a burst of kickRedraw calls into one
 * server-side resize/refresh. A tab switch alone fires several kicks inside the
 * same second (replay kick + the Android view poke at 300/800ms + the resize
 * callback), and each used to issue its own `resize-window`.
 */
private const val REDRAW_COALESCE_MS = 150L

/**
 * Low-level tmux/shell probe + terminal-redraw primitives. Originally extracted
 * verbatim from SessionOrchestrator (same timings — the shrink-then-restore
 * delay(80), the 1500ms exec timeouts, waitForShellPrompt's poll loop — and the
 * same fail-open/fail-closed semantics). Since then kickRedraw coalesces bursts
 * and skips no-op resizes; see REDRAW_COALESCE_MS and singleClientPreamble for
 * why (tmux server SIGSEGVs under resize churn).
 */
internal class TmuxProbes(
    private val scope: CoroutineScope,
    private val registry: ConnectionRegistry,
    private val tabManager: TabManager,
    private val terminalIO: TerminalIOService,
) {
    /**
     * Nudge tmux to redraw a session's pane at [cols]x[rows] without disturbing
     * the input line. Preferred path: `tmux refresh-client` over an exec channel,
     * which repaints every attached client to the pane's current server-side
     * geometry. The SIGWINCH toggle is kept only as a fallback for when the
     * exec channel fails (connection mid-reconnect, tmux probe error).
     *
     * Called by the platform after it has laid out the terminal for the new
     * session at the current dimensions. Safe to call from the UI thread —
     * the SSH round-trip runs on [scope].
     */
    fun kickRedraw(sessionId: String, cols: Int, rows: Int) {
        // B7: a new SUB brings the whole screen; no refresh-client and no size toggle beside it
        if (registry.crdTabs?.holds(sessionId) == true) {
            if (cols > 1 && rows > 0) terminalIO.resize(sessionId, cols, rows)
            if (registry.crdTabs?.kick(sessionId, cols, rows) == true) return
        }
        val conn = registry.ssh(sessionId) ?: return
        if (cols <= 1 || rows <= 0) return
        FileLogger.log("TermGeom", "kickRedraw $sessionId requested ${cols}x${rows}")
        // Sync pty geometry to the current view first (no-op if unchanged) —
        // each session's pty keeps the size from the last time *it* was
        // active, which may be stale after switching between sessions.
        // C4: through terminalIO, so the tab remembers the size (its next reconnect starts at it, not at 80x24)
        terminalIO.resize(sessionId, cols, rows)
        val tmuxName = tabManager.getTab(sessionId)?.tmuxSessionName
        // COALESCE the burst. Every kick used to run `resize-window` server
        // side, and continuous resize churn is the leading suspect for the
        // tmux 3.3a layout SIGSEGVs that kill the whole server (and with it
        // every session). Trailing edge only: the last kick of a burst carries
        // the final geometry, so replace any pending one with this.
        val kick = scope.launch {
            kotlinx.coroutines.delay(REDRAW_COALESCE_MS)
            // CURRENT-DEVICE-WINS sizing via tmux's native `window-size latest`
            // (the default; we never set `manual`). The `conn.resize(cols,rows)`
            // above is a channel SIGWINCH → tmux MSG_RESIZE, which promotes THIS
            // (active) client to the window's `latest` and sizes the window to
            // its pty — so the device the user is actually on wins, with NO
            // server-side `resize-window`. We deliberately dropped that call: it
            // implicitly flips the window to `window-size manual` (documented
            // tmux side-effect) and PINS it to one device, which is exactly why
            // a phone kept seeing a stale desktop width. A zombie/stale client
            // can only steal the size at the instant the active client drops
            // (tmux promotes a survivor), and the next attach's SIGWINCH self-
            // heals it — no manual pinning needed.
            val refreshed = tmuxName != null && refreshTmuxClient(conn, tmuxName, registry.serverIdOf(sessionId))
            if (!refreshed) {
                // Fallback: SIGWINCH toggle. Shrink COLS, not ROWS — row
                // shrink pushes the tmux status line up a cell during the
                // kick and its bytes leak into scrollback as a stray
                // status-line artifact mid-history. Restore in `finally`: a
                // kick superseded mid-toggle (see the coalescing above) must
                // not leave the pty one column short.
                conn.resize(cols - 1, rows)
                try {
                    kotlinx.coroutines.delay(80)
                } finally {
                    conn.resize(cols, rows)
                }
            }
        }
        // Supersede: the pending kick (if any) is now stale — drop it.
        redrawJobs.put(sessionId, kick)?.cancel()
    }

    // Pending (debounced) redraw per session — see REDRAW_COALESCE_MS.
    private val redrawJobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    /** Session teardown: cancel a pending redraw. */
    fun dispose(sessionId: String, @Suppress("UNUSED_PARAMETER") tmuxName: String?) {
        redrawJobs.remove(sessionId)?.cancel()
    }

    /**
     * Shell preamble that keeps this DEVICE to at most ONE tmux client per
     * session, run immediately before `tmux attach-session`.
     *
     * Why: a dropped transport does NOT always take the server-side shell with
     * it — a half-open SSH-over-CF socket lives until sshd's ClientAlive gives
     * up, and Eternal Terminal deliberately keeps its shells alive across
     * drops. The old `tmux attach` in that shell therefore stays a live,
     * "focused" client while the reconnect attaches a second one, and the tmux
     * server ends up with two clients of DIFFERENT sizes on one session, each
     * fighting over its layout (measured on the live box: /dev/pts/8 and
     * /dev/pts/34 both attached and focused on the same session). That is the
     * resize churn we think crashes tmux 3.3a.
     *
     * How: every attach records its own tty in
     * `~/.claude-remote/clients/<deviceKey>-<session>`; the next attach reads
     * that file and detaches THAT ONE client (`detach-client -t <tty>`, never
     * `-a`) if it is still attached to this session. Keyed by [deviceKey]
     * (AppSettings.installId — stable across app restarts), so another device's
     * client is never touched: intentional multi-device attach keeps working,
     * one client each.
     *
     * Note `-t '=name'`: plain `-t` prefix-matches, which would list/detach
     * clients of a differently-named session that merely starts with ours.
     */
    fun singleClientPreamble(tmuxName: String, deviceKey: String): String {
        val escaped = tmuxName.replace("'", "'\\''")
        // Marker path component: keep it filesystem-safe and bounded, but still
        // 1:1 with (device, tmux session) so two tabs can't share a marker.
        // Truncate each part separately so a long tmux name can never eat the
        // device part (which is what keeps devices from sharing a marker).
        val key = clientMarkerKey(tmuxName, deviceKey)
        return "CRD=\"\$HOME/.claude-remote/clients\"; mkdir -p \"\$CRD\" 2>/dev/null; " +
            "CRF=\"\$CRD/$key\"; CRT=\$(cat \"\$CRF\" 2>/dev/null); " +
            "[ -n \"\$CRT\" ] && tmux list-clients -t '=$escaped' -F '#{client_tty}' 2>/dev/null " +
            "| grep -qxF -- \"\$CRT\" && tmux detach-client -t \"\$CRT\" 2>/dev/null; " +
            // Record OUR tty for the next attach. `case /dev/*`: a shell with no
            // controlling terminal makes `tty` print "not a tty" on stdout and
            // exit 1, which would otherwise be stored as the marker.
            "CRT=\$(tty 2>/dev/null); case \"\$CRT\" in /dev/*) printf '%s' \"\$CRT\" > \"\$CRF\" 2>/dev/null;; esac; "
    }

    /**
     * Run `tmux refresh-client` for every client attached to [tmuxName] via a
     * short-lived exec channel. Returns true only if at least one client was
     * actually refreshed (the command echoes OK per successful refresh).
     */
    private suspend fun refreshTmuxClient(conn: SshManager, tmuxName: String, serverId: String? = null): Boolean =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val cmd = refreshCmd(tmuxName)
                if (serverId != null && registry.execActive(serverId)) {
                    // Exec transport: a refresh must not cost the attached shell's own channel budget. With the
                    // exec transport down execRead falls back to a tab transport WITH room (counted); no room is
                    // no kick, never a channel of the attached shell's own session (the geometry fallback of the
                    // caller needs none).
                    // C1 priority class: a poll permit or none (no kick; the caller's SIGWINCH toggle needs no channel).
                    // 2.5 s: what is left after the permit must stay above Cloudflare's floor (1.5 s) for the open; a
                    // tick skipped for want of a permit or of that floor is counted, not an error (review C1-1)
                    val out = try {
                        registry.execRead(serverId, cmd, totalMs = REFRESH_MS, kind = ExecKind.POLL, tag = com.clauderemote.session.service.crp.layer.TaggedExec.REDRAW)
                    } catch (e: ExecUnavailable) {
                        if (e.reason != ExecUnavailableReason.GATE_TIMEOUT && !e.belowFloor) throw e
                        PollSkipLog.skipped(serverId, PollSkipLog.PROBE)
                        null
                    }
                    return@withContext out?.contains("OK") ?: false
                }
                val sshSession = conn.getSession() ?: return@withContext false
                // Legacy: the attached shell's own session, one channel counted where the shells are packed. No room =
                // no kick here (the SIGWINCH toggle of the caller needs no channel).
                val run: suspend (com.jcraft.jsch.Session) -> Boolean = { sess ->
                    val ch = sess.openChannel("exec") as com.jcraft.jsch.ChannelExec
                    ch.setCommand(cmd)
                    ch.inputStream = null
                    val input = ch.inputStream
                    // keep snappy on cell links; fallback toggle covers failure. C1: ChannelOpen (floor, detached open)
                    try {
                        com.clauderemote.connection.ChannelOpen.connect(ch, 1500, com.clauderemote.connection.ChannelUse("refresh-client"))
                        input.bufferedReader().readText().contains("OK")
                    } finally {
                        com.clauderemote.connection.ChannelOpen.disconnect(ch)
                    }
                }
                if (serverId == null) run(sshSession)
                else registry.withTabChannel(serverId, sshSession, "refresh-client", run)?.value ?: false
            } catch (e: Exception) {
                FileLogger.log(TAG, "refresh-client failed for $tmuxName: ${e.message}")
                false
            }
        }

    /**
     * Read-only geometry probe (TermGeom): logs tmux's actual pane geometry and
     * the window-size option for [tmuxName] against the [cols]x[rows] the client
     * requested, and returns the window's CURRENT width x height (null if the
     * probe or the parse fails). kickRedraw uses
     * the return value to skip a `resize-window` that would be a no-op — the
     * window is what we'd pin, so comparing it to the request is exact. Changes
     * no tmux state.
     */
    /**
     * Synchronous tmux session existence probe via SSH exec channel.
     * Returns true if `tmux has-session -t=<name>` exits 0. Returns true on
     * exec failure too (fail-open: fall through to attach which will create
     * via -A if needed — old behavior).
     *
     * EXACT target (`-t '=name'`): plain `-t` falls back to prefix matching, so
     * `has-session` answered YES for a DEAD session whenever some other session
     * merely started with the same name (`…--cashy` vs `…--cashy-2`) — and the
     * attach that followed landed the user in the wrong conversation instead of
     * rebuilding theirs.
     */
    suspend fun probeTmuxSession(sshManager: SshManager, sessionName: String): Boolean =
        // C5 kolo 4 (adv N3): the open, the read and the CLOSE off the caller's thread
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { probeTmuxSessionBlocking(sshManager, sessionName) }

    private fun probeTmuxSessionBlocking(sshManager: SshManager, sessionName: String): Boolean {
        return try {
            val sshSession = sshManager.getSession() ?: return true
            val ch = sshSession.openChannel("exec") as com.jcraft.jsch.ChannelExec
            ch.setCommand(hasSessionCmd(sessionName))
            ch.inputStream = null
            val input = ch.inputStream
            // fail-open probe — keep snappy on cell links. C1: ChannelOpen (floor, detached open)
            val out = try {
                com.clauderemote.connection.ChannelOpen.connect(ch, 1500, com.clauderemote.connection.ChannelUse("tmux-probe"))
                input.bufferedReader().readText().trim()
            } finally {
                com.clauderemote.connection.ChannelOpen.disconnect(ch)
            }
            // Only an explicit NO means gone. A channel that closed before
            // answering reads as "" — and "gone" makes the caller kill-session and
            // rebuild a LIVE session mid-task, so it is fail-open like an exception.
            !out.endsWith("NO")
        } catch (e: Exception) {
            FileLogger.error(TAG, "Tmux probe failed for $sessionName: ${e.message}", e)
            true // fail-open
        }
    }

    /**
     * [probeTmuxSession] by server: runs on the exec transport (falling back to a live
     * tab session), so it works with zero attached shells. Same fail-open contract:
     * anything but an explicit NO reads as alive.
     */
    suspend fun probeTmuxSession(serverId: String, sessionName: String): Boolean = try {
        // interactive (SHORT): it decides launch/attach and what an ended attach means (review C1-1 adv 4), never skipped
        // B2a C5/E5: may ride CRP; a "NO" from there is confirmed on Stage A before launch/attach acts on it
        val out = registry.execRead(
            serverId, hasSessionCmd(sessionName), totalMs = probeBudgetMs(),
            tag = com.clauderemote.session.service.crp.layer.TaggedExec.HAS_SESSION,
            crpNegative = com.clauderemote.session.service.crp.layer.TaggedExec.NEGATIVE_NO,
        )?.trim()
        out == null || !out.endsWith("NO")
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.error(TAG, "Tmux probe failed for $sessionName: ${e.message}", e)
        true // fail-open
    }

    internal companion object {
        /**
         * C1 round 2 (adv 3): bounded and off the channel's pipe (N7-1 pattern). A check cut short (124) prints nothing,
         * which reads as alive (fail-open). Kolo 4 (adv N8): only tmux's own "no such session / no server" (status 1 and
         * [NO_SESSION_RE] on its stderr, kept in the temp file) is NO; any other failure — tmux missing (127), a socket
         * it cannot reach (too long a path, permissions) — prints nothing: fail-open.
         */
        fun hasSessionCmd(sessionName: String): String =
            com.clauderemote.session.ClaudeConfig.TMUX_OUT_FILE + " " +
                boundedTmux("has-session -t '=${sessionName.replace("'", "'\\''")}' </dev/null >/dev/null 2>\"\$CR_F\"", env = "LC_ALL=C ") +
                "; CR_R=\$?; " +
                "if [ \$CR_R -eq 0 ]; then echo YES; elif [ \$CR_R -eq 1 ] && grep -qE \"$NO_SESSION_RE\" \"\$CR_F\"; then echo NO; fi"

        /**
         * C1 round 2 (adv 3, N7-1 pattern): every tmux client bounded and never on the channel's pipe — a stopped tmux
         * server keeps a client's stdout, and with it the channel and sshd's session, until it wakes up. Prints one OK
         * per client refreshed.
         */
        fun refreshCmd(tmuxName: String): String {
            val escaped = tmuxName.replace("'", "'\\''")
            return com.clauderemote.session.ClaudeConfig.TMUX_OUT_FILE + " " +
                boundedTmux("list-clients -t '=$escaped' -F '#{client_name}' </dev/null >\"\$CR_F\" 2>/dev/null") + "; " +
                "while IFS= read -r c; do " + boundedTmux("refresh-client -t \"\$c\" </dev/null >/dev/null 2>&1") +
                " && echo OK; done <\"\$CR_F\""
        }

        /** The shell probe behind [probeTranscriptExists]: prints YES or NO (the `probe.transcript` builder, B2a C5). */
        internal fun transcriptProbeCmd(folder: String, rawUuid: String): String {
            val escapedFolder = folder.replace("'", "'\\''")
            // Interpolated into the shell command: keep it to a uuid's charset.
            val uuid = rawUuid.filter { it.isLetterOrDigit() || it == '-' }
            return """
                F='$escapedFolder'
                E="${'$'}{F/#~/${'$'}HOME}"
                case "${'$'}E" in /*) ;; *) E="${'$'}HOME/${'$'}E";; esac
                # UUID is globally unique — a transcript matching it anywhere means
                # it exists, immune to the lossy cwd->dir encoding. Fall back to the
                # corrected encoding (every non-alphanumeric -> '-') for a not-yet-
                # globbable path.
                ENC=${'$'}(echo "${'$'}E" | sed 's|[^a-zA-Z0-9]|-|g')
                if ls "${'$'}HOME/.claude/projects/"*/"$uuid.jsonl" >/dev/null 2>&1 || [ -f "${'$'}HOME/.claude/projects/${'$'}ENC/$uuid.jsonl" ]; then echo YES; else echo NO; fi
            """.trimIndent()
        }

        /**
         * Name of the file under `~/.claude-remote/clients/` holding this device's client tty for [tmuxName]
         * ([singleClientPreamble]); `CloseFactsCommands` reads it to tell the closing device's own client apart.
         */
        fun clientMarkerKey(tmuxName: String, deviceKey: String): String =
            (deviceKey.take(40) + "-" + tmuxName.takeLast(120)).replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    /** [probeTranscriptExists] by server (exec transport, no attached shell needed). Null = could not answer. */
    suspend fun probeTranscriptExists(serverId: String, folder: String, uuid: String): Boolean? = try {
        // B2a C5/E5: may ride CRP; a "NO" from there is confirmed on Stage A first
        val out = registry.execRead(
            serverId, transcriptProbeCmd(folder, uuid), totalMs = 3_000,
            tag = com.clauderemote.session.service.crp.layer.TaggedExec.TRANSCRIPT,
            crpNegative = com.clauderemote.session.service.crp.layer.TaggedExec.NEGATIVE_NO,
        )?.trim()
        when {
            out == null -> null
            out.endsWith("YES") -> true
            out.endsWith("NO") -> false
            else -> null // closed before answering: unknown, not "no"
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.error(TAG, "Transcript probe failed for $uuid in $folder: ${e.message}", e)
        null
    }

    /**
     * Probe whether a Claude Code transcript file exists for the given UUID
     * in the encoded form of [folder]. Used to decide whether `--resume <uuid>`
     * will succeed or whether we need to launch fresh with `--session-id <uuid>`.
     *
     * Encoding: `~` is expanded to `$HOME`, relative folders are anchored at
     * `$HOME`, then every `/` becomes `-` (matches Claude Code's on-disk layout
     * under `~/.claude/projects/`).
     *
     * NULL when the probe could not answer (no session, channel timeout). It
     * used to say false then, and false is not a safe guess: callers launch
     * `--session-id` on it, which Claude refuses for an EXISTING conversation
     * ("Session ID … is already in use") and leaves the pane a dead prompt.
     * That is how an account switch during a flaky link killed a live
     * conversation — the caller's own "probe failed → let the server decide"
     * branch never ran, because this function swallowed the failure. Each
     * caller now chooses what an unknown means for it.
     */
    fun probeTranscriptExists(sshManager: SshManager, folder: String, uuid: String): Boolean? {
        return try {
            val sshSession = sshManager.getSession() ?: return null
            val cmd = transcriptProbeCmd(folder, uuid)
            val ch = sshSession.openChannel("exec") as com.jcraft.jsch.ChannelExec
            ch.setCommand(cmd)
            ch.inputStream = null
            val input = ch.inputStream
            // C1: ChannelOpen (floor, detached open)
            val out = try {
                com.clauderemote.connection.ChannelOpen.connect(ch, 1500, com.clauderemote.connection.ChannelUse("tmux-probe"))
                input.bufferedReader().readText().trim()
            } finally {
                com.clauderemote.connection.ChannelOpen.disconnect(ch)
            }
            when {
                out.endsWith("YES") -> true
                out.endsWith("NO") -> false
                else -> null // closed before answering: unknown, not "no"
            }
        } catch (e: Exception) {
            FileLogger.error(TAG, "Transcript probe failed for $uuid in $folder: ${e.message}", e)
            null
        }
    }

    /**
     * Wait for shell prompt by watching output buffer for prompt chars ($ # > %).
     * Returns as soon as prompt detected or after maxWait ms.
     */
    suspend fun waitForShellPrompt(sessionId: String, maxWait: Long) {
        val start = System.currentTimeMillis()
        val promptChars = setOf('$', '#', '>', '%')
        while (System.currentTimeMillis() - start < maxWait) {
            val lastLine = terminalIO.lastLine(sessionId)
            if (lastLine.isNotEmpty() && lastLine.any { it in promptChars }) return
            kotlinx.coroutines.delay(50)
        }
    }
}
