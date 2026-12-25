package com.clauderemote.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.formatElapsedCompact
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/** tmux's last activity (epoch SECONDS) by (server id, tmux name): two servers may hold a session of the same name. */
internal fun activityByTmux(remotes: List<RemoteSession>): Map<Pair<String, String>, Long> =
    remotes.associate { (it.server.id to it.tmuxSession.name) to it.tmuxSession.lastActivity }

/** How long ago something last happened in a session; null when the server did not say ([activityAtS] is 0). */
internal fun sinceActivity(activityAtS: Long, nowMs: Long): String? =
    if (activityAtS <= 0) null else formatElapsedCompact(nowMs / 1000 - activityAtS)

/** The time a session list shows: since the last activity, the same value the list is ordered by. Unknown = nothing. */
@Composable
internal fun LastActivityText(activityAtS: Long) {
    val ago = sinceActivity(activityAtS, System.currentTimeMillis()) ?: return
    Text(
        ago,
        style = CRType.monoTiny,
        color = CRTheme.colors.textDim,
        modifier = Modifier.clearAndSetSemantics { contentDescription = "Poslední aktivita před $ago" },
    )
}
