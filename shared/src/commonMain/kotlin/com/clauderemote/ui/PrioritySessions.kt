package com.clauderemote.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/**
 * The Launcher's "Prioritní" section. The Launcher lists every server's sessions in ONE list (no folders, no server
 * sections — not [SessionGrouping]), so its priority section is global, where the drawer and the side panel have one
 * per server. Decided here, without Compose, so "a priority row is shown once" can be tested.
 */
internal object LauncherPriority {
    data class Section(val tabs: List<ClaudeSession>, val remotes: List<RemoteSession>) {
        val size: Int get() = tabs.size + remotes.size
        fun isEmpty(): Boolean = size == 0
    }

    /**
     * The priority rows: tabs whose tmux name is marked on their server and that are not in "needs attention"
     * ([attentionIds] — a waiting session stays there, as in [SessionGrouping]), and [remotes] (un-attached sessions)
     * marked the same way. Ordered like the Launcher's list: server, folder leaf, alias. The caller leaves both out of
     * its main list.
     */
    fun select(
        tabs: List<ClaudeSession>,
        remotes: List<RemoteSession>,
        attentionIds: Set<String>,
        priorities: Map<String, Set<String>>,
    ): Section {
        fun marked(serverId: String, name: String) = name in priorities[serverId].orEmpty()
        val t = tabs
            .filter { it.id !in attentionIds && marked(it.server.id, it.tmuxSessionName) }
            .sortedWith(compareBy({ it.server.name.lowercase() }, { it.folder.trimEnd('/').substringAfterLast('/').lowercase() }, { it.alias.lowercase() }, { it.id }))
        val r = remotes
            .filter { marked(it.server.id, it.tmuxSession.name) }
            .sortedWith(compareBy({ it.server.name.lowercase() }, { r -> TmuxNameParser.parse(r.tmuxSession.name, r.server.name).let { p -> p.folder.trimEnd('/').substringAfterLast('/').lowercase() + "\u0000" + p.alias.lowercase() } }, { it.tmuxSession.name }))
        return Section(t, r)
    }
}

/**
 * The ★ of a session row, in the colour the server list's ★ uses. With [onToggle] it is a tap target (☆ when not
 * marked) — the way to mark a row that has no context menu (a session with no tab here); without it only a marked row
 * shows anything.
 */
@Composable
internal fun PriorityStar(priority: Boolean, onToggle: (() -> Unit)?) {
    val c = CRTheme.colors
    if (onToggle == null) {
        if (priority) Text("★", style = CRType.monoTiny, color = c.working)
        return
    }
    // on a phone the ★ sits inside a row whose own tap connects the session: a 48 dp target, so a thumb toggles it
    // instead of opening the session; a screen reader hears what it does
    val what = if (priority) "Zrušit prioritu" else "Označit jako prioritní"
    Text(
        if (priority) "★" else "☆",
        style = CRType.bodyDim,
        color = if (priority) c.working else c.textDim,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .then(if (isMobile) Modifier.minimumInteractiveComponentSize() else Modifier)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = what, onClick = onToggle)
            .semantics { contentDescription = what }
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}
