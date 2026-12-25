package com.clauderemote.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import com.clauderemote.session.service.RefuseReason
import com.clauderemote.session.service.ReplyGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal sealed interface ReplyOutcome {
    data object Sending : ReplyOutcome
    data object Sent : ReplyOutcome
    data class Refused(val why: RefuseReason) : ReplyOutcome
}

/**
 * The inbox's half-written answers and what became of the sent ones, kept outside the Velín (App holds it): scrolling a
 * card away, another tab or another screen loses neither. A draft is keyed by the session and its prompt
 * ([InboxItem.key]), so a text never turns up under another question by itself; a result by the one wait it answered
 * ([InboxItem.wait]), so a new question never shows the result of an earlier one. [scope] is the UI's own (Main) and outlives the screen.
 */
internal class VelinReplies(private val scope: CoroutineScope) {
    private data class Draft(val sessionId: String, val text: String, val seq: Long)

    private val drafts = mutableStateMapOf<String, Draft>()
    private var seq = 0L

    /** The answer on its way for a wait; a result that finds another one, or none, came too late. */
    private val running = mutableMapOf<String, Any>()

    val outcomes = mutableStateMapOf<String, ReplyOutcome>()

    /** Waits answered from here: one that then leaves the inbox was not "vyřízeno jinde". */
    val answeredHere = mutableStateListOf<String>()

    fun draft(item: InboxItem): String = drafts[item.key]?.text.orEmpty()

    fun setDraft(item: InboxItem, text: String) {
        if (text.isEmpty()) drafts.remove(item.key) else drafts[item.key] = Draft(item.sessionId, text, ++seq)
    }

    /** What was being written to an earlier question of the same session, offered while the field of [item] is empty. */
    fun leftover(item: InboxItem): String? =
        if (draft(item).isNotEmpty()) null
        else drafts.values.filter { it.sessionId == item.sessionId && it.text.isNotBlank() }.maxByOrNull { it.seq }?.text

    fun takeLeftover(item: InboxItem) {
        val text = leftover(item) ?: return
        forgetDrafts(item.sessionId)
        setDraft(item, text)
    }

    /** [send] gets the callback for the result (any thread; null = sent). A second answer while one is on its way is dropped. */
    fun answer(item: InboxItem, reply: ReplyGuard.Reply, send: (onResult: (RefuseReason?) -> Unit) -> Unit) {
        val key = item.wait
        if (outcomes[key] == ReplyOutcome.Sending) return
        outcomes[key] = ReplyOutcome.Sending
        val mine = Any()
        running[key] = mine
        if (key !in answeredHere) answeredHere.add(key)
        send { why ->
            scope.launch {
                val typed = why == null || why == RefuseReason.MAYBE_SENT || why == RefuseReason.TYPED_NOT_SENT
                if (typed && reply == ReplyGuard.Reply.TEXT) forgetDrafts(item.sessionId)
                if (running[key] !== mine) return@launch // the item left the inbox meanwhile: nobody's result
                running.remove(key)
                outcomes[key] = if (why == null) ReplyOutcome.Sent else ReplyOutcome.Refused(why)
                // Only a reply that surely went nowhere lets the item count as "answered elsewhere" later.
                if (!typed && why != RefuseReason.ALREADY_ANSWERED) answeredHere.remove(key)
            }
        }
    }

    /**
     * [waits] is the whole inbox now: the outcome of any other wait is history, also of one that ended while no Velín
     * was open. The drafts stay, for [leftover].
     */
    fun inboxIs(waits: Set<String>) {
        outcomes.keys.retainAll(waits)
        answeredHere.retainAll(waits)
        running.keys.retainAll(waits)
    }

    /** Drops the drafts of sessions that are no longer open. */
    fun keepOnly(sessionIds: Set<String>) {
        drafts.filterValues { it.sessionId !in sessionIds }.keys.toList().forEach { drafts.remove(it) }
    }

    private fun forgetDrafts(sessionId: String) {
        drafts.filterValues { it.sessionId == sessionId }.keys.toList().forEach { drafts.remove(it) }
    }
}
