package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyListScope
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.status.RemoteSessionStatus
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.voice.SpeakerButton
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.mikepenz.markdown.m3.Markdown
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.launch

internal sealed class RenderItem {
    data class Single(
        val entry: TranscriptEntry,
        /** True for a turn's final assistant answer — rendered with a frame. */
        val isFinalAnswer: Boolean = false,
    ) : RenderItem()
    data class ToolGroup(val calls: List<TranscriptEntry.ToolCall>) : RenderItem()
    data class TurnSteps(
        val turnKey: String,
        val steps: Int,
        val durationMs: Long?,
        val expanded: Boolean,
    ) : RenderItem()
    data class TimeGap(val key: String, val label: String) : RenderItem()
}

internal data class TurnMeta(val steps: Int, val durationMs: Long?)

/** Subtype of the note the parser makes of "[Request interrupted by user…]". */
internal const val INTERRUPTED_SUBTYPE = "interrupted"

private fun isInterrupted(e: TranscriptEntry): Boolean =
    e is TranscriptEntry.SystemNote && e.subtype == INTERRUPTED_SUBTYPE

private fun isStopMarker(e: TranscriptEntry): Boolean =
    e is TranscriptEntry.SystemNote && e.subtype == "stop_hook_summary"

/**
 * Is Claude working, judging by the transcript alone? Null = it cannot tell (no
 * stop marker yet: a fresh session, or no Stop hook), the caller falls back to
 * the statusline.
 *
 * A turn ends with a `stop_hook_summary` — or without one, when an API error or
 * the user cut it off. A slash command starts nothing by itself: `/model` is
 * answered locally and no record of a turn ever follows. One that does start
 * work (a skill) shows with Claude's first record after it.
 */
internal fun transcriptWorking(entries: List<TranscriptEntry>): Boolean? {
    val lastEnd = entries.indexOfLast {
        isStopMarker(it) || isInterrupted(it) || (it is TranscriptEntry.AssistantText && it.isError)
    }
    if (lastEnd < 0) return null
    val contentAfter = (lastEnd + 1 until entries.size).any {
        entries[it] !is TranscriptEntry.SystemNote && entries[it] !is TranscriptEntry.SlashCommand
    }
    if (!contentAfter) return false
    // Without a single stop marker nothing would ever end this turn again.
    return if (entries.any(::isStopMarker)) true else null
}

/**
 * Ids of the texts that ended a stop: the last content before each
 * `stop_hook_summary`. One prompt can have several — a background agent or a
 * hook wakes Claude again without a new prompt — and each is an answer the user
 * was given. Computed from the RAW entries: the display filter drops the markers.
 */
internal fun stopAnswerIds(entries: List<TranscriptEntry>): Set<String> {
    val out = HashSet<String>()
    var last: TranscriptEntry? = null
    for (e in entries) {
        if (isStopMarker(e)) {
            (last as? TranscriptEntry.AssistantText)?.takeIf { !it.isError }?.let { out += it.id }
        } else if (isInterrupted(e)) {
            last = null
        } else if (e !is TranscriptEntry.SystemNote) last = e
    }
    return out
}

/** Stays on screen when its turn's steps are collapsed, and splits them in two. */
private fun splitsSteps(e: TranscriptEntry, answerIds: Set<String>): Boolean =
    e.id in answerIds || isInterrupted(e)

/**
 * Work-step count + summed duration, computed from the RAW entry list so entries
 * hidden by display filters (thinking, system) still count. Keyed by the entry
 * the steps follow: the prompt, or an earlier answer / interruption of the same
 * turn (see [splitsSteps]). A "step" is a tool call, a thinking block, or an
 * intermediate assistant text; an answer is not a step. Durations are summed
 * because hook-driven loops can stop a turn more than once.
 */
internal fun computeTurnMeta(
    entries: List<TranscriptEntry>,
    answerIds: Set<String> = emptySet(),
): Map<String, TurnMeta> {
    val out = HashMap<String, TurnMeta>()
    var promptId: String? = null
    var prevKey: String? = null // the piece an answer just closed
    var steps = 0
    var lastContentWasText = false
    var duration = 0L
    var hasDuration = false
    fun flush() {
        promptId?.let {
            out[it] = TurnMeta(
                steps = (steps - if (lastContentWasText) 1 else 0).coerceAtLeast(0),
                durationMs = if (hasDuration) duration else null,
            )
        }
    }
    for (e in entries) {
        if (promptId != null && splitsSteps(e, answerIds)) {
            flush()
            prevKey = promptId
            promptId = e.id
            steps = 0
            lastContentWasText = false
            duration = 0L
            hasDuration = false
            continue
        }
        // turn_duration is written after the stop marker: it times the steps
        // before the answer, not the (still empty) ones after it.
        if (e is TranscriptEntry.SystemNote && e.durationMs != null && steps == 0 && prevKey != null) {
            out[prevKey]?.let { out[prevKey] = it.copy(durationMs = (it.durationMs ?: 0L) + e.durationMs) }
            continue
        }
        when (e) {
            is TranscriptEntry.UserPrompt, is TranscriptEntry.SlashCommand -> {
                flush()
                prevKey = null
                promptId = e.id
                steps = 0
                lastContentWasText = false
                duration = 0L
                hasDuration = false
            }
            is TranscriptEntry.ToolCall -> { steps++; lastContentWasText = false }
            is TranscriptEntry.AssistantThinking -> { steps++; lastContentWasText = false }
            is TranscriptEntry.AssistantText -> { steps++; lastContentWasText = true }
            is TranscriptEntry.SystemNote -> if (e.durationMs != null) {
                duration += e.durationMs
                hasDuration = true
            }
            else -> {}
        }
    }
    flush()
    return out
}

/**
 * Build the LazyColumn item list from display-filtered entries.
 *
 * Entries are segmented into turns anchored on user prompts / slash commands.
 * Every turn but the last renders as: prompt · [▶ N steps · duration] · final
 * answer, with the middle expanded on demand. Answers to earlier stops of the
 * turn ([answerIds]) and interruptions stay visible too, with the steps between
 * them collapsed piece by piece. The last (live) turn renders in full. The
 * final answer is extracted only when it is literally the turn's
 * last filtered entry, so display order is always preserved.
 */
internal fun buildRenderList(
    filtered: List<TranscriptEntry>,
    meta: Map<String, TurnMeta>,
    liveTurnDone: Boolean,
    /** Backlog hit the tail cap — see [HISTORY_TRUNCATED_KEY]. */
    historyTruncated: Boolean = false,
    /** See [stopAnswerIds]. */
    answerIds: Set<String> = emptySet(),
    isExpanded: (String) -> Boolean,
): List<RenderItem> {
    val head = if (historyTruncated) listOf(historyTruncatedMarker()) else emptyList()
    val anchors = filtered.indices.filter { isTurnAnchor(filtered[it]) }
    if (anchors.isEmpty()) return head + insertTimeGaps(groupConsecutiveTools(filtered))
    val out = ArrayList<RenderItem>(filtered.size)
    // Pre-anchor prefix (post-compaction summary etc.) renders as-is.
    out += groupConsecutiveTools(filtered.subList(0, anchors.first()))
    for ((ai, start) in anchors.withIndex()) {
        val end = if (ai + 1 < anchors.size) anchors[ai + 1] else filtered.size
        val prompt = filtered[start]
        val body = filtered.subList(start + 1, end)
        out += RenderItem.Single(prompt)
        if (ai == anchors.size - 1) {
            // Live turn — never collapsed. Frame the trailing answer only once
            // the turn is complete (stop marker seen), so the frame doesn't
            // flicker on and off while Claude streams tools after a text block.
            val fIdx = if (liveTurnDone) finalAnswerIndex(body) else -1
            val framed = if (fIdx >= 0) answerIds + body[fIdx].id else answerIds
            out += groupConsecutiveTools(body).map {
                if (it is RenderItem.Single && it.entry.id in framed) it.copy(isFinalAnswer = true) else it
            }
            continue
        }
        val finalIdx = finalAnswerIndex(body)
        // A turn that ended in an API error has no final answer — but the error
        // is the only explanation the user gets for a turn that produced
        // nothing, so it must stay visible while the steps are collapsed.
        // Without this it fell into `middle` and vanished behind "▶ N steps".
        val errorIdx = if (finalIdx >= 0) -1 else errorTailIndex(body)
        val cutIdx = if (finalIdx >= 0) finalIdx else errorIdx
        val final = if (finalIdx >= 0) body[finalIdx] else null
        val errorTail = if (errorIdx >= 0) body[errorIdx] else null
        val middle = if (cutIdx >= 0) body.subList(0, cutIdx) else body
        val trailing = if (cutIdx >= 0) body.subList(cutIdx + 1, body.size) else emptyList()
        // Each piece of steps is keyed by the visible entry above it: unique,
        // and stable while the turn grows.
        fun addSteps(key: String, piece: List<TranscriptEntry>) {
            if (piece.isEmpty()) return
            val m = meta[key]
            val expanded = isExpanded(key)
            out += RenderItem.TurnSteps(
                turnKey = key,
                // Raw-entry step count when available (counts hidden thinking);
                // fall back to the visible middle size.
                steps = m?.steps?.takeIf { it > 0 } ?: piece.size,
                durationMs = m?.durationMs,
                expanded = expanded,
            )
            if (expanded) out += groupConsecutiveTools(piece)
        }
        var pieceKey = prompt.id
        var pieceStart = 0
        for ((i, e) in middle.withIndex()) {
            if (!splitsSteps(e, answerIds)) continue
            addSteps(pieceKey, middle.subList(pieceStart, i))
            out += RenderItem.Single(e, isFinalAnswer = e.id in answerIds)
            pieceKey = e.id
            pieceStart = i + 1
        }
        addSteps(pieceKey, middle.subList(pieceStart, middle.size))
        if (final != null) out += RenderItem.Single(final, isFinalAnswer = true)
        // Not isFinalAnswer: the card gives it error chrome, not the answer frame.
        if (errorTail != null) out += RenderItem.Single(errorTail)
        for (t in trailing) out += RenderItem.Single(t)
    }
    return head + insertTimeGaps(out)
}

/**
 * Does this entry start a new turn? Prompts and slash commands obviously do —
 * and so does a compaction, which ends the conversation so far and restarts it
 * from a summary. It used to be an anchor by accident: the injected summary was
 * parsed as a user bubble. Now that it is correctly a system note, saying so
 * explicitly keeps the answer BEFORE a compaction framed as that turn's answer
 * (15 real ones in this user's transcripts lost their frame otherwise) and
 * keeps post-compaction work out of the previous turn's step count.
 */
private fun isTurnAnchor(entry: TranscriptEntry): Boolean = when (entry) {
    is TranscriptEntry.UserPrompt, is TranscriptEntry.SlashCommand -> true
    is TranscriptEntry.SystemNote -> entry.subtype == "compact_summary"
    else -> false
}

/**
 * Key of the "earlier messages were not loaded" marker. Stable and namespaced
 * so it can never collide with an entry-derived item key.
 */
internal const val HISTORY_TRUNCATED_KEY = "hist:truncated"

/**
 * The chat starts mid-conversation whenever the backlog hit the `tail -n`
 * cap (or the in-memory entry cap trimmed the head). Saying so is cheap and
 * stops the user reading a half conversation as the whole one. It reuses the
 * TimeGap row — a labelled hairline is exactly the right weight for this; it
 * is deliberately NOT a "load more" button, since nothing loads more.
 */
private fun historyTruncatedMarker() =
    RenderItem.TimeGap(key = HISTORY_TRUNCATED_KEY, label = "earlier messages not loaded")

/**
 * Index of the turn's final answer: the last AssistantText followed only by
 * system notes (turn_duration / stop_hook_summary trail the answer when
 * system notes are shown). -1 when the turn ends in anything else (e.g. a
 * tool call) — then there is no final answer.
 *
 * An `isError` text (rate limit, transport failure) ends the turn without
 * answering it, so it is never the final answer — framing it as one dresses a
 * failure up as Claude's conclusion. Same for a text the user cut off.
 */
internal fun finalAnswerIndex(body: List<TranscriptEntry>): Int {
    for (i in body.indices.reversed()) {
        val e = body[i]
        if (isInterrupted(e)) return -1
        if (e is TranscriptEntry.SystemNote) continue
        return if (e is TranscriptEntry.AssistantText && !e.isError) i else -1
    }
    return -1
}

/**
 * Index of a [TranscriptEntry.AssistantText] that ends the turn without being
 * its answer — an error, or a text the user interrupted (system notes may trail
 * it) — or -1. Counterpart of [finalAnswerIndex]: that one refuses to call it
 * the answer, this one keeps it on screen anyway.
 */
internal fun errorTailIndex(body: List<TranscriptEntry>): Int {
    var interrupted = false
    for (i in body.indices.reversed()) {
        val e = body[i]
        if (isInterrupted(e)) interrupted = true
        if (e is TranscriptEntry.SystemNote) continue
        return if (e is TranscriptEntry.AssistantText && (e.isError || interrupted)) i else -1
    }
    return -1
}

/** Minimum quiet period between two entries that earns a visual separator. */
private const val TIME_GAP_MINUTES = 30L

/**
 * Minimum BACKWARDS step that earns a "resumed from" separator. A resumed or
 * compacted session re-emits old turns after new ones, so the conversation can
 * jump a month back between two adjacent items with nothing to mark it. The
 * threshold exists because most inversions are not that: of 304 observed
 * backwards steps, 296 are under a second — clock jitter between two records
 * written in the same moment, which must not draw anything.
 */
private const val RESUMED_GAP_SECONDS = 60L

/**
 * Insert a thin `── 14:32 ──` separator wherever two adjacent items are more
 * than [TIME_GAP_MINUTES] apart — an anchor for "I came back hours later", with
 * the date (`2026-06-08 09:15`) once the local day changed —
 * and a `resumed from <date>` one where time runs BACKWARDS by more than
 * [RESUMED_GAP_SECONDS].
 */
internal fun insertTimeGaps(items: List<RenderItem>): List<RenderItem> {
    if (items.size < 2) return items
    val out = ArrayList<RenderItem>(items.size + 4)
    var prev: Long? = null
    var prevTs: String? = null
    for (item in items) {
        val ts = itemTimestamp(item)
        val cur = isoToEpochSeconds(ts)
        val delta = if (prev != null && cur != null) cur - prev else null
        // Key derived from the item the gap precedes: at most one gap per
        // item, and stable across streaming updates (a positional index
        // would re-key every gap whenever an earlier item is inserted).
        if (delta != null && delta >= TIME_GAP_MINUTES * 60) {
            out += RenderItem.TimeGap(
                key = "gap:" + itemKey(item),
                label = listOfNotNull(
                    localDate(ts).takeIf { it != localDate(prevTs) },
                    formatTimestamp(ts!!).take(5),
                ).joinToString(" ")
            )
        } else if (delta != null && delta <= -RESUMED_GAP_SECONDS) {
            out += RenderItem.TimeGap(
                key = "gap:" + itemKey(item),
                // UTC date straight off the record: commonMain has no date
                // formatter, and a day-boundary skew matters less here than
                // showing the user which conversation they are looking at.
                label = "resumed from " + ts!!.take(10)
            )
        }
        if (cur != null) {
            prev = cur
            prevTs = ts
        }
        out += item
    }
    return out
}

/**
 * Seconds, not [isoToEpochMinutes]'s minutes: a sub-second backwards step that
 * happens to straddle a minute boundary reads as a full minute back, which
 * would draw a "resumed" divider in the middle of one live turn.
 */
private fun isoToEpochSeconds(iso: String?): Long? {
    val minutes = isoToEpochMinutes(iso) ?: return null
    val seconds = if (iso!!.length >= 19 && iso[16] == ':') {
        iso.substring(17, 19).toLongOrNull() ?: 0L
    } else 0L
    return minutes * 60 + seconds
}

/**
 * Tool calls that render as standalone prominent cards — never folded into a
 * collapsed tool group: questions, todo checklists, subagent launches, plans.
 */
private val standaloneTools = setOf("AskUserQuestion", "TodoWrite", "Task", "Agent", "ExitPlanMode")

/**
 * Walk the entries and fuse any run of two-or-more consecutive ToolCall
 * entries into a single ToolGroup item.
 */
private fun groupConsecutiveTools(entries: List<TranscriptEntry>): List<RenderItem> {
    val out = ArrayList<RenderItem>(entries.size)
    var i = 0
    while (i < entries.size) {
        val e = entries[i]
        if (e is TranscriptEntry.ToolCall && e.name !in standaloneTools) {
            var j = i + 1
            while (j < entries.size && entries[j] is TranscriptEntry.ToolCall &&
                (entries[j] as TranscriptEntry.ToolCall).name !in standaloneTools
            ) j++
            if (j - i >= 2) {
                @Suppress("UNCHECKED_CAST")
                val run = entries.subList(i, j).toList() as List<TranscriptEntry.ToolCall>
                out += RenderItem.ToolGroup(run)
                i = j
                continue
            }
        }
        out += RenderItem.Single(e)
        i++
    }
    return out
}

internal fun itemKey(item: RenderItem): String = when (item) {
    is RenderItem.Single -> "s:" + item.entry.id
    is RenderItem.ToolGroup -> "tg:" + item.calls.first().id
    is RenderItem.TurnSteps -> "ts:" + item.turnKey
    is RenderItem.TimeGap -> item.key
}

/** Map every collapsible entry id to the key of the steps row that hides it. */
internal fun mapEntryToTurn(
    filtered: List<TranscriptEntry>,
    answerIds: Set<String> = emptySet(),
): Map<String, String> {
    val out = HashMap<String, String>()
    var turn: String? = null
    for (e in filtered) {
        // Same anchor rule as buildRenderList, so a compaction closes the turn
        // here too instead of folding what follows into the previous one.
        if (isTurnAnchor(e) || (turn != null && splitsSteps(e, answerIds))) turn = e.id
        else turn?.let { out[e.id] = it }
    }
    return out
}

