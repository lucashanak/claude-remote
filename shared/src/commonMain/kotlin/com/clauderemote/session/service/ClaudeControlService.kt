package com.clauderemote.session.service

import com.clauderemote.model.ClaudeEffort
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.ClaudeConfig
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.crp.codec.CrpInOnce
import com.clauderemote.session.service.crp.input.CrpInput
import com.clauderemote.session.service.crp.input.CrpInputText
import com.clauderemote.session.service.crp.input.InOutcome
import com.clauderemote.util.FileLogger
import com.clauderemote.util.Stopwatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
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
        val msg = "\r\n\u001B[31mNot connected — not sent. Try reconnecting.\u001B[0m\r\n"
        terminalIO.append(sessionId, msg)
        if (tabManager.activeTabId.value == sessionId) {
            onOutput(sessionId, msg)
        }
    }

    fun sendInput(sessionId: String, data: String) {
        typeUser(sessionId, data)
    }

    /** User input [data]; false (nothing sent, said so) without a route. */
    private fun typeUser(sessionId: String, data: String): Boolean {
        notifications.promptDetector.onUserInput(sessionId)
        // Try ET, then mosh, then SSH.
        val route = route(sessionId)
        if (route == null) {
            warnNoConnection(sessionId)   // kolo 5: never queued, never sent later
            return false
        }
        noteSent(sessionId, data)
        route.text(data)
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
        transportRoute(sessionId)?.bytes(data)
    }

    fun sendBytes(sessionId: String, data: ByteArray) {
        notifications.promptDetector.onUserInput(sessionId)
        val route = route(sessionId)
        if (route == null) { warnNoConnection(sessionId); return }
        noteSent(sessionId, String(data, Charsets.ISO_8859_1))
        route.bytes(data)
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

    /** Where a send for one session goes: both write paths of one transport. */
    internal class InputRoute(val text: (String) -> Unit, val bytes: (ByteArray) -> Unit)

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
        return transportRoute(sessionId)
    }

    /** The transport a send would ride, whatever the tab's state (see [route] for what may type into it). */
    private fun transportRoute(sessionId: String): InputRoute? {
        routeOverride?.let { return it(sessionId) }
        registry.et(sessionId)?.let { if (it.isConnected) return InputRoute(it::sendInput, it::sendBytes) }
        registry.mosh(sessionId)?.let { if (it.isConnected) return InputRoute(it::sendInput, it::sendBytes) }
        // Kolo 4 (adv N2): the SSH shell of an ET tab is only its carrier (a hidden bash whose output is dropped):
        // input never goes there
        if (registry.isEtCarrier(sessionId)) return null
        registry.ssh(sessionId)?.let { if (it.isConnected) return InputRoute(it::sendInput, it::sendBytes) }
        return null
    }

    private fun activeInput(sessionId: String): ((String) -> Unit)? = route(sessionId)?.text

    /**
     * Whether the session's transport is up — the staleness input of `ReplyGuard` for a reply sent over exec, kept as it
     * was (kolo 5: the replies are unchanged; typing into the tab also needs it ACTIVE, see [route]).
     */
    fun canDeliverNow(sessionId: String): Boolean = transportRoute(sessionId) != null || parkedDeliverable(sessionId)

    /**
     * A tab whose shell the background park let go is deliverable while its server's exec transport is up: the reply
     * goes over exec either way and the server checks it against the hook event log (wired by the orchestrator).
     */
    internal var parkedDeliverable: (String) -> Boolean = { false }

    /** Test seam: replaces the exec of [sendCheckedReply] ((serverId, command) -> stdout, null = failed). */
    internal var replyExecOverride: (suspend (String, String) -> String?)? = null

    /**
     * Type a reply into the session through one exec that first checks the server's hook event
     * log against [expect] ([ReplyGuard.serverCommand]). Not through the PTY: the check and the
     * keys must run in the same shell on the server. [approve]: a `y` / `n` dialog answer, sent
     * with its Enter in one tmux call. Returns null when sent, else why not: an exec that never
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

    suspend fun sendCheckedReplyTimed(
        sessionId: String,
        expect: ServerExpectation,
        text: String,
        approve: Boolean = false,
        emptyInput: Boolean = false,
    ): CheckedReply {
        val tab = tabManager.getTab(sessionId) ?: return CheckedReply(RefuseReason.NOT_CONNECTED)
        val cmd = ReplyGuard.serverCommand(tab.tmuxSessionName, expect, text, approve, emptyInput)
        val exec = replyExecOverride
        val out = try {
            inTurnOfChat(sessionId, tab.server.id) {
                if (exec != null) exec(tab.server.id, cmd) else registry.execRead(tab.server.id, cmd, totalMs = REPLY_EXEC_MS)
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
        val why = ReplyGuard.serverResult(out)
        if (why == null) {
            // What sendClaudeCommand does around a PTY send: the dot goes to WORKING, a dialog
            // hold ends, the detector re-arms.
            notifications.promptDetector.onUserInput(sessionId)
            noteSent(sessionId, text + "\r")
        }
        return CheckedReply(why, if (why == null) ReplyGuard.sentAtServerMs(out) else null)
    }


    /** False (nothing sent, said so) without a route. */
    fun sendClaudeCommand(sessionId: String, command: String): Boolean {
        val send = activeInput(sessionId)
        if (send == null) {
            warnNoConnection(sessionId)   // kolo 5: never queued, never sent later
            return false
        }
        FileLogger.log(TAG, "sendClaudeCommand: ${command.length} bytes to $sessionId")
        notifications.promptDetector.onUserInput(sessionId)
        noteSent(sessionId, command)
        send(command)
        return true
    }

    /**
     * Kolo 6 (adv M2, F5): one message of the input bar for ONE tab, fixed by the caller at the moment of the send (the
     * active tab may change during the typing). A slash command goes key by key, other text as body + Enter (see the
     * reasons at [sendSlashCommand] and in TerminalScreen). Without a route: one "not sent" line, and once a part did not
     * go, nothing after it goes — never an Enter alone.
     *
     * With crd-in on for the server the message goes as ONE frame through crd instead ([deliver], batch B6).
     */
    fun sendMessage(sessionId: String, text: String) {
        if (overCrd(sessionId)) return deliver(sessionId, text) { typeMessage(sessionId, text) }
        scope.launch {
            val typed = typing(sessionId) { typeMessage(sessionId, text) }
            if (typed != Typed.ALL) showTyped(outbound.begin(sessionId, text), typed)
        }
    }

    /** A slash-command chip or a snippet of the chat: like [sendMessage], but typed as one write with its Enter. */
    fun sendChatCommand(sessionId: String, text: String) {
        val type = { if (sendClaudeCommand(sessionId, text + "\r")) Typed.ALL else Typed.NOTHING }
        if (overCrd(sessionId)) return deliver(sessionId, text) { type() }
        type().let { if (it != Typed.ALL) showTyped(outbound.begin(sessionId, text), it) }
    }

    /** The Escape of the chat view. Every other Escape (terminal keys, the palette, "n", a login cancel) is [sendEscape]. */
    fun sendChatEscape(sessionId: String) {
        val type = { if (typeUser(sessionId, ClaudeConfig.escapeSequence())) Typed.ALL else Typed.NOTHING }
        if (overCrd(sessionId)) return deliver(sessionId, null) { type() }
        type().let { if (it != Typed.ALL) showTyped(outbound.begin(sessionId, null), it) }
    }

    /** `/limit-reset`: always typed into the terminal (R8), its caller has checked the tab's prompt just now. */
    fun typeIntoTerminal(sessionId: String, text: String) {
        scope.launch { typing(sessionId) { typeMessage(sessionId, text) } }
    }

    /** What of a message went into the tab's terminal; PART = some of it, but not its Enter. */
    private enum class Typed { ALL, PART, NOTHING }

    private suspend fun typeMessage(sessionId: String, text: String): Typed {
        if (text.startsWith("/") && !text.contains('\n') && text.length < 64) return sendSlashCommand(sessionId, text)
        if (!sendClaudeCommand(sessionId, text)) return Typed.NOTHING
        kotlinx.coroutines.delay(40)
        return if (sendClaudeCommand(sessionId, "\r")) Typed.ALL else Typed.PART
    }

    private fun showTyped(shown: ChatOutbound.Ticket, typed: Typed) = when (typed) {
        Typed.ALL -> shown.arrived()
        Typed.PART -> shown.maybe()
        Typed.NOTHING -> shown.notSent(ChatOutbound.NOT_CONNECTED)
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

    /** One tab's messages: [turn] = one at a time through crd, [typing] = messages being typed on today's path. */
    private class Lane {
        val turn = Mutex()
        val typing = MutableStateFlow(0)
    }

    private val lanes = java.util.concurrent.ConcurrentHashMap<String, Lane>()

    private fun laneOf(sessionId: String): Lane = lanes.getOrPut(sessionId) { Lane() }

    /**
     * The message joins the tab's queue: crd is ready, or a message sent through it has not ended yet (the order holds), or one of them
     * ended unclear (then nothing may be typed blind, see [typeToday]).
     */
    private fun overCrd(sessionId: String): Boolean {
        val serverId = tabManager.getTab(sessionId)?.server?.id ?: return false
        return crdInput?.ready(serverId) == true || lanes[sessionId]?.turn?.isLocked == true ||
            outbound.unclear(sessionId)
    }

    private suspend fun <T> typing(sessionId: String, block: suspend () -> T): T {
        val n = laneOf(sessionId).typing
        n.update { it + 1 }
        try { return block() } finally { n.update { it - 1 } }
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
     * for it might answer a dialog that was not there.
     */
    private fun deliver(sessionId: String, text: String?, stageA: suspend () -> Typed) {
        val age = stopwatch.start()
        val ttlMs = if (text == null) CrpInOnce.ESCAPE_EXP_MS else CrpInOnce.TEXT_EXP_MS
        val left = { ttlMs - age() }
        val shown = outbound.begin(sessionId, text, crd = true)
        val lane = laneOf(sessionId)
        // UNDISPATCHED up to the lock: two messages sent one after the other queue in that order
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!takeTurn(lane, ttlMs)) {
                shown.notSent(ChatOutbound.reasonOf(CrpInOnce.EXPIRED))
                return@launch
            }
            try {
                yield() // off the caller's (UI) thread
                lane.typing.first { it == 0 }
                deliverInTurn(sessionId, text, shown, left, stageA)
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

    private suspend fun deliverInTurn(sessionId: String, text: String?, shown: ChatOutbound.Ticket, left: () -> Long, stageA: suspend () -> Typed) {
        if (left() <= 0) return shown.notSent(ChatOutbound.reasonOf(CrpInOnce.EXPIRED)) // it waited (or the device slept) too long
        val tab = tabManager.getTab(sessionId) ?: return shown.arrived() // closed meanwhile: nothing to show it in
        val blob = if (text == null) CrpInputText.ESCAPE else CrpInputText.blobOf(text)
        val input = crdInput
        val outcome = if (blob == null || input == null || !mayUseCrd(tab) || !input.ready(tab.server.id)) InOutcome.NotHanded else {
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
        else -> showTyped(shown, stageA())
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

    /**
     * K12: a checked reply and a chat message of one tab never type at once. Without crd-in (and nothing left of it in the tab's
     * queue) [block] runs at once, as ever; a turn not had in time = nothing was sent.
     */
    private suspend fun <T> inTurnOfChat(sessionId: String, serverId: String, block: suspend () -> T): T {
        val lane = laneOf(sessionId)
        if (crdInput?.ready(serverId) != true && !lane.turn.isLocked) return block()
        if (!takeTurn(lane, REPLY_EXEC_MS)) throw ExecUnavailable(ExecUnavailableReason.GATE_TIMEOUT)
        try { return block() } finally { lane.turn.unlock() }
    }

    fun switchModel(sessionId: String, model: ClaudeModel) {
        scope.launch { sendSlashCommand(sessionId, ClaudeConfig.modelSwitchCommand(model)) }
    }

    fun switchModelForAllSessions(model: ClaudeModel) {
        tabManager.tabs.value.forEach { switchModel(it.id, model) }
    }

    fun switchEffort(sessionId: String, effort: ClaudeEffort) {
        scope.launch { sendSlashCommand(sessionId, ClaudeConfig.effortSwitchCommand(effort)) }
    }

    fun switchEffortForAllSessions(effort: ClaudeEffort) {
        tabManager.tabs.value.forEach { switchEffort(it.id, effort) }
    }

    /**
     * Type [command] as discrete keystrokes with small gaps, then Enter
     * after a longer pause — mirrors the chat input's slash-command send
     * path (TerminalScreen's PromptInputBar/ExpandedInput). Sending a slash
     * command as one burst (whole string + \n in a single write) is detected
     * by Claude's TUI as a paste: it lands as literal text in the prompt
     * ("//model opus") instead of driving the interactive picker, so nothing
     * actually switches. switchModel/switchEffort used to do exactly that.
     */
    private suspend fun sendSlashCommand(sessionId: String, command: String): Typed {
        command.forEachIndexed { i, ch ->
            // kolo 6 (F5): one "not sent", the rest and Enter stay
            if (!typeUser(sessionId, ch.toString())) return if (i == 0) Typed.NOTHING else Typed.PART
            kotlinx.coroutines.delay(15)
        }
        kotlinx.coroutines.delay(60)
        return if (typeUser(sessionId, "\r")) Typed.ALL else Typed.PART
    }

    /** Submit a pasted /login auth code: send the code, then a separate Enter so
     *  Claude's prompt doesn't treat code+CR as one paste (which won't submit). */
    fun submitLoginCode(sessionId: String, code: String) {
        scope.launch {
            if (!typeUser(sessionId, code)) return@launch   // kolo 6: no Enter alone
            kotlinx.coroutines.delay(120)
            typeUser(sessionId, "\r")
        }
    }

    /** Trigger Claude's /login flow on [sessionId] (types it char-by-char like a
     *  real slash command so the TUI doesn't treat it as a paste). */
    fun sendLoginCommand(sessionId: String) {
        scope.launch { sendSlashCommand(sessionId, "/login") }
    }

    fun sendEscape(sessionId: String) {
        sendInput(sessionId, ClaudeConfig.escapeSequence())
    }
}
