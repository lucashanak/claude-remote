package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.connection.HostKeyMismatchException
import com.clauderemote.connection.HostKeyPins
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/**
 * Above every screen (terminal and chat alike) while a server's host key is refused; a tap opens that server's editor.
 * A column, not an overlay: the desktop terminal is a heavyweight component that would draw over an overlay.
 */
@Composable
fun HostKeyBannerColumn(onEditServer: (String) -> Unit, content: @Composable BoxScope.() -> Unit) {
    val refusals by HostKeyPins.refusals.collectAsState()
    HostKeyBannerLayout(refusals, onEditServer, WindowInsets.systemBars.only(WindowInsetsSides.Top), content)
}

/**
 * With a banner it takes [topInsets] (the status bar; nothing on the desktop) and consumes them for the content below,
 * so the content does not pad for the bar a second time. Without one nothing is padded or consumed.
 */
@Composable
internal fun HostKeyBannerLayout(
    refusals: List<HostKeyMismatchException>,
    onEditServer: (String) -> Unit,
    topInsets: WindowInsets,
    content: @Composable BoxScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        if (refusals.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().background(CRTheme.colors.surface).windowInsetsPadding(topInsets)) {
                refusals.distinctBy { it.serverId }.forEach { refusal ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onEditServer(refusal.serverId) }.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            hostKeyBannerText(refusal),
                            style = CRType.bodyDim, color = CRTheme.colors.disconnected,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text("Review", style = CRType.pill, color = CRTheme.colors.accent, modifier = Modifier.padding(start = 12.dp))
                    }
                }
            }
        }
        val below = if (refusals.isEmpty()) Modifier else Modifier.consumeWindowInsets(topInsets)
        // A Box: in a column whatever the app draws over its screens (a button, the snackbar on Android) took their height.
        Box(Modifier.weight(1f).fillMaxWidth().then(below)) { content() }
    }
}

/** Two lines at most over every screen: the explanation and both fingerprints are in the editor a tap opens. */
internal fun hostKeyBannerText(refusal: HostKeyMismatchException): String {
    val name = refusal.serverName.let { if (it.length > 24) it.take(23) + "…" else it } // what happened must stay visible
    return if (refusal.saved == null) "$name: saved host key is damaged, not connecting"
    else "$name: host key CHANGED, not connecting"
}
