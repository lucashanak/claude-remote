package com.clauderemote.ui.components

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberDialogState
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.reprovide

/**
 * A separate undecorated, transparent top-level window (it stacks above the SwingPanel terminal like any other
 * window), as wide as [maxWidth] and as tall as its content (an unspecified height packs the window).
 */
@Composable
actual fun FloatingSheet(
    onDismiss: () -> Unit,
    theme: CRThemeSnapshot,
    maxWidth: Dp,
    widthFraction: Float,
    content: @Composable (cardModifier: Modifier) -> Unit,
) {
    DialogWindow(
        onCloseRequest = onDismiss,
        state = rememberDialogState(
            position = WindowPosition.Aligned(Alignment.Center),
            size = DpSize(maxWidth, Dp.Unspecified),
        ),
        title = "Claude Remote",
        undecorated = true,
        transparent = true,
        resizable = false,
        onPreviewKeyEvent = { e ->
            if (e.key == Key.Escape && e.type == KeyEventType.KeyDown) {
                onDismiss(); true
            } else {
                false
            }
        },
    ) {
        theme.reprovide { content(Modifier.width(maxWidth)) }
    }
}
