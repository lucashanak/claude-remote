package com.clauderemote.session.service

import com.clauderemote.session.DialogView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the chat shows where Claude waits for an answer. No state at all = nobody looks (the plain "open the terminal" card). */
sealed interface DialogCardState {
    /** The first reading has not come back yet. */
    data object Reading : DialogCardState

    /** Not read: no connection, no room, a server the script does not run on. */
    data object Failed : DialogCardState

    /** Nothing waits on that screen any more. */
    data object Gone : DialogCardState

    /**
     * A dialog with the [token] its buttons carry. [phase] says which buttons work, [message] why the last tap did nothing;
     * [changed] = that tap met another dialog, and this is the new one.
     */
    data class Open(
        val token: DialogToken, val view: DialogView, val phase: Phase = Phase.IDLE, val message: String? = null, val changed: Boolean = false,
    ) : DialogCardState {
        val answers: Boolean get() = view !is DialogView.Unknown || view.refusable
    }

    enum class Phase {
        IDLE, SENDING,
        /** The answer may be on its way, or Claude does not react: no second Yes, only a No. */
        STUCK,
        /** Nobody knows whether it went: only the terminal can tell. */
        MAYBE,
        /** The own answer stands in the terminal, not sent: it is finished there. */
        TYPED,
    }
}

/**
 * The dialog cards of the sessions somebody looks at. A tap carries the token of the card it was made on ([answer]), never one read
 * later, and is never repeated: a dialog that changed is shown again and waits for a new tap.
 */
internal class DialogCards(
    private val scope: CoroutineScope,
    private val read: suspend (sessionId: String, periodic: Boolean) -> DialogScript.State?,
    private val step: suspend (sessionId: String, DialogToken, DialogAct) -> DialogScript.Reply,
    /** Emits when the app learns of another prompt of the session (a hook event, the screen detector). */
    private val prompts: (sessionId: String) -> Flow<Any?>,
    private val isBackground: () -> Boolean = { false },
    /** The screen of a session said to wait shows no dialog. */
    private val onGone: (sessionId: String) -> Unit = {},
) {
    private val _states = MutableStateFlow<Map<String, DialogCardState>>(emptyMap())
    val states: StateFlow<Map<String, DialogCardState>> = _states

    private val lock = Any()
    private val watchers = HashMap<String, Int>()
    /** Counts the steps of a session, at their start and end (odd = one runs): a reading that ran into one is dropped. */
    private val steps = HashMap<String, Int>()

    /** The dialog whose last answer has no certain end. It stays held, whatever its events or the pane's width, until it is seen gone. */
    private class Held(val token: DialogToken, val phase: DialogCardState.Phase, val message: String?)
    private val held = java.util.concurrent.ConcurrentHashMap<String, Held>()

    private fun stepsOf(id: String) = synchronized(lock) { steps[id] ?: 0 }

    /** Keeps the card of [sessionId] true while somebody looks at it; runs until cancelled. */
    suspend fun watch(sessionId: String) {
        synchronized(lock) { watchers.merge(sessionId, 1, Int::plus) }
        try {
            _states.update { if (sessionId in it) it else it + (sessionId to DialogCardState.Reading) }
            var prompt = prompts(sessionId).first()
            var asked = true
            var empty = 0
            while (true) {
                if (!isBackground()) {
                    val before = stepsOf(sessionId)
                    val got = read(sessionId, !asked)
                    // another prompt was announced while the screen was on its way: that reading says nothing about it
                    val now = prompts(sessionId).first()
                    if (now != prompt) { prompt = now; asked = true; empty = 0; continue }
                    if (before % 2 == 0 && before == stepsOf(sessionId)) {
                        // the hook of a question fires before the dialog is drawn: gone only when it is still not there
                        empty = if (got?.view is DialogView.Gone) empty + 1 else 0
                        if (empty != 1) show(sessionId, got)
                        if (empty == 2) onGone(sessionId)
                    }
                }
                val wait = when {
                    empty == 1 -> AGAIN_MS
                    empty > 1 -> GONE_POLL_MS
                    else -> POLL_MS
                }
                val next = withTimeoutOrNull(wait) { prompts(sessionId).first { it != prompt } }
                asked = next != null || empty == 1
                if (next != null) { prompt = next; empty = 0 }
            }
        } finally {
            val last = synchronized(lock) {
                (watchers.merge(sessionId, -1, Int::plus) == 0).also { if (it) watchers.remove(sessionId) }
            }
            if (last) _states.update { it - sessionId }
        }
    }

    /** A reading: the same dialog keeps what the card says about its last tap. */
    private fun show(id: String, got: DialogScript.State?) = put(id) { old ->
        when {
            got == null -> old.takeIf { it != DialogCardState.Reading } ?: DialogCardState.Failed
            got.view is DialogView.Gone -> DialogCardState.Gone.also { held.remove(id) }
            old is DialogCardState.Open && old.token == got.token -> old
            else -> opened(id, got)
        }
    }

    private fun opened(id: String, now: DialogScript.State, changed: Boolean = false, message: String? = null): DialogCardState.Open {
        val open = DialogCardState.Open(now.token, now.view, message = message, changed = changed)
        val h = held[id] ?: return open
        return when {
            now.token.sameDialog(h.token) -> open.copy(phase = h.phase, message = h.message, changed = false)
            // cut off or unreadable: that is no proof that the dialog is gone
            now.view is DialogView.Unknown -> if (open.answers) open.copy(phase = h.phase, message = h.message, changed = false) else open
            else -> open.also { held.remove(id) }
        }
    }

    private fun put(id: String, next: (DialogCardState?) -> DialogCardState) =
        _states.update { all -> if (synchronized(lock) { id in watchers }) all + (id to next(all[id])) else all }

    /** One tap on the card [shown]. Ignored while a step runs, or when that card has no such button. */
    fun answer(sessionId: String, shown: DialogCardState.Open, act: DialogAct) {
        if (!offered(shown, act)) return
        synchronized(lock) {
            val now = _states.value[sessionId] as? DialogCardState.Open ?: return
            if (now.phase == DialogCardState.Phase.SENDING) return
            steps.merge(sessionId, 1, Int::plus)
            _states.update { it + (sessionId to shown.copy(phase = DialogCardState.Phase.SENDING, message = null, changed = false)) }
        }
        scope.launch {
            var reply: DialogScript.Reply? = null
            val prompt = prompts(sessionId).first()
            var announced = false
            try {
                reply = step(sessionId, shown.token, act)
                announced = prompts(sessionId).first().let { it != null && it != prompt }
            } finally {
                synchronized(lock) { steps.merge(sessionId, 1, Int::plus) }
                val next = after(sessionId, shown, act, reply ?: DialogScript.Reply(DialogOutcome.MAYBE, null))
                put(sessionId) { if (next == DialogCardState.Gone && announced) DialogCardState.Reading else next }
            }
        }
    }

    private fun after(id: String, shown: DialogCardState.Open, act: DialogAct, reply: DialogScript.Reply): DialogCardState {
        val now = reply.state
        val outcome = reply.outcome ?: DialogOutcome.MAYBE
        if (outcome == DialogOutcome.SENT || now?.view is DialogView.Gone) held.remove(id)
        if (now?.view is DialogView.Gone) return DialogCardState.Gone
        if (outcome == DialogOutcome.SENT) {
            // it went: whatever stands there now is a new card, null = it did not come back
            return if (now == null) DialogCardState.Reading else DialogCardState.Open(now.token, now.view)
        }
        val phase = when (outcome) {
            DialogOutcome.MAYBE -> DialogCardState.Phase.MAYBE
            DialogOutcome.TYPED -> DialogCardState.Phase.TYPED
            // a tick closes nothing: what it did is on the card, and another one may go
            DialogOutcome.UNMOVED -> if (act is DialogAct.Toggle) DialogCardState.Phase.IDLE else DialogCardState.Phase.STUCK
            DialogOutcome.ALREADY -> DialogCardState.Phase.STUCK
            else -> DialogCardState.Phase.IDLE
        }
        if (phase != DialogCardState.Phase.IDLE) {
            // with the text in it the dialog reads otherwise than on the card
            val of = if (outcome == DialogOutcome.TYPED && now != null) now.token else shown.token
            held[id] = Held(of, phase, outcome.message)
        }
        // a refused No on a dialog that is held (somebody else answers just now) does not give its Yes back
        if (now == null || now.token == shown.token) {
            val still = held[id]?.takeIf { it.token.sameDialog(shown.token) }?.phase ?: phase
            return shown.copy(phase = still, message = outcome.message, changed = false)
        }
        return opened(id, now, changed = outcome == DialogOutcome.STALE, message = outcome.message.takeIf { outcome != DialogOutcome.STALE })
    }

    companion object {
        private const val POLL_MS = 5_000L
        private const val AGAIN_MS = 1_500L
        /** A question the transcript never closed (an abandoned turn) would be asked about for ever. */
        private const val GONE_POLL_MS = 30_000L

        fun endsWithBackslash(text: String) = text.trimEnd().endsWith('\\')

        /** What the buttons of [card] can send; the server checks it again. */
        fun offered(card: DialogCardState.Open, act: DialogAct): Boolean {
            if (card.phase != DialogCardState.Phase.IDLE && !(card.phase == DialogCardState.Phase.STUCK && act == DialogAct.No)) return false
            return when (val v = card.view) {
                is DialogView.Permission -> act == DialogAct.Yes && v.noYes == null || act == DialogAct.No
                is DialogView.Question -> when (act) {
                    is DialogAct.Pick -> !v.multi && v.options.any { it.n == act.n }
                    is DialogAct.Toggle -> v.multi && v.options.any { it.n == act.n }
                    // Claude takes a backslash and Enter for a new line
                    is DialogAct.Say -> act.n == v.ownAnswer && act.text.isNotBlank() && !endsWithBackslash(act.text)
                    DialogAct.Done -> v.multi
                    DialogAct.No -> true
                    else -> false
                }
                is DialogView.Review -> act == DialogAct.Submit || act == DialogAct.No
                is DialogView.Plan -> act == DialogAct.No
                is DialogView.Unknown -> act == DialogAct.No && v.refusable
                DialogView.Gone -> false
            }
        }
    }
}
