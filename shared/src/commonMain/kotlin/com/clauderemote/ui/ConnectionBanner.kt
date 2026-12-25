package com.clauderemote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.ReconnectInfo
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

private val ClaudeSession.isLost get() = status == SessionStatus.DISCONNECTED || status == SessionStatus.ERROR

/**
 * The strip over a lost session: red with "Reconnect", yellow without a button while it connects again. The same height
 * in both, for the terminal under it is the tmux window's size. A first connect shows nothing: a strip that goes away
 * once connected would resize that window right after the start.
 */
@Composable
internal fun ConnectionBanner(
    tabs: List<ClaudeSession>,
    session: ClaudeSession?,
    reconnect: ReconnectInfo?,
    onReconnect: ((String) -> Unit)?,
) {
    // Tabs lost since they were last connected; all of them, as a tab may be lost while another is on the screen.
    var lost by rememberSaveable { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(tabs) {
        lost = tabs.filter { it.isLost || it.status == SessionStatus.CONNECTING && it.id in lost }.map { it.id }
    }
    if (session == null) return
    val connecting = session.status == SessionStatus.CONNECTING && session.id in lost
    if (!session.isLost && !connecting) return
    val c = CRTheme.colors
    val label = rememberReconnectLabel(reconnect)
    Surface(color = if (connecting) c.tintYellow else c.tintRed) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
                .heightIn(min = if (onReconnect != null) 48.dp else 0.dp), // a TextButton's height
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (connecting) CircularProgressIndicator(Modifier.size(14.dp), color = c.working, strokeWidth = 2.dp)
            Text(
                label ?: if (connecting) "Connecting…" else "Disconnected",
                style = CRType.bodyDim,
                color = if (connecting) c.working else c.disconnected,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (!connecting && onReconnect != null) {
                TextButton(onClick = { onReconnect(session.id) }) { Text("Reconnect", color = c.accent) }
            }
        }
    }
}
