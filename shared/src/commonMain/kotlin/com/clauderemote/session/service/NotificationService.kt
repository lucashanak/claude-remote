package com.clauderemote.session.service

import com.clauderemote.connection.SshManager
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.ClaudeState
import com.clauderemote.session.InputPromptDetector
import com.clauderemote.session.PromptType
import com.clauderemote.session.TabManager
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.session.transcript.TranscriptStream
import com.clauderemote.session.service.crp.layer.crpStreams
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

// Preserve the exact log tag the moved bodies used while they lived in
// SessionOrchestrator, so device-log lines are byte-identical.
private const val TAG = "SessionOrchestrator"

/**
 * Where the Stop hook appends its completion markers, and where the watcher
 * tails from. Moved off `/tmp/claude-notify`: that lives in a world-writable
 * directory, so on a shared host any local user could read the user's tmux
 * session names out of it — or append forged marker lines and raise
 * notifications on the user's phone. The per-user cache dir with mode 600
 * closes both. Servers still carrying the old `/tmp` hook migrate on the next
 * connect: the install script rewrites any marker entry that differs from the
 * one it wants.
 */
internal const val MARKER_PATH = "~/.cache/claude-remote/notify"
private const val MARKER_DIR = "~/.cache/claude-remote"

/**
 * The pre-migration marker file. Still tailed because claude-local sessions keep
 * the legacy hook that appends here, and sessions started before the move may not
 * have reloaded their settings; see the watcher. Remove both this and that half of
 * the tail only when no config on the box carries the /tmp hook any more.
 */
internal const val LEGACY_MARKER_PATH = "/tmp/claude-notify"

/** Rotate the marker file when it passes this many lines, down to [MARKER_KEEP_LINES]. */
private const val MARKER_MAX_LINES = 1000
private const val MARKER_KEEP_LINES = 200

/**
 * Single-quote a path for the remote shell. A leading `~` must stay OUTSIDE the
 * quotes or the shell hands the literal string to `mkdir`; everything after it
 * is quoted, so a home directory with a space or an apostrophe still works.
 */
private fun shellQuote(path: String): String {
    val (prefix, rest) = if (path.startsWith("~/")) "~/" to path.substring(2) else "" to path
    return prefix + "'" + rest.replace("'", "'\\''") + "'"
}

/** `~/.claude-remote/forget.log`: one line per tombstone any device wrote (see ManifestCommands.tombstone). */
private const val FORGET_LOG_PATH = "~/.claude-remote/forget.log"

/** CAP=1: terminal silence after which a WORKING session without a hook `stop` counts as ready. */
private const val SILENCE_DROP_MS = 10_000L

/** Rotate the events file at most once per 24 h, so concurrent readers are not disturbed every few minutes. */
private const val EVENTS_ROTATE_MIN_INTERVAL_MIN = 1440

/**
 * The shell command of the per-server watcher channel.
 *
 * Without [withHooks] it is the legacy command, character for character. With it,
 * the same channel also follows the hook events file and the forget log, and
 * rotates the events file (> [MARKER_MAX_LINES] lines, keep [MARKER_KEEP_LINES],
 * at most once per 24 h, BEFORE `tail` starts so it never sees a truncation).
 * `tail -n 25` is per file, so the Stop replay is never starved by the others.
 *
 * Jarvis' alerts (F3) ride the same tail, never a channel of their own. The app only reads that file: jarvis-d is its
 * only writer and its only rotator, and `-F` follows the rename. A box without Jarvis just has no such file.
 *
 * BOTH marker paths are tailed: the old /tmp file is still appended to by
 * claude-local sessions (their own settings carry the legacy hook) and by sessions
 * that have not reloaded settings since the move. `-q` suppresses the
 * "==> file <==" headers, `-F` retries a path that does not exist yet, and a
 * marker that lands in both files is dropped by epoch identity. The old file is
 * deliberately NOT deleted or truncated: other processes still append to it.
 */
internal fun buildNotifyWatcherCommand(withHooks: Boolean): String {
    val marker = shellQuote(MARKER_PATH)
    val head = "echo claude-remote-clock \$(date +%s); " +
        "mkdir -p ${shellQuote(MARKER_DIR)} && touch $marker && chmod 600 $marker; " +
        "if [ \"\$(wc -l < $marker)\" -gt $MARKER_MAX_LINES ]; then " +
        "tail -n $MARKER_KEEP_LINES $marker > $marker.rot && mv $marker.rot $marker && " +
        "chmod 600 $marker; fi; "
    if (!withHooks) return head + "tail -q -n 25 -F $marker ${shellQuote(LEGACY_MARKER_PATH)}"
    val ev = shellQuote(HookCommands.EVENTS_PATH)
    return head +
        "touch $ev && chmod 600 $ev; " +
        "if [ -z \"\$(find $ev.rotated -mmin -$EVENTS_ROTATE_MIN_INTERVAL_MIN 2>/dev/null)\" ] && " +
        "[ \"\$(wc -l < $ev)\" -gt $MARKER_MAX_LINES ]; then " +
        "tail -n $MARKER_KEEP_LINES $ev > $ev.rot && mv $ev.rot $ev && chmod 600 $ev && touch $ev.rotated; fi; " +
        "tail -q -n 25 -F $marker ${shellQuote(LEGACY_MARKER_PATH)} $ev ${shellQuote(FORGET_LOG_PATH)} " +
        shellQuote(JARVIS_ALERTS_PATH)
}

/**
 * Body of a Stop-hook notification when no assistant text could be resolved.
 * Taken from the detector's own INPUT_PROMPT hint so the two phrasings — and
 * the language they are in — cannot drift apart.
 */
private val READY_HINT = PromptType.INPUT_PROMPT.displayHint

/**
 * Shell command run via SSH exec to ensure `~/.claude/settings.json` on the
 * remote server contains a `Stop` hook that appends to [MARKER_PATH].
 * Uses `python3` for safe JSON merge (preserves all existing content).
 * Idempotent — checks for our marker string before adding.
 *
 * Three things this script must survive, because it runs on EVERY
 * connectSsh (so several tabs on one server race it) against a file Claude
 * Code itself writes:
 *  - a `Stop` value that is not a list (a dict, or a string): iterating it
 *    yielded its keys/characters and the rewrite replaced the user's config
 *    with that garbage. We now refuse to touch a shape we do not understand
 *    and report HOOK_FAILED — screen-scrape detection covers the session,
 *    and the user's configuration survives.
 *  - an unparseable settings.json: reported as HOOK_FAILED instead of a
 *    traceback, and never rewritten from a half-read state.
 *  - a torn write: the new content goes to a temp file in the same
 *    directory and is `os.replace`d in (atomic on POSIX), with an
 *    `flock` spanning the read AND the write so concurrent copies of this
 *    script serialize instead of losing each other's edits.
 */
internal val LEGACY_STOP_HOOK_COMMAND: String = """
        python3 -c "
import json, os, fcntl, shlex, tempfile
p = os.path.expanduser('~/.claude/settings.json')
os.makedirs(os.path.dirname(p), exist_ok=True)
lock = open(p + '.claude-remote.lock', 'a+')
fcntl.flock(lock, fcntl.LOCK_EX)
try:
    d = {}
    if os.path.exists(p):
        try:
            with open(p) as f: d = json.load(f)
        except Exception:
            print('HOOK_FAILED')
            raise SystemExit(0)
    if not isinstance(d, dict): d = {}
    hooks = d.get('hooks')
    if not isinstance(hooks, dict):
        hooks = {}
        d['hooks'] = hooks
    stop = hooks.get('Stop')
    if stop is None: stop = []
    if not isinstance(stop, list):
        # A shape this script does not understand. Rewriting it would silently
        # destroy whatever the user (or a future Claude Code format) put there,
        # so bail and let screen-scrape detection cover the session instead.
        print('HOOK_FAILED')
        raise SystemExit(0)
    marker = 'claude-remote-notify'
    out = os.path.expanduser('$MARKER_PATH')
    q = shlex.quote(out)
    qd = shlex.quote(os.path.dirname(out))
    cmd = \"mkdir -p %s && touch %s && chmod 600 %s && echo claude-remote-notify \$(tmux -u display-message -p '#S' 2>/dev/null || echo unknown) \$(date +%%s) >> %s\" % (qd, q, q, q)
    want = {'matcher': '', 'hooks': [{'type': 'command', 'command': cmd}]}
    def has_marker(e):
        if not isinstance(e, dict): return False
        if marker in str(e.get('command', '')): return True
        for h in e.get('hooks') or []:
            if isinstance(h, dict) and marker in str(h.get('command', '')): return True
        return False
    canonical_ok = any(e == want for e in stop if isinstance(e, dict))
    stale = [e for e in stop if has_marker(e) and e != want]
    if canonical_ok and not stale:
        print('HOOK_EXISTS')
    else:
        hooks['Stop'] = [e for e in stop if not has_marker(e)] + [want]
        mode = (os.stat(p).st_mode & 0o777) if os.path.exists(p) else 0o600
        fd, tmp = tempfile.mkstemp(dir=os.path.dirname(p), prefix='.claude-remote-settings-')
        with os.fdopen(fd, 'w') as f: json.dump(d, f, indent=2)
        os.chmod(tmp, mode)
        os.replace(tmp, p)
        print('HOOK_FIXED')
finally:
    fcntl.flock(lock, fcntl.LOCK_UN)
    lock.close()
" 2>&1 || echo 'HOOK_FAILED'
""".trimIndent()

/**
 * Input-prompt detection, "Claude needs input" notifications, the SHARED
 * per-server Stop-hook watcher and the `/login` OAuth flow surface (the offline
 * input queue was removed in kolo 5 of batch C). Extracted verbatim from SessionOrchestrator:
 * the state, timing, ordering, LOCKING and atomic map operations are unchanged
 * — a pure move so the public API and runtime behavior stay identical.
 *
 * [promptDetector] is exposed as-is so the orchestrator keeps calling
 * `notificationService.promptDetector.X` for its many passthrough sites
 * (onOutput, onUserInput, suppressFor, markInteracted, parseClaudeWorking,
 * onClaudeWorking, parseContextPercent, parseUsage) — exposing the same
 * instance keeps those calls byte-identical.
 */
internal class NotificationService(
    private val scope: CoroutineScope,
    private val registry: ConnectionRegistry,
    private val tabManager: TabManager,
    private val isBackground: () -> Boolean,
    // Bridge to statusService.updateActivity — the promptDetector callbacks call it.
    private val updateActivity: (String, SessionActivity) -> Unit,
    // Bridge to transcriptService.lastAssistantEntry — the notify watcher reads it.
    private val lastAssistantEntry: (String) -> TranscriptEntry.AssistantText?,
    // Bridge to transcriptService.entries — the Stop path needs the whole entry
    // list, not just the last assistant message, to tell "answers THIS turn"
    // from "was already in the backlog" (see StopBodySelector).
    private val entriesOf: (String) -> List<TranscriptEntry>,
    // Bridge to transcriptService.streamOrNull — the notify watcher polls it.
    private val streamOrNull: (String) -> TranscriptStream?,
    // Bridge to the facade's public `var onClaudeNeedsInput`. The last argument names the prompt
    // the alert is for, so a reply from the notification or the watch can be checked against it.
    private val onNeedsInput: (String, NotifyKind, String, Boolean, String?, PromptFingerprint?) -> Unit,
    // The session's current activity: a live v2 `stop` may only LEAVE an approval, never overwrite
    // the ready state the legacy Stop marker (which lands first) has already set.
    private val activityOf: (String) -> SessionActivity? = { null },
    // statusService.promptTokens: the newest prompt of each session (ReplyGuard).
    private val promptTokens: PromptTokens = PromptTokens(),
    // The hook reducer saw a pending perm/ask answered (the pane's next work/askdone/stop/end).
    private val onApprovalAnswered: (String) -> Unit = {},
    // Every applied hook event of a session: `end` (Claude exited, the pane is back at its shell)
    // with when it fired (device clock), any other event with null (Claude runs again).
    private val onClaudeEnded: (sessionId: String, endedAtMs: Long?) -> Unit = { _, _ -> },
    /** Jarvis' alerts and heartbeat lease, fed from the same tail (F3). */
    internal val jarvis: JarvisAlertHub = JarvisAlertHub(),
    /** [isBackground] as a flow: a backgrounded watcher retry without a connection is cut short by the return to front. */
    private val backgroundSignal: kotlinx.coroutines.flow.StateFlow<Boolean> = com.clauderemote.session.AppBackground.background,
    /** The device's wall clock as the watcher loop measures the server's skew with it; a test moves it (B2b K2). */
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    /** The CRP layer's streams side (B2b K4, dodatek B2bc-1 §2.6); null = no CRP streams: Stage A only. A test gives a fake. */
    private val streams: () -> com.clauderemote.session.service.crp.layer.CrpStreamHost? = { registry.crpStreams() },
) {
    // Prompt detection for notifications — quiescence-based, reads rendered screen state.
    internal val promptDetector = InputPromptDetector().apply {
        onDetection = { det ->
            val isActive = tabManager.activeTabId.value == det.sessionId
            // Key on the detection COUNTER, not on the last assistant message:
            // consecutive tool permissions inside one turn share the same last
            // message, so the old key made every prompt after the first look
            // like a duplicate and the user was never told.
            fireNeedsInput(
                det.sessionId, NotifyKind.ofPrompt(det.type), det.type.displayHint, isActive,
                eventKey = NotifyKeys.detection(det.type, det.seq),
            )
            // Bridge prompt types that require explicit user approval to the
            // APPROVAL_NEEDED activity so the y/n buttons visually emphasize.
            // The onStateChange callback will overwrite this on the next state
            // change (e.g. WORKING), so it self-clears automatically.
            if (det.type == PromptType.APPROVAL_NEEDED || det.type == PromptType.PERMISSION_PROMPT) {
                updateActivity(det.sessionId, SessionActivity.APPROVAL_NEEDED)
            }
        }
        onStateChange = { sessionId, state ->
            when (state) {
                ClaudeState.WORKING -> updateActivity(sessionId, SessionActivity.WORKING)
                ClaudeState.IDLE -> updateActivity(sessionId, SessionActivity.WAITING_FOR_INPUT)
                ClaudeState.APPROVAL -> updateActivity(sessionId, SessionActivity.APPROVAL_NEEDED)
                ClaudeState.UNKNOWN -> {} // keep last known activity
            }
        }
        // A screen that shows no dialog (input box or spinner) ends the hold behind an announced
        // hook approval (PromptDialogDedup): the dialog was answered somewhere. Only a screen that
        // showed the dialog before, or got output after it, can tell (screenShowsNoDialog).
        onScreenSeen = { sid, st ->
            when (st) {
                ClaudeState.APPROVAL -> dialogDedup.dialogSeen(sid)
                ClaudeState.IDLE, ClaudeState.WORKING -> dialogDedup.screenShowsNoDialog(sid, lastOutputAtMs(sid))
                ClaudeState.UNKNOWN -> {}
            }
        }
        // `hookev.off` reported by the bootstrap of the session's server: CAP=0.
        hookCapVeto = { sid -> hooksSwitchedOff(sid) }
        onLoginDetected = { sid, url ->
            // SECURITY: never log the URL — it seams into the pasted auth code.
            _loginFlow.update { cur ->
                val next = if (url != null) com.clauderemote.model.LoginFlowState(sid, url)
                else if (cur?.sessionId == sid) null else cur
                if ((cur == null) != (next == null)) {
                    FileLogger.log(TAG, "login flow ${if (next != null) "detected" else "cleared"} for $sid")
                }
                next
            }
        }
        onLoginExpiryWarning = { sid, warning ->
            _loginExpiryWarnings.update { cur ->
                if (warning == null) cur - sid else cur + (sid to warning)
            }
        }
    }

    /**
     * Every finished turn with the body its notification got (F5a: Jarvis' conversation mode reads his answer from
     * here, so it is the very text the Stop notification would show — [StopBodySelector], one place). Emitted after
     * the dispatch, whether or not an alert was raised (a foreground tab raises none). Replays and primed baselines
     * never get here. Not replayed to a late collector: a turn that ended before someone listened is not his answer.
     */
    private val _stopAnswers = kotlinx.coroutines.flow.MutableSharedFlow<StopAnswer>(
        extraBufferCapacity = 16, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val stopAnswers: kotlinx.coroutines.flow.SharedFlow<StopAnswer> = _stopAnswers

    // Sessions whose idle/working state is driven by the Claude Code Stop hook
    // (authoritative: flips to WAITING the instant Claude finishes, regardless
    // of which screen the user is on). The UI uses this to know it can trust
    // `activity` outright instead of falling back to a stale-WORKING timer.
    private val _hookActiveSessions = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    val hookActiveSessions: kotlinx.coroutines.flow.StateFlow<Set<String>> = _hookActiveSessions

    fun setHookActive(sessionId: String, active: Boolean) {
        if (active) promptDetector.markHookActive(sessionId)
        else promptDetector.markHookInactive(sessionId)
        _hookActiveSessions.update { if (active) it + sessionId else it - sessionId }
    }


    private val dialogDedup = PromptDialogDedup()

    /** Device clock of the notify gates and the hook reducer; a test moves it. */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    /**
     * CAP=1 (see [InputPromptDetector.markHookEvents]): how long the terminal of a WORKING session
     * may stay silent before the dot drops to ready. An interrupt (Escape) emits no hook event at all,
     * and with the statusline out nothing else would end WORKING until the next `stop`; while Claude
     * works its spinner and elapsed-time counter repaint continuously, so a quiet terminal means it
     * stopped. Checked every [silenceTickMs]; with the app in the background at the silence deadline, at most
     * [silenceBgTickMs] apart.
     */
    internal var silenceDropMs = SILENCE_DROP_MS
    internal var silenceTickMs = 1_000L

    /**
     * The longest wait between two silence checks while the app is in the background. There the watch sleeps until
     * the moment the silence would reach [silenceDropMs] instead of waking every [silenceTickMs], so the drop comes
     * as on time as in the foreground. An outage that falls entirely between two checks is not missed for that: a
     * reconnect replaces the session's transport ([outputLink]), and a check that finds another one counts the
     * silence from then on, however long the checks are apart.
     */
    internal var silenceBgTickMs = 5_000L

    /**
     * The objects that carry the session's output now: every reconnect puts a NEW manager (and the shell a new jsch
     * session) into the registry, so a change of any of them between two silence checks means the link was down and
     * back meanwhile, even when both checks found it connected. Compared by identity.
     */
    internal var outputLink: (String) -> List<Any?> = { sid ->
        val ssh = registry.ssh(sid)
        listOf(registry.et(sid), registry.mosh(sid), ssh, ssh?.getSession()) + listOfNotNull(registry.crdTabs?.genOf(sid))
    }

    /** Whether output of the session can reach this device at all: silence on a dead transport says nothing. */
    internal var outputLive: (String) -> Boolean = { sid ->
        // an ET carrier is no terminal but counts here, as it always did
        // a crd tab off the display is live but gets no output
        if (registry.crdTabs?.holds(sid) == true) registry.crdTabs?.flowing(sid) == true
        else registry.terminal(sid) != null || registry.ssh(sid)?.isConnected == true
    }

    internal companion object {
        private val UNSET = Any()
        /** CAP=1 ends when the legacy Stop hook fires and no v2 event of the session arrived for this long. */
        const val CAP_STALE_MS = 2L * 60 * 1000
        /** Only an applied event at most this old sets CAP=1: not the hour-old backlog of a watcher's replay. */
        const val CAP_FRESH_MAX_AGE_MS = HookEventReducer.FIRST_SIGHTING_MAX_AGE_MS
        /** KBH-7: the longest a replayed perm/ask waits for the end of CRP's replay (the hand-over's own cap). */
        const val REPLAY_HOLD_MAX_MS = 30_000L
    }

    /** Longest wait between two silence ticks while no transport of the session is connected (backoff). */
    internal var silenceDeadTickMaxMs = 30_000L

    /** How long a legacy Stop marker waits for the v2 `stop` (another file of the same tail) before CAP=1 is judged. */
    internal var capStopGraceMs = 5_000L

    /** The bootstrap of [serverId] found `~/.claude-remote/hookev.off`: the hooks emit nothing. */
    internal var hookOffSwitch: (String) -> Boolean = { serverId -> HookInstallControl.shared.status.value[serverId]?.offSwitch == true }

    /** Test seam: the tail of [serverId] connected or lost (the rig has no exec channel). */
    internal fun setWatcherLiveForTest(serverId: String, live: Boolean) {
        if (serverNotifyWatchers[serverId] != null) evServer(serverId).live = live
    }

    private fun hooksSwitchedOff(sessionId: String): Boolean {
        for (w in serverNotifyWatchers.values) {
            if (w.tmuxToSession.containsValue(sessionId)) return hookOffSwitch(w.serverId)
        }
        return false
    }

    /** A key sent from this app answered the dialog on screen (a digit, `y`, Escape): it is gone. */
    fun noteDialogAnswered(sessionId: String) = dialogDedup.dialogGone(sessionId)

    /**
     * A live legacy Stop marker of [sessionId]: the Stop hook runs. When no v2 event of the session
     * arrived for [CAP_STALE_MS] (the v2 `stop` of this same turn included, after [capStopGraceMs]),
     * the v2 hooks are silent (hookev.off the bootstrap has not seen yet, settings rewritten): CAP=0.
     * Checked only at a turn end, where an event is due: an idle session sends none for hours.
     */
    internal fun noteLegacyStop(sessionId: String) {
        if (!promptDetector.hasHookEvents(sessionId)) return
        scope.launch {
            kotlinx.coroutines.delay(capStopGraceMs)
            val at = promptDetector.hookEventAtMs(sessionId) ?: return@launch
            val silentMs = System.currentTimeMillis() - at
            if (silentMs > CAP_STALE_MS) {
                FileLogger.log(TAG, "Stop hook of $sessionId without any v2 hook event for ${silentMs}ms: CAP=0")
                promptDetector.clearHookEvents(sessionId)
            }
        }
    }

    private val silenceWatches = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val silenceArmedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * A CAP=1 session was just set WORKING (a prompt submitted from this app, a hook `work` /
     * `askdone`): (re)start its silence watch. No-op for a session without hook events, whose
     * statusline still drives the state (and the UI's 45 s stale-WORKING decay stays its only one).
     */
    fun armSilenceWatch(sessionId: String) {
        if (!promptDetector.hasHookEvents(sessionId)) return
        silenceArmedAt[sessionId] = System.currentTimeMillis()
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { runSilenceWatch(sessionId) }
        silenceWatches.put(sessionId, job)?.cancel()
        job.start()
    }

    private suspend fun runSilenceWatch(sessionId: String) {
        val self = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
        var tick = silenceTickMs
        var lastTickAt = System.currentTimeMillis()
        // Since when output can reach this device without a break: silence before it says nothing.
        var liveFrom: Long? = lastTickAt
        var link = outputLink(sessionId)
        try {
            while (true) {
                kotlinx.coroutines.delay(tick)
                if (!promptDetector.hasHookEvents(sessionId)) return
                if (activityOf(sessionId) != SessionActivity.WORKING) return
                val live = outputLive(sessionId)
                val now = System.currentTimeMillis()
                // A tick far later than asked: the process was frozen (Doze) and the transport may only say connected.
                val woke = now - lastTickAt > tick + maxOf(silenceTickMs, silenceDropMs / 2)
                lastTickAt = now
                if (!live) {
                    // Nothing can arrive: no silence is measured, and the watch backs off instead of waking every tick.
                    liveFrom = null
                    tick = minOf(tick * 2, maxOf(silenceTickMs, silenceDeadTickMaxMs))
                    continue
                }
                tick = silenceTickMs
                // A reconnect since the last check (the transport was replaced, whether or not a check saw it down).
                val linkNow = outputLink(sessionId)
                val relinked = linkNow.size != link.size || linkNow.indices.any { linkNow[it] !== link[it] }
                link = linkNow
                // Back after a reconnect or a freeze: the re-attach repaint has not arrived yet.
                val from = if (liveFrom == null || woke || relinked) now.also { liveFrom = it } else liveFrom!!
                val quietFrom = maxOf(promptDetector.lastOutputAtMs(sessionId) ?: 0L, silenceArmedAt[sessionId] ?: 0L, from)
                val quietMs = now - quietFrom
                if (quietMs >= silenceDropMs) {
                    FileLogger.log(TAG, "No terminal output from $sessionId for ${quietMs}ms while WORKING and no hook stop: ready")
                    updateActivity(sessionId, SessionActivity.WAITING_FOR_INPUT)
                    return
                }
                // Backgrounded: the next check at the silence deadline (output meanwhile only moves it later), not
                // every second while nobody looks at the dot.
                if (isBackground()) tick = (silenceDropMs - quietMs).coerceIn(silenceTickMs, maxOf(silenceTickMs, silenceBgTickMs))
            }
        } finally {
            if (self != null) silenceWatches.remove(sessionId, self)
        }
    }

    /**
     * The reducer's pending hook approval of [sessionId] (server-clock start), whichever server watches
     * it, and whether that server's hooks are live: its tail connected and no `hookev.off` reported.
     */
    private fun hookApprovalOf(sessionId: String): Pair<Long?, Boolean> {
        for (w in serverNotifyWatchers.values) {
            for ((tmux, sid) in w.tmuxToSession) {
                if (sid == sessionId) {
                    w.reducer.approvalSince(tmux)?.let { return it to (evServers[w.serverId]?.live == true && !hookOffSwitch(w.serverId)) }
                }
            }
        }
        return null to false
    }

    private fun dialogSource(eventKey: String?): PromptDialogDedup.Source? = when {
        NotifyKeys.isHook(eventKey) -> PromptDialogDedup.Source.HOOK
        NotifyKeys.isDetection(eventKey) -> PromptDialogDedup.Source.SCREEN
        else -> null
    }

    /** Dispatch [onNeedsInput] no more than once per [notifyDebounceMs] per
     *  session — protects against rapid duplicate fires from the Stop-hook stream
     *  and from the screen-state fallback firing on transient quiescence. */
    private fun fireNeedsInput(
        sessionId: String,
        // What the event asks of the user, from the source that knows it — the
        // platform policy alerts on a completion only when the user asked for it.
        kind: NotifyKind,
        hint: String,
        isActive: Boolean,
        // Precise identity of the triggering event when the caller has one —
        // the Stop-hook path passes "stop#<tmux>#<epoch>" so one completion
        // maps to exactly one key regardless of transcript freshness.
        eventKey: String? = null,
        // Raw assistant text (markdown) for the just-finished turn, resolved by
        // the Stop path after its atomic epoch claim wins; null for the other
        // callers, in which case the platform falls back to the generic hint.
        body: String? = null,
    ) {
        val now = clock()
        // Dedup by the explicit event key when given, else by (hint + last
        // assistant message). On reconnect the tmux buffer is replayed and the
        // screen looks idle/approval again, and a flapping
        // OMC statusline (WORKING→idle→WORKING around a prompt) re-raises the
        // SAME alert — both re-fired a notification for an event the user already
        // saw. Keying on the hint TOO lets a genuine APPROVAL after an
        // INPUT_PROMPT on the same message still get through, while the same
        // (hint, message) repeat is suppressed. Previously only INPUT_PROMPT was
        // deduped, so APPROVAL/PERMISSION spammed on every flap.
        // The check-and-update runs under a lock so non-epoch callers (APPROVAL
        // etc.) can't race two coroutines through the same dedup slot; the
        // platform callback is invoked OUTSIDE the lock (never hold a lock
        // across a platform callback).
        val key = eventKey ?: lastAssistantEntry(sessionId)?.id?.let { "$hint#$it" }
        val prompt = NotifyKeys.prompt(eventKey)
        val source = dialogSource(eventKey)
        // Outside lastNotifiedKey's monitor: the reducer has its own lock and never takes this one.
        val (pendingHookApproval, hooksLive) = if (source != null) hookApprovalOf(sessionId) else (null to false)
        val proceed = synchronized(lastNotifiedKey) {
            if (key != null && lastNotifiedKey[sessionId] == key) {
                FileLogger.log(TAG, "Suppressed needs-input for $sessionId (same event)")
                false
            } else if (source != null && !dialogDedup.allow(sessionId, source, now, pendingHookApproval, hooksLive)) {
                // The same dialog was already announced by the other source (hook event vs screen).
                // Its key names that dialog too, so a reply to either alert stays answerable.
                prompt?.let { promptTokens.sameDialog(sessionId, it.key) }
                if (source == PromptDialogDedup.Source.SCREEN && dialogDedup.isHeldByHook(sessionId, pendingHookApproval, now, hooksLive)) {
                    FileLogger.log(TAG, "Suppressed needs-input for $sessionId (the hook approval since $pendingHookApproval it announced is still pending)")
                } else {
                    FileLogger.log(TAG, "Suppressed needs-input for $sessionId (the same dialog was just announced by the other source)")
                }
                false
            } else {
                // The debounce collapses repeats of one event, and a screen
                // -detected PROMPT is never that: answering permission prompt #1
                // and being asked for #2 two seconds later is two things the
                // user must act on, and the window swallowed the second one.
                // Stop markers stay debounced — several fire inside one turn
                // (model handoff, tool retries) and the user experiences them as
                // a single completion. See NotifyKeys.isDebounceExempt.
                // Past both "same prompt" gates: this is the session's newest prompt even when the
                // debounce swallows its alert, so a reply to the previous one no longer matches it.
                prompt?.let { promptTokens.note(sessionId, it, now) }
                val last = lastNeedsInputAt[sessionId] ?: 0L
                if (!NotifyKeys.isDebounceExempt(eventKey) && now - last < notifyDebounceMs) {
                    FileLogger.log(TAG, "Suppressed needs-input for $sessionId (debounce)")
                    false
                } else {
                    lastNeedsInputAt[sessionId] = now
                    if (key != null) lastNotifiedKey[sessionId] = key
                    true
                }
            }
        }
        if (!proceed) return
        onNeedsInput(sessionId, kind, hint, isActive, body, prompt)
    }

    /**
     * SHARED per-server Stop-hook watcher. All sessions on a server tail the
     * SAME marker file, so one watcher per server replaces N identical
     * long-lived tail -f channels (20 fewer at 21 sessions) and dispatches each
     * marker to its owning session by the exact tmux-name token in the line.
     */
    private class ServerNotifyWatcher(val serverId: String) {
        /** tmux session name → app session id, updated on attach/detach. */
        val tmuxToSession = java.util.concurrent.ConcurrentHashMap<String, String>()
        var job: kotlinx.coroutines.Job? = null
        /**
         * The live `tail -f` exec channel. Held here because coroutine
         * cancellation cannot interrupt a blocking stream read: after
         * `job.cancel()` the watcher stays parked inside `readLine()` until the
         * server happens to emit another line — which, for a server whose
         * sessions are all closed, may be never. Disconnecting the channel
         * closes the piped stream, so the read returns and the `finally` runs.
         */
        @Volatile var channel: com.jcraft.jsch.ChannelExec? = null
        /** Hook-event state of this server (dedup LRU, per-session order, pending approvals). */
        val reducer = HookEventReducer()
        /** Replay guard for forget.log lines. */
        val forgets = ForgetTracker()
    }
    private val serverNotifyWatchers = java.util.concurrent.ConcurrentHashMap<String, ServerNotifyWatcher>()

    /**
     * One server's event roads (B2b K2; dodatek B2bc-2 V6, RABA-4): which road owns the live state (the hook-active flags,
     * Jarvis' "tail connected"), whether that state is live, whether Jarvis was told so, the Stage A attempt counter and the
     * one serialized sink. Per SERVER, not per watcher object: it outlives the last unregistration and the next watcher, so a
     * road that owns the state keeps it, a new tab of the server gets its lines, and attempts keep growing (K10).
     * [owner], [live] and [jarvisUp] change only in the sink's transitions, under THIS object's monitor (lock order: sink →
     * this → the watcher's); Jarvis is told after that monitor, in order, through [effects] (V2).
     */
    private class EvServer(val serverId: String) {
        @Volatile var owner: EvPath? = null
        /** True while the owner's road is up (hook-based detection active). */
        @Volatile var live = false
        var jarvisUp = false
        /** The Stage A attempt counter: every channel a loop opens is one attempt of [EvPath.STAGE_A] (R10), per server. */
        val runIds = java.util.concurrent.atomic.AtomicLong()
        val effects = EffectQueue()
        lateinit var sink: WatcherEventSink
        /** B2b K4: the route between Stage A and crd's `SUB ev`; NotificationService only posts to it. */
        lateinit var route: com.clauderemote.session.service.crp.layer.EvRoute
        /** KBH-7: true while CRP replays a resumed backlog — its perm/ask notifications wait for the end of it. */
        val replayHold = kotlinx.coroutines.flow.MutableStateFlow(false)
    }
    private val evServers = java.util.concurrent.ConcurrentHashMap<String, EvServer>()

    private fun evServer(serverId: String): EvServer =
        evServers.computeIfAbsent(serverId) { id ->
            EvServer(id).also {
                it.sink = WatcherEventSink(evOps(it))
                it.route = com.clauderemote.session.service.crp.layer.EvRoute(
                    id, evRouteSide(it), streams, scope, kotlinx.coroutines.Dispatchers.Default,
                    clock = { System.nanoTime() / 1_000_000 }, log = { line -> FileLogger.log(TAG, line); evRouteLogForTest?.invoke(line) },
                    overlapMaxMs = evOverlapMaxMsForTest, statsEveryMs = evStatsEveryMsForTest,
                )
            }
        }

    /** What [com.clauderemote.session.service.crp.layer.EvRoute] may do here: nothing that waits for it or calls it back. */
    private fun evRouteSide(ev: EvServer) = object : com.clauderemote.session.service.crp.layer.EvRouteSide {
        override fun sink(): EventSink = evRouteSinkForTest?.invoke(ev.sink) ?: ev.sink
        override fun setOwner(to: EvPath?) = setEvOwner(ev.serverId, to)
        override fun hasSessions(): Boolean = serverNotifyWatchers[ev.serverId]?.tmuxToSession?.isNotEmpty() == true
        override fun stopStageA() = stopStageA(ev.serverId)
        override fun hooksOn(): Boolean = CommFlags.effectiveFor(ev.serverId).hooks
        override fun repairBootstrap() {
            registry.bootstrap?.let { b ->
                b.invalidate(ev.serverId)
                scope.launch { b.ensure(ev.serverId) }
            }
        }
        override fun hookInactive(sessionId: String) = setHookActive(sessionId, false)
        override fun replayHold(on: Boolean) { ev.replayHold.value = on }
        override fun unknownSrcDropped(): Long = ev.sink.unknownSrcDropped
    }

    /**
     * THE only place a Stage A reader starts (B2b K2, R9; KBH-1/KBK-3), under [ev]'s and [w]'s monitors, and not while CRP
     * owns the live state — a registration, a reconnect of a tab or a second session then starts no second `tail`. The
     * loop itself ends once CRP owns the state ([runServerNotifyWatcher]), so no road starts one around this.
     */
    private fun launchStageA(ev: EvServer, w: ServerNotifyWatcher) {
        if (ev.owner == EvPath.CRP) return
        if (w.job?.isActive != true) {
            w.job = scope.launch { runServerNotifyWatcher(w, coroutineContext[kotlinx.coroutines.Job]!!) }
        }
    }

    /** The sink's view of the service, for one server: dispatch to the server's CURRENT watcher, the live state under [ev]. */
    private fun evOps(ev: EvServer) = object : WatcherOps {
        private fun w() = serverNotifyWatchers[ev.serverId]
        override fun stopMarker(line: String, skewMs: Long?) { w()?.let { dispatchStopMarker(it, line, skewMs) } }
        override fun hookEvent(line: String, skewMs: Long, errMs: Long, path: EvPath) {
            w()?.let { dispatchHookEvent(it, line, skewMs, errMs, hold = if (path == EvPath.CRP && ev.replayHold.value) ev.replayHold else null) }
        }
        override fun forgetLine(line: String, skewMs: Long) { w()?.let { dispatchForgetLine(it, line, skewMs) } }
        override fun jarvisLine(line: String, skewMs: Long) {
            // No clock line yet means no skew to judge an age by: the clock probe is echoed
            // before tail starts, so this only guards a malformed probe.
            if (!jarvis.onLine(ev.serverId, line, skewMs)) {
                FileLogger.log(TAG, "Jarvis alert line not understood: ${line.take(120)}")
            } else {
                jarvis.ensureTicker(scope, isBackground)
            }
        }

        override fun applyOwner(owner: EvPath?, live: Boolean, jarvisUp: Boolean) = synchronized(ev) {
            beforeOwnerSwitch?.invoke()
            ev.owner = owner
            if (ev.live != live) {
                ev.live = live
                // Under the monitor a registration takes, so a session registering right now can't slip between `live`
                // and the fan-out and miss both.
                beforeFanOut?.invoke()
                w()?.let { w -> synchronized(w) { w.tmuxToSession.values.forEach { setHookActive(it, live) } } }
            }
            // Jarvis by STATE (RKBA-2, RABA-3): told only when what it holds differs from what the new owner says.
            if (ev.jarvisUp != jarvisUp) {
                ev.jarvisUp = jarvisUp
                val id = ev.serverId
                ev.effects.post(if (jarvisUp) { { jarvis.connected(id) } } else { { jarvis.disconnected(id) } })
            }
        }

        override fun runEffects() = ev.effects.drain()
    }

    /** Test seam (B2b K2): between `live` changing and the fan-out, inside the monitor. */
    @Volatile internal var beforeFanOut: (() -> Unit)? = null

    /** Test seam (B2b K2): inside the monitor of an owner transition, before the owner changes. */
    @Volatile internal var beforeOwnerSwitch: (() -> Unit)? = null

    /** Test seam (RABAb-5, BAc6): a Stage A loop decided to end because CRP owns the state, before its job completes. */
    @Volatile internal var afterStageAEndDecided: (() -> Unit)? = null

    /** Test seam (B2b K5 rig, EV-1): what EvRoute gets as the sink (a recording decorator of [it]); null = the sink itself. */
    @Volatile internal var evRouteSinkForTest: ((EventSink) -> EventSink)? = null

    /** Test seam (EV-1): every line an EvRoute logs (`ev stats`, `ev handover-timeout`), besides the FileLogger. */
    @Volatile internal var evRouteLogForTest: ((String) -> Unit)? = null

    /** Test seam (EV-1): the `ev stats` period of the routes created after it was set. */
    @Volatile internal var evStatsEveryMsForTest: Long = com.clauderemote.session.service.crp.layer.EvRoute.STATS_EVERY_MS

    /** Test seam (EV-1): the hand-over cap of the routes created after it was set. */
    @Volatile internal var evOverlapMaxMsForTest: Long = com.clauderemote.session.service.crp.layer.EvRoute.OVERLAP_MAX_MS

    /** Test seam (EV-2): every owner transition of a server, after the sink applied it. */
    @Volatile internal var afterEvOwnerForTest: ((serverId: String, to: EvPath?) -> Unit)? = null

    /**
     * RABAb-5 (BAc6): whether a Stage A loop ends because CRP owns the state, decided under the monitors [launchStageA]
     * takes, and the loop's [job] let go there: a hand-back racing with the end either finds the loop going on (the owner is
     * no longer CRP) or no job at all (so it starts a fresh one), never a job that is about to end.
     */
    private fun endsUnderCrp(ev: EvServer, w: ServerNotifyWatcher, job: kotlinx.coroutines.Job): Boolean {
        val ends = synchronized(ev) {
            synchronized(w) {
                if (ev.owner != EvPath.CRP) false
                else { if (w.job === job) w.job = null; true }
            }
        }
        if (ends) afterStageAEndDecided?.invoke()
        return ends
    }

    /** Test seam (RTBA-9): the channel [serverId]'s watcher has published, null = none. */
    internal fun watcherChannelForTest(serverId: String): Any? = serverNotifyWatchers[serverId]?.channel

    /** Test seam (B2b K2, KBH-1): the Stage A job [serverId]'s watcher holds, null = none ever launched. */
    internal fun watcherJobForTest(serverId: String): Any? = serverNotifyWatchers[serverId]?.job

    /** The road that owns [serverId]'s live state, null = none. */
    internal fun evOwner(serverId: String): EvPath? = evServers[serverId]?.owner

    /**
     * The one sink of [serverId]'s lines, per server (null = no session of it ever registered). A road takes it at EVERY
     * call, never keeps it: it is the same object for the server's life in this service, but only this says so.
     */
    internal fun evSink(serverId: String): EventSink? = evServers[serverId]?.sink

    /**
     * Hands the live state to [to] (B2b K2; K4's hand-over), the whole transition (dodatek B2bc-2 V6): owner, live, the
     * hook-active fan-out and Jarvis by the new owner's state, effects after the monitor. A state handed to Stage A (or to
     * nobody) starts the Stage A reader when sessions are registered and none runs.
     */
    internal fun setEvOwner(serverId: String, to: EvPath?) {
        val ev = evServers[serverId] ?: return
        ev.sink.setOwner(to)
        afterEvOwnerForTest?.invoke(serverId, to)
        if (to == EvPath.CRP) return
        val w = serverNotifyWatchers[serverId] ?: return
        synchronized(ev) {
            synchronized(w) {
                if (serverNotifyWatchers[serverId] === w && w.tmuxToSession.isNotEmpty()) launchStageA(ev, w)
            }
        }
    }

    /**
     * Ends the Stage A reader without touching the registrations: the job is cancelled and the channel closes OFF the caller
     * (`ChannelOpen.disconnect` on IO, never under a monitor — RTBA-3). The live state is left alone only while another road
     * (CRP) owns it — K4 calls this after the hand-over; when Stage A still owns it, the end of its road gives it up.
     */
    internal fun stopStageA(serverId: String) {
        val w = serverNotifyWatchers[serverId] ?: return
        val c = synchronized(w) {
            w.job?.cancel()
            w.channel
        } ?: return
        scope.launch(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
            try { com.clauderemote.connection.ChannelOpen.disconnect(c) } catch (_: Exception) {}
        }
    }

    /**
     * Where hook events that reach beyond this service go (latch re-arm on `work`,
     * UUID re-check on `start`, closed-elsewhere check from forget.log). Defaults to
     * a no-op; the orchestrator wiring replaces it.
     */
    @Volatile internal var hookSink: HookEventSink = HookEventSink.NoOp

    /** "This device just closed that session" (forget.log lines we wrote ourselves must not trigger a check). */
    @Volatile internal var closures: PersistenceClosures = PersistenceClosures.None

    /**
     * Server-clock start (epoch ms) of the hook-reported approval pending for
     * [tmuxName] on [serverId], or null. For "asking since 12 min" in the UI and
     * for the policy that a hook approval younger than 10 min survives a tab switch.
     */
    internal fun hookApprovalSince(serverId: String, tmuxName: String): Long? =
        serverNotifyWatchers[serverId]?.reducer?.approvalSince(tmuxName)

    /** Pause between a `perm` / `ask` event and its notification, so an answer that follows in the same replay cancels it. */
    private val hookSettleMs = 250L

    /** A forget.log line of a session this device did not just close; one retry follows the first check. */
    private val forgetRetryMs = 5_000L
    private val forgetCheckDelayMs = 3_000L
    private val closedLocallyWindowMs = 60_000L

    /** Per-session timestamp of the last "needs input" dispatch, used to debounce
     *  the Stop-hook fire stream — claude can emit several markers in quick
     *  succession (model handoff, tool retries) and we don't want to vibrate
     *  the phone for each one. */
    private val lastNeedsInputAt = mutableMapOf<String, Long>()
    /** Last "(hint)#(assistant-message-id)" we fired a notification for, per
     *  session — dedups reconnect replays / statusline flaps re-notifying an
     *  already-seen event (per prompt type). */
    private val lastNotifiedKey = mutableMapOf<String, String>()
    // Highest Stop-hook marker epoch (seconds) SEEN and NOTIFIED per session.
    // A completion is identified by its epoch, so a marker we have already seen
    // is a replay (tail -n 25 on every reconnect, watcher restart every ~30-45
    // min) and one we have not is a real completion — however old it looks.
    private val notifyEpochs = NotifyEpochTracker()
    // Assistant-message id sent in the last notification per session, so we never
    // resend the previous round's message as a "new" completion body.
    private val lastNotifiedAssistantId = java.util.concurrent.ConcurrentHashMap<String, String>()
    // Tail of each session's marker lane: the Job of the most recently dispatched
    // handler. Each new handler joins it before running, which is what actually
    // makes the lane ORDERED. A Mutex here would only give mutual exclusion:
    // `scope` is Dispatchers.IO, so two launched bodies can reach lock() in
    // either order, and the ordering the watch depends on (alert resolved before
    // the activity flip) would not hold. Chaining is done synchronously on the
    // tail reader, which reads markers in file order, so the chain is FIFO.
    private val sessionNotifyChain = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
    private val sessionNotifyChainLock = Any()
    /** The per-session debounce of needs-input alerts; a test seam (the K5 acceptance counts every Stop marker's alert, RK2b-7). */
    @Volatile internal var notifyDebounceMs = 5_000L
    /**
     * How long to wait for the transcript to produce this turn's answer before
     * sending the generic hint instead.
     */
    private val bodyPollMs = 3_000L
    /**
     * Absurdity bound on a Stop marker's skew-corrected age. This is NOT the old
     * two-minute stale filter: that dropped exactly the completion the user was
     * waiting for, because a phone whose socket froze reads a real marker
     * minutes late and "old" cannot be told from "replayed". Identity does that
     * now (see [NotifyEpochTracker]); this only rejects a marker file whose
     * epochs are nonsense — a day-old line still gets the activity flip, just
     * not a buzz.
     */
    private val notifyAbsurdAgeMs = 24L * 60 * 60 * 1000
    /**
     * How recent the FIRST marker seen for a session must be to notify rather
     * than merely establish a baseline. Roughly the old stale window, but it now
     * applies once per session per process instead of to every marker, so it
     * cannot swallow the late-arriving completions H3 was about.
     */
    private val firstSightingGraceMs = 120_000L

    // Active Claude `/login` OAuth flow detected on the current screen, or null.
    // Fed by InputPromptDetector.onLoginDetected. The URL is never logged.
    private val _loginFlow = kotlinx.coroutines.flow.MutableStateFlow<com.clauderemote.model.LoginFlowState?>(null)
    val loginFlow: kotlinx.coroutines.flow.StateFlow<com.clauderemote.model.LoginFlowState?> = _loginFlow

    /** Clear the login card for [sessionId] (user submitted the code or cancelled). */
    fun clearLoginFlow(sessionId: String) { _loginFlow.update { if (it?.sessionId == sessionId) null else it } }

    /**
     * Sessions currently showing Claude's renewal banner, keyed by session id.
     * A MAP rather than the single value [loginFlow] uses: every session on the
     * expiring login shows the banner, and the user may be looking at any of
     * them. Entries clear themselves on the next screen check once the banner
     * is gone (i.e. right after a successful `/login`).
     */
    private val _loginExpiryWarnings =
        kotlinx.coroutines.flow.MutableStateFlow<Map<String, com.clauderemote.model.LoginExpiryWarning>>(emptyMap())
    val loginExpiryWarnings: kotlinx.coroutines.flow.StateFlow<Map<String, com.clauderemote.model.LoginExpiryWarning>> =
        _loginExpiryWarnings

    // ---- Claude Code Stop-hook integration ----

    /**
     * The legacy `Stop` hook ensure ([LEGACY_STOP_HOOK_COMMAND], kept verbatim at file
     * level so the bootstrap can run it inside its single exec). See there.
     */
    private val ENSURE_HOOK_COMMAND = LEGACY_STOP_HOOK_COMMAND

    /**
     * Ensure the Claude Code `Stop` hook is present on the remote server. Runs
     * a one-shot SSH exec. Safe to call multiple times — the script is
     * idempotent. Failures are logged but non-fatal (screen-scraping fallback
     * still works).
     */
    suspend fun ensureStopHook(sshManager: SshManager) {
        try {
            val result = kotlinx.coroutines.withContext(Dispatchers.IO) {
                val sshSession = sshManager.getSession() ?: return@withContext "NO_SESSION"
                val run: suspend (com.jcraft.jsch.Session) -> String = { sess ->
                    val ch = sess.openChannel("exec") as com.jcraft.jsch.ChannelExec
                    ch.setCommand(ENSURE_HOOK_COMMAND)
                    ch.inputStream = null
                    val input = ch.inputStream
                    com.clauderemote.connection.ChannelMeter.connect(ch, 10_000, "stop-hook")
                    val out = input.bufferedReader().readText().trim()
                    ch.disconnect()
                    out
                }
                // The tab's own session: one channel counted where the shells are packed (no room: try with the next connect).
                val serverId = registry.serverIdOfManager(sshManager) ?: return@withContext run(sshSession)
                registry.withTabChannel(serverId, sshSession, "stop-hook", run)?.value ?: "NO_ROOM"
            }
            FileLogger.log(TAG, "Stop hook setup: $result")
        } catch (e: Exception) {
            FileLogger.error(TAG, "Stop hook setup failed: ${e.message}", e)
        }
    }

    /**
     * Register [sessionId] with the SHARED per-server Stop-hook watcher and
     * make sure that watcher is running. The watcher holds ONE `tail -f
     * <marker file>` exec channel per server (all sessions share the
     * file) and dispatches each marker to the owning session by tmux name,
     * firing [onNeedsInput]. Registered sessions are marked hook-active
     * in the detector so screen-state polling is skipped.
     *
     * If the watcher channel drops (SSH reconnect), screen-state fallback
     * resumes automatically via [markHookInactive]; on reconnect the last 25
     * marker lines are replayed (stale-filtered + deduped) so completions
     * that happened during the gap still notify.
     */
    fun startNotifyWatcher(sessionId: String, tmuxName: String, serverId: String) {
        // Seed "the message we last notified for" with whatever the transcript
        // already holds. Without this the id is null on the first Stop marker
        // after a cold start, the backlog's last assistant message trivially
        // differs from null, and the PREVIOUS turn's answer is adopted as the
        // body with zero waiting — the reported "notification shows the old
        // answer" bug. putIfAbsent so a reconnect never rewinds a live session.
        lastAssistantEntry(sessionId)?.id?.let { lastNotifiedAssistantId.putIfAbsent(sessionId, it) }
        while (true) {
            // computeIfAbsent, not getOrPut: the latter is get-then-put and two
            // attaching sessions could each install their own watcher for one
            // server. The re-check below would still catch it, but only after a
            // second tail had been minted on the same file.
            val ev = evServer(serverId)
            val w = serverNotifyWatchers.computeIfAbsent(serverId) { ServerNotifyWatcher(serverId) }
            // The server's event monitor first (lock order: sink → ev → w): the live state and its fan-out live there.
            val registered = synchronized(ev) { synchronized(w) {
                // Whole register sequence under the watcher's monitor, and
                // re-checked against the map: a concurrent last-session
                // disconnect may have just emptied + removed this instance —
                // registering into the removed orphan would leave the session
                // served by a watcher nobody can ever cancel (and a later
                // attach would mint a SECOND tail on the same file).
                if (serverNotifyWatchers[serverId] !== w) return@synchronized false
                // Re-point this session's registration (a relaunched tab may
                // have a new tmux name — drop the stale mapping first).
                w.tmuxToSession.entries.removeAll { it.value == sessionId && it.key != tmuxName }
                w.tmuxToSession[tmuxName] = sessionId
                // Watcher already tailing → hook detection is live for this
                // session now. Under the monitor so it can't interleave with
                // the connect fan-out and miss the one-shot activation.
                if (ev.live) setHookActive(sessionId, true)
                launchStageA(ev, w)
                true
            } }
            if (registered) { ev.route.registered(sessionId); return }
        }
    }

    /**
     * Runs [block] on the watcher's long-lived exec channel and disconnects it afterwards. The
     * server's exec transport carries it as a LONG permit when exec routing is on for the server
     * (no permit-less channel on a session that already has all of its permits spoken for);
     * otherwise, or when that transport is not up, it is a channel on a live tab session, as
     * before. False when there is no usable connection at all. [block] runs at most once.
     */
    private suspend fun useWatcherChannel(serverId: String, block: suspend (com.jcraft.jsch.Channel) -> Unit): Boolean {
        val gated = registry.execChannels
        if (gated != null && CommFlags.effectiveFor(serverId).exec) {
            var entered = false
            try {
                gated.use(serverId, ExecKind.LONG) { ch -> entered = true; block(ch) }
                return true
            } catch (e: ExecUnavailable) {
                if (entered || e.reason != ExecUnavailableReason.NOT_UP) throw e
            }
        }
        // A tab session: the LONG channel is counted against its transport for as long as the tail runs where the shells
        // are packed (exec routing off with 8 shells per transport, or the exec transport down); no room = no watcher now.
        return registry.onServerTabChannel(serverId) { session ->
            val ch = session.openChannel("exec")
            try {
                block(ch)
            } finally {
                try { com.clauderemote.connection.ChannelOpen.disconnect(ch) } catch (_: Exception) {}
            }
        } != null
    }

    /**
     * The backgrounded watcher's wait after its [n]-th probe in a row found no connection: 5 s, 10 s, 20 s, 40 s, then
     * 60 s (it was 5 s for good: a phone offline overnight woke every 5 s per server). [awaitRouteBack] keeps the
     * return prompt.
     */
    internal fun watcherNoRouteWaitMs(n: Int): Long = (watcherNoRouteBaseMs shl (n - 1).coerceIn(0, 4)).coerceAtMost(watcherNoRouteMaxMs)
    internal var watcherNoRouteBaseMs = 5_000L
    internal var watcherNoRouteMaxMs = 60_000L

    /**
     * Up to [maxMs], cut short the moment the link can be back: a tab of [serverId] turns ACTIVE (it reconnected), the
     * server's exec transport comes up (parked tabs stay DISCONNECTED in the background, and the tail rides the exec
     * transport anyway), or the app comes to the front. Only EDGES count, each against the previous state seen — an
     * ACTIVE tab that went CONNECTING and back during the wait wakes it, while a tab or transport that stays up without
     * giving the watcher a channel (no room) does not end the next wait, so it never spins.
     */
    private suspend fun awaitRouteBack(serverId: String, maxMs: Long) {
        fun activeOn(tabs: List<com.clauderemote.model.ClaudeSession>) =
            tabs.filter { it.server.id == serverId && it.status == com.clauderemote.model.SessionStatus.ACTIVE }.map { it.id }.toSet()
        val signalSaysBackground = backgroundSignal.value
        val exec = (registry.execSessions as? ExecTransportManager)?.state(serverId)
        kotlinx.coroutines.withTimeoutOrNull(maxMs) {
            kotlinx.coroutines.flow.merge(
                tabManager.tabs.map { activeOn(it) }.zipWithPrevious().filter { (before, now) -> (now - before).isNotEmpty() }.map { },
                exec?.map { it is LinkState.Up }?.zipWithPrevious()?.filter { (wasUp, isUp) -> isUp && !wasUp }?.map { }
                    ?: kotlinx.coroutines.flow.emptyFlow(),
                // the signal only when it says background now: unfed (false) it would end every wait at once
                if (signalSaysBackground) backgroundSignal.filter { !it }.map { } else kotlinx.coroutines.flow.emptyFlow(),
            ).first()
        }
    }

    /** Each value with the one before it (the first value only seeds: a state that holds already is no edge). */
    private fun <T> kotlinx.coroutines.flow.Flow<T>.zipWithPrevious(): kotlinx.coroutines.flow.Flow<Pair<T, T>> = kotlinx.coroutines.flow.flow {
        var previous: Any? = UNSET
        collect { v ->
            @Suppress("UNCHECKED_CAST")
            if (previous !== UNSET) emit(previous as T to v)
            previous = v
        }
    }

    /** [myJob] = the job [launchStageA] put into `w.job` for this loop. */
    private suspend fun runServerNotifyWatcher(w: ServerNotifyWatcher, myJob: kotlinx.coroutines.Job) = kotlinx.coroutines.coroutineScope {
        // Retry loop: the exec channel can die silently (mobile networks,
        // HyperOS battery management kill the socket without dropping the
        // main SSH channel). Previously the watcher exited permanently and
        // hook-based detection was gone until a FULL transport reconnect —
        // background sessions then had no detection path at all.
        var attempt = 0
        var noRoute = 0
        val ev = evServer(w.serverId)
        while (isActive && w.tmuxToSession.isNotEmpty()) {
            // A road that CRP owns has no Stage A reader: neither a new job (launchStageA) nor this loop's next attempt
            // (RKBA-3, RABA-1). K4 starts Stage A again through setEvOwner when CRP gives the state back.
            if (endsUnderCrp(ev, w, myJob)) break
            var overtaken = false
            try {
                // The long-lived tail is ONE stream: it goes through useWatcherChannel (a LONG permit
                // of the server's exec transport when that runs, else a tab's session), never around it.
                val ran = useWatcherChannel(w.serverId) { opened ->
                    val ch = opened as com.jcraft.jsch.ChannelExec
                    // RKBAb-5 (BAc8): only a live run takes an attempt number, so a run cancelled while its open was in flight
                    // never makes the valid one look replaced
                    val runId = synchronized(w) { if (isActive) ev.runIds.incrementAndGet() else null } ?: return@useWatcherChannel
                    try {
                        // Emit the server clock first (learns phone↔server skew), then
                        // tail INCLUDING the last 25 lines: markers appended while the
                        // watcher was down (channel drop + retry backoff) used to be
                        // lost forever — a completion during a reconnect window never
                        // notified. The per-session epoch identity below makes replaying
                        // the recent backlog safe. The marker file is created here too,
                        // with mode 600, so the first tail on a fresh server works and
                        // the file never appears world-readable even for an instant.
                        //
                        // BOTH marker paths are tailed (see buildNotifyWatcherCommand): the
                        // old /tmp one is still written by claude-local sessions, whose
                        // own settings carry the legacy hook, and by sessions that were
                        // started before the move and have not reloaded settings.
                        // DROP it only when no claude-local config carries the /tmp hook
                        // any more. The old file is deliberately NOT deleted or
                        // truncated here: other processes still append to it.
                        //
                        // Rotation runs BEFORE tail starts, never while it follows, so
                        // tail cannot see a truncation and replay from the top.
                        // One decision per (re)connect: comm_hooks OFF (or a legacy / force-off
                        // server) keeps today's command and ignores the new prefixes.
                        val hooksOn = CommFlags.effectiveFor(w.serverId).hooks
                        ch.setCommand(buildNotifyWatcherCommand(hooksOn))
                        ch.inputStream = null
                        val reader = ch.inputStream.bufferedReader()
                        val connectStartedAt = wallClock()
                        // Through ChannelOpen (R15): a confirmation that comes after the budget is closed, not orphaned in sshd.
                        com.clauderemote.connection.ChannelOpen.connect(ch, 5000, com.clauderemote.connection.ChannelUse("watcher"))

                        // `channel` is published under the monitor BEFORE anything can observe this watcher as
                        // live, so a last-session disconnect always finds it: publishing it later left a window
                        // where the job was cancelled, the channel seen null, and the coroutine parked in
                        // readLine() forever. `live` and the fan-out follow in the sink, under the server's monitor
                        // (so a session registering right now can't slip between them and miss both).
                        // Only a VALID run publishes (RKBA-1): one cancelled while its open was in flight, one a newer run
                        // replaced, or one that CRP overtook meanwhile would hide the live channel of the run that counts
                        // (or open Stage A under CRP); it publishes nothing and its `finally` closes the channel.
                        // A newer run's number replaces this one only when this run is no longer the watcher's job (BAc8).
                        overtaken = synchronized(w) {
                            if (!isActive || ev.owner == EvPath.CRP || (ev.runIds.get() != runId && w.job !== myJob)) true
                            else { w.channel = ch; false }
                        }
                        if (overtaken) return@useWatcherChannel
                        ev.sink.onLive(w.serverId, EvPath.STAGE_A, runId, true, hooksOn)
                        if (attempt > 0) {
                            // First success after a watcher reconnect: a settings.json that was
                            // rewritten meanwhile (Claude, OMC) is repaired by a fresh ensure.
                            registry.bootstrap?.let { b ->
                                b.invalidate(w.serverId)
                                scope.launch { b.ensure(w.serverId) }
                            }
                        }
                        attempt = 0
                        FileLogger.log(TAG, "Notify watcher started for server ${w.serverId} (${w.tmuxToSession.size} sessions)")

                        while (isActive && ch.isConnected) {
                            // LongReads, not IO: this read blocks for the watcher's life (see LongReads).
                            val line = kotlinx.coroutines.withContext(com.clauderemote.connection.LongReads) {
                                reader.readLine()
                            } ?: break
                            // Server clock probe (emitted once, first): the offset (ms) between this device's clock and the
                            // server's (echo runs before tail, so it always precedes any marker), which lets the sink reject
                            // stale markers by AGE despite clock skew. How far it can be off: the server's `date +%s` is
                            // truncated to the second and the line only arrives after the exec started (bounded by the
                            // time since connect). Both belong to THIS attempt of THIS road (R10).
                            if (line.startsWith("claude-remote-clock")) {
                                line.trim().split(Regex("\\s+")).getOrNull(1)?.toLongOrNull()?.let { serverEpochSec ->
                                    val skewMs = wallClock() - serverEpochSec * 1000L
                                    val errMs = 1_000L + (wallClock() - connectStartedAt)
                                    ev.sink.onClock(w.serverId, EvPath.STAGE_A, runId, skewMs, errMs)
                                }
                                continue
                            }
                            ev.sink.onSplitLine(w.serverId, EvPath.STAGE_A, runId, line)
                        }
                    } finally {
                        // Compare-and-clear (R9, KBH-2): a slow close of THIS channel must not take away the one a newer run
                        // published meanwhile. The end of the road changes the live state only while Stage A owns it.
                        synchronized(w) { if (w.channel === ch) w.channel = null }
                        try { com.clauderemote.connection.ChannelOpen.disconnect(ch) } catch (_: Exception) {}
                        ev.sink.onLive(w.serverId, EvPath.STAGE_A, runId, false)
                    }
                }
                if (!ran) {
                    // No live connection right now (mid-reconnect). Keep probing
                    // — the shared watcher rides ANY session's connection, so it
                    // resumes as soon as the first tab on this server is back.
                    if (isBackground()) awaitRouteBack(w.serverId, watcherNoRouteWaitMs(++noRoute)) else { noRoute = 0; kotlinx.coroutines.delay(5_000) }
                    continue
                }
                noRoute = 0
            } catch (e: Exception) {
                FileLogger.error(TAG, "Notify watcher failed for server ${w.serverId}: ${e.message}", e)
            }
            // No backoff for a road that is no longer ours: stopped, replaced, or CRP owns the state now (decided where
            // launchStageA decides, BAc6). A run that CRP overtook and has handed back meanwhile tries again at once.
            if (!isActive || w.tmuxToSession.isEmpty()) break
            if (endsUnderCrp(ev, w, myJob)) break
            if (overtaken) { if (synchronized(w) { w.job !== myJob }) break else continue }
            attempt++
            val backoffMs = (5_000L * attempt).coerceAtMost(30_000L)
            FileLogger.log(TAG, "Notify watcher retrying for server ${w.serverId} in ${backoffMs}ms (attempt $attempt)")
            kotlinx.coroutines.delay(backoffMs)
        }
        FileLogger.log(TAG, "Notify watcher stopped for server ${w.serverId}")
    }

    /**
     * One legacy Stop marker line (`claude-remote-notify <#S> <epoch>`) of the shared tail: dispatched
     * to its session, deduplicated by epoch identity, then handled on the session's lane.
     */
    private fun dispatchStopMarker(w: ServerNotifyWatcher, line: String, clockSkewMs: Long?) {
        // EXACT tmux-session match. The marker line is
        // "claude-remote-notify <#S> <epoch>" and ALL sessions on a
        // server share one marker file, so a substring match cross-
        // fired between sessions whose names are prefixes of each
        // other (e.g. "cashy" matched "cashy-test"). Dispatch on the
        // second whitespace token exactly.
        val parts = line.trim().split(Regex("\\s+"))
        val markerTmux = parts.getOrNull(1) ?: return
        val sessionId = w.tmuxToSession[markerTmux] ?: return
        val markerEpochSec = parts.getOrNull(2)?.toLongOrNull()
        // Identity, not age. The marker file is append-only and we
        // replay its last 25 lines on every (re)connect, so a marker
        // we have already SEEN is a replay and is dropped; one we
        // have not seen is a completion the user is waiting on and
        // notifies however late it arrives — a frozen socket
        // flushing minutes of buffered bytes is indistinguishable
        // from a replay by age, which is how the old two-minute
        // filter killed exactly the notification that mattered.
        // Malformed lines (null epoch) fall through to
        // fireNeedsInput's own dedup unchanged.
        var claim: NotifyEpochTracker.Claim? = null
        if (markerEpochSec != null) {
            val ageMs = wallClock() - (markerEpochSec * 1000L + (clockSkewMs ?: 0L))
            // FIRST sighting for this session in this process. With
            // no baseline, "never seen" and "newer than anything
            // seen" are the same thing, so the replayed backlog of a
            // file shared by every session on the server would buzz
            // the user once per session for completions they
            // answered hours ago. Record it as seen, flip the dot,
            // stay quiet. From the second marker on, identity alone
            // decides — so a genuinely late marker still notifies,
            // which is the case the age filter used to break.
            when (val outcome = notifyEpochs.observe(
                sessionId, markerEpochSec, ageMs, firstSightingGraceMs,
            )) {
                is NotifyEpochTracker.Outcome.Primed -> {
                    FileLogger.log(TAG, "Priming Stop-hook baseline for $sessionId (epoch $markerEpochSec, age ${ageMs}ms) — activity only")
                    // Seed the message id too, so the first REAL
                    // notification for this session has the id gate
                    // behind it and not just the timestamp bounds.
                    lastAssistantEntry(sessionId)?.id
                        ?.let { lastNotifiedAssistantId.putIfAbsent(sessionId, it) }
                    flipToWaiting(sessionId)
                    return
                }
                is NotifyEpochTracker.Outcome.Replay -> {
                    FileLogger.log(TAG, "Suppressed replayed Stop hook for $sessionId (epoch $markerEpochSec <= last seen)")
                    return
                }
                is NotifyEpochTracker.Outcome.Claimed -> claim = outcome.claim
            }
            // Sanity bound only — see notifyAbsurdAgeMs. The session
            // really is idle, so still flip the dot; just don't buzz.
            if (ageMs > notifyAbsurdAgeMs) {
                FileLogger.log(TAG, "Stop hook for $sessionId is ${ageMs}ms old — activity only, no notification")
                flipToWaiting(sessionId)
                return
            }
        }
        FileLogger.log(TAG, "Stop hook fired for $sessionId: $line")
        noteLegacyStop(sessionId)
        // Hand the marker to its own coroutine: resolving the body
        // can take up to bodyPollMs, and doing that here stalled the
        // tail reader — markers for OTHER sessions on this server
        // queued behind it and their activity dots lagged by the
        // same amount.
        val claimForSession = claim
        onSessionLane(sessionId) {
            handleStopMarker(
                sessionId, markerTmux, markerEpochSec, claimForSession,
                // unknown skew = unknown time: a guessed one could hide (or pass off) an answer by minutes
                markerAtMs = if (markerEpochSec != null && clockSkewMs != null) markerEpochSec * 1000L + clockSkewMs else null,
            )
        }
    }

    /** Test seam: one legacy Stop marker line of [serverId] as if the tail had read it (the watcher must exist). */
    internal fun dispatchStopMarkerLineForTest(serverId: String, line: String) {
        val w = serverNotifyWatchers[serverId] ?: error("no watcher for $serverId")
        dispatchStopMarker(w, line, 0L)
    }

    /**
     * One `claude-remote-ev` line: reduce it ([HookEventReducer]) and apply the result
     * on the session's lane (after everything already dispatched for it).
     * Background sessions only get a notification; the active tab in the foreground is
     * covered by the screen detector, so a second alert is not raised for it.
     */
    private fun dispatchHookEvent(
        w: ServerNotifyWatcher, line: String, skewMs: Long, skewErrMs: Long,
        /** KBH-7: a CRP line of a resume replay — its notification waits until this is false (≤ [REPLAY_HOLD_MAX_MS]). */
        hold: kotlinx.coroutines.flow.StateFlow<Boolean>? = null,
    ) {
        val e = HookEventLine.parse(line)
        if (e == null) {
            FileLogger.log(TAG, "Hook event line not understood: ${line.take(120)}")
            return
        }
        val sessionId = w.tmuxToSession[e.tmux] ?: return
        val r = w.reducer.reduce(e, clock(), skewMs, skewErrMs)
        if (r.ignored != null) return
        // CAP=1 from now on: an applied, fresh v2 event of this pane proves its hooks run now. A
        // replayed duplicate (ignored above) or the hour-old backlog of a cold start proves nothing.
        if (r.ageMs <= CAP_FRESH_MAX_AGE_MS) promptDetector.markHookEvents(sessionId, wallClock() - maxOf(0L, r.ageMs))
        val isActive = tabManager.activeTabId.value == sessionId
        FileLogger.log(TAG, "Hook event ${e.ev} for $sessionId (${if (isActive) "fg" else "bg"}) age=${r.ageMs}")
        onSessionLane(sessionId) {
            hookSink.onActivity(w.serverId, e.tmux, e.atMs)
            if (r.callWorking) hookSink.onClaudeWorking(w.serverId, e.tmux, true)
            if (r.checkUuid) hookSink.onCheckUuid(w.serverId, e.tmux)
            r.activity?.let { act ->
                val onlyLeavesApproval = e.ev == "stop" && act == SessionActivity.WORKING
                if (!onlyLeavesApproval || activityOf(sessionId) == SessionActivity.APPROVAL_NEEDED) {
                    updateActivity(sessionId, act)
                    if (act == SessionActivity.WORKING) armSilenceWatch(sessionId)
                }
            }
            // A new dialog replaces the prompt a pending reply was written for NOW, not after the
            // settle delay, and also when no alert follows (the foreground tab, an old event).
            if (r.clearedApproval) onApprovalAnswered(sessionId)
            onClaudeEnded(sessionId, if (e.ev == "end") clock() - r.ageMs else null)
            // Stamped with when the hook FIRED (device clock, skew-corrected): that is what tells a
            // late hook of the dialog the screen already saw from the next dialog (PromptTokens.sameDialog).
            if (e.ev == "perm" || e.ev == "ask") {
                NotifyKeys.prompt(NotifyKeys.hook(e.ev, e.tmux, e.atMs))?.let {
                    promptTokens.note(sessionId, it, clock() - r.ageMs, text = e.extra.ifBlank { null })
                }
            }
            val n = r.notify ?: return@onSessionLane
            kotlinx.coroutines.delay(hookSettleMs)
            // KBH-7: a replayed perm/ask waits for the end of the replay, so its successor (if the replay holds one) has
            // passed the reducer by the time it is judged superseded
            if (hold != null) kotlinx.coroutines.withTimeoutOrNull(REPLAY_HOLD_MAX_MS) { hold.first { !it } }
            if (w.reducer.isSuperseded(e.tmux, e.atMs)) return@onSessionLane
            if (isActive && !isBackground()) return@onSessionLane
            val hint = if (n.kind == "ask") PromptType.INPUT_PROMPT.displayHint else PromptType.PERMISSION_PROMPT.displayHint
            fireNeedsInput(sessionId, NotifyKind.ofHook(n.kind), hint, isActive, eventKey = n.key, body = n.text)
            hookSink.onNotify(w.serverId, e.tmux, n.kind, n.text)
        }
    }

    /** Test seam: one watcher line of [serverId] as if the tail had read it (the watcher must exist). */
    internal fun dispatchHookLineForTest(serverId: String, line: String) {
        val w = serverNotifyWatchers[serverId] ?: error("no watcher for $serverId")
        dispatchHookEvent(w, line, 0L, 0L)
    }

    /**
     * One `forget.log` line: a tombstone some device wrote. For a tab of ours that this
     * device did not just close, ask the reconciler whether the session is really gone
     * (after a delay, because the tombstone is written BEFORE the kill), once more later.
     */
    private fun dispatchForgetLine(w: ServerNotifyWatcher, line: String, skewMs: Long) {
        val f = ForgetLine.parse(line) ?: return
        val sessionId = w.tmuxToSession[f.name] ?: return
        if (!w.forgets.shouldAct(f, wallClock(), skewMs)) return
        if (closures.recentlyClosedLocally(w.serverId, f.name, closedLocallyWindowMs)) {
            FileLogger.log(TAG, "forget.log: ${f.name} was closed by this device, no check")
            return
        }
        FileLogger.log(TAG, "forget.log: ${f.name} tombstoned elsewhere, checking $sessionId")
        scope.launch {
            hookSink.onCheckClosed(w.serverId, f.name, forgetCheckDelayMs)
            kotlinx.coroutines.delay(forgetRetryMs)
            hookSink.onCheckClosed(w.serverId, f.name, forgetCheckDelayMs)
        }
    }

    /**
     * Run [block] on [sessionId]'s marker lane: off the tail reader, after
     * everything already dispatched for this session, and before anything
     * dispatched later. Call it from the tail reader only — the chaining is what
     * fixes the order, and it is only FIFO because that one thread does it.
     */
    private fun onSessionLane(sessionId: String, block: suspend () -> Unit) {
        synchronized(sessionNotifyChainLock) {
            val previous = sessionNotifyChain[sessionId]
            sessionNotifyChain[sessionId] = scope.launch {
                // join() returns for a failed or cancelled predecessor too, so
                // one bad marker cannot wedge the lane.
                previous?.join()
                block()
            }
        }
    }

    /** Activity-only outcome for a marker we deliberately do not notify for.
     *  Goes through the lane so it can't overtake an in-flight handler's flip
     *  for the same session. */
    private fun flipToWaiting(sessionId: String) =
        onSessionLane(sessionId) { updateActivity(sessionId, SessionActivity.WAITING_FOR_INPUT) }

    /**
     * One Stop marker, end to end: resolve the body for the turn that just
     * finished, notify, then flip the activity. Runs on its own coroutine,
     * serialized per session by the caller.
     *
     * ORDER MATTERS and must not be "optimized": the watch notifies on the
     * activity transition and reads the message text at that moment, so the
     * activity flip has to come AFTER the body has been resolved and the phone
     * alert dispatched. Flipping early is exactly how the wrist ended up
     * buzzing with the previous turn's answer.
     */
    private suspend fun handleStopMarker(
        sessionId: String,
        markerTmux: String,
        markerEpochSec: Long?,
        claim: NotifyEpochTracker.Claim?,
        markerAtMs: Long? = null,
    ) {
        var dispatched = false
        try {
            val stream = streamOrNull(sessionId)
            var body: String? = null
            if (stream != null) {
                // Lazy seed. The eager seed in startNotifyWatcher runs before
                // the transcript stream exists (attachSessionRuntime registers
                // the watcher first, and the backlog then loads over SSH), so on
                // the FIRST marker of a process it stored nothing and the id
                // gate was vacuous — exactly the cold start the stale-body bug
                // was reported on. Read it here instead, before the first poll,
                // so whatever the backlog already holds counts as "already
                // seen" rather than as this turn's answer.
                val prevId = lastNotifiedAssistantId[sessionId]
                    ?: if (claim?.prevSeen == null) {
                        lastAssistantEntry(sessionId)?.id
                            ?.also { lastNotifiedAssistantId.putIfAbsent(sessionId, it) }
                    } else null
                // The previous completion for this session bounds the answer to
                // this one: a turn's answer cannot predate the end of the turn
                // before it. Unlike the id gate this works on a cold start.
                val prevMarkerEpochSec = claim?.prevSeen
                kotlinx.coroutines.withTimeoutOrNull(bodyPollMs) {
                    while (true) {
                        // Called directly, not via scope.launch{}.join(): inside
                        // withTimeoutOrNull the poll is then cancelled when the
                        // budget runs out instead of being left running with
                        // nobody waiting for it.
                        stream.pollNow()
                        val entry = StopBodySelector.select(
                            entriesOf(sessionId), prevId, markerEpochSec, prevMarkerEpochSec,
                        )
                        if (entry != null) {
                            // Record the id of the entry we are ACTUALLY sending,
                            // not a fresh re-read: the background poller can append
                            // a newer message in that window, and storing its id
                            // meant the next turn had to advance past a message the
                            // user was never shown before it could produce a body.
                            body = entry.text
                            lastNotifiedAssistantId[sessionId] = entry.id
                            break
                        }
                        kotlinx.coroutines.delay(400)
                    }
                }
                if (body == null) {
                    // The poll timed out, so this completion goes out with the
                    // generic hint. Still record where the transcript stands, or
                    // the id stays a turn behind and the NEXT marker adopts the
                    // message we failed to send as if it were the new turn's
                    // answer — one timeout poisoning every turn after it.
                    StopBodySelector.idToRecordOnTimeout(entriesOf(sessionId))
                        ?.let { lastNotifiedAssistantId[sessionId] = it }
                }
            }
            val isActiveTab = tabManager.activeTabId.value == sessionId
            fireNeedsInput(
                sessionId, NotifyKind.COMPLETION, READY_HINT, isActiveTab,
                eventKey = markerEpochSec?.let { NotifyKeys.stop(markerTmux, it) },
                body = body,
            )
            dispatched = true
            _stopAnswers.tryEmit(StopAnswer(sessionId, markerAtMs, body, markerEpochSec))
            // Outside the dispatch guard on purpose: a completion the debounce
            // swallowed is still a completion, and the dot must say so.
            updateActivity(sessionId, SessionActivity.WAITING_FOR_INPUT)
        } catch (e: Exception) {
            // Give the epoch back if we never got as far as notifying, so the
            // next tail replay retries it. Without this the claim made on behalf
            // of a notification that never happened suppresses it forever.
            if (!dispatched && claim != null) notifyEpochs.rollback(claim)
            // Shutdown is not a failure, and swallowing it here would break
            // cancellation for everything waiting on this session's lock.
            if (e is kotlinx.coroutines.CancellationException) throw e
            FileLogger.error(TAG, "Stop hook handling failed for $sessionId: ${e.message}", e)
        }
    }

    // ---- Disconnect teardown helpers (each reproduces one orchestrator line
    // at its exact position; do NOT reorder relative to the facade's teardown). ----

    /** Drop every per-session notify dedup slot. */
    fun clearNotifyDedup(sessionId: String) {
        // Under the SAME monitor fireNeedsInput uses. These two are plain
        // LinkedHashMaps and this runs on an arbitrary dispatcher (via
        // disconnectSession) while the shared per-server watcher may be inside
        // fireNeedsInput for a different session — an unsynchronized structural
        // modification during a resize can drop unrelated entries or corrupt a
        // bucket chain, leaving a session that never dedups or always does.
        synchronized(lastNotifiedKey) {
            lastNeedsInputAt.remove(sessionId)
            lastNotifiedKey.remove(sessionId)
        }
        // Only on permanent forget — NOT on transient disconnect/reconnect, or
        // a tail replay after reconnect would re-fire an already-notified epoch.
        notifyEpochs.clear(sessionId)
        lastNotifiedAssistantId.remove(sessionId)
        dialogDedup.forget(sessionId)
        silenceWatches.remove(sessionId)?.cancel()
        silenceArmedAt.remove(sessionId)
        // Safe to drop even with a handler still in flight: that handler holds
        // its own Job, and this runs only on permanent forget — disconnectSession
        // has already unregistered the session from its watcher, so no further
        // marker can be dispatched for it and nothing can race the in-flight one.
        sessionNotifyChain.remove(sessionId)
    }


    /**
     * Unregister [sessionId] from its server's Stop-hook watcher on disconnect —
     * reproduces the orchestrator's per-server teardown block VERBATIM under the
     * watcher's monitor (removeAll → conditional remove(key,value) → cancel).
     */
    fun unregisterNotifyWatcher(serverId: String, sessionId: String) {
        serverNotifyWatchers[serverId]?.let { w ->
            synchronized(w) {
                w.tmuxToSession.entries.filter { it.value == sessionId }.forEach { w.reducer.forget(it.key) }
                w.tmuxToSession.entries.removeAll { it.value == sessionId }
                // Conditional remove(key, value): only cancel if this exact
                // instance is still the registered watcher AND nobody
                // re-registered between the removeAll and here (both are
                // under w's monitor, matching startNotifyWatcher).
                if (w.tmuxToSession.isEmpty()) {
                    // Conditional remove(key, value): a false return means
                    // another instance already replaced this one in the map, so
                    // THIS one is an orphan with no sessions and no owner —
                    // cancel it either way, or it stays parked forever.
                    serverNotifyWatchers.remove(serverId, w)
                    w.job?.cancel()
                    // Cancellation alone cannot interrupt the blocking readLine
                    // the watcher is parked in; closing the channel closes the
                    // piped stream so the read returns and the finally (which
                    // clears the hook-active flags) actually runs.
                    // C5 kolo 4 (review MEDIUM-1): off the caller's thread — the UI closes the last tab of a server from
                    // Android's main thread, and the CLOSE is a packet on a shared transport
                    w.channel?.let { c ->
                        scope.launch(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                            try { com.clauderemote.connection.ChannelOpen.disconnect(c) } catch (_: Exception) {}
                        }
                    }
                }
            }
            // after the monitor, non-blocking (B2b K4: the route closes the subscription once no session is left)
            evServers[serverId]?.route?.unregistered(sessionId)
        }
    }
}

/**
 * One finished turn of [sessionId]: [body] = the assistant text the Stop notification carried (null = none could be
 * chosen in time), [markerAtMs] = when the Stop hook fired, on the DEVICE clock (server epoch + measured skew; null =
 * unknown), [markerEpochSec] = the marker's own second on the server's clock.
 */
data class StopAnswer(val sessionId: String, val markerAtMs: Long?, val body: String?, val markerEpochSec: Long? = null)
