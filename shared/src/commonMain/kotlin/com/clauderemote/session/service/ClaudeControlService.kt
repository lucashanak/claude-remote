package com.clauderemote.session.service

import com.clauderemote.model.ClaudeEffort
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.ClaudeConfig
import com.clauderemote.session.DialogView
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.crp.codec.CrpInOnce
import com.clauderemote.session.service.crp.input.CrpInput
import com.clauderemote.session.service.crp.input.CrpInputText
import com.clauderemote.session.service.crp.input.InOutcome
import com.clauderemote.session.service.crp.term.CrpTermKeys
import com.clauderemote.session.service.term.CrdTermLink
import com.clauderemote.util.FileLogger
import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

// Preserve the exact log tag the moved bodies used while they lived in
// SessionOrchestrator, so device-log lines are byte-identical.
private const val TAG = "SessionOrchestrator"

/**
 * A bracketed paste (`ESC[200~` … `ESC[201~`, or to the very end when split across sends): its CR/LF
 * are text, not Enter. `\z`, not `$`: `$` also matches before a final line terminator, which left the
 * trailing CR of a split paste outside the match as a submit.
 */
private val BRACKETED_PASTE = Regex("\u001b\\[200~[\\s\\S]*?(?:\u001b\\[201~|\\z)")

/**
 * User input delivery (mosh-first, ssh-fallback) and the Claude slash-command control surface (model/effort switching,
 * /login flow, escape). A COORDINATOR service composing the already-extracted
 * services. Extracted verbatim from SessionOrchestrator: the ordering, timing
 * (the char-by-char slash-command pacing) and mosh-first/ssh-fallback order are
 * unchanged — a pure move so the public API and runtime behavior stay identical.
 *
 * [onOutput] bridges to the facade's `onTerminalOutput` callback so the "not sent"
 * banner still echoes to the active tab.
 */
private const val REPLY_EXEC_MS = 8_000L

/** A dialog's step walks to its option key by key, each one checked. */
private const val DIALOG_STEP_MS = 20_000L
private const val DIALOG_READ_MS = 8_000L

/** The screen read of a pending approval, while a message waits for it. */
private const val SCREEN_EXEC_MS = 3_000L

private const val SHIFT_TAB = "\u001b[Z"

/** What the chat calls a key of [ClaudeControlService.sendChatKey] that did not go. */
private val KEY_NAMES = mapOf(
    "\u001b" to "Esc", "\r" to "Enter", "\t" to "Tab", SHIFT_TAB to "Shift+Tab", "\u0003" to "Ctrl+C", "\u0004" to "Ctrl+D",
    "\u001b[A" to "Šipka nahoru", "\u001b[B" to "Šipka dolů", "\u001b[C" to "Šipka doprava", "\u001b[D" to "Šipka doleva",
    "\u001bc" to "Reset terminal",
)

/** The keys that can say yes to a dialog: Enter, Shift+Tab and whatever is typed as text (a digit, "y"). */
private fun mayApprove(key: String) = key == "\r" || key == SHIFT_TAB || key.none { it < ' ' }

internal class ClaudeControlService(
    private val scope: CoroutineScope,
    private val registry: ConnectionRegistry,
    private val tabManager: TabManager,
    private val status: StatusService,
    private val notifications: NotificationService,
    private val terminalIO: TerminalIOService,
    private val onOutput: (String, String) -> Unit,
) {
    /**
     * Kolo 5 (decision of the lead): input for a tab without a deliverable route is NEVER sent later — no queue. Three
     * rounds showed a delayed send cannot be made safe (the prompt token is gone after a loss, the UI sends keys as
     * "messages", order, a killed process). It is dropped and the terminal says so.
     */
    private fun warnNoConnection(sessionId: String) {
        // B7: a line of ours would spoil the image tmux keeps; the bar above the terminal speaks for a crd tab
        if (registry.crdTabs?.notSent(sessionId) == true) return
        val msg = "\r\n\u001B[31mNot connected — not sent. Try reconnecting.\u001B[0m\r\n"
        terminalIO.append(sessionId, msg)
        if (tabManager.activeTabId.value == sessionId) {
            onOutput(sessionId, msg)
        }
    }

    fun sendInput(sessionId: String, data: String) {
        if (CrpTermKeys.hovers(data)) hover(sessionId, data) else typeUser(sessionId, data, hold = !dialogOpen(sessionId), typed = true)
    }

    /** The pointer rests or moves over the terminal: nobody types. Nothing waits for it, no state changes, and nothing tells of a lost one. */
    private fun hover(sessionId: String, data: String) {
        val send = { route(sessionId)?.hover?.invoke(data); Unit }
        registry.crdTabs?.hovers(sessionId, send) ?: send()
    }

    /**
     * User input [data]; false (nothing sent, said so) without a route, or when the terminal refused it. [hold] and [typed]: as in
     * [CrdTermLink.text]; what the app composes itself never waits for a screen, but whatever can answer a dialog is `typed`.
     */
    private fun typeUser(sessionId: String, data: String, hold: Boolean = false, typed: Boolean = false): Boolean {
        registry.crdTabs?.typed(sessionId)
        // Try ET, then mosh, then SSH.
        val route = route(sessionId)
        if (route == null) {
            warnNoConnection(sessionId)   // kolo 5: never queued, never sent later
            return false
        }
        return hand(sessionId, data, route) { lost -> route.text(data, hold, typed, lost) }
    }

    /**
     * Gives [data] to its terminal by [send]. Only a key it took changes the session ([noteSent], the latch of the prompt detector), and
     * only after it was given: WORKING takes the terminal of an answered dialog off the display. Refused (false), the dialog, its terminal
     * and the reason above it stay. Taken but lost later, the session gets its state back, unless something has changed it since.
     */
    private fun hand(sessionId: String, data: String, route: InputRoute, send: (lost: () -> Unit) -> Boolean): Boolean {
        val lock = Any()
        var lost = false // maybe before [send] returns
        var undo = {}
        if (!send { synchronized(lock) { lost = true; undo() } }) {
            if (route.crd == null) warnNoConnection(sessionId) // a crd link says why above its terminal
            return false
        }
        synchronized(lock) {
            if (lost) return true
            val detector = notifications.promptDetector
            detector.onUserInput(sessionId)
            val before = status.stateOf(sessionId)
            val event = detector.hookEventAtMs(sessionId)
            noteSent(sessionId, data)
            val after = status.stateOf(sessionId)
            undo = { if (detector.hookEventAtMs(sessionId) == event) status.giveBack(sessionId, before, after) }
        }
        return true
    }

    /**
     * Kolo 6 (regression of kolo 5): the terminal emulator's OWN answers to the program (DA, CPR, XTVERSION … — tmux asks
     * at every attach) are no user input: they go whenever the tab's transport is up, also before the tab is ACTIVE
     * again (the answer comes one round trip after the attach, inside a reconnect), and never print "not sent". Not
     * counted as typing (no activity, no prompt-detector reset). The platforms hand them in apart from the keys
     * (Termux: the emulator's own output; JediTerm: `sendBytes(…, userInput = false)`).
     */
    fun sendTerminalReply(sessionId: String, data: ByteArray) {
        val over = routeOverride
        if (over != null) { over(sessionId)?.bytes?.invoke(data); return }
        registry.terminal(sessionId)?.reply(data)
    }

    fun sendBytes(sessionId: String, data: ByteArray) {
        val hold = !dialogOpen(sessionId)
        registry.crdTabs?.typed(sessionId)
        val route = route(sessionId)
        if (route == null) { warnNoConnection(sessionId); return }
        hand(sessionId, String(data, Charsets.ISO_8859_1), route) { lost -> route.bytes(data, hold, typed = true, lost) }
    }

    /**
     * The optimistic WORKING of a send. Without hook events for the session every send sets it, as
     * before (the statusline corrects it). With them (CAP=1) the statusline is out, so only a
     * submitted prompt (Enter: a CR outside a bracketed paste, not Shift+Enter's `ESC CR`; a LF is
     * a newline in the draft) starts work: Escape, arrows, digits and typing a draft do not, or the
     * dot would stay "Working" until the next hook `stop`, which an interrupt never sends. The
     * silence watch then ends a WORKING that no `stop` will end.
     * At an APPROVAL a printable key or a lone Escape answers the dialog (a digit, `y`, Escape =
     * deny); an escape SEQUENCE (arrows, terminal replies such as OSC or a focus report) does not.
     * No hook reports that answer: it starts work too, ends the notification hold behind the
     * dialog, and after a deny the silence watch brings the dot to ready.
     */
    private fun noteSent(sessionId: String, data: String) {
        val typed = data.replace(BRACKETED_PASTE, "")
        val answersDialog = status.currentActivity(sessionId) == SessionActivity.APPROVAL_NEEDED &&
            (data == "\u001b" || (!data.startsWith("\u001b") && typed.any { it == '\r' || it >= ' ' }))
        // Also without CAP=1 (a hook approval announced from an event too old for CAP, or CAP ended
        // since): only a hold behind an announced hook approval reads it, so without hooks it is a no-op.
        if (answersDialog) notifications.noteDialogAnswered(sessionId)
        if (!notifications.promptDetector.hasHookEvents(sessionId)) {
            status.updateActivity(sessionId, SessionActivity.WORKING)
            return
        }
        val submitted = typed.replace("\u001b\r", "").indexOf('\r') >= 0
        if (!submitted && !answersDialog) return
        status.updateActivity(sessionId, SessionActivity.WORKING)
        notifications.armSilenceWatch(sessionId)
    }

    /** Where a send for one session goes: both write paths of one transport, false = not taken (ET and mosh take all). */
    internal class InputRoute(
        val text: (String) -> Boolean, val bytes: (ByteArray) -> Boolean, val crd: CrdTermLink? = null, val hover: (String) -> Unit = { text(it) },
    ) {
        fun text(data: String, hold: Boolean, typed: Boolean, lost: () -> Unit): Boolean = if (crd != null) crd.text(data, hold, typed, lost) else text(data)
        fun bytes(data: ByteArray, hold: Boolean, typed: Boolean, lost: () -> Unit): Boolean = if (crd != null) crd.bytes(data, hold, typed, lost) else bytes(data)
    }

    /** Test seam: replaces the transport lookup below (a unit test has no live ET/mosh/SSH). */
    internal var routeOverride: ((String) -> InputRoute?)? = null

    /** The active input target for a session: ET, then mosh, then SSH (null if
     *  none is connected). Keeps every send path routing to the same transport —
     *  an ET session's carrier SSH shell is idle, so a send that goes there
     *  instead of to ET vanishes. */
    private fun route(sessionId: String): InputRoute? {
        // Kolo 5 (adv N3, N4): only an ACTIVE tab has a route. While it reconnects its new shell is a bare login shell
        // until the attach (a message typed then ran as a command in $HOME), and an ET client left from before a
        // hand-off to autoReconnect is no terminal of the tab. (A session without a tab has no transport either.)
        val status = tabManager.getTab(sessionId)?.status
        if (status != null && status != com.clauderemote.model.SessionStatus.ACTIVE) return null
        // B7: a crd tab off the display has no gen to type into
        registry.crdTabs?.let { if (it.holds(sessionId) && !it.onDisplay(sessionId)) return null }
        return transportRoute(sessionId)
    }

    /** The transport a send would ride, whatever the tab's state (see [route] for what may type into it). */
    private fun transportRoute(sessionId: String): InputRoute? {
        routeOverride?.let { return it(sessionId) }
        return registry.terminal(sessionId)?.let { InputRoute(it::text, it::bytes, (it as? ConnectionRegistry.CrdLink)?.crd, it::hover) }
    }

    /**
     * Whether the session's transport is up — the staleness input of `ReplyGuard` for a reply sent over exec, kept as it
     * was (kolo 5: the replies are unchanged; typing into the tab also needs it ACTIVE, see [route]).
     */
    fun canDeliverNow(sessionId: String): Boolean = registry.crdTabs?.holds(sessionId) == true || transportRoute(sessionId) != null || parkedDeliverable(sessionId)

    /**
     * A tab whose shell the background park let go is deliverable while its server's exec transport is up: the reply
     * goes over exec either way and the server checks it against the hook event log (wired by the orchestrator).
     */
    internal var parkedDeliverable: (String) -> Boolean = { false }

    /** Test seam: replaces the exec of [sendCheckedReply] ((serverId, command) -> stdout, null = failed); a dialog answer is the script on stdin. */
    internal var replyExecOverride: (suspend (String, String) -> String?)? = null

    /**
     * Type a reply into the session through one exec that first checks the server's hook event
     * log against [expect] ([ReplyGuard.serverCommand]). Not through the PTY: the check and the
     * keys must run in the same shell on the server. [approve]: a `y` / `n` dialog answer, sent
     * on stdin ([StdinScript]): the check of a "yes" outgrows an exec request. Returns null when sent, else why not: an exec that never
     * ran fails closed, one that broke off after it started may have sent the keys.
     */
    suspend fun sendCheckedReply(
        sessionId: String,
        expect: ServerExpectation,
        text: String,
        approve: Boolean = false,
        emptyInput: Boolean = false,
    ): RefuseReason? = sendCheckedReplyTimed(sessionId, expect, text, approve, emptyInput).why

    /** [why] as [sendCheckedReply]; [serverAtMs] = when the server pressed Enter (only with `emptyInput`), else null. */
    data class CheckedReply(val why: RefuseReason?, val serverAtMs: Long? = null)

    /**
     * [onStdin]: the command goes on stdin also for a text: it may be longer than an exec request, and a lost answer is always
     * [RefuseReason.MAYBE_SENT], never "not verifiable". [once]: see [ReplyGuard.serverCommand].
     */
    suspend fun sendCheckedReplyTimed(
        sessionId: String,
        expect: ServerExpectation,
        text: String,
        approve: Boolean = false,
        emptyInput: Boolean = false,
        onStdin: Boolean = approve,
        once: ReplyGuard.Once? = null,
    ): CheckedReply {
        val tab = tabManager.getTab(sessionId) ?: return CheckedReply(RefuseReason.NOT_CONNECTED)
        val cmd = ReplyGuard.serverCommand(tab.tmuxSessionName, expect, text, approve, emptyInput, once)
        val exec = replyExecOverride
        var oldInput = false
        val out = try {
            inTurnOfChat(sessionId) {
                // the server checks the dialog this answer goes to, not the next one, where the old input would land
                oldInput = registry.oldInputPending(tab)
                when {
                    oldInput -> null
                    exec != null -> exec(tab.server.id, cmd)
                    onStdin -> registry.execRun(tab.server.id, StdinScript.EXEC, stdin = StdinScript.stdin(cmd), totalMs = REPLY_EXEC_MS)?.stdout
                    else -> registry.execRead(tab.server.id, cmd, totalMs = REPLY_EXEC_MS)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ExecUnavailable) {
            FileLogger.log(TAG, "checked reply exec failed for $sessionId: ${e.reason}")
            return CheckedReply(when (e.reason) {
                // the command never started
                ExecUnavailableReason.NOT_UP, ExecUnavailableReason.GATE_TIMEOUT, ExecUnavailableReason.REFUSED ->
                    RefuseReason.NOT_VERIFIABLE
                ExecUnavailableReason.TIMEOUT, ExecUnavailableReason.IO -> RefuseReason.MAYBE_SENT
            })
        } catch (e: Exception) {
            FileLogger.log(TAG, "checked reply exec failed for $sessionId: ${e.message}")
            return CheckedReply(RefuseReason.MAYBE_SENT)
        }
        if (oldInput) return CheckedReply(RefuseReason.OLD_INPUT)
        val why = if (onStdin && out != null) ReplyGuard.stdinResult(out) else ReplyGuard.serverResult(out)
        if (why == null) {
            // What sendClaudeCommand does around a PTY send: the dot goes to WORKING, a dialog
            // hold ends, the detector re-arms.
            notifications.promptDetector.onUserInput(sessionId)
            noteSent(sessionId, text + "\r")
        }
        return CheckedReply(why, if (why == null) ReplyGuard.sentAtServerMs(out) else null)
    }

    /** Whether some device has already typed the message [once] into this session; null = the server did not say. */
    suspend fun typedBefore(sessionId: String, once: ReplyGuard.Once): Boolean? {
        val tab = tabManager.getTab(sessionId) ?: return null
        val cmd = ReplyGuard.claimCommand(once)
        return try {
            val exec = replyExecOverride
            ReplyGuard.claimResult(if (exec != null) exec(tab.server.id, cmd) else registry.execRead(tab.server.id, cmd, totalMs = REPLY_EXEC_MS))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.log(TAG, "claim of a voice item for $sessionId not read: ${(e as? ExecUnavailable)?.reason ?: e::class.simpleName}")
            null
        }
    }

    /** Test seam: replaces the exec of the dialog card ((serverId, script) -> stdout, null = no route). */
    internal var dialogExecOverride: (suspend (String, String) -> String?)? = null

    /** The dialog on the tab's screen right now ([DialogScript]); null = not read. A [periodic] reading may be skipped. */
    internal suspend fun readDialog(sessionId: String, periodic: Boolean): DialogScript.State? {
        val tab = tabManager.getTab(sessionId) ?: return null
        return try {
            dialogExec(tab.server.id, DialogScript.read(tab.tmuxSessionName), DIALOG_READ_MS, periodic)?.let { DialogScript.parse(it).state }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.log(TAG, "dialog of $sessionId not read: ${(e as? ExecUnavailable)?.reason ?: e.message}")
            null
        }
    }

    /**
     * One step of the dialog card in the dialog [token] names. Checked by the server alone: the prompt the app knows of may be the
     * screen detector's, which has no hook event to check. Only a step after which no dialog is left counts as input
     * ([noteSent]): in the middle of several questions, or with the next dialog already there, Claude still waits.
     */
    internal suspend fun dialogStep(sessionId: String, token: DialogToken, act: DialogAct): DialogScript.Reply {
        val tab = tabManager.getTab(sessionId)
        if (tab == null || !canDeliverNow(sessionId)) return DialogScript.Reply(DialogOutcome.OFFLINE, null)
        val before = status.promptTokens.current(sessionId)?.prompt
        var oldInput = false
        val reply = try {
            val out = inTurnOfChat(sessionId) {
                oldInput = registry.oldInputPending(tab)   // as for a checked reply
                if (oldInput) null else dialogExec(tab.server.id, DialogScript.step(tab.tmuxSessionName, token, act), DIALOG_STEP_MS, periodic = false)
            }
            if (out == null) DialogScript.Reply(if (oldInput) DialogOutcome.OLD_INPUT else DialogOutcome.OFFLINE, null) else DialogScript.parse(out)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ExecUnavailable) {
            DialogScript.Reply(
                when (e.reason) {
                    // the script never started
                    ExecUnavailableReason.NOT_UP, ExecUnavailableReason.GATE_TIMEOUT, ExecUnavailableReason.REFUSED -> DialogOutcome.FAILED
                    ExecUnavailableReason.TIMEOUT, ExecUnavailableReason.IO -> DialogOutcome.MAYBE
                },
                null,
            )
        } catch (e: Exception) {
            FileLogger.log(TAG, "dialog step in $sessionId failed: ${e.message}")
            DialogScript.Reply(DialogOutcome.MAYBE, null)
        }
        // never what the dialog says or what was written
        FileLogger.log(TAG, "Dialog step ${act::class.simpleName} in $sessionId (${token.event}): ${reply.outcome}, now ${reply.state?.kind?.name}")
        if (reply.outcome == DialogOutcome.SENT && reply.state?.view is DialogView.Gone) {
            // the hook of the next dialog may have come while the step ran: that one still waits, and its card reads it
            val now = status.promptTokens.current(sessionId)?.prompt
            if (now == null || now == before) dialogAnswered(sessionId)
        }
        return reply
    }

    /** The tab still says a dialog waits, but its screen shows none: answered in the terminal or elsewhere, which no hook reports. */
    internal fun dialogGone(sessionId: String) {
        if (status.currentActivity(sessionId) == SessionActivity.APPROVAL_NEEDED) dialogAnswered(sessionId)
    }

    private fun dialogAnswered(sessionId: String) {
        notifications.promptDetector.onUserInput(sessionId)
        noteSent(sessionId, "\r")
    }

    /** stdout of [script], null = no route; what did not come back whole is told by [DialogScript.parse]. */
    private suspend fun dialogExec(serverId: String, script: String, totalMs: Long, periodic: Boolean): String? {
        dialogExecOverride?.let { return it(serverId, script) }
        return registry.execRun(
            serverId, StdinScript.EXEC, stdin = StdinScript.stdin(script), totalMs = totalMs,
            kind = if (periodic) ExecKind.POLL else ExecKind.SHORT, periodic = periodic,
        )?.stdout
    }


    /**
     * False (nothing sent, said so) without a route, or when the terminal refused it. All that goes this way is meant for what the terminal
     * shows now, so it is `typed`: the mode button (Shift+Tab), Enter and "y" of the bar are keys the user presses over the terminal, and the text
     * of a message and its Enter belong into the box. Shift+Tab approves an edit and a plan, an Enter anything.
     */
    fun sendClaudeCommand(sessionId: String, command: String): Boolean {
        val route = route(sessionId)
        if (route == null) {
            warnNoConnection(sessionId)   // kolo 5: never queued, never sent later
            return false
        }
        FileLogger.log(TAG, "sendClaudeCommand: ${command.length} bytes to $sessionId")
        return hand(sessionId, command, route) { lost -> route.text(command, hold = false, typed = true, lost) }
    }

    /**
     * Kolo 6 (adv M2, F5): one message of the input bar for ONE tab, fixed by the caller at the moment of the send (the
     * active tab may change during the typing). A slash command goes key by key, other text as body + Enter (see the
     * reasons at [sendSlashCommand] and in TerminalScreen). Without a route: one "not sent" line, and once a part did not
     * go, nothing after it goes — never an Enter alone.
     *
     * With crd-in on for the server the message goes as ONE frame through crd instead ([deliver], batch B6).
     *
     * An empty one is told unsent: its bare Enter could answer a dialog the app does not know of.
     */
    fun sendMessage(sessionId: String, text: String) =
        if (text.isBlank()) outbound.refuseEmpty(sessionId) else deliver(sessionId, text) { typeMessage(sessionId, text) }

    /** A slash-command chip or a snippet of the chat: like [sendMessage], but typed as one write with its Enter. */
    fun sendChatCommand(sessionId: String, text: String) = deliver(sessionId, text) {
        when {
            dialogWaits(sessionId) -> Typed.DIALOG
            sendClaudeCommand(sessionId, text + "\r") -> Typed.ALL
            else -> Typed.NOTHING
        }
    }

    /** The Escape of the chat view. Every other Escape (terminal keys, the palette, "n", a login cancel) is [sendChatKey] or [sendEscape]. */
    fun sendChatEscape(sessionId: String) = deliver(sessionId, null) { typeKey(sessionId, ClaudeConfig.escapeSequence()) }

    /**
     * One key the user picked outside the terminal (special keys, control bar, palette): typed into the tab's terminal in its turn.
     * A crd tab off the display has no terminal to type into: its Escape goes through crd, its Enter as a checked answer of the dialog,
     * a command as a message; any other key is told unsent in the chat, like Shift+Tab at a dialog (it would approve an edit).
     * It may wait for its turn: a key that can approve goes only while the tab shows the same dialog, or none, as at the press.
     */
    fun sendChatKey(sessionId: String, key: String) {
        val escape = ClaudeConfig.escapeSequence()
        when {
            key.length > 1 && key.endsWith("\r") -> sendChatCommand(sessionId, key.dropLast(1))
            key == escape && terminalHidden(sessionId) -> sendChatEscape(sessionId)
            else -> {
                val age = stopwatch.start()
                val shown = outbound.begin(sessionId, null, key = KEY_NAMES[key] ?: "Klávesa")
                val seen = seenNow(sessionId)
                scope.launch(start = CoroutineStart.UNDISPATCHED) { keyInTurn(sessionId, key, seen, shown, age) }
            }
        }
    }

    /**
     * What the tab showed when a key was pressed: [prompt] for the checked answer, [dialog] = one was open, since [sinceMs]. [token]
     * tells one dialog from another: [prompt] is an instruction once the session waits for input, also while the token of a dialog
     * that went away without a hook event is still there.
     */
    private class Seen(val prompt: PromptFingerprint?, val token: PromptFingerprint?, val dialog: Boolean, val sinceMs: Long?)

    private fun seenNow(sessionId: String): Seen {
        val activity = status.currentActivity(sessionId)
        val token = status.promptTokens.current(sessionId)?.prompt
        return Seen(ReplyGuard.promptShown(token, activity), token, dialogOpen(sessionId), status.activitySinceMs(sessionId))
    }

    /** No dialog then and none now, or still the same one (its hook event may have joined the prompt the screen gave). */
    private fun stillShown(sessionId: String, seen: Seen): Boolean {
        val now = seenNow(sessionId)
        if (!seen.dialog || !now.dialog) return seen.dialog == now.dialog
        val same = if (seen.token == null) now.token == null else status.promptTokens.current(sessionId)?.names(seen.token.key) == true
        return same && seen.sinceMs == now.sinceMs
    }

    private suspend fun keyInTurn(sessionId: String, key: String, seen: Seen, shown: ChatOutbound.Ticket, age: () -> Long) = try {
        var answers = false
        val (had, _) = inTurn(sessionId, CrpInOnce.ESCAPE_EXP_MS) {
            yield() // off the caller's (UI) thread
            answers = key == "\r" && terminalHidden(sessionId)
            when {
                age() >= CrpInOnce.ESCAPE_EXP_MS -> { answers = false; shown.notSent(ChatOutbound.reasonOf(CrpInOnce.EXPIRED)) }
                mayApprove(key) && !stillShown(sessionId, seen) -> {
                    answers = false
                    if (dialogOpen(sessionId)) showTyped(sessionId, shown, Typed.DIALOG) else shown.notSent(RefuseReason.PROMPT_CHANGED.message)
                }
                answers -> Unit
                key == SHIFT_TAB && dialogWaits(sessionId) -> showTyped(sessionId, shown, Typed.DIALOG)
                else -> showTyped(sessionId, shown, typeKey(sessionId, key))
            }
        }
        if (!had) shown.notSent(ChatOutbound.reasonOf(CrpInOnce.EXPIRED))
        else if (answers) when (val why = answerDialog(sessionId, seen.prompt)) { // it takes the turn itself
            null -> shown.arrived()
            RefuseReason.MAYBE_SENT -> shown.maybe()
            else -> shown.notSent(why.message)
        } else Unit
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        FileLogger.log(TAG, "chat key to $sessionId: ${e::class.simpleName}")
        shown.maybe()
    }

    /** The checked "yes" to the prompt the tab showed at the press ([ReplyGuard]); null = sent (wired by the orchestrator). */
    internal var answerDialog: suspend (String, PromptFingerprint?) -> RefuseReason? = { _, _ -> RefuseReason.NOT_VERIFIABLE }

    /** `/limit-reset`: always typed into the terminal (R8), its caller has checked the tab's prompt just now. */
    fun typeIntoTerminal(sessionId: String, text: String) = deliver(sessionId, text, crd = false) { typeMessage(sessionId, text) }

    /** The tab's terminal goes through crd and is off the display: nothing can be typed into it ([route]). */
    private fun terminalHidden(sessionId: String): Boolean =
        registry.crdTabs?.let { it.holds(sessionId) && !it.onDisplay(sessionId) } == true

    /** Claude waits in a dialog, as far as the app knows: whatever carries an Enter would answer it. */
    internal fun dialogOpen(sessionId: String): Boolean =
        status.currentActivity(sessionId) == SessionActivity.APPROVAL_NEEDED ||
            status.promptTokens.current(sessionId)?.prompt?.kind.let { it == PromptKind.PERMISSION || it == PromptKind.QUESTION }

    /**
     * [dialogOpen], checked on the screen: a dialog refused or answered on another terminal leaves no hook event, and the tab would
     * take no message until the next one. A screen that cannot be read counts as the dialog.
     */
    private suspend fun dialogWaits(sessionId: String): Boolean {
        if (!dialogOpen(sessionId)) return false
        val tab = tabManager.getTab(sessionId) ?: return false
        val cmd = ReplyGuard.inputBoxCommand(tab.tmuxSessionName)
        val exec = replyExecOverride
        val out = try {
            if (exec != null) exec(tab.server.id, cmd) else registry.execRead(tab.server.id, cmd, totalMs = SCREEN_EXEC_MS)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.log(TAG, "dialog check failed for $sessionId: ${e.message}")
            null
        }
        return !ReplyGuard.inputBoxShown(out)
    }

    /** What of a message went into the tab's terminal; PART = some of it, but not its Enter; DIALOG = nothing, DIALOG_PART = PART, for a dialog is open. */
    private enum class Typed { ALL, PART, NOTHING, DIALOG, DIALOG_PART }

    /** A key that may say yes says what the terminal showed, like one of the keyboard; an Escape or an arrow goes in any case. */
    private fun typeKey(sessionId: String, key: String): Typed = if (typeUser(sessionId, key, typed = mayApprove(key))) Typed.ALL else Typed.NOTHING

    private suspend fun typeMessage(sessionId: String, text: String): Typed {
        if (text.startsWith("/") && !text.contains('\n') && text.length < 64) return sendSlashCommand(sessionId, text)
        if (dialogWaits(sessionId)) return Typed.DIALOG
        if (!sendClaudeCommand(sessionId, text)) return Typed.NOTHING
        kotlinx.coroutines.delay(40)
        if (dialogWaits(sessionId)) return Typed.DIALOG_PART
        return if (sendClaudeCommand(sessionId, "\r")) Typed.ALL else Typed.PART
    }

    private fun whyNothing(sessionId: String): String = when {
        terminalHidden(sessionId) -> ChatOutbound.TERMINAL_HIDDEN
        route(sessionId)?.crd != null -> ChatOutbound.TERMINAL_REFUSED
        else -> ChatOutbound.NOT_CONNECTED
    }

    private fun showTyped(sessionId: String, shown: ChatOutbound.Ticket, typed: Typed) = when (typed) {
        Typed.ALL -> shown.arrived()
        Typed.PART -> shown.maybe()
        Typed.NOTHING -> shown.notSent(whyNothing(sessionId))
        Typed.DIALOG -> shown.notSent(ChatOutbound.reasonOf("E_DIALOG"))
        Typed.DIALOG_PART -> shown.stayed()
    }

    // ---- chat messages through crd (batch B6, R8–R10) ----

    /** What the chat shows of its messages on their way. */
    val outbound = ChatOutbound(scope)

    /** The crd way (wired by the orchestrator); null or not ready = every message takes today's path. */
    @Volatile internal var crdInput: CrpInput? = null

    /** Measures a chat message's age from the moment the user pressed send (tests put a virtual one in). */
    internal var stopwatch: Stopwatch = Stopwatch.SYSTEM

    /** The tab's session may not be found under its name now (a rename without a certain answer): no IN at all. */
    @Volatile internal var nameUncertain: (ClaudeSession) -> Boolean = { false }

    /** A tab that is not ACTIVE, yet its session is known to live and nothing is happening to it (R9; wired by the orchestrator). */
    @Volatile internal var reachableWhileDown: (ClaudeSession) -> Boolean = { false }

    /** One tab's messages, typed or through crd, one at a time ([turn]); [crd] = the last one queued was crd's. */
    private class Lane {
        val turn = Mutex()
        @Volatile var crd = false
    }

    private val lanes = java.util.concurrent.ConcurrentHashMap<String, Lane>()

    private fun laneOf(sessionId: String): Lane = lanes.getOrPut(sessionId) { Lane() }

    /**
     * The message is one of crd's queue: crd is ready, or a message sent through it has not ended yet, or one of them ended unclear
     * (then nothing may be typed blind, see [typeToday]).
     */
    private fun overCrd(sessionId: String, lane: Lane): Boolean {
        val serverId = tabManager.getTab(sessionId)?.server?.id
        return (serverId != null && crdInput?.ready(serverId) == true) || (lane.turn.isLocked && lane.crd) || outbound.unclear(sessionId)
    }

    /** The tab is closed for good. */
    fun forgetChat(sessionId: String) {
        lanes.remove(sessionId)
        outbound.forget(sessionId)
    }

    /**
     * One message ([text]; null = Escape) in the tab's turn: through crd when it is ready, else (or when not one byte of it went in)
     * [stageA], today's typing, which itself refuses a tab that is not ACTIVE. Sent once: after an unclear end nothing follows but
     * the note in the chat. Its age counts from here, the user's press: one older than 10 s (an Escape 4 s) goes by no way any more,
     * for it might answer a dialog that was not there. [crd] false = by the terminal only.
     */
    private fun deliver(sessionId: String, text: String?, crd: Boolean = true, stageA: suspend () -> Typed) {
        val age = stopwatch.start()
        val ttlMs = if (text == null) CrpInOnce.ESCAPE_EXP_MS else CrpInOnce.TEXT_EXP_MS
        val left = { ttlMs - age() }
        val lane = laneOf(sessionId)
        lane.crd = overCrd(sessionId, lane)
        val shown = outbound.begin(sessionId, text, crd = lane.crd)
        // UNDISPATCHED up to the lock: two messages sent one after the other queue in that order
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!takeTurn(lane, ttlMs)) {
                shown.notSent(ChatOutbound.reasonOf(CrpInOnce.EXPIRED))
                return@launch
            }
            try {
                yield() // off the caller's (UI) thread
                deliverInTurn(sessionId, text, shown, left, crd, stageA)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                FileLogger.log(TAG, "chat message to $sessionId: ${e::class.simpleName}")
                shown.maybe()
            } finally {
                lane.turn.unlock()
            }
        }
    }

    private suspend fun deliverInTurn(sessionId: String, text: String?, shown: ChatOutbound.Ticket, left: () -> Long, crd: Boolean, stageA: suspend () -> Typed) {
        if (left() <= 0) return shown.notSent(ChatOutbound.reasonOf(CrpInOnce.EXPIRED)) // it waited (or the device slept) too long
        val tab = tabManager.getTab(sessionId) ?: return shown.arrived() // closed meanwhile: nothing to show it in
        val blob = if (text == null) CrpInputText.ESCAPE else CrpInputText.blobOf(text)
        val input = crdInput.takeIf { crd }
        val outcome = if (blob == null || input == null || !mayUseCrd(tab) || !input.ready(tab.server.id)) InOutcome.NotHanded else {
            if (registry.oldInputPending(tab)) return shown.notSent(ChatOutbound.OLD_INPUT)
            val hookBefore = notifications.promptDetector.hookEventAtMs(sessionId)
            notifications.promptDetector.onUserInput(sessionId)
            input.send(tab.server.id, tab.tmuxSessionName, blob, left()).also {
                // the hooks may have told the turn's start (or its end) before the INACK came: then they know better
                if (it == InOutcome.Applied && notifications.promptDetector.hookEventAtMs(sessionId) == hookBefore) {
                    noteSent(sessionId, if (text == null) ClaudeConfig.escapeSequence() else text + "\r")
                }
            }
        }
        if (tabManager.getTab(sessionId) == null) return shown.arrived()
        when (outcome) {
            InOutcome.Applied -> { if (text != null) outbound.fieldWasEmpty(sessionId); shown.arrived() }
            is InOutcome.Unknown -> shown.maybe()
            InOutcome.NotHanded -> typeToday(sessionId, text, shown, left, stageA)
            is InOutcome.Refused -> {
                val why = ChatOutbound.reasonOf(outcome.code)
                val active = tabManager.getTab(sessionId)?.status == SessionStatus.ACTIVE
                if (active && CrpInOnce.REFUSED_STAGE_A[outcome.code] == true) typeToday(sessionId, text, shown, left, stageA) else shown.notSent(why)
            }
        }
    }

    /** Today's way of a message of the queue. It types blind, so only a message that is still fresh and has nothing unclear before it. */
    private suspend fun typeToday(sessionId: String, text: String?, shown: ChatOutbound.Ticket, left: () -> Long, stageA: suspend () -> Typed) = when {
        left() <= 0 -> shown.notSent(ChatOutbound.reasonOf(CrpInOnce.EXPIRED))
        // an Escape has no Enter: it cannot send what waits in the field
        text != null && outbound.unclear(sessionId) -> shown.notSent(ChatOutbound.EARLIER_UNCLEAR)
        else -> showTyped(sessionId, shown, stageA())
    }

    private fun mayUseCrd(tab: ClaudeSession): Boolean =
        !nameUncertain(tab) && (tab.status == SessionStatus.ACTIVE ||
            (status.currentActivity(tab.id) != SessionActivity.APPROVAL_NEEDED && reachableWhileDown(tab)))

    /** False = not had within [maxMs]. */
    private suspend fun takeTurn(lane: Lane, maxMs: Long): Boolean {
        var had = false // not the block's result: the time may run out right after the lock was had
        withTimeoutOrNull(maxMs) { lane.turn.lock(); had = true }
        return had
    }

    /** [block] in the tab's turn; false and null when the turn was not had within [maxMs]. */
    private suspend fun <T> inTurn(sessionId: String, maxMs: Long, block: suspend () -> T): Pair<Boolean, T?> {
        val lane = laneOf(sessionId)
        if (!takeTurn(lane, maxMs)) return false to null
        try { return true to block() } finally { lane.turn.unlock() }
    }

    /** K12: a checked reply and a chat message of one tab never type at once; a turn not had in time = nothing was sent. */
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> inTurnOfChat(sessionId: String, block: suspend () -> T): T {
        val (had, result) = inTurn(sessionId, REPLY_EXEC_MS, block)
        if (!had) throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT)
        return result as T
    }

    fun switchModel(sessionId: String, model: ClaudeModel) {
        if (model.isLocal) return // no /model name for it: "/model default" would switch to another one
        sendCommand(sessionId, ClaudeConfig.modelSwitchCommand(model))
    }

    /** A command of the app's own controls: through crd like a message, else key by key. */
    private fun sendCommand(sessionId: String, command: String) = deliver(sessionId, command) { sendSlashCommand(sessionId, command) }

    fun switchModelForAllSessions(model: ClaudeModel) {
        if (model.isLocal) return
        toAll(ClaudeConfig.modelSwitchCommand(model)) { switchModel(it, model) }
    }

    fun switchEffort(sessionId: String, effort: ClaudeEffort) = sendCommand(sessionId, ClaudeConfig.effortSwitchCommand(effort))

    fun switchEffortForAllSessions(effort: ClaudeEffort) {
        toAll(ClaudeConfig.effortSwitchCommand(effort)) { switchEffort(it, effort) }
    }

    /**
     * B7: a crd tab off the display is not attached for this. Where only typing is left and it cannot be done (such a tab, or a dialog is
     * open), the tab is left out and the user is told: how many are hidden, which ones wait in a dialog.
     */
    private fun toAll(command: String, type: (String) -> Unit) {
        val crd = registry.crdTabs
        var hidden = 0
        val asking = ArrayList<String>()
        for (tab in tabManager.tabs.value) when {
            crdInput?.ready(tab.server.id) == true -> type(tab.id)
            terminalHidden(tab.id) -> hidden++
            dialogOpen(tab.id) -> asking += tab.tabTitle
            else -> type(tab.id)
        }
        val shownIn = tabManager.activeTabId.value ?: return
        if (hidden > 0) crd?.skipped(shownIn, hidden)
        if (hidden > 0 || asking.isNotEmpty()) outbound.begin(shownIn, null, key = command).notSent(ChatOutbound.skippedTabs(hidden, asking))
    }

    /**
     * Type [command] as discrete keystrokes with small gaps, then Enter
     * after a longer pause — mirrors the chat input's slash-command send
     * path (TerminalScreen's PromptInputBar). Sending a slash
     * command as one burst (whole string + \n in a single write) is detected
     * by Claude's TUI as a paste: it lands as literal text in the prompt
     * ("//model opus") instead of driving the interactive picker, so nothing
     * actually switches. switchModel/switchEffort used to do exactly that.
     */
    private suspend fun sendSlashCommand(sessionId: String, command: String): Typed {
        var i = 0
        while (i < command.length) {
            // a digit alone picks an option of a dialog
            if (dialogWaits(sessionId)) return if (i == 0) Typed.DIALOG else Typed.DIALOG_PART
            val next = command.offsetByCodePoints(i, 1) // half of a surrogate pair is no character
            // kolo 6 (F5): one "not sent", the rest and Enter stay
            if (!typeUser(sessionId, command.substring(i, next), typed = true)) return if (i == 0) Typed.NOTHING else Typed.PART
            i = next
            kotlinx.coroutines.delay(15)
        }
        kotlinx.coroutines.delay(60)
        if (dialogWaits(sessionId)) return Typed.DIALOG_PART
        return if (typeUser(sessionId, "\r", typed = true)) Typed.ALL else Typed.PART
    }

    /**
     * Submit a pasted /login auth code: the code, then a separate Enter so Claude's prompt doesn't treat code+CR as one paste (which
     * won't submit). Null = sent, else why not, for the login card: the code itself is shown nowhere else. Never through crd: its
     * daemon types only into the empty input box, which the login screen does not have.
     */
    suspend fun submitLoginCode(sessionId: String, code: String): String? {
        if (code.isBlank()) return "Nedošlo: kód je prázdný"
        // not the caller's scope: a card that goes away must not cut the Enter off
        return scope.async {
            val (had, typed) = inTurn(sessionId, CrpInOnce.TEXT_EXP_MS) {
                when {
                    dialogWaits(sessionId) -> Typed.DIALOG
                    !typeUser(sessionId, code, typed = true) -> Typed.NOTHING // kolo 6: no Enter alone
                    else -> {
                        kotlinx.coroutines.delay(120)
                        if (dialogWaits(sessionId)) Typed.DIALOG_PART else if (typeUser(sessionId, "\r", typed = true)) Typed.ALL else Typed.PART
                    }
                }
            }
            when {
                !had -> "Nedošlo: " + ChatOutbound.reasonOf(CrpInOnce.EXPIRED)
                typed == Typed.ALL -> null
                typed == Typed.DIALOG -> "Nedošlo: " + ChatOutbound.reasonOf("E_DIALOG")
                typed == Typed.NOTHING -> "Nedošlo: " + whyNothing(sessionId)
                else -> "Kód je možná napsaný, ale neodeslaný, dokonči ho v terminálu"
            }
        }.await()
    }

    /** Trigger Claude's /login flow on [sessionId]. */
    fun sendLoginCommand(sessionId: String) = sendCommand(sessionId, "/login")

    fun sendEscape(sessionId: String) {
        sendInput(sessionId, ClaudeConfig.escapeSequence())
    }
}
