package com.clauderemote.session.service

import com.clauderemote.session.service.crp.codec.CrpInOnce
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** One message of the chat field (or a key, [key] its name: [text] null) that is on its way, or did not certainly arrive. */
class OutgoingMessage internal constructor(val id: Long, val text: String?, val state: State, val reason: String? = null, val key: String = "Esc") {
    enum class State {
        /** No answer yet (shown only after [ChatOutbound.SHOW_AFTER_MS]). */
        SENDING,
        /** Not delivered, for sure. */
        NOT_SENT,
        /** It may have been typed: only the user can tell, from the transcript. */
        MAYBE,
    }

    /** Never the content: this may end up in a log line. */
    override fun toString(): String = "OutgoingMessage($id, len=${text?.length ?: 0}, $state)"
}

/**
 * What the chat shows of its own messages (batch B6, R10), per session id, in memory only. Nothing here ever sends anything: a
 * message that did not arrive goes back to the field by the user's own hand.
 */
class ChatOutbound internal constructor(private val scope: CoroutineScope) {
    private val _state = MutableStateFlow<Map<String, List<OutgoingMessage>>>(emptyMap())
    val state: StateFlow<Map<String, List<OutgoingMessage>>> = _state.asStateFlow()

    private val ids = AtomicLong(0)

    /** Session id → its messages of crd's queue that may sit in Claude's field, see [unclear]. */
    private val unclear = ConcurrentHashMap<String, Set<Long>>()

    /**
     * A message sent while crd was the way ended "Možná došlo", and since then neither did the user settle it here nor did crd deliver
     * another text (it types only into an empty field). Its text may still wait in Claude's field, so nothing may be typed blind.
     */
    internal fun unclear(sessionId: String): Boolean = unclear.containsKey(sessionId)

    /** crd delivered a text: the field was empty before it. The notes in the strip stay. */
    internal fun fieldWasEmpty(sessionId: String) { unclear.remove(sessionId) }

    /** One message from its hand-over to its result; end it with exactly one of the three calls. */
    internal inner class Ticket(private val sessionId: String, private val text: String?, private val crd: Boolean, private val key: String) {
        private val id = ids.incrementAndGet()
        private val showing: Job = scope.launch {
            delay(SHOW_AFTER_MS)
            put(OutgoingMessage.State.SENDING, null)
        }
        private var ended = false

        private fun put(state: OutgoingMessage.State, reason: String?) = synchronized(this) {
            if (ended) return@synchronized
            if (state != OutgoingMessage.State.SENDING) { ended = true; showing.cancel() }
            // an Escape (no text) leaves nothing in the field
            if (crd && text != null && state == OutgoingMessage.State.MAYBE) unclear.compute(sessionId) { _, ids -> ids.orEmpty() + id }
            val m = OutgoingMessage(id, text, state, reason, key)
            _state.update { all -> all + (sessionId to (all[sessionId].orEmpty().filter { it.id != id } + m)) }
        }

        fun arrived() {
            synchronized(this) { ended = true; showing.cancel() }
            drop(sessionId, id)
        }

        fun notSent(reason: String) = put(OutgoingMessage.State.NOT_SENT, reason)

        fun maybe() = put(OutgoingMessage.State.MAYBE, null)

        /** Nothing is lost with it, so its note goes by itself. */
        fun empty() {
            notSent(EMPTY)
            scope.launch { delay(EMPTY_MS); drop(sessionId, id) }
        }

        /** Its text is in Claude's field without the Enter, for a dialog opened meanwhile: nothing may be typed behind it blind. */
        fun stayed() {
            if (text != null) unclear.compute(sessionId) { _, ids -> ids.orEmpty() + id }
            put(OutgoingMessage.State.NOT_SENT, STAYED)
        }
    }

    /** [crd] = the message is in crd's queue ([ClaudeControlService]), whatever way it takes in the end. */
    internal fun begin(sessionId: String, text: String?, crd: Boolean = false, key: String = "Esc"): Ticket = Ticket(sessionId, text, crd, key)

    /** An empty message; one note at a time, or they would push the others out of the strip. */
    internal fun refuseEmpty(sessionId: String) {
        _state.value[sessionId].orEmpty().filter { it.reason == EMPTY }.forEach { drop(sessionId, it.id) }
        begin(sessionId, null, key = "").empty()
    }

    /** The user took the message back or threw it away. */
    fun drop(sessionId: String, id: Long) {
        unclear.computeIfPresent(sessionId) { _, ids -> (ids - id).ifEmpty { null } }
        _state.update { all ->
            val left = all[sessionId]?.filter { it.id != id } ?: return@update all
            if (left.isEmpty()) all - sessionId else all + (sessionId to left)
        }
    }

    /** The tab is gone. */
    internal fun forget(sessionId: String) {
        unclear.remove(sessionId)
        _state.update { it - sessionId }
    }

    companion object {
        const val SHOW_AFTER_MS = 500L

        const val EMPTY = "zpráva je prázdná"
        const val EMPTY_MS = 5_000L

        const val NOT_CONNECTED = "session není připojená"

        /** The tab's terminal goes through crd and only the terminal view holds it. */
        const val TERMINAL_HIDDEN = "z chatu to teď poslat nejde, otevři terminál"

        /** The tab's terminal over crd refused the keys; the line above it says why. */
        const val TERMINAL_REFUSED = "terminál klávesy zrovna nebere"

        const val STAYED = "Claude se mezitím zeptal, text zůstal v jeho vstupu neodeslaný"

        /** A command for all sessions was not typed into some of them. */
        internal fun skippedTabs(hidden: Int, asking: List<String>): String = listOfNotNull(
            "$hidden× není terminál zobrazený".takeIf { hidden > 0 }, asking.joinToString(", ", prefix = "čeká dialog: ").takeIf { asking.isNotEmpty() },
        ).joinToString(", ", prefix = "vynechané záložky: ")

        const val OLD_INPUT = "staré spojení ještě dobíhá, zkus to za chvíli"

        const val EARLIER_UNCLEAR = "předchozí zpráva možná došla, nejdřív ji vyřiď (Vrátit do pole nebo Zahodit)"

        /** Why the daemon refused, in the user's words. */
        internal fun reasonOf(code: String): String = when (code) {
            "E_DIALOG" -> "Claude čeká na odpověď v dialogu"
            "E_DRAFT" -> "ve vstupu Claude je rozepsaný text, otevři terminál"
            "E_PANE_CMD" -> "v session teď neběží Claude"
            "E_NO_SESSION" -> "session na serveru není"
            CrpInOnce.EXPIRED -> "vypršel čas na doručení"
            "E_NO_PROMPT", "E_PANE_MODE" -> "vstup Claude teď není vidět, otevři terminál"
            "E_BUSY" -> "server má plnou frontu zpráv"
            "E_OFF", "E_SHUTDOWN", "E_TMUX_SOCKET" -> "server teď zprávy nepřijímá"
            "E_IN_SIZE" -> "zpráva je moc dlouhá"
            else -> "server ji odmítl"
        }

        /** A message put back into the field never overwrites what is being written there. */
        fun restoredInto(draft: String, text: String): String = if (draft.isBlank()) text else draft.trimEnd() + "\n" + text
    }
}
