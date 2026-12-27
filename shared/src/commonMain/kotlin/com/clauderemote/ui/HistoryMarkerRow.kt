package com.clauderemote.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.clauderemote.session.transcript.HistoryPhase
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlin.math.abs

/** Loads the older part of a session's chat (SessionOrchestrator.loadEarlier). Provided once, by App; null = the row only says so. */
internal val LocalLoadEarlier = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** The first row of a chat that starts mid-conversation. [onLoad] null = it cannot be loaded from here. */
@Composable
internal fun HistoryMarkerRow(phase: HistoryPhase, onLoad: (() -> Unit)?) {
    val c = CRTheme.colors
    val tap = onLoad?.takeIf { phase.canLoad }
    val label = when (phase) {
        HistoryPhase.IDLE -> if (onLoad == null) "earlier messages not loaded" else "↑ Load earlier messages"
        HistoryPhase.WAITING -> "Waiting for another transfer…"
        HistoryPhase.LOADING -> "Loading earlier messages…"
        HistoryPhase.FAILED -> "Couldn't load earlier messages · Retry"
        HistoryPhase.CHANGED -> "The transcript changed · Retry"
        HistoryPhase.LIMIT -> "Older messages stay on the server (memory limit)"
    }
    Row(
        modifier = Modifier.fillMaxWidth()
            .clickable(enabled = tap != null, role = Role.Button) { tap?.invoke() }
            .heightIn(min = 40.dp).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f), color = c.border.copy(alpha = 0.4f))
        Text(
            label,
            style = CRType.monoTiny,
            color = if (tap != null) c.accent else c.textDim,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        HorizontalDivider(modifier = Modifier.weight(1f), color = c.border.copy(alpha = 0.4f))
    }
}

/**
 * The chat as it was drawn last. From it the next composition sees that messages came (or went) at the head of the list,
 * and which ones the user was looking at: a list finds a moved item by its key only a hundred items around.
 */
internal class DrawnChat {
    var entries: List<TranscriptEntry> = emptyList()
        private set
    private var items: Map<Any, RenderItem> = emptyMap()
    private var hits: List<String> = emptyList()

    fun update(entries: List<TranscriptEntry>, rendered: List<RenderItem>, hits: List<String>) {
        if (this.entries !== entries || items.size != rendered.size) items = rendered.associateBy { itemKey(it) }
        this.entries = entries
        this.hits = hits
    }

    fun headChanged(now: List<TranscriptEntry>): Boolean =
        entries.isNotEmpty() && now.isNotEmpty() && entries !== now && entries.first().id != now.first().id

    /** Entry ids behind the row with [key]; empty for the rows that are none. */
    fun entriesOf(key: Any): List<String> = when (val item = items[key]) {
        is RenderItem.Single -> listOf(item.entry.id)
        is RenderItem.ToolGroup -> item.calls.map { it.id }
        else -> emptyList()
    }

    /** Whether a list whose first row was at [before] finds it at [now] by its key; -1 = it is gone. */
    fun isNear(before: Int, now: Int): Boolean = now >= 0 && abs(now - before) <= KEY_REACH

    /** The search hit that was number [pos]. */
    fun hit(pos: Int): String? = hits.getOrNull(pos)
}

/** How far from its last place a `LazyColumn` still finds its first row (NearestItemsExtraItemCount in Compose). */
private const val KEY_REACH = 100

/** Where to put the list so that the row at [offset] stays where it was. */
internal class KeptRow(val index: Int, val offset: Int)
