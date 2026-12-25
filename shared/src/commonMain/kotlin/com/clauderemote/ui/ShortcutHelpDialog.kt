package com.clauderemote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType

/** Every shortcut that does something here: the keyboard mode exists only on Android. */
internal fun helpShortcuts(mobile: Boolean): List<AppShortcut> =
    AppShortcut.entries.filter { mobile || it != AppShortcut.TOGGLE_KEYBOARD_MODE }

/**
 * Ctrl+Shift+H. Rendered from [helpShortcuts], so it lists
 * exactly what the dispatcher handles — there is no second list to forget.
 *
 * The closing note matters as much as the table: the shortcuts moved from
 * plain Ctrl to Ctrl+Shift, and "where did Ctrl+K go" is answered by saying
 * that plain Ctrl now belongs to the terminal.
 */
@Composable
internal fun ShortcutHelpDialog(
    visible: Boolean,
    theme: CRThemeSnapshot,
    onDismiss: () -> Unit,
) {
    val c = theme.colors
    com.clauderemote.ui.components.FloatingDialog(
        visible = visible,
        onDismiss = onDismiss,
        theme = theme,
        title = { Text("Klávesové zkratky", style = CRType.cardTitle, color = c.text) },
        text = {
            ShortcutList()
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Zavřít", color = c.accent) }
        },
    )
}

/** The table and its note, also shown in Settings → About. */
@Composable
internal fun ShortcutList() {
    val c = CRTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoxWithConstraints {
            // A narrow dialog or large text: the keys above their description, so that no word is broken.
            val stacked = maxWidth < 300.dp || LocalDensity.current.fontScale > 1.2f
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                helpShortcuts(isMobile).forEach { s ->
                    if (stacked) Column {
                        Text(s.keys, style = CRType.mono, color = c.accent)
                        Text(s.label, style = CRType.bodyDim, color = c.text)
                    } else Row(modifier = Modifier.fillMaxWidth()) {
                        Text(s.keys, style = CRType.mono, color = c.accent, modifier = Modifier.width(128.dp))
                        Text(s.label, style = CRType.bodyDim, color = c.text, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Holé Ctrl patří terminálu — Ctrl+W maže slovo, Ctrl+K do konce řádku, " +
                "Ctrl+C přeruší. Na Macu dál fungují Cmd+K, Cmd+N, Cmd+W a Cmd+Shift+T." +
                if (isMobile) "" else " Hledání v terminálu: Ctrl+Alt+F, na Macu Cmd+F.",
            style = CRType.bodyDim,
            color = c.textDim,
        )
    }
}
