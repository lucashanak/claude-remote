package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.ImeAction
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
import com.clauderemote.session.transcript.HistoryPhase
import com.clauderemote.session.transcript.SKIPPED_RECORD_SUBTYPE
import com.clauderemote.session.transcript.TASK_REMINDER_SUBTYPE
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Read-only structured view of a Claude Code transcript. Renders user
 * prompts, assistant text (with code-fence aware monospace), tool calls
 * with collapsible results, and slash commands. Entire view is wrapped
 * in a SelectionContainer so any text can be copied.
 */
// Fallback only, for sessions without the Stop hook: how long a WORKING state
// may persist with no new transcript content before we assume Claude is idle.
// Generous so a slow tool (build, test run) doesn't flip the indicator off.
private const val STALE_WORKING_MS = 45_000L

/**
 * System notes that are CONTENT, not plumbing, and so ignore the "show system"
 * toggle. `interrupted` says why a turn just stops; the other two carry a
 * conversation summary — `summary` the one Claude Code
 * writes for a session, `compact_summary` the one it injects after compaction,
 * which is the only record of everything that was compacted away. Hiding those
 * two behind a toggle that is off by default hid the earlier half of the
 * conversation; the rest of the subtypes (turn_duration, stop_hook_summary, …)
 * really are plumbing and stay hidden.
 */
private val alwaysShownSystemNotes = setOf("summary", "compact_summary", INTERRUPTED_SUBTYPE, SKIPPED_RECORD_SUBTYPE)

/** How far from the end (dp) the view still counts as "at the bottom" and follows. */
private val STICK_TOLERANCE = 48.dp

/**
 * A scroll distance no conversation tail reaches. Not Float.MAX_VALUE: the list
 * subtracts it as an Int, overflows and stays where it is.
 */
private const val PAST_THE_END = 1_000_000f

/** How long the prev/next prompt arrows stay after the last scroll. */
private const val PROMPT_ARROWS_MS = 1_500L

/**
 * How long after a tap in the list a change of the tapped item is the tap's own
 * doing. The markdown of an opened text is laid out only a few frames later.
 */
private const val OWN_TAP_MS = 1_000L

/** The display filter behind the Chat view's system/thinking toggles. */
internal fun shouldShowEntry(
    entry: TranscriptEntry,
    showSystem: Boolean,
    showThinking: Boolean,
    pairedResultIds: Set<String>,
): Boolean = when (entry) {
    // Read by [taskBoard]; as a row it would be a piece of JSON.
    is TranscriptEntry.SystemNote -> entry.subtype != TASK_REMINDER_SUBTYPE && (showSystem || entry.subtype in alwaysShownSystemNotes)
    is TranscriptEntry.AssistantThinking -> showThinking
    // Paired results are rendered inside their tool-call card.
    is TranscriptEntry.ToolResult -> entry.id !in pairedResultIds
    else -> true
}

@Composable
fun TranscriptView(
    entries: List<TranscriptEntry>,
    modifier: Modifier = Modifier,
    contextPercent: Int? = null,
    sessionUsagePercent: Int? = null,
    weekUsagePercent: Int? = null,
    sessionResetMin: Int? = null,
    weekResetMin: Int? = null,
    latencyMs: Long? = null,
    remoteStatus: RemoteSessionStatus? = null,
    activity: SessionActivity? = null,
    hookActive: Boolean = false,
    claudeSessionId: String? = null,
    streamStatus: String? = null,
    connectionLabel: String? = null,
    /** Tapped a file path Claude mentioned in an answer — null disables the links. */
    onFileLink: ((String) -> Unit)? = null,
    /** Claude account this session runs under, for the status bar; null hides it. */
    accountLabel: String? = null,
    /** Narrows file-path candidates to the ones that really exist on the server. */
    onVerifyPaths: (suspend (List<String>) -> Set<String>)? = null,
    /** Inline images in Claude's answers — see AssistantTextCard. */
    loadImage: ServerImageLoader? = null,
    onOpenImage: OpenImagePreview? = null,
    /** The session's id. */
    imageScope: String = "",
    /**
     * Not null: what is shown is not the whole conversation — the first poll hit the
     * `tail -n` cap, or the entry cap trimmed the head. Draws a marker at the
     * top, which loads the part before; see TranscriptStream.history.
     */
    history: HistoryPhase? = null,
    /** Chat text scale (1f = 100%). Ignored unless [onFontScaleChange] is wired. */
    fontScale: Float = 1f,
    /** Wire to persist the A−/A+ choice; when null the scale stays view-local. */
    onFontScaleChange: ((Float) -> Unit)? = null,
    /** Grows with every message the user sends from here: the chat then goes to its end. */
    ownSendTick: Int = 0,
    /** Claude's dialog with its buttons, instead of the plain "open the terminal" card. */
    dialogCard: DialogCardSlot? = null,
    /** Kept empty under the last entry, for what the caller draws over the bottom of the chat. */
    endRoom: androidx.compose.ui.unit.Dp = 0.dp,
) {
    // Key list+scroll state on the session uuid so switching tabs resets
    // scroll position and stickiness — otherwise the new session inherits
    // the previous one's "user scrolled up" flag and never auto-scrolls
    // to the latest entry on open.
    val sessionKey = claudeSessionId ?: ""
    val listState = remember(sessionKey) { androidx.compose.foundation.lazy.LazyListState(0, 0) }
    val scope = rememberCoroutineScope()
    var showSystem by remember { mutableStateOf(false) }
    var showThinking by remember { mutableStateOf(false) }
    // Chat text scale. Hoisted (and persisted in AppSettings) when the caller
    // wires onFontScaleChange; otherwise falls back to view-local state so the
    // A−/A+ control still works for an unwired caller.
    var localFontScale by rememberSaveable { mutableStateOf(fontScale) }
    val effectiveFontScale = if (onFontScaleChange != null) fontScale else localFontScale
    var searchOpen by remember(sessionKey) { mutableStateOf(false) }
    var searchQuery by remember(sessionKey) { mutableStateOf("") }
    var searchPos by remember(sessionKey) { mutableStateOf(0) }

    // Pair each ToolCall with its matching ToolResult so we can render them
    // in a single collapsible row. Orphan ToolResults (no preceding call,
    // streamed before its call appears, etc.) still render standalone.
    val resultsByToolId = remember(entries) {
        entries.filterIsInstance<TranscriptEntry.ToolResult>()
            .mapNotNull { r -> r.toolUseId?.let { it to r } }
            .toMap()
    }
    val pairedResultIds = remember(entries, resultsByToolId) {
        entries.filterIsInstance<TranscriptEntry.ToolCall>()
            .mapNotNull { resultsByToolId[it.toolUseId]?.id }
            .toSet()
    }
    // Working/idle from the transcript itself — the only reliable source in
    // chat view (the screen classifier can't read the disposed terminal, and the
    // OMC statusline can scroll out of the parse buffer during heavy streaming).
    // Claude Code writes a `stop_hook_summary` system entry at the end of every
    // turn, AFTER the final assistant text. No timer needed — the marker is the
    // authoritative boundary. Null ⇒ no marker yet → the caller falls back to
    // statusline + pending-tool heuristics.
    val transcriptWorking = remember(entries) { transcriptWorking(entries) }
    // Fallback signal when there are no stop markers: a tool call whose result
    // hasn't arrived ⇒ Claude is working (the statusline shows no "thinking"
    // during tool execution).
    val pendingTool = remember(entries, resultsByToolId) {
        val lastUserIdx = entries.indexOfLast {
            it is TranscriptEntry.UserPrompt || it is TranscriptEntry.SlashCommand
        }
        entries.asSequence().drop(lastUserIdx + 1).any {
            it is TranscriptEntry.ToolCall && resultsByToolId[it.toolUseId] == null
        }
    }

    val filtered = remember(entries, showSystem, showThinking, pairedResultIds) {
        entries.filter { shouldShowEntry(it, showSystem, showThinking, pairedResultIds) }
    }
    val allTasks = remember(entries) { taskBoard(entries) }
    // What the user opened or closed wins over "open while Claude works".
    var tasksExpanded by remember(sessionKey) { mutableStateOf<Boolean?>(null) }
    var toTasksTick by remember(sessionKey) { mutableStateOf(0) }

    // Decay a stuck WORKING state. The prompt detector that drives `activity`
    // runs off the terminal's rendered screen — when the user is in the
    // transcript view the terminal is disposed, the detector can't read
    // anything, and a WORKING reading from before the toggle freezes here.
    // If no new entry has arrived for ~6 s, treat the state as ready so the
    // pulsing dot + skeleton card stop misleading the user.
    var lastChangeAt by remember { mutableStateOf(System.currentTimeMillis()) }
    // Track content freshness on more than list size: a long single streaming
    // assistant/thinking message grows in place without changing entries.size,
    // and keying decay on size alone made Claude look "stuck → waiting" while it
    // was actively streaming. Fold in the last entry's id + text length.
    val contentTick = remember(entries) {
        val last = entries.lastOrNull()
        val len = when (last) {
            is TranscriptEntry.AssistantText -> last.text.length
            is TranscriptEntry.AssistantThinking -> last.text.length
            is TranscriptEntry.ToolResult -> last.text.length
            else -> 0
        }
        // Not the size: older messages loaded at the head are no sign of work.
        last?.id to len
    }
    LaunchedEffect(contentTick) { lastChangeAt = System.currentTimeMillis() }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    // Move the clock while the statusline/hook reports WORKING so a stale WORKING
    // (hook miss after Claude finished) can decay. A pending tool is handled
    // separately below and does NOT decay. One wake-up at the decay deadline, not
    // a tick every second: each tick recomposed and redrew the whole window.
    LaunchedEffect(activity == SessionActivity.WORKING, lastChangeAt) {
        if (activity != SessionActivity.WORKING) return@LaunchedEffect
        now = System.currentTimeMillis()
        val wait = lastChangeAt + STALE_WORKING_MS + 1 - now
        if (wait > 0) {
            kotlinx.coroutines.delay(wait)
            now = System.currentTimeMillis()
        }
    }
    // Whether Claude is working, deciding by the most reliable available signal.
    val working = when {
        // Transcript stop-marker present → authoritative (no timer).
        transcriptWorking != null -> transcriptWorking
        // No markers yet: a pending tool, or a fresh statusline WORKING that
        // hasn't gone stale, means working.
        pendingTool -> true
        else -> activity == SessionActivity.WORKING && now - lastChangeAt <= STALE_WORKING_MS
    }
    val effectiveActivity = when {
        activity == SessionActivity.DISCONNECTED -> SessionActivity.DISCONNECTED
        // A permission / AskUserQuestion selector detected on the LIVE screen is
        // the single most reliable "Claude is blocked waiting for YOU" signal, so
        // it must win over the transcript-derived `working` guess. During a
        // pending AskUserQuestion the tool_use line isn't flushed to the .jsonl
        // until it's answered (see TranscriptParser) — so the pre-question
        // assistant text is the last transcript entry and sits after the last
        // stop marker, making transcriptWorking read true. Without this branch
        // first, "Claude is working…" sticks while Claude is actually awaiting
        // the answer.
        activity == SessionActivity.APPROVAL_NEEDED -> SessionActivity.APPROVAL_NEEDED
        working -> SessionActivity.WORKING
        else -> SessionActivity.WAITING_FOR_INPUT
    }

    val awaitingShowing = effectiveActivity == SessionActivity.APPROVAL_NEEDED || dialogCard != null
    val skeletonShowing = effectiveActivity == SessionActivity.WORKING && !awaitingShowing
    val turnRuns = skeletonShowing || awaitingShowing
    // All done and the turn is over: nothing left to follow.
    val tasks = allTasks.takeIf { it.open > 0 || (turnRuns && it.items.isNotEmpty()) }

    Column(modifier = modifier) {
        StatusBar(
            entryCount = entries.size,
            contextPercent = contextPercent,
            sessionUsagePercent = sessionUsagePercent,
            weekUsagePercent = weekUsagePercent,
            sessionResetMin = sessionResetMin,
            weekResetMin = weekResetMin,
            latencyMs = latencyMs,
            tasks = tasks,
            onTasks = { toTasksTick++ },
            activeSkill = remoteStatus?.activeSkill,
            activeSubagents = remoteStatus?.activeSubagents ?: 0,
            activity = effectiveActivity,
            connectionLabel = connectionLabel,
            accountLabel = accountLabel,
            showThinking = showThinking,
            showSystem = showSystem,
            onToggleThinking = { showThinking = !showThinking },
            onToggleSystem = { showSystem = !showSystem },
            fontScale = effectiveFontScale,
            onFontScaleDelta = { delta ->
                val next = (effectiveFontScale + delta).coerceIn(0.7f, 1.6f)
                if (onFontScaleChange != null) onFontScaleChange(next) else localFontScale = next
            },
            searchOpen = searchOpen,
            onToggleSearch = {
                searchOpen = !searchOpen
                if (!searchOpen) searchQuery = ""
            }
        )

        // Mid-conversation trouble (a failing poll, a dropped stream) used to be
        // reported only in the empty state below, i.e. never once a single
        // entry had arrived — the chat just silently stopped updating. A thin
        // dim line says it without taking the conversation's room; the next
        // successful poll clears it.
        if (filtered.isNotEmpty() && !streamStatus.isNullOrBlank()) {
            Text(
                streamStatus,
                style = CRType.monoTiny,
                color = CRTheme.colors.textDim,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 2.dp),
            )
        }

        if (filtered.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        if (claudeSessionId.isNullOrBlank())
                            "Waiting for Claude session id…"
                        else
                            "Waiting for transcript…",
                        style = CRType.bodyDim,
                        color = CRTheme.colors.textDim
                    )
                    if (!claudeSessionId.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "uuid: ${claudeSessionId.take(8)}",
                            style = CRType.bodyDim,
                            color = CRTheme.colors.textDim
                        )
                    }
                    // Diagnostic: what the tail is actually doing / why no data.
                    if (!streamStatus.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            streamStatus,
                            style = CRType.monoTiny,
                            color = CRTheme.colors.textDim,
                        )
                    }
                }
            }
            // A dialog waits whether its transcript is here or not.
            if (awaitingShowing) {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, base.fontScale * effectiveFontScale)) {
                    Column(Modifier.fillMaxWidth().weight(4f, fill = false).verticalScroll(rememberScrollState()).padding(10.dp)) {
                        dialogCard?.content?.invoke() ?: AwaitingAnswerCard()
                    }
                }
            }
            return@Column
        }

        val baseDensity = LocalDensity.current
        val cardGap = CRTheme.metrics.cardGap
        // Turn-aware render list: every turn except the live last one collapses
        // its working middle (tools / thinking / intermediate text) behind a
        // "N steps · duration" expander; within expanded content consecutive
        // ToolCalls still fuse into a single group row.
        val answerIds = remember(entries) { stopAnswerIds(entries) }
        val turnMeta = remember(entries, answerIds) { computeTurnMeta(entries, answerIds) }
        val expandedTurns = remember(sessionKey) { mutableStateMapOf<String, Boolean>() }
        val turnKeyByEntryId = remember(filtered, answerIds) { mapEntryToTurn(filtered, answerIds) }
        val drawn = remember(sessionKey) { DrawnChat() }
        val headChanged = drawn.headChanged(entries)
        // The rows on the screen, from before the change, without the marker: it goes with the head.
        val rowsBefore = if (!headChanged) emptyList() else Snapshot.withoutReadObservation {
            listState.layoutInfo.visibleItemsInfo.filter { it.key != HISTORY_MARKER_KEY }
        }
        if (headChanged) {
            // Messages without their prompt are drawn in full. Once it is loaded they are the steps of its turn, which would
            // fold up under the reader's eyes.
            val folded = buildRenderList(filtered, turnMeta, transcriptWorking == false, history, answerIds) { expandedTurns[it] == true }
                .flatMapTo(HashSet()) { item ->
                    when (item) {
                        is RenderItem.Single -> listOf(item.entry.id)
                        is RenderItem.ToolGroup -> item.calls.map { it.id }
                        else -> emptyList()
                    }
                }
            for (row in rowsBefore) for (id in drawn.entriesOf(row.key)) {
                if (id !in folded) turnKeyByEntryId[id]?.let { expandedTurns[it] = true }
            }
        }
        // Read the map in composition (snapshot-tracked) so toggling a turn
        // recomposes; the plain copy doubles as a stable remember key.
        val expandedSnapshot = expandedTurns.toMap()
        // Frame the live turn's answer only once the stop marker confirms the
        // turn is over (transcriptWorking == false); while working — or with
        // no marker info at all — leave it flat to avoid frame flicker.
        val liveTurnDone = transcriptWorking == false
        val rendered = remember(filtered, turnMeta, answerIds, expandedSnapshot, liveTurnDone, history) {
            buildRenderList(filtered, turnMeta, liveTurnDone, history, answerIds) { key ->
                expandedSnapshot[key] == true
            }
        }

        // ── Search & navigation lookups ──────────────────────────────────
        // Matches are computed over filtered ENTRIES (not render items) so a
        // hit inside a collapsed turn can be navigated to by first expanding
        // that turn. keyByEntryId maps an entry to the LazyColumn item that
        // hosts it (a grouped tool call maps to its group row).
        val searchMatches = remember(filtered, resultsByToolId, searchQuery) {
            if (searchQuery.length < 2) emptyList()
            else searchHits(filtered, resultsByToolId, searchQuery)
        }
        val keyByEntryId = remember(rendered) {
            buildMap {
                for (item in rendered) when (item) {
                    is RenderItem.Single -> put(item.entry.id, itemKey(item))
                    is RenderItem.ToolGroup -> {
                        val k = itemKey(item)
                        for (call in item.calls) put(call.id, k)
                    }
                    is RenderItem.TurnSteps -> {}
                    is RenderItem.TimeGap -> {}
                    is RenderItem.HistoryMarker -> {}
                }
            }
        }
        // The hit the user stands on keeps its place among those of the messages that came or went before it.
        if (headChanged) drawn.hit(searchPos)?.let { id ->
            searchMatches.indexOf(id).takeIf { it >= 0 && it != searchPos }?.let { searchPos = it }
        }
        // What was on the screen stays where it was. The list sees to it by itself when its first row is still near; asking
        // it for a place ends a scroll that runs, and at the entry limit every new record cuts the head.
        val holds = headChanged && Snapshot.withoutReadObservation {
            val first = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == listState.firstVisibleItemIndex }
            first != null && first.key != HISTORY_MARKER_KEY && drawn.isNear(first.index, rendered.indexOfFirst { itemKey(it) == first.key })
        }
        val kept = if (!headChanged || holds) null else rowsBefore.firstNotNullOfOrNull { row ->
            val key = drawn.entriesOf(row.key).firstNotNullOfOrNull { keyByEntryId[it] } ?: row.key
            rendered.indexOfFirst { itemKey(it) == key }.takeIf { it >= 0 }?.let { KeptRow(it, row.offset) }
        }
        val promptIndices = remember(rendered) {
            rendered.indices.filter {
                val item = rendered[it]
                item is RenderItem.Single &&
                    (item.entry is TranscriptEntry.UserPrompt || item.entry is TranscriptEntry.SlashCommand)
            }
        }
        var pendingScrollEntryId by remember(sessionKey) { mutableStateOf<String?>(null) }

        // ── Auto-scroll ──────────────────────────────────────────────────
        // The user is either at the bottom (stickToBottom) or reading further
        // up, and only the end of a scroll of theirs decides which. While at the
        // bottom, the view returns to the very end after ANY change of layout:
        // a new item, the skeleton swapped for the answer (same item count), the
        // last message or an image in it growing, the viewport shrinking. Except
        // for what the user opened or closed with a tap: that is there to be read.
        var stickToBottom by remember(sessionKey) { mutableStateOf(true) }
        var userScrolling by remember(sessionKey) { mutableStateOf(false) }
        // Our own scrolls. A counter, not a flag: two of them may overlap.
        var programmaticDepth by remember(sessionKey) { mutableStateOf(0) }
        // The last tap something in the list reacted to, for [OWN_TAP_MS].
        var ownTap by remember(sessionKey) { mutableStateOf<OwnTap?>(null) }
        SideEffect {
            if (kept != null) listState.requestScrollToItem(kept.index, -kept.offset)
            drawn.update(entries, rendered, searchMatches)
        }
        val shownEntries by rememberUpdatedState(entries)
        val shownItems by rememberUpdatedState(rendered)
        LaunchedEffect(ownTap) {
            if (ownTap != null) {
                kotlinx.coroutines.delay(OWN_TAP_MS)
                ownTap = null
            }
        }

        suspend fun scrollToEnd() {
            // The layout change that called us may still be in progress, and a
            // scroll inside a measure pass throws.
            withFrameNanos { }
            val info = listState.layoutInfo
            val last = info.totalItemsCount - 1
            // scrollBy composes everything it passes: from far away go to the
            // tail first. The jump lands at the TOP of the item, and only the
            // next frame has it measured.
            if (last - (info.visibleItemsInfo.lastOrNull()?.index ?: 0) > 5) {
                listState.scrollToItem(last)
                withFrameNanos { }
            }
            var frames = 0
            while (listState.canScrollForward && frames++ < 10) {
                listState.scrollBy(PAST_THE_END)
                withFrameNanos { }
            }
        }

        val stickTolerancePx = with(LocalDensity.current) { STICK_TOLERANCE.toPx() }
        LaunchedEffect(listState, sessionKey, stickTolerancePx) {
            var tapLayout: List<Any?>? = null
            snapshotFlow {
                val info = listState.layoutInfo
                val tail = info.visibleItemsInfo.lastOrNull()
                ListPosition(
                    scrolling = listState.isScrollInProgress,
                    byProgram = programmaticDepth > 0,
                    moreBelow = listState.canScrollForward,
                    // The distance to the end, not the item index: the last
                    // answer alone can be many screens tall.
                    nearEnd = !listState.canScrollForward || (
                        tail != null && tail.index == info.totalItemsCount - 1 &&
                            tail.offset + tail.size - info.viewportEndOffset <= stickTolerancePx
                        ),
                    byTap = ownTap?.let { tap ->
                        // New records or another viewport are not the tap's doing.
                        tap.entries === shownEntries && tap.viewportHeight == info.viewportSize.height && (
                            tap.items !== shownItems ||
                                // Pushed out of view by another item: not the tap's doing either.
                                info.visibleItemsInfo.any { it.key == tap.key && it.size != tap.size }
                            )
                    } == true,
                    layout = listOf(info.totalItemsCount, info.viewportSize.height, tail?.key, tail?.size),
                )
            }.collect { pos ->
                // Only [pos] is read here: emitted from inside a measure pass,
                // the list state itself may still show the layout before it.
                if (pos.byProgram) return@collect
                if (pos.scrolling) {
                    userScrolling = true
                    return@collect
                }
                if (userScrolling) {
                    userScrolling = false
                    stickToBottom = pos.nearEnd
                    // Not back to the end at once: a short scroll up would be undone.
                    return@collect
                }
                if (pos.byTap) {
                    stickToBottom = pos.nearEnd
                    tapLayout = pos.layout
                    return@collect
                }
                // The tap got old, nothing else changed.
                if (pos.layout == tapLayout) return@collect
                tapLayout = null
                if (!stickToBottom || !pos.moreBelow) return@collect
                programmaticDepth++
                try {
                    scrollToEnd()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // The user's own scroll takes over and cancels ours. That must
                    // not end this effect, or the chat would never follow again.
                    currentCoroutineContext().ensureActive()
                } finally {
                    programmaticDepth--
                }
            }
        }

        // ── Navigation actions ───────────────────────────────────────────
        fun scrollGuarded(block: suspend () -> Unit) {
            scope.launch {
                programmaticDepth++
                try {
                    block()
                    // Hold the guard until the layout settles, so the effect
                    // above does not take this for a scroll of the user's.
                    kotlinx.coroutines.delay(120)
                } finally {
                    programmaticDepth--
                }
            }
        }
        // Prev/next prompt arrows: they lie over the cards (and their copy
        // buttons), so they show only around a scroll.
        var arrowsTick by remember(sessionKey) { mutableStateOf(0) }
        var arrowsShown by remember(sessionKey) { mutableStateOf(false) }
        val arrowsHover = remember { MutableInteractionSource() }
        val arrowsHovered by arrowsHover.collectIsHoveredAsState()
        LaunchedEffect(userScrolling, arrowsHovered, arrowsTick) {
            if (userScrolling || arrowsHovered) {
                arrowsShown = true
            } else if (arrowsShown) {
                kotlinx.coroutines.delay(PROMPT_ARROWS_MS)
                arrowsShown = false
            }
        }
        fun jumpToPrompt(direction: Int) {
            arrowsTick++
            val cur = listState.firstVisibleItemIndex
            val target = if (direction < 0) promptIndices.lastOrNull { it < cur }
            else promptIndices.firstOrNull { it > cur }
            if (target != null) {
                stickToBottom = false
                scrollGuarded { listState.animateScrollToItem(target) }
            }
        }
        fun jumpToBottom() {
            stickToBottom = true
            userScrolling = false
            scrollGuarded { scrollToEnd() }
        }
        var seenSendTick by remember(sessionKey) { mutableStateOf(ownSendTick) }
        LaunchedEffect(ownSendTick) {
            if (ownSendTick != seenSendTick) {
                seenSendTick = ownSendTick
                jumpToBottom()
            }
        }
        LaunchedEffect(toTasksTick) { if (toTasksTick > 0) jumpToBottom() }
        fun gotoMatch(pos: Int) {
            if (searchMatches.isEmpty()) return
            val p = ((pos % searchMatches.size) + searchMatches.size) % searchMatches.size
            searchPos = p
            val id = searchMatches[p]
            // Hit inside a collapsed turn: expand it first; the pending-scroll
            // effect below resolves the item once the new render list exists.
            if (keyByEntryId[id] == null) turnKeyByEntryId[id]?.let { expandedTurns[it] = true }
            pendingScrollEntryId = id
        }
        // Resolve a pending search target once (re)composition produced an
        // item hosting it — needed because expanding a turn changes `rendered`
        // a frame after gotoMatch runs.
        LaunchedEffect(pendingScrollEntryId, rendered) {
            val id = pendingScrollEntryId ?: return@LaunchedEffect
            val key = keyByEntryId[id] ?: return@LaunchedEffect
            val idx = rendered.indexOfFirst { itemKey(it) == key }
            if (idx < 0) return@LaunchedEffect
            pendingScrollEntryId = null
            stickToBottom = false
            programmaticDepth++
            try {
                kotlinx.coroutines.yield()
                listState.scrollToItem(idx)
                kotlinx.coroutines.delay(120)
            } finally {
                programmaticDepth--
            }
        }
        // Keep the match cursor valid when streaming shrinks the match list —
        // otherwise the counter can read "6/3" and the highlight vanishes.
        LaunchedEffect(searchMatches.size) {
            if (searchPos >= searchMatches.size) {
                searchPos = (searchMatches.size - 1).coerceAtLeast(0)
            }
        }
        // New query → navigate to its most recent (bottom-most) hit. Keyed on
        // the query, not the match list, so streaming entries don't yank the
        // viewport while the search bar is open. lastNavQuery is only advanced
        // once a hit exists: a match that arrives a moment after typing still
        // gets focused.
        var lastNavQuery by remember(sessionKey) { mutableStateOf("") }
        LaunchedEffect(searchMatches, searchQuery) {
            if (searchQuery != lastNavQuery && searchMatches.isNotEmpty()) {
                lastNavQuery = searchQuery
                gotoMatch(searchMatches.size - 1)
            }
        }
        val currentMatchKey =
            if (searchOpen && searchMatches.isNotEmpty())
                searchMatches.getOrNull(searchPos)?.let { keyByEntryId[it] }
            else null

        if (searchOpen) {
            TranscriptSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
                matchCount = searchMatches.size,
                matchPos = searchPos,
                onPrev = { gotoMatch(searchPos - 1) },
                onNext = { gotoMatch(searchPos + 1) },
                onClose = {
                    searchOpen = false
                    searchQuery = ""
                },
            )
        }
        // Rich selection-copy: wrap the SelectionContainer's clipboard so a
        // mouse/drag selection copies inline formatting (bold/italic/code/…) as
        // HTML too, not just plain text. `by baseClipboard` delegates every other
        // ClipboardManager member so this stays version-proof.
        val richCopy = rememberRichCopy()
        val baseClipboard = LocalClipboardManager.current
        val richClipboard = remember(baseClipboard, richCopy) {
            object : androidx.compose.ui.platform.ClipboardManager by baseClipboard {
                override fun setText(annotatedString: AnnotatedString) {
                    richCopy(annotatedString.text, MarkdownHtml.annotatedToHtml(annotatedString))
                }
            }
        }
        CompositionLocalProvider(
            LocalDensity provides Density(
                density = baseDensity.density,
                fontScale = baseDensity.fontScale * effectiveFontScale
            ),
            LocalClipboardManager provides richClipboard,
        ) {
            // Full-screen turntables live here, above the list, so one opened
            // from an answer survives that item scrolling out (see TurntableHost).
            val turntableHost = remember { TurntableHost() }
            val loadEarlier = LocalLoadEarlier.current
            val toolImageLoader = LocalToolImageLoader.current
            val toolImages = remember(toolImageLoader, imageScope, claudeSessionId, onOpenImage) {
                if (toolImageLoader == null || claudeSessionId.isNullOrBlank()) null
                else ToolImageSource(imageScope, claudeSessionId, toolImageLoader, onOpenImage)
            }
            Box(Modifier.fillMaxSize()) {
                turntableHost.Content()
                CompositionLocalProvider(LocalTurntableHost provides turntableHost, LocalToolImages provides toolImages) {
                SelectionContainer {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp).pointerInput(sessionKey) {
                            awaitPointerEventScope {
                                while (true) {
                                    // After the items had it: only a tap one of them used counts.
                                    val event = awaitPointerEvent(PointerEventPass.Final)
                                    val up = event.changes.firstOrNull { it.isConsumed } ?: continue
                                    if (event.type != PointerEventType.Release) continue
                                    val info = listState.layoutInfo
                                    val y = up.position.y + info.viewportStartOffset
                                    ownTap = info.visibleItemsInfo
                                        .firstOrNull { y >= it.offset && y < it.offset + it.size }
                                        ?.let { OwnTap(shownEntries, shownItems, info.viewportSize.height, it.key, it.size) }
                                }
                            }
                        },
                        verticalArrangement = Arrangement.spacedBy(cardGap),
                        contentPadding = PaddingValues(top = 8.dp, bottom = maxOf(8.dp, endRoom))
                    ) {
                        items(
                            items = rendered,
                            // Keys are namespaced per render type (see itemKey) so a
                            // Single entry id can never collide with a ToolGroup key —
                            // a duplicate LazyColumn key is a hard crash, not a glitch.
                            key = { itemKey(it) }
                        ) { item ->
                            val highlighted = currentMatchKey != null && itemKey(item) == currentMatchKey
                            Box(
                                // The border is drawn over the content: a card
                                // with its own background hides the tint.
                                modifier = if (highlighted)
                                    Modifier
                                        .background(CRTheme.colors.tintYellow, RoundedCornerShape(6.dp))
                                        .border(2.dp, CRTheme.colors.working, RoundedCornerShape(6.dp))
                                else Modifier
                            ) {
                                when (item) {
                                    is RenderItem.Single -> when (val e = item.entry) {
                                        is TranscriptEntry.UserPrompt -> UserPromptCard(e)
                                        is TranscriptEntry.SlashCommand -> SlashCommandRow(e)
                                        is TranscriptEntry.AssistantText ->
                                            AssistantTextCard(
                                                e,
                                                framed = item.isFinalAnswer,
                                                onFileLink = onFileLink,
                                                onVerifyPaths = onVerifyPaths,
                                                loadImage = loadImage,
                                                onOpenImage = onOpenImage,
                                                imageScope = imageScope,
                                            )
                                        is TranscriptEntry.AssistantThinking -> ThinkingCard(e)
                                        // the dialog card shows this very question or plan
                                        is TranscriptEntry.ToolCall -> if (e.name != dialogCard?.hides || resultsByToolId[e.toolUseId] != null) when (e.name) {
                                            "AskUserQuestion" ->
                                                AskUserQuestionCard(e, resultsByToolId[e.toolUseId])
                                            "Task", "Agent" ->
                                                AgentCard(e, resultsByToolId[e.toolUseId])
                                            "ExitPlanMode" ->
                                                PlanCard(
                                                    e, resultsByToolId[e.toolUseId], onFileLink, onVerifyPaths,
                                                    loadImage, onOpenImage, imageScope,
                                                )
                                            else -> ToolRow(e, resultsByToolId[e.toolUseId])
                                        }
                                        is TranscriptEntry.ToolResult -> ToolResultCard(e)
                                        is TranscriptEntry.SystemNote ->
                                            if (e.subtype == INTERRUPTED_SUBTYPE) TimeGapRow("interrupted")
                                            else if (e.subtype == SKIPPED_RECORD_SUBTYPE) TimeGapRow(e.text)
                                            else SystemNoteRow(e)
                                    }
                                    is RenderItem.ToolGroup -> ToolGroupBlock(item.calls, resultsByToolId)
                                    is RenderItem.TurnSteps -> TurnStepsRow(item) {
                                        expandedTurns[item.turnKey] =
                                            !(expandedTurns[item.turnKey] ?: false)
                                    }
                                    is RenderItem.TimeGap -> TimeGapRow(item.label)
                                    is RenderItem.HistoryMarker -> HistoryMarkerRow(
                                        item.phase,
                                        loadEarlier?.takeIf { imageScope.isNotEmpty() }?.let { load -> { load(imageScope) } },
                                    )
                                }
                            }
                        }
                        if (tasks != null) item(key = TASKS_KEY) {
                            val open = tasksExpanded ?: turnRuns
                            TaskListCard(tasks, open) { tasksExpanded = !open }
                        }
                        if (skeletonShowing) {
                            item(key = "__working_skeleton__") { WorkingSkeletonCard() }
                        } else if (awaitingShowing) {
                            // Claude waits in a dialog on the live screen: the card answers it, and where it
                            // could not be read the plain one says to open the terminal.
                            item(key = "__awaiting_answer__") { dialogCard?.content?.invoke() ?: AwaitingAnswerCard() }
                        }
                    }
                }
                }
                // Prev/next user-prompt jumps — only useful with 2+ prompts.
                if (promptIndices.size > 1 && arrowsShown) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .hoverable(arrowsHover)
                            .padding(end = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OverlayCircleButton(
                            icon = Icons.Default.KeyboardArrowUp,
                            contentDescription = "Previous prompt",
                            onClick = { jumpToPrompt(-1) }
                        )
                        OverlayCircleButton(
                            icon = Icons.Default.KeyboardArrowDown,
                            contentDescription = "Next prompt",
                            onClick = { jumpToPrompt(1) }
                        )
                    }
                }
                if (!stickToBottom) {
                    OverlayCircleButton(
                        icon = Icons.Default.KeyboardArrowDown,
                        contentDescription = "Jump to bottom",
                        accent = true,
                        onClick = { jumpToBottom() },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            // beside what stands in that corner
                            .padding(end = if (endRoom > 0.dp) 84.dp else 12.dp, bottom = 12.dp)
                    )
                }
            }
        }
    }
}

/** What the auto-scroll decides from; see its effect in [TranscriptView]. */
private data class ListPosition(
    val scrolling: Boolean,
    /** One of our own scrolls runs. */
    val byProgram: Boolean,
    val moreBelow: Boolean,
    val nearEnd: Boolean,
    /** The user just opened or closed something in the list, and this is what it did. */
    val byTap: Boolean,
    /** Only here so that any change of it is looked at. */
    val layout: List<Any?>,
)

/** What the list was like when the user tapped the item [key]. */
private class OwnTap(
    val entries: List<TranscriptEntry>,
    val items: List<RenderItem>,
    val viewportHeight: Int,
    val key: Any,
    val size: Int,
)

/** Small semi-transparent circular overlay button used by chat navigation. */
@Composable
private fun OverlayCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
) {
    val c = CRTheme.colors
    Box(
        modifier = modifier
            .size(36.dp)
            .background(
                if (accent) c.accent.copy(alpha = 0.9f) else c.surface2.copy(alpha = 0.85f),
                CircleShape
            )
            .border(1.dp, if (accent) c.accent else c.border, CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            tint = if (accent) c.accentInk else c.textDim,
            modifier = Modifier.size(20.dp)
        )
    }
}

/** Inline search bar: query field · match position · prev/next · close. */
@Composable
private fun TranscriptSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    matchCount: Int,
    matchPos: Int,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val c = CRTheme.colors
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.surface)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                (event.key == Key.Escape).also { if (it) onClose() }
            }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            textStyle = CRType.mono.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onNext() }),
            modifier = Modifier
                .weight(1f)
                .focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    if (event.key != Key.Enter && event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                    if (event.isShiftPressed) onPrev() else onNext()
                    true
                }
                .background(c.surface2, RoundedCornerShape(6.dp))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            decorationBox = { inner ->
                Box {
                    if (query.isEmpty()) {
                        Text("Search transcript…", style = CRType.mono, color = c.textDim)
                    }
                    inner()
                }
            }
        )
        Text(
            if (matchCount > 0) "${matchPos + 1}/$matchCount" else "0/0",
            style = CRType.monoTiny,
            color = if (matchCount > 0) c.text else c.textDim
        )
        IconButton(onClick = onPrev, modifier = Modifier.size(28.dp), enabled = matchCount > 0) {
            Icon(Icons.Default.KeyboardArrowUp, "Previous match", tint = c.textDim, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onNext, modifier = Modifier.size(28.dp), enabled = matchCount > 0) {
            Icon(Icons.Default.KeyboardArrowDown, "Next match", tint = c.textDim, modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
            Text("✕", style = CRType.mono, color = c.textDim)
        }
    }
}
