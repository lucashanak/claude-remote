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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.connection.OldInputWaits
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.ReconnectInfo
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlinx.coroutines.delay

private val ClaudeSession.isLost get() = status == SessionStatus.DISCONNECTED || status == SessionStatus.ERROR

internal const val OLD_INPUT_TEXT = "Waiting for earlier input to expire…"
private const val OLD_INPUT_TOLD_MS = 1_000L

/** The terminal of [tab] has waited for its old input for [OLD_INPUT_TOLD_MS], and still does. */
@Composable
private fun waitsForOldInput(tab: String): Boolean {
    val waits by OldInputWaits.running.collectAsState()
    val since = waits.firstOrNull { it.tab == tab }?.sinceNanos ?: return false
    var told by remember(tab, since) { mutableStateOf(false) }
    LaunchedEffect(tab, since) { delay(OLD_INPUT_TOLD_MS - (System.nanoTime() - since) / 1_000_000); told = true }
    return told
}

/**
 * The strip over a lost session: red with "Reconnect", yellow without a button while it connects again. The same height
 * in both, for the terminal under it is the tmux window's size. A first connect shows nothing: a strip that goes away
 * once connected would resize that window right after the start. Only a terminal that waits for its old input says so
 * in every state, for that takes up to 20 s.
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
    val waiting = waitsForOldInput(session.id)
    val connecting = !session.isLost && (waiting || session.status == SessionStatus.CONNECTING && session.id in lost)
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
                if (waiting) OLD_INPUT_TEXT else label ?: if (connecting) "Connecting…" else "Disconnected",
                style = CRType.bodyDim,
                color = if (connecting) c.working else c.disconnected,
                maxLines = if (waiting) 2 else 1, // beside the button a narrow phone has no room for it in one
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (!connecting && onReconnect != null) {
                TextButton(onClick = { onReconnect(session.id) }) { Text("Reconnect", color = c.accent) }
            }
        }
    }
}
