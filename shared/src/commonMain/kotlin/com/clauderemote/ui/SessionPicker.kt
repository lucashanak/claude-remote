package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.FloatingSheet
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType

/** Where the "Sessions" button shows the sessions. */
internal enum class SessionsSurface { DRAWER, SIDE_PANEL, SHEET }

/** [hidden]: an overlay in the window would be behind the terminal, so the drawer is no choice. */
internal fun sessionsSurface(hidden: Boolean, wideMode: Boolean, sidebarHidden: Boolean): SessionsSurface = when {
    !hidden -> SessionsSurface.DRAWER
    wideMode && sidebarHidden -> SessionsSurface.SIDE_PANEL
    else -> SessionsSurface.SHEET
}

/** The session of a pane: a menu at the pane, or a [SessionPickSheet] when the terminal would cover the menu. */
@Composable
internal fun PaneSessionPicker(
    expanded: Boolean,
    asSheet: Boolean,
    tabs: List<ClaudeSession>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (asSheet) {
        if (expanded) SessionPickSheet(tabs, onPick = onPick, onDismiss = onDismiss)
        return
    }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        tabs.forEach { t ->
            DropdownMenuItem(
                text = { Text(t.tabTitle.ifBlank { t.displayLabel }, color = CRTheme.colors.text) },
                onClick = { onPick(t.id) },
            )
        }
    }
}

/** The open sessions as a list above everything, the raw terminal included. */
@Composable
internal fun SessionPickSheet(
    tabs: List<ClaudeSession>,
    activities: Map<String, SessionActivity> = emptyMap(),
    activeId: String? = null,
    onNew: (() -> Unit)? = null,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = CRTheme.colors
    FloatingSheet(onDismiss = onDismiss, theme = CRThemeSnapshot.current(), maxWidth = 320.dp, widthFraction = 0.8f) { card ->
        CRCard(modifier = card, padding = PaddingValues(0.dp)) {
            Column(Modifier.fillMaxWidth()) {
                Text("Sessions", style = CRType.cardTitle, color = c.text, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                HorizontalDivider(color = c.border)
                Column(Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    tabs.forEach { t ->
                        Row(
                            Modifier.fillMaxWidth()
                                .background(if (t.id == activeId) c.tintAccent else c.surface)
                                .clickable { onPick(t.id) }
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.size(8.dp).background(activityDotColor(activities[t.id], t.status), CircleShape))
                            Text(t.tabTitle, style = CRType.bodyDim, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            if (t.id != activeId) DraftBadge(t.id, small = true)
                        }
                    }
                }
                HorizontalDivider(color = c.border)
                Row(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.End) {
                    @Composable
                    fun Action(label: String, onClick: () -> Unit) =
                        Text(label, style = CRType.bodyDim, color = c.accent, modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 8.dp))
                    if (onNew != null) Action("New session", onNew)
                    Action("Cancel", onDismiss)
                }
            }
        }
    }
}
