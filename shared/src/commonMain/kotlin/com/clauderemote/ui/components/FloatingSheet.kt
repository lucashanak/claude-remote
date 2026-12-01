package com.clauderemote.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.clauderemote.ui.theme.CRThemeSnapshot

/**
 * A card (a context menu, a small form) above every surface of the window, for the same reason as
 * [FloatingDialog]: on desktop a plain Compose `Dialog` darkened the window but drew its card below the
 * terminal's SwingPanel, so a right-click on a session in the side panel showed only the dark scrim and no
 * menu (Mac, 2026-12-01). The desktop actual is a separate undecorated window sized to its content; Android
 * keeps the in-window `Dialog`.
 *
 * [content] draws the card and puts [content]'s modifier on it: it carries the card's width for the platform
 * (a fraction of the screen up to [maxWidth] on a phone, [maxWidth] on desktop). Escape closes it on desktop.
 * [theme] must be captured with `CRThemeSnapshot.current()` in the caller's composition.
 */
@Composable
expect fun FloatingSheet(
    onDismiss: () -> Unit,
    theme: CRThemeSnapshot,
    maxWidth: Dp,
    widthFraction: Float,
    content: @Composable (cardModifier: Modifier) -> Unit,
)
