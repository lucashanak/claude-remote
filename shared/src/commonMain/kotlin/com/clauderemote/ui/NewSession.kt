package com.clauderemote.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.model.SshServer
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.FloatingSheet
import com.clauderemote.ui.components.ServerGlyph
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType

/** Where "New session" leads. */
internal sealed interface NewSessionTarget {
    /** There is no server to run it on. */
    data object AddServer : NewSessionTarget
    data class Connect(val server: SshServer) : NewSessionTarget
    data class Choose(val servers: List<SshServer>) : NewSessionTarget
}

/**
 * [currentServerId] = the server of the session on screen, null outside the terminal. One that was deleted since (its
 * tab lives on) is no answer. Favorites come first in a choice, as in the Launcher.
 */
internal fun newSessionTarget(servers: List<SshServer>, currentServerId: String?): NewSessionTarget =
    (servers.firstOrNull { it.id == currentServerId } ?: servers.singleOrNull())?.let { NewSessionTarget.Connect(it) }
        ?: if (servers.isEmpty()) NewSessionTarget.AddServer else NewSessionTarget.Choose(servers.sortedByDescending { it.favorite })

/** "New session" from its press to the Connect screen, by way of a choice of the server where one is needed. */
@Stable
internal class NewSessionChoice {
    /** The servers offered; null = nothing is asked. */
    var servers by mutableStateOf<List<SshServer>?>(null)
        private set

    fun start(target: NewSessionTarget, addServer: () -> Unit, connect: (SshServer) -> Unit) = when (target) {
        NewSessionTarget.AddServer -> addServer()
        is NewSessionTarget.Connect -> connect(target.server)
        is NewSessionTarget.Choose -> servers = target.servers
    }

    fun close() { servers = null }
}

@Composable
internal fun NewSessionChoiceSheet(choice: NewSessionChoice, connect: (SshServer) -> Unit) {
    choice.servers?.let { NewSessionServerSheet(it, onPick = { server -> choice.close(); connect(server) }, onDismiss = choice::close) }
}

/** The choice of a server for a new session; above everything, the raw terminal included. */
@Composable
internal fun NewSessionServerSheet(servers: List<SshServer>, onPick: (SshServer) -> Unit, onDismiss: () -> Unit) {
    val c = CRTheme.colors
    FloatingSheet(onDismiss = onDismiss, theme = CRThemeSnapshot.current(), maxWidth = 360.dp, widthFraction = 0.9f) { card ->
        CRCard(modifier = card, padding = PaddingValues(0.dp)) {
            Column(Modifier.fillMaxWidth()) {
                Text("New session on…", style = CRType.cardTitle, color = c.text, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                HorizontalDivider(color = c.border)
                Column(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    servers.forEach { server ->
                        Row(
                            Modifier.fillMaxWidth().clickable { onPick(server) }.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            ServerGlyph(name = server.name, modifier = Modifier.size(28.dp).clearAndSetSemantics {})
                            Column(Modifier.weight(1f)) {
                                Text(server.name, style = CRType.bodyDim, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(server.displayAddress, style = CRType.monoTiny, color = c.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (server.favorite) Text("★", color = c.working, style = CRType.bodyDim)
                        }
                    }
                }
                HorizontalDivider(color = c.border)
                Row(
                    Modifier.fillMaxWidth().clickable(onClick = onDismiss).padding(horizontal = 16.dp, vertical = 11.dp),
                    horizontalArrangement = Arrangement.Center,
                ) { Text("Cancel", style = CRType.bodyDim, color = c.textDim) }
            }
        }
    }
}
