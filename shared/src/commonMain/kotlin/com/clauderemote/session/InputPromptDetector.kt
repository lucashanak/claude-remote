package com.clauderemote.session

import com.clauderemote.model.LoginExpiryWarning
import com.clauderemote.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Detects when Claude Code CLI transitions to "waiting for user input".
 *
 * Strategy: wait for output QUIESCENCE (no new bytes for [QUIESCENCE_MS]),
 * then ask the platform for a snapshot of the rendered terminal grid and let
 * [ScreenStateClassifier] decide working vs. idle by the color of the
 * "working indicator" slot above the input box.
 *
 * Rationale: the old regex-on-raw-stream approach matched `❯` and fired
 * whenever the prompt box was redrawn — but the box is visible even while
 * Claude is streaming, so it produced false positives on nearly every turn.
 * The rendered cell grid with per-cell colors is unambiguous: Claude's
 * working indicator is always dark red, idle content never is.
 *
 * Also parses context window / usage stats from the raw stream — unrelated
 * to prompt detection, kept here for historical reasons.
 */
class InputPromptDetector(
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
) {

    // All three collections below are touched from MANY threads at once: onOutput
    // runs on each session's own SshManager read loop, runIdleCheck/scheduleRecheck
    // on this class's Dispatchers.Default scope, and the hook-active flags from the
    // notify watcher's connect fan-out and from disconnectSession. A plain
    // HashMap resized concurrently can drop unrelated entries or corrupt a bucket
    // chain — a session that then stops deduping, or dedups forever.
    // Read/created via computeIfAbsent, never getOrPut: Kotlin's getOrPut is
    // get-then-put, so two threads racing a first touch each build their own
    // SessionState and the loser's latch reset (or its pending check) is
    // silently dropped. Concurrent maps fixed the corruption; this fixes the
    // lost update.
    private val sessionStates = java.util.concurrent.ConcurrentHashMap<String, SessionState>()
    /** Rolling stripped-ANSI output buffer per session — used by context/usage parsers. */
    private val recentOutput = java.util.concurrent.ConcurrentHashMap<String, StringBuilder>()

    /**
     * Sessions whose idle detection is handled by the Claude Code `Stop` hook
     * watcher. The hook fires a shell command the moment Claude finishes a
     * turn — faster and more reliable than polling the rendered terminal — so
     * for these sessions the screen-state check runs in APPROVAL-ONLY mode:
     * WORKING/IDLE classifications are dropped (the hook owns them) and only
     * an on-screen selector (APPROVAL) is acted on, because a mid-turn
     * AskUserQuestion / permission prompt never triggers the Stop hook.
     */
    private val hookActiveSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Detection suppression deadline PER SESSION. It used to be one field for
     * the whole detector, so `connectSsh` (3 s), the reconnect path (3 s), a tab
     * switch (2 s) and a Claude restart (5 s) each blinded detection for EVERY
     * session — with many tabs reconnecting after a blip the detector was
     * suppressed almost continuously and an approval prompt on an unrelated
     * session was simply missed.
     */
    private val suppressUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Platform-provided screen snapshot reader. The implementation MUST marshal
     * onto whatever thread is safe to access the emulator (main looper on
     * Android, EDT on Swing) — this class invokes it from [scope]'s dispatcher.
     */
    var screenReader: (suspend (sessionId: String) -> ScreenStateSnapshot?)? = null

    /**
     * Platform-provided FULL de-wrapped visible screen reader. Returns the whole
     * visible screen text (wrapped rows joined, no '\n' at wrap points) for the
     * ACTIVE session, or null for background tabs. Used only for login-URL
     * extraction, which needs the hard-wrapped authorize URL recovered.
     */
    var fullScreenReader: (suspend (sessionId: String) -> String?)? = null

    /** Fired once per transition into "waiting for input". */
    var onDetection: ((PromptDetection) -> Unit)? = null

    /**
     * Fires with the extracted OAuth URL when the Claude /login flow is on screen,
     * or null when it has cleared. Never logs the URL (it carries the auth code seam).
     */
    var onLoginDetected: ((sessionId: String, url: String?) -> Unit)? = null

    /**
     * Fires with the day count when Claude's own "Your login expires in N days ·
     * run /login to renew" banner is on screen, or null when it has cleared.
     *
     * Worth scraping even though [AccountService] reads the real deadline out of
     * `.credentials.json`: the banner is per-SESSION and appears in the pane the
     * user is looking at, while the credentials read is per-account and only
     * refreshes when the accounts list is loaded. It is also the only signal
     * that survives a login the app doesn't know about (an account logged in
     * from a shell). `days` inside the warning is null when the banner is
     * present but its count didn't parse — the warning still shows, just
     * without a number; a null WARNING means no banner on screen.
     */
    var onLoginExpiryWarning: ((sessionId: String, warning: LoginExpiryWarning?) -> Unit)? = null

    /** Fired on every quiescence check (WORKING / IDLE / UNKNOWN) so UI can update activity dots. */
    var onStateChange: ((sessionId: String, state: ClaudeState) -> Unit)? = null

    /** Suppress detections for [sessionId] for [millis] — use during that
     *  session's tmux redraws / reconnects. Never widen this back to all
     *  sessions: a redraw on one tab says nothing about the others. */
    fun suppressFor(sessionId: String, millis: Long) {
        suppressUntil[sessionId] = currentTimeMillis() + millis
    }

    private fun suppressed(sessionId: String): Boolean =
        currentTimeMillis() < (suppressUntil[sessionId] ?: 0L)

    /** Mark a session as using the Claude Code `Stop` hook for idle detection. */
    fun markHookActive(sessionId: String) { hookActiveSessions.add(sessionId) }

    /** Remove hook-active flag (session disconnected or hook watcher failed). */
    fun markHookInactive(sessionId: String) { hookActiveSessions.remove(sessionId) }

    /**
     * CAP=1: sessions for which an applied, fresh v2 hook event (`claude-remote-ev`) was seen
     * since they were attached in this process (set by the notify watcher, cleared by
     * [removeSession], [clearHookEvents] and [hookCapVeto]); the value is the device time of
     * the newest such event. For them the hooks drive working/ready and [parseClaudeWorking]
     * stays out: OMC's `thinking` segment only means "a thinking block within 30 s of the
     * render" and the HUD cache shows the PREVIOUS render, so it freezes at the end of a turn.
     * NOT the same as [hookActiveSessions], which only says the legacy Stop-marker watcher is live.
     */
    private val hookEventSessions = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Device time of the last terminal output chunk per session (the silence drop of CAP=1). */
    private val lastOutputAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Clock of [lastOutputAtMs]: the device clock; a test moves it with NotificationService's. */
    internal var outputClock: () -> Long = { currentTimeMillis() }

    /** A v2 hook event of [sessionId] that happened at device time [atMs]: CAP=1 (newest stamp kept). */
    fun markHookEvents(sessionId: String, atMs: Long = currentTimeMillis()) {
        hookEventSessions.merge(sessionId, atMs) { a, b -> maxOf(a, b) }
    }

    /** CAP=1 for [sessionId]; a [hookCapVeto] (hooks switched off on the server) ends it for good. */
    fun hasHookEvents(sessionId: String): Boolean {
        if (!hookEventSessions.containsKey(sessionId)) return false
        if (hookCapVeto?.invoke(sessionId) == true) {
            hookEventSessions.remove(sessionId)
            return false
        }
        return true
    }

    /** Device time of the newest v2 hook event that set CAP=1 for [sessionId], or null. */
    fun hookEventAtMs(sessionId: String): Long? = hookEventSessions[sessionId]

    /** CAP=0 for [sessionId] until its next fresh v2 event. */
    fun clearHookEvents(sessionId: String) { hookEventSessions.remove(sessionId) }

    /** True for a session whose server reports its hooks switched off (`hookev.off`): no CAP=1 then. */
    @Volatile var hookCapVeto: ((String) -> Boolean)? = null

    /**
     * Every screen classification of the quiescence check, also for hook-active sessions whose
     * [onStateChange] only hears APPROVAL: that a dialog is gone ends the notification hold
     * behind an announced hook approval.
     */
    @Volatile var onScreenSeen: ((sessionId: String, state: ClaudeState) -> Unit)? = null

    fun lastOutputAtMs(sessionId: String): Long? = lastOutputAt[sessionId]

    /**
     * Feed a chunk of terminal output. Always updates the recent-output buffer
     * (for context/usage parsing) and, unless the session uses hook-based
     * detection or is suppressed, resets the per-session quiescence timer.
     * Returns immediately; detection is async.
     */
    fun onOutput(sessionId: String, text: String) {
        lastOutputAt[sessionId] = outputClock()
        feedRecentOutput(sessionId, text)

        // Hook-active sessions still run the quiescence screen check, but in
        // APPROVAL-ONLY mode (see runIdleCheck). The Stop hook is authoritative
        // for end-of-turn (idle), but it CANNOT see a pending AskUserQuestion /
        // permission selector — those block MID-turn, the hook never fires, and
        // the old unconditional skip here meant APPROVAL_NEEDED was never
        // emitted for hook-active sessions: the chat stayed "Claude is
        // working…" while Claude sat waiting for an answer.
        if (suppressed(sessionId)) return

        val state = sessionStates.computeIfAbsent(sessionId) { SessionState() }
        state.recheckCount = 0 // fresh output → fresh retry budget
        // Atomic swap-and-cancel: onOutput (SSH reader thread) and
        // scheduleRecheck (detector scope) both install here, and a plain
        // read-cancel-write between them leaks a scheduled recheck that then
        // fires against a session the caller thought it had re-armed.
        val next = scope.launch {
            delay(QUIESCENCE_MS)
            runIdleCheck(sessionId)
        }
        state.pendingCheck.getAndSet(next)?.cancel()
    }

    private suspend fun runIdleCheck(sessionId: String) {
        val state = sessionStates[sessionId] ?: return
        // The quiescence check is OUTPUT-driven: while a question/selector sits
        // on screen there is NO further output, so a check eaten by the
        // suppress window, a transiently-null screenReader, or an UNKNOWN
        // classification used to be a PERMANENT miss ("I only find out Claude
        // asked something when I get suspicious and switch to Raw").
        // scheduleRecheck re-arms a bounded retry so a single bad sample
        // self-heals; an APPROVAL result also re-checks (unbounded, 3s cadence)
        // so the activity stays asserted against statusline WORKING clobbers
        // for as long as the dialog is actually on screen.
        if (suppressed(sessionId)) {
            scheduleRecheck(state, sessionId)
            return
        }
        val snapshot = screenReader?.invoke(sessionId)?.bottom(BOTTOM_ROWS)
        if (snapshot == null) {
            scheduleRecheck(state, sessionId)
            return
        }
        val classified = ScreenStateClassifier.classify(snapshot)

        // Login (/login OAuth) detection — cheap marker check on the bottom
        // snapshot, then a full de-wrapped read to recover the hard-wrapped
        // authorize URL. runIdleCheck runs per-session, so only this session's
        // login state is touched (null clears only when its own marker is gone).
        val bottomText = snapshot.rows.joinToString("\n") { it.text }
        if (bottomText.contains("Paste code here") || bottomText.contains("Browser didn't open")) {
            val full = fullScreenReader?.invoke(sessionId)
            val url = full?.let { LOGIN_URL_REGEX.find(it)?.value }
            onLoginDetected?.invoke(sessionId, url)
        } else {
            onLoginDetected?.invoke(sessionId, null)
        }

        // Expiry warning. Claude prints it in the session banner, which is near
        // the TOP of the screen and scrolls away, so unlike the login markers it
        // is read from the full screen when one is available. Nothing else in
        // the app sees it: it is terminal chrome, not transcript content, so a
        // user living in Chat view would never be warned at all.
        val expiryHaystack = fullScreenReader?.invoke(sessionId) ?: bottomText
        onLoginExpiryWarning?.invoke(sessionId, parseLoginExpiry(sessionId, expiryHaystack))

        when (classified) {
            ClaudeState.UNKNOWN -> scheduleRecheck(state, sessionId)
            ClaudeState.APPROVAL -> {
                state.recheckCount = 0
                scheduleRecheck(state, sessionId)
            }
            else -> {}
        }

        // Claude is visibly WORKING again → a new turn started. Re-arm the
        // notify latch so the NEXT idle/approval fires even when the user
        // never typed in this app (dismissed the notification, answered from
        // another client, …). Without this the latch stuck forever and the
        // session notified exactly once ("fires once, then never again").
        if (classified == ClaudeState.WORKING) state.waitingForInput = false

        // Approval-only mode for hook-active sessions: the hook + statusline own
        // WORKING/IDLE (screen-based idle is the flappy signal the hook replaced),
        // so the screen check contributes ONLY the one state they can't see — a
        // selector awaiting the user. APPROVAL never gets stuck from here: a
        // working statusline overrides it (orchestrator FIX 3 allows WORKING
        // over APPROVAL) and the Stop hook forces WAITING at end of turn. For a
        // CAP=1 session the statusline is out (parseClaudeWorking), so after an
        // answer given in another client or on another device APPROVAL lasts
        // until the next hook event (known limit); an answer sent from this app
        // sets WORKING (ClaudeControlService.noteSent).
        onScreenSeen?.invoke(sessionId, classified)
        if (sessionId in hookActiveSessions && classified != ClaudeState.APPROVAL) return

        onStateChange?.invoke(sessionId, classified)

        // Screen-state IDLE no longer raises a "ready for input" notification.
        // The rendered screen routinely LOOKS idle mid-turn — between a message
        // and the next tool call the input box is visible and the dark-red
        // working indicator hasn't repainted — which spammed false "Claude is
        // ready" alerts WHILE Claude was still working. The Claude Code Stop
        // hook (startNotifyWatcher) is now the SOLE authority for end-of-turn
        // "ready": it fires only when the turn genuinely ends. Screen-state
        // still drives the activity dot (onStateChange above) and still raises
        // APPROVAL — a selector genuinely needs the user, and the Stop hook
        // can't see a mid-turn AskUserQuestion / permission prompt.
        val promptType = when (classified) {
            ClaudeState.APPROVAL -> PromptType.APPROVAL_NEEDED
            else -> return
        }
        // Don't notify on startup prompt — only after user has interacted at least once.
        if (!state.userHasInteracted) return
        // Already notified; wait for user input to reset.
        if (state.waitingForInput) return
        // Cooldown against flapping.
        val now = currentTimeMillis()
        if (now - state.lastDetectionTime < COOLDOWN_MS) return

        state.waitingForInput = true
        state.lastDetectionTime = now
        // seq names THIS prompt. Two tool permissions inside one turn produce no
        // new assistant text between them, so a key built from the last message
        // id was identical for both and the second never notified.
        val seq = state.detectionSeq.incrementAndGet()
        // Names the source, so a second alert can be traced to the screen detector in the device log.
        FileLogger.log(TAG, "detection APPROVAL source=SCREEN seq=$seq for $sessionId")
        onDetection?.invoke(PromptDetection(sessionId, promptType, seq))
    }

    /**
     * Re-arm a delayed screen re-check. Bounded by [MAX_RECHECKS] consecutive
     * tries (reset whenever fresh output arrives or APPROVAL is confirmed) so a
     * disconnected/scrolled session doesn't poll the snapshot forever.
     */
    private suspend fun scheduleRecheck(state: SessionState, sessionId: String) {
        if (state.recheckCount >= MAX_RECHECKS) return
        state.recheckCount++
        val next = scope.launch {
            delay(RECHECK_MS)
            runIdleCheck(sessionId)
        }
        // Swap-and-cancel, but never cancel OUR OWN job: scheduleRecheck runs
        // inside the check that pendingCheck usually still points at, so an
        // unconditional cancel would cancel this very coroutine mid-check.
        // Anything else sitting there is a check that fresh output installed
        // while we were sampling the screen, and leaving it running would fire
        // a second check the caller never asked for.
        val displaced = state.pendingCheck.getAndSet(next)
        if (displaced !== currentCoroutineContext()[Job]) displaced?.cancel()
    }

    /** Reset the latch so the next idle transition will fire a detection. */
    fun onUserInput(sessionId: String) {
        val state = sessionStates.computeIfAbsent(sessionId) { SessionState() }
        state.waitingForInput = false
        state.userHasInteracted = true
    }

    /**
     * The statusline says Claude is actively working — re-arm the notify
     * latch (same rationale as the WORKING screen classification, but this
     * source flows through terminal output for EVERY session, including
     * background tabs whose screenReader returns null).
     */
    fun onClaudeWorking(sessionId: String) {
        sessionStates[sessionId]?.waitingForInput = false
    }

    /**
     * Treat the session as already-interacted. Called on session RESTORE /
     * reconnect: Claude may already be sitting idle waiting for input, and
     * the `userHasInteracted` startup guard (meant to silence the shell's
     * own prompt on a brand-new session) would otherwise swallow the first —
     * and only — notification until the user happened to type something.
     */
    fun markInteracted(sessionId: String) {
        sessionStates.computeIfAbsent(sessionId) { SessionState() }.userHasInteracted = true
    }

    fun removeSession(sessionId: String) {
        sessionStates.remove(sessionId)?.pendingCheck?.getAndSet(null)?.cancel()
        recentOutput.remove(sessionId)
        suppressUntil.remove(sessionId)
        hookEventSessions.remove(sessionId)
        lastOutputAt.remove(sessionId)
    }

    /** Feed a chunk to the rolling buffer used by context/usage parsers. */
    fun feedRecentOutput(sessionId: String, text: String) {
        val buf = recentOutput.computeIfAbsent(sessionId) { StringBuilder() }
        // The buffer is appended from the session's SSH reader thread and read
        // by the context/usage parsers on another — a StringBuilder mutated
        // while it is being copied out can throw or hand back a torn string.
        synchronized(buf) {
            buf.append(stripAnsi(text))
            if (buf.length > 2048) buf.delete(0, buf.length - 2048)
        }
    }

    /** Snapshot of the rolling buffer, taken under the buffer's own monitor. */
    private fun recentOutputText(sessionId: String): String? =
        recentOutput[sessionId]?.let { synchronized(it) { it.toString() } }

    // ---- Context / usage parsing (independent of prompt detection) ----

    fun parseContextPercent(sessionId: String, text: String): Int? {
        val stripped = recentOutputText(sessionId) ?: stripAnsi(text)

        CONTEXT_RATIO_REGEX.find(stripped)?.let { match ->
            val used = parseTokenCount(match.groupValues[1])
            val total = parseTokenCount(match.groupValues[2])
            if (total > 0) return ((used / total) * 100).toInt().coerceIn(0, 100)
        }
        // LAST match — the rolling buffer can hold several statusline renders;
        // the bottom-most is the current one.
        CONTEXT_PERCENT_REGEX.findAll(stripped).lastOrNull()?.let { match ->
            return (match.groupValues.getOrNull(1)?.toIntOrNull()
                ?: match.groupValues.getOrNull(2)?.toIntOrNull()
                ?: match.groupValues.getOrNull(3)?.toIntOrNull())
                ?.coerceIn(0, 100)
        }
        TOKENS_REMAINING_REGEX.find(stripped)?.let { match ->
            val remaining = parseTokenCount(match.groupValues[1])
            // Infer context window size from remaining tokens
            val total = when {
                remaining <= 200_000 -> 200_000.0
                remaining <= 1_000_000 -> 1_000_000.0
                else -> remaining * 1.5 // unknown window, estimate conservatively
            }
            if (remaining in 0.0..total) {
                return ((1.0 - remaining / total) * 100).toInt().coerceIn(0, 100)
            }
        }
        return null
    }

    fun parseUsage(sessionId: String, text: String): Map<String, Int>? {
        val stripped = recentOutputText(sessionId) ?: stripAnsi(text)
        val result = mutableMapOf<String, Int>()
        // LAST match, not first: recentOutput is a rolling buffer holding many
        // concatenated statusline renders (and possibly stale old-format
        // scrollback) — the bottom-most render is the current truth.
        SESSION_USAGE_REGEX.findAll(stripped).lastOrNull()?.let { m ->
            // Either capture group 1 (legacy '/usage' output) or 2 (OMC '5h:NN%').
            (m.groupValues.getOrNull(1)?.toIntOrNull()
                ?: m.groupValues.getOrNull(2)?.toIntOrNull())
                ?.let { pct -> result["session"] = pct.coerceIn(0, 100) }
        }
        WEEK_USAGE_REGEX.findAll(stripped).lastOrNull()?.let { m ->
            (m.groupValues.getOrNull(1)?.toIntOrNull()
                ?: m.groupValues.getOrNull(2)?.toIntOrNull())
                ?.let { pct -> result["week"] = pct.coerceIn(0, 100) }
        }
        // Reset times in total minutes — only captured when paired with the
        // OMC short-form, since /usage doesn't print them in this layout.
        SESSION_RESET_REGEX.findAll(stripped).lastOrNull()?.let { m ->
            resetToMinutes(m)?.let { result["session_reset_min"] = it }
        }
        WEEK_RESET_REGEX.findAll(stripped).lastOrNull()?.let { m ->
            resetToMinutes(m)?.let { result["week_reset_min"] = it }
        }
        return result.ifEmpty { null }
    }

    /** Total minutes from a reset match with optional (d, h, m) groups, or null
     *  if the parenthesised duration was empty. */
    private fun resetToMinutes(m: MatchResult): Int? {
        val d = m.groupValues.getOrNull(1)?.toIntOrNull() ?: 0
        val h = m.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
        val mins = m.groupValues.getOrNull(3)?.toIntOrNull() ?: 0
        val total = d * 1440 + h * 60 + mins
        return if (total > 0) total else null
    }

    /**
     * Working/idle from the OMC statusline, which flows through terminal output
     * in EVERY view (unlike the Stop hook, which can silently fail). The
     * rendered-screen classifier now also works in Chat for the active
     * single-pane session on Android (#75: emulator is kept composed under the
     * Chat overlay), but the statusline remains the ground truth for all other
     * cases (background tabs, desktop, grid panes).
     *
     * The statusline carries a state segment between the weekly-usage block and
     * `session:` only while Claude is active:
     *   working: `... wk:14%(10h52m) | thinking | session:6464m | ctx:42% ...`
     *   idle:    `... wk:14%(6d10h) | session:6m | ctx:6% ...`
     * Any non-empty segment there (thinking / a skill / compacting / …) means
     * working; going straight to `session:` means idle. Returns null when no
     * statusline is in the recent buffer (can't tell — leave activity as is),
     * and always for a CAP=1 session ([markHookEvents]): there the segment is
     * no evidence of work (`thinking` = a thinking block within 30 s of a render
     * that the HUD cache shows one frame late), so the hooks decide.
     */
    fun parseClaudeWorking(sessionId: String): Boolean? {
        // CAP=1: the hooks (and the optimistic WORKING of a submitted prompt) own the state.
        if (hasHookEvents(sessionId)) return null
        val s = recentOutputText(sessionId) ?: return null
        // recentOutput is a rolling buffer holding MANY concatenated statusline
        // renders. Take the LAST (current/bottom) one, not the first — otherwise
        // on a working→idle transition an older "thinking" render still in the
        // window would re-assert WORKING after the session went idle.
        val m = OMC_STATE_REGEX.findAll(s).lastOrNull() ?: return null
        return m.groupValues[1].replace("|", " ").trim().isNotEmpty()
    }

    private fun parseTokenCount(s: String): Double {
        val clean = s.replace(",", "").trim()
        return when {
            clean.endsWith("k", ignoreCase = true) -> clean.dropLast(1).toDoubleOrNull()?.times(1_000.0) ?: 0.0
            clean.endsWith("m", ignoreCase = true) -> clean.dropLast(1).toDoubleOrNull()?.times(1_000_000.0) ?: 0.0
            else -> clean.toDoubleOrNull() ?: 0.0
        }
    }

    // Every field is written on one thread and read on another (the notify latch
    // from the statusline path on the SSH reader thread, the check itself on the
    // detector scope), so each needs to be visible across them.
    private class SessionState {
        @Volatile var waitingForInput = false
        @Volatile var lastDetectionTime = 0L
        @Volatile var userHasInteracted = false
        val pendingCheck = java.util.concurrent.atomic.AtomicReference<Job?>(null)
        /** Consecutive scheduled re-checks since the last fresh output/APPROVAL. */
        @Volatile var recheckCount = 0
        /** Monotonic per-session detection counter — names one prompt occasion. */
        val detectionSeq = java.util.concurrent.atomic.AtomicLong(0L)
    }

    companion object {
        private const val TAG = "InputPromptDetector"
        /** What [ScreenStateClassifier] reads of the screen. */
        private const val BOTTOM_ROWS = 16
        /** How long to wait after the last output chunk before running an idle check. */
        private const val QUIESCENCE_MS = 1000L
        /** Minimum time between two detections on the same session. */
        private const val COOLDOWN_MS = 3000L
        /** Delay between screen re-checks when a check was eaten / confirmed APPROVAL. */
        private const val RECHECK_MS = 3000L
        /** Max consecutive re-checks without fresh output (≈15s of self-healing). */
        private const val MAX_RECHECKS = 5

        private val ANSI_REGEX = Regex("\u001B(?:\\[\\??[0-9;]*[a-zA-Z]|\\][^\u0007]*\u0007)")
        private val CONTEXT_RATIO_REGEX = Regex("([\\d,.]+[km]?)\\s*/\\s*([\\d,.]+[km]?)\\s*tokens", RegexOption.IGNORE_CASE)
        // Match Claude Code /usage output ("33% context", "context: 33%")
        // OR the OMC statusline at the bottom of every turn. OMC ≥4.15 renders
        // a progress bar between the label and the number — "ctx:[###----]26%"
        // — so the `\[[^\]]*\]` bar is OPTIONAL in every statusline pattern
        // below. Without it none of the scrapes matched after the plugin
        // update: the usage chips froze on old-format scrollback values and
        // the working/idle statusline detection went silent.
        private val CONTEXT_PERCENT_REGEX = Regex(
            "(\\d{1,3})%\\s*context|context[:\\s]+(\\d{1,3})%|ctx[:\\s]+(?:\\[[^\\]]*\\]\\s*)?(\\d{1,3})%",
            RegexOption.IGNORE_CASE
        )
        private val TOKENS_REMAINING_REGEX = Regex("([\\d,.]+[km]?)\\s*tokens?\\s*remaining", RegexOption.IGNORE_CASE)
        // Match both `/usage` command output ("Current session ... 33% used")
        // and the OMC statusline ("5h:33%(2h59m)"). OMC is what actually paints
        // on every turn — without this fallback the chip stays at '—' forever
        // unless the user explicitly runs /usage.
        private val SESSION_USAGE_REGEX = Regex(
            "Current session[\\s\\S]{0,50}?(\\d{1,3})%\\s*used|5h[:\\s]+(?:\\[[^\\]]*\\]\\s*)?(\\d{1,3})%",
            RegexOption.IGNORE_CASE
        )
        private val WEEK_USAGE_REGEX = Regex(
            "Current week[\\s\\S]{0,60}?(\\d{1,3})%\\s*used|wk[:\\s]+(?:\\[[^\\]]*\\]\\s*)?(\\d{1,3})%",
            RegexOption.IGNORE_CASE
        )
        // OMC also prints time-to-reset right after the percentage as
        // `(XhYm)` — e.g. `5h:33%(2h59m)`, `wk:73%(15h9m)`. We anchor each
        // reset capture to its own prefix so 5h's window doesn't get
        // confused with wk's.
        // Reset is rendered as (XdYhZm) with any field optional and absent
        // fields dropped — e.g. session "(2h27m)", week "(5d10h)" or "(45m)".
        // The old pattern required a trailing `m`, so "5d10h" never matched and
        // the week-reset chip stayed blank.
        private val SESSION_RESET_REGEX = Regex(
            "5h[:\\s]+(?:\\[[^\\]]*\\]\\s*)?\\d{1,3}%\\s*\\((?:(\\d+)d)?(?:(\\d+)h)?(?:(\\d+)m)?\\)",
            RegexOption.IGNORE_CASE
        )
        private val WEEK_RESET_REGEX = Regex(
            "wk[:\\s]+(?:\\[[^\\]]*\\]\\s*)?\\d{1,3}%\\s*\\((?:(\\d+)d)?(?:(\\d+)h)?(?:(\\d+)m)?\\)",
            RegexOption.IGNORE_CASE
        )
        // Captures the OMC statusline segment between the weekly-usage block and
        // `session:`. Non-empty → Claude is active. Single-line (no
        // DOT_MATCHES_ALL) so a wrapped statusline simply yields no match.
        private val OMC_STATE_REGEX = Regex(
            "wk:(?:\\[[^\\]]*\\]\\s*)?\\d{1,3}%\\([^)]*\\)\\s*\\|(.*?)session:",
            RegexOption.IGNORE_CASE
        )

        // Claude /login prints an OAuth authorize URL; recovered from the
        // de-wrapped full screen so the hard row-wrapping doesn't split it.
        private val LOGIN_URL_REGEX = Regex("""https://[^\s]*oauth/authorize[^\s]*""")

        /**
         * Claude's renewal banner: "Your login expires in 3 days · run /login to
         * renew", with "in 1 day" and "today"/"soon" variants.
         *
         * Matched loosely on purpose — this is scraped TUI chrome, not an API.
         * The anchor is "login expires" (plus the `/login` call-to-action as an
         * alternative anchor); the day count is optional so a reworded banner
         * still warns instead of going silent, which is the failure mode that
         * matters here.
         */
        private val LOGIN_EXPIRY_REGEX =
            Regex("""login\s+expires?\b|expires?\s+in\s+\d+\s+days?\s*[·|-]?\s*run\s+/login""", RegexOption.IGNORE_CASE)
        private val LOGIN_EXPIRY_DAYS_REGEX =
            Regex("""expires?\s+in\s+(\d+)\s+days?""", RegexOption.IGNORE_CASE)

        /** The banner as a warning, or null when it isn't on screen. */
        internal fun parseLoginExpiry(sessionId: String, screen: String): LoginExpiryWarning? {
            val text = stripAnsi(screen)
            if (!LOGIN_EXPIRY_REGEX.containsMatchIn(text)) return null
            val days = LOGIN_EXPIRY_DAYS_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
            return LoginExpiryWarning(sessionId, days)
        }

        fun stripAnsi(text: String): String = ANSI_REGEX.replace(text, "")

        private fun currentTimeMillis(): Long = System.currentTimeMillis()
    }
}

// The hints are the notification body the user reads when no assistant text
// could be resolved, and the Play action reads them aloud through a Czech TTS
// voice — so they are Czech, like the rest of the phone UI.
enum class PromptType(val displayHint: String) {
    INPUT_PROMPT("Claude \u010dek\u00e1 na vstup"),
    APPROVAL_NEEDED("Pot\u0159ebuje schv\u00e1len\u00ed"),
    PERMISSION_PROMPT("\u017d\u00e1dost o opr\u00e1vn\u011bn\u00ed"),
}

/** [seq] is a per-session monotonic counter naming this prompt occasion. */
data class PromptDetection(val sessionId: String, val type: PromptType, val seq: Long)
