package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.model.SessionActivity
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.StatusIndicator
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.theme.CRStatusViz
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/** The action's name in [SessionContextSheet], carried on by the dialog it opens. */
internal const val RENAME_CS = "Přejmenovat"

/** The same action where the menu around it is English. */
internal const val RENAME = "Rename"

/** A rename the server turned down: what was typed, why it did not happen, and the [action] it was asked for by. */
internal class RenameRetry(val typed: String, val problem: String, val action: String)

/** Map a session activity to the status-dot style used in the menu header. */
fun SessionActivity.toMenuCRStatus(): CRStatus = when (this) {
    SessionActivity.WORKING -> CRStatus.Working
    SessionActivity.WAITING_FOR_INPUT -> CRStatus.Ready
    SessionActivity.APPROVAL_NEEDED -> CRStatus.Approval
    SessionActivity.IDLE -> CRStatus.Idle
    SessionActivity.DISCONNECTED -> CRStatus.Disconnected
}

/** "server · folder" with a long folder cut from its start: the last two parts are what tells sessions apart. */
internal fun shortLocation(location: String): String {
    val server = location.substringBefore(" · ")
    val folder = location.substringAfter(" · ", "")
    val parts = folder.split('/').filter { it.isNotEmpty() && it != "~" }
    return if (parts.size <= 2) location else "$server · …/" + parts.takeLast(2).joinToString("/")
}

/**
 * App-styled long-press action sheet for a session — matches the CR design
 * (surface card, border, accent rows) instead of the stock Material dialog.
 */
@Composable
fun SessionContextSheet(
    title: String,
    subtitle: String,
    status: CRStatus,
    canRename: Boolean,
    onRename: () -> Unit,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
    onDismiss: () -> Unit,
    /**
     * "Skrýt z tohoto zařízení": the tab leaves this device only, the session keeps running everywhere else.
     * Null hides the row.
     */
    onHide: (() -> Unit)? = null,
    /** The session is a priority one (★); used for the label of [onTogglePriority]. */
    priority: Boolean = false,
    /** "Označit jako prioritní" / "Zrušit prioritu" (shared through the server); null hides the row. */
    onTogglePriority: (() -> Unit)? = null,
) {
    val c = CRTheme.colors
    // A FloatingSheet, not a plain Dialog: on desktop the Dialog's card was drawn below the terminal (see FloatingSheet).
    com.clauderemote.ui.components.FloatingSheet(
        onDismiss = onDismiss,
        theme = com.clauderemote.ui.theme.CRThemeSnapshot.current(),
        maxWidth = 360.dp,
        widthFraction = 0.86f,
    ) { cardModifier ->
        CRCard(
            modifier = cardModifier,
            padding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        ) {
            Column(Modifier.fillMaxWidth()) {
                // Header
                Row(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusIndicator(status = status, modifier = Modifier.size(7.dp), viz = CRStatusViz.Dot)
                    Column(Modifier.weight(1f)) {
                        Text(title, style = CRType.cardTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (subtitle.isNotBlank()) {
                            Spacer(Modifier.height(1.dp))
                            Text(shortLocation(subtitle), style = CRType.monoTiny, color = c.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                HorizontalDivider(color = c.border, thickness = 1.dp)

                if (onTogglePriority != null) {
                    MenuRow(
                        Icons.Default.Star,
                        if (priority) "Zrušit prioritu" else "Označit jako prioritní",
                        if (priority) c.text else c.working,
                        onTogglePriority,
                    )
                }
                if (canRename) {
                    MenuRow(Icons.Default.Edit, RENAME_CS, c.text, onRename)
                }
                MenuRow(Icons.Default.Refresh, "Znovu připojit", c.text, onReconnect)
                // Kept apart from Close on purpose: Close kills the session for every device, this only drops the tab here.
                if (onHide != null) {
                    MenuRow(Icons.Default.VisibilityOff, "Skrýt z tohoto zařízení (běží dál)", c.text, onHide)
                }
                MenuRow(Icons.Default.Close, "Ukončit session všude", c.disconnected, onClose)

                HorizontalDivider(color = c.border, thickness = 1.dp)
                Row(
                    Modifier.fillMaxWidth().clickable(onClick = onDismiss)
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text("Zrušit", style = CRType.bodyDim, color = c.textDim)
                }
            }
        }
    }
}

/**
 * Long-press action sheet for a saved server. Long-press used to fire Quick
 * Connect directly (a new session) with no way to reach Edit on the dense card —
 * so server settings (e.g. the Tailscale host) were unreachable. This surfaces
 * Edit, Quick connect and Delete in one discoverable menu, matching the session
 * sheet.
 */
@Composable
fun ServerContextSheet(
    name: String,
    address: String,
    onEdit: () -> Unit,
    onQuickConnect: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = CRTheme.colors
    // A FloatingSheet, not a plain Dialog: on desktop the Dialog's card was drawn below the terminal (see FloatingSheet).
    com.clauderemote.ui.components.FloatingSheet(
        onDismiss = onDismiss,
        theme = com.clauderemote.ui.theme.CRThemeSnapshot.current(),
        maxWidth = 360.dp,
        widthFraction = 0.86f,
    ) { cardModifier ->
        CRCard(
            modifier = cardModifier,
            padding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(name, style = CRType.cardTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (address.isNotBlank()) {
                            Spacer(Modifier.height(1.dp))
                            Text(address, style = CRType.monoTiny, color = c.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                HorizontalDivider(color = c.border, thickness = 1.dp)
                MenuRow(Icons.Default.Edit, "Edit settings", c.text, onEdit)
                MenuRow(Icons.Default.PlayArrow, "Quick connect", c.text, onQuickConnect)
                MenuRow(Icons.Default.Delete, "Delete server", c.disconnected, onDelete)
                HorizontalDivider(color = c.border, thickness = 1.dp)
                Row(
                    Modifier.fillMaxWidth().clickable(onClick = onDismiss)
                        .padding(horizontal = 16.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text("Cancel", style = CRType.bodyDim, color = c.textDim)
                }
            }
        }
    }
}

@Composable
private fun MenuRow(icon: ImageVector, label: String, tint: Color, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .heightIn(min = if (isMobile) 48.dp else 0.dp)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Text(label, style = CRType.cardTitle, color = tint)
    }
}

/** [value] cut to [max] characters, the cursor and the selection with it. */
internal fun cappedField(value: TextFieldValue, max: Int): TextFieldValue =
    if (value.text.length <= max) value
    else TextFieldValue(value.text.take(max), TextRange(value.selection.start.coerceAtMost(max), value.selection.end.coerceAtMost(max)))

/**
 * App-styled rename dialog (alias input). The whole name is selected, Enter / Done confirms, an unchanged name only
 * closes. After a failed rename: [attempted] is what the user typed then, [problem] why it did not happen.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RenameSessionDialog(
    initialAlias: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    attempted: String? = null,
    problem: String? = null,
    /** What the menu that opened the dialog calls the action. */
    action: String = RENAME,
) {
    val c = CRTheme.colors
    val max = com.clauderemote.model.TmuxNameParser.ALIAS_MAX
    var text by remember { mutableStateOf((attempted ?: initialAlias).let { TextFieldValue(it, TextRange(0, it.length)) }) }
    // Once: a key and the keyboard's own action may both arrive.
    var done by remember { mutableStateOf(false) }
    fun submit() {
        if (done) return
        done = true
        val name = text.text.trim()
        if (name == initialAlias) onDismiss() else onConfirm(name)
    }
    com.clauderemote.ui.components.FloatingSheet(
        onDismiss = onDismiss,
        theme = com.clauderemote.ui.theme.CRThemeSnapshot.current(),
        maxWidth = 320.dp,
        widthFraction = 0.8f,
    ) { cardModifier ->
        CRCard(
            modifier = cardModifier,
            padding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        ) {
            Column(Modifier.fillMaxWidth()) {
                Text("$action session", style = CRType.cardTitle, color = c.text)
                Spacer(Modifier.height(14.dp))
                val shape = RoundedCornerShape(8.dp)
                val focus = remember { FocusRequester() }
                // Again when the window gets the focus: on desktop the sheet is a window of its own, which may be late.
                val windowFocused = LocalWindowInfo.current.isWindowFocused
                LaunchedEffect(windowFocused) { runCatching { focus.requestFocus() } }
                BasicTextField(
                    value = text,
                    // kolo 5 W5: an alias carries at most ALIAS_MAX characters into the tmux name
                    onValueChange = { text = cappedField(it, max) },
                    singleLine = true,
                    textStyle = CRType.cardTitle.copy(color = c.text),
                    cursorBrush = SolidColor(c.accent),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { submit() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focus)
                        .onPreviewKeyEvent { e ->
                            val enter = e.key == Key.Enter || e.key == Key.NumPadEnter
                            if (enter && e.type == KeyEventType.KeyDown) submit()
                            enter
                        }
                        .clip(shape)
                        .background(c.surface2)
                        .border(1.dp, c.border, shape)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    decorationBox = { inner ->
                        if (text.text.isEmpty()) Text("Alias…", style = CRType.bodyDim, color = c.textDim)
                        inner()
                    },
                )
                if (problem != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(problem, style = CRType.bodyDim, color = c.disconnected)
                }
                Spacer(Modifier.height(16.dp))
                // Under each other where big letters leave no room for both, never a name broken in two.
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    Text(
                        "Cancel",
                        style = CRType.cardTitle,
                        color = c.textDim,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.clickable(onClick = onDismiss).padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                    Text(
                        action,
                        style = CRType.cardTitle,
                        color = c.accent,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.clickable { submit() }.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}
