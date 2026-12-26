package com.clauderemote.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/** Open tasks shown at most; the rest is a number. */
private const val MAX_TASK_ROWS = 6

/** Key of the card in the chat's list. */
internal const val TASKS_KEY = "__tasks__"

/** Claude's task list as it stands now, at the end of the chat. */
@Composable
internal fun TaskListCard(board: TaskBoard, expanded: Boolean, onToggle: () -> Unit) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    CRCard(
        background = c.surface,
        borderColor = c.border,
        padding = PaddingValues(0.dp),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = if (expanded) "Collapse" else "Expand", role = Role.Button, onClick = onToggle)
                    .padding(horizontal = m.cardPadH, vertical = 8.dp),
            ) {
                Text(if (expanded) "▼" else "▶", style = CRType.monoTiny, color = c.textDim, modifier = Modifier.padding(end = 6.dp))
                Text("Tasks ${board.done}/${board.items.size}", style = CRType.mono, color = c.text)
                if (!expanded && board.open > 0) Text(" · ${board.open} open", style = CRType.mono, color = c.textDim)
            }
            if (expanded) Column(
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.padding(start = m.cardPadH, end = m.cardPadH, bottom = 8.dp),
            ) {
                if (board.done > 0) TaskRow("✓", c.ready, "${board.done} done", c.textDim)
                val open = board.items.filter { !it.isDone }.sortedByDescending { it.isRunning }
                for (t in open.take(MAX_TASK_ROWS)) TaskRow(
                    if (t.isRunning) "◐" else "☐",
                    if (t.isRunning) c.working else c.textDim,
                    (if (t.isRunning) t.activeForm else null) ?: t.subject ?: "Task #${t.id}",
                    if (t.isRunning) c.text else c.textDim,
                    t.owner,
                )
                if (open.size > MAX_TASK_ROWS) {
                    Text("+${open.size - MAX_TASK_ROWS} more", style = CRType.monoTiny, color = c.textDim)
                }
            }
        }
    }
}

@Composable
private fun TaskRow(glyph: String, glyphColor: Color, text: String, color: Color, owner: String? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(glyph, style = CRType.mono, color = glyphColor, modifier = Modifier.padding(end = 6.dp))
        Text(text, style = CRType.mono, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (owner != null) {
            Text(
                "@$owner", style = CRType.monoTiny, color = CRTheme.colors.textDim, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp, top = 2.dp).widthIn(max = 120.dp))
        }
    }
}
