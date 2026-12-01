package com.clauderemote.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.clauderemote.ui.theme.CRThemeSnapshot

/** Android has no heavyweight surface: the in-window Dialog is already above everything ([theme] is unused). */
@Composable
actual fun FloatingSheet(
    onDismiss: () -> Unit,
    theme: CRThemeSnapshot,
    maxWidth: Dp,
    widthFraction: Float,
    content: @Composable (cardModifier: Modifier) -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        content(Modifier.fillMaxWidth(widthFraction).widthIn(max = maxWidth))
    }
}
