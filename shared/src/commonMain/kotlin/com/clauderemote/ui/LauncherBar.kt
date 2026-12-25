package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clauderemote.model.ClaudeEffort
import com.clauderemote.model.ClaudeModel
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/** What is open at the Launcher's "⋮": the menu itself, or the choice one of its items leads to. */
private enum class BarMenu { MORE, MODEL, EFFORT }

/**
 * The Launcher's top bar: the everyday buttons, and everything else with its name behind "⋮" — so the app's name has
 * room and no icon has to be guessed. A null action is not offered. [onSwitchModel], [onSwitchEffort] and [onRestart]
 * only ask: the caller confirms them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LauncherBar(
    onSettings: () -> Unit,
    onJarvis: (() -> Unit)?,
    onVelin: (() -> Unit)?,
    onConnectAll: (() -> Unit)?,
    onSwitchModel: ((ClaudeModel) -> Unit)?,
    onSwitchEffort: ((ClaudeEffort) -> Unit)?,
    onRestart: (() -> Unit)?,
    onUsage: (() -> Unit)?,
    onCheckUpdate: (() -> Unit)?,
) {
    val c = CRTheme.colors
    var menu by remember { mutableStateOf<BarMenu?>(null) }
    val more: List<Triple<String, ImageVector, () -> Unit>> = buildList {
        if (onSwitchModel != null) add(Triple("Switch model for all sessions…", Icons.Default.SwapHoriz) { menu = BarMenu.MODEL })
        if (onSwitchEffort != null) add(Triple("Switch effort for all sessions…", Icons.Default.Speed) { menu = BarMenu.EFFORT })
        if (onRestart != null) add(Triple("Restart Claude everywhere…", Icons.Default.RestartAlt) { menu = null; onRestart() })
        if (onUsage != null) add(Triple("Usage", Icons.Default.DateRange) { menu = null; onUsage() })
        if (onCheckUpdate != null) add(Triple("Check for update", Icons.Default.SystemUpdate) { menu = null; onCheckUpdate() })
    }
    TopAppBar(
        title = {
            Text(
                "Claude Remote",
                style = CRType.cardTitle.copy(fontSize = 17.sp, color = c.accent),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        actions = {
            if (onJarvis != null) JarvisButton(onJarvis = onJarvis, onVelin = onVelin, tint = c.accent, size = 48.dp, iconSize = 22.dp)
            if (onConnectAll != null) IconButton(onClick = onConnectAll) {
                Icon(Icons.Default.PlayArrow, contentDescription = "Connect all sessions", tint = c.accent)
            }
            IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, contentDescription = "Settings", tint = c.textDim) }
            if (more.isNotEmpty()) Box {
                IconButton(onClick = { menu = BarMenu.MORE }) { Icon(Icons.Default.MoreVert, contentDescription = "More", tint = c.textDim) }
                val close = { menu = null }
                DropdownMenu(expanded = menu == BarMenu.MORE, onDismissRequest = close) {
                    more.forEach { (label, icon, run) ->
                        DropdownMenuItem(text = { Text(label) }, leadingIcon = { Icon(icon, contentDescription = null) }, onClick = run)
                    }
                }
                DropdownMenu(expanded = menu == BarMenu.MODEL, onDismissRequest = close) {
                    ClaudeModel.switchable.filter { it != ClaudeModel.DEFAULT }.forEach { model ->
                        DropdownMenuItem(text = { Text("Switch all to ${model.displayName}") }, onClick = { menu = null; onSwitchModel?.invoke(model) })
                    }
                }
                DropdownMenu(expanded = menu == BarMenu.EFFORT, onDismissRequest = close) {
                    ClaudeEffort.entries.forEach { effort ->
                        DropdownMenuItem(text = { Text("Switch all to ${effort.displayName}") }, onClick = { menu = null; onSwitchEffort?.invoke(effort) })
                    }
                }
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = c.surface, scrolledContainerColor = c.surface),
    )
}
