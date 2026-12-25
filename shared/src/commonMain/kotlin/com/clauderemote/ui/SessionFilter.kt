package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/**
 * The status filter above a list of sessions (the session drawer, the Launcher). Deliberately few states, not a chip
 * per activity: the question is almost always "what is waiting on me", "what is still running" or "what is done".
 */
internal enum class SessionFilter(val label: String) {
    All("Vše"),
    NeedsYou("Čeká"),
    Running("Běží"),
    Done("Hotovo");

    fun accepts(activity: SessionActivity?): Boolean = when (this) {
        All -> true
        NeedsYou -> activity == SessionActivity.APPROVAL_NEEDED
        Running -> activity == SessionActivity.WORKING
        Done -> activity == SessionActivity.WAITING_FOR_INPUT
    }

    /**
     * Un-attached tmux sessions have no activity of their own — the app isn't
     * reading their screen — so they can only ever answer "unknown". Showing
     * them under a status filter would be a guess presented as a fact.
     */
    val acceptsRemote: Boolean get() = this == All

    companion object {
        /** The drawer is narrow and keeps to three: every extra chip costs a row of the list it is meant to make findable. */
        val drawer = listOf(All, NeedsYou, Running)
    }
}

/** How many sessions each filter would show; [remotes] = sessions with no tab here, they count under [SessionFilter.All] only. */
internal fun sessionFilterCounts(tabs: List<ClaudeSession>, activities: Map<String, SessionActivity>, remotes: Int = 0): Map<SessionFilter, Int> =
    SessionFilter.entries.associateWith { f -> tabs.count { f.accepts(activities[it.id]) } + if (f.acceptsRemote) remotes else 0 }

internal fun filterSessions(sessions: List<ClaudeSession>, query: String): List<ClaudeSession> {
    if (query.isBlank()) return sessions
    return sessions.filter { s -> TextMatch.matches(query, s.folder, s.alias, s.server.name, s.mode.name) }
}

internal fun filterRemote(remote: List<RemoteSession>, query: String): List<RemoteSession> {
    if (query.isBlank()) return remote
    return remote.filter { r ->
        val parsed = TmuxNameParser.parse(r.tmuxSession.name, r.server.name)
        TextMatch.matches(query, parsed.folder, parsed.alias, r.server.name, r.tmuxSession.name)
    }
}

/** What a list that [query] and [filter] left empty says. */
internal fun nothingFoundText(query: String, filter: SessionFilter): String = when {
    query.isNotBlank() -> "Nic neodpovídá „$query“" + if (filter == SessionFilter.All) "" else " ve filtru ${filter.label}"
    filter == SessionFilter.NeedsYou -> "Nikdo na tebe nečeká"
    filter == SessionFilter.Running -> "Teď nic neběží"
    filter == SessionFilter.Done -> "Nic není hotové"
    else -> "No sessions"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SessionFilterChips(
    selected: SessionFilter,
    counts: Map<SessionFilter, Int>,
    onSelect: (SessionFilter) -> Unit,
    modifier: Modifier = Modifier,
    filters: List<SessionFilter> = SessionFilter.entries,
    /** The number also at [SessionFilter.All], for a list that does not say it elsewhere. */
    countAll: Boolean = false,
    /** The least height of the touched area; the pill inside keeps its own. */
    touchHeight: Dp = 0.dp,
) {
    val c = CRTheme.colors
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        filters.forEach { filter ->
            val count = counts[filter] ?: 0
            val isSelected = filter == selected
            // A filter that would empty the list is disabled rather than hidden:
            // a chip that appears and vanishes as sessions change state is a
            // moving target, and "Čeká 0" is itself the answer to the question.
            val enabled = count > 0 || filter == SessionFilter.All
            Box(
                Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .selectable(selected = isSelected, enabled = enabled, role = Role.RadioButton) { onSelect(filter) }
                    .heightIn(min = touchHeight),
                contentAlignment = Alignment.Center,
            ) {
                Pill(
                    text = if (filter == SessionFilter.All && !countAll) filter.label else "${filter.label} $count",
                    background = if (isSelected) c.tintAccent else c.surface2,
                    foreground = when {
                        isSelected -> c.accent
                        enabled -> c.textDim
                        else -> c.textDim.copy(alpha = 0.4f)
                    },
                    singleLine = true,
                )
            }
        }
    }
}

/** Never takes the focus by itself: on a phone that would open the keyboard over the list. */
@Composable
internal fun SessionSearchField(
    query: String, onQuery: (String) -> Unit, modifier: Modifier = Modifier, placeholder: String = "Filter…",
    /** Also the height left to the cross, which lies inside. */
    minHeight: Dp = 0.dp,
) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(8.dp)
    Box(modifier) {
        BasicTextField(
            value = query,
            onValueChange = onQuery,
            singleLine = true,
            textStyle = CRType.bodyDim.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .clip(shape)
                .background(c.surface2)
                .border(1.dp, c.border, shape)
                .padding(start = 12.dp, end = if (query.isEmpty()) 12.dp else 36.dp, top = 8.dp, bottom = 8.dp),
            decorationBox = { innerTextField ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(placeholder, style = CRType.bodyDim, color = c.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    innerTextField()
                }
            },
        )
        // Laid over the field, so that the field does not grow with the first letter.
        if (query.isNotEmpty()) Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
            IconButton(onClick = { onQuery("") }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.Close, contentDescription = "Clear search", tint = c.textDim, modifier = Modifier.size(16.dp))
            }
        }
    }
}
