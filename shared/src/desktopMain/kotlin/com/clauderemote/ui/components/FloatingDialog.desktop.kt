package com.clauderemote.ui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberDialogState
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.reprovide
import java.awt.GraphicsEnvironment

/**
 * A real separate top-level OS window (DialogWindow), not an in-window
 * Compose overlay — it stacks above the main window's SwingPanel-embedded
 * terminal (JediTerm) the same way any other window would, regardless of
 * whether Raw or Chat is the active terminal view. The title/text/button
 * slots are laid out by hand here to match Material3 AlertDialog's shape,
 * since AlertDialog itself is the primitive we're replacing (a DialogWindow
 * hosts a full independent composition, not another AlertDialog). [theme]
 * re-establishes CRTheme's composition locals inside this window's own
 * composition root, which does not inherit them from the caller.
 *
 * The window is as tall as its content, up to the screen; content that still does not fit scrolls behind a visible
 * scrollbar. (It was a fixed 400×560 with no scrollbar: the "..." menu's last entries, Restart among them, sat below
 * the edge with nothing to hint at them.)
 */
@Composable
actual fun FloatingDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    theme: CRThemeSnapshot,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier,
    dismissButton: (@Composable () -> Unit)?,
    title: (@Composable () -> Unit)?,
    text: (@Composable () -> Unit)?,
) {
    if (!visible) return
    if (DesktopWindowing.inWindowSurfaces) {
        // Native Wayland: no separate windows (see DesktopWindowing); the same card as a dialog layer in the window,
        // so the window's own height is the limit.
        androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
            theme.reprovide {
                Box(Modifier.padding(vertical = 16.dp).widthIn(max = DIALOG_WIDTH)) {
                    FloatingDialogCard(theme, modifier, title, text, dismissButton, confirmButton)
                }
            }
        }
        return
    }
    val maxHeight = remember { maxDialogHeight() }
    val state = rememberDialogState(
        position = WindowPosition.Aligned(Alignment.Center),
        size = DpSize(DIALOG_WIDTH, Dp.Unspecified), // an unspecified height packs the window around its content
    )
    DialogWindow(
        onCloseRequest = onDismiss,
        state = state,
        title = "Claude Remote",
        resizable = true,
        onPreviewKeyEvent = { dismissOnEscape(it, onDismiss) },
    ) {
        val scroll = rememberScrollState()
        val density = LocalDensity.current
        // Compose packs a window once. Content that grows later (a list that loaded, a warning, an editor) would push the
        // buttons below the edge, so the window grows with it. Only growth counts: a window the user made smaller stays.
        LaunchedEffect(scroll) {
            var known = 0
            snapshotFlow { if (scroll.maxValue == Int.MAX_VALUE) 0 else scroll.maxValue + scroll.viewportSize }.collect { content ->
                if (known in 1 until content && scroll.maxValue > 0) {
                    val target = minOf(state.size.height + with(density) { scroll.maxValue.toDp() }, maxHeight)
                    if (target > state.size.height) {
                        state.size = DpSize(state.size.width, target)
                        state.position = WindowPosition.Aligned(Alignment.Center)
                    }
                }
                if (content > 0) known = content
            }
        }
        theme.reprovide {
            Box(Modifier.packedDialogSize(DIALOG_WIDTH, maxHeight).background(theme.colors.surface)) {
                FloatingDialogCard(theme, modifier, title, text, dismissButton, confirmButton, scroll)
            }
        }
    }
}

private val DIALOG_WIDTH = 400.dp

/** The screen's usable height (AWT units are dp here) minus room for the title bar and a margin. */
private fun maxDialogHeight(): Dp {
    val usable = runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds.height }.getOrDefault(720)
    return (usable - 72).coerceAtLeast(240).dp
}

/** Compose packs a window by measuring its content with constraints of 32 766 px (its "unlimited"), no real window's size. */
private const val PACKING_PX = 30_000

/**
 * While the window is being packed the dialog is [width] wide (so its texts wrap as they will) and as tall as its
 * content, at most [maxHeight]. In the window itself it fills whatever the window is, so a resized one has no gap.
 */
internal fun Modifier.packedDialogSize(width: Dp, maxHeight: Dp): Modifier = layout { measurable, c ->
    val w = if (c.maxWidth < PACKING_PX) c.maxWidth else width.roundToPx()
    val inWindow = c.maxHeight < PACKING_PX
    val h = if (inWindow) c.maxHeight else maxHeight.roundToPx()
    val placeable = measurable.measure(Constraints(minWidth = w, maxWidth = w, minHeight = if (inWindow) h else 0, maxHeight = h))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/** The dialog's title, text and buttons, laid out like Material3's AlertDialog (shared by both window modes). */
@Composable
internal fun FloatingDialogCard(
    theme: CRThemeSnapshot,
    modifier: Modifier,
    title: (@Composable () -> Unit)?,
    text: (@Composable () -> Unit)?,
    dismissButton: (@Composable () -> Unit)?,
    confirmButton: @Composable () -> Unit,
    scroll: ScrollState = rememberScrollState(),
) {
    val c = theme.colors
    Box(Modifier.background(c.surface).border(1.dp, c.border, RoundedCornerShape(0.dp))) {
        Column(modifier = modifier.fillMaxWidth().verticalScroll(scroll).padding(24.dp)) {
            if (title != null) {
                title()
                Spacer(Modifier.height(16.dp))
            }
            if (text != null) {
                text()
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                dismissButton?.invoke()
                confirmButton()
            }
        }
        if (scroll.canScrollForward || scroll.canScrollBackward) {
            // matchParentSize: the scrollbar must not make a short dialog as tall as the limit
            Box(Modifier.matchParentSize(), contentAlignment = Alignment.CenterEnd) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    modifier = Modifier.fillMaxHeight().padding(horizontal = 4.dp, vertical = 4.dp),
                    style = ScrollbarStyle(
                        minimalHeight = 32.dp,
                        thickness = 8.dp,
                        shape = RoundedCornerShape(4.dp),
                        hoverDurationMillis = 150,
                        unhoverColor = c.textDim.copy(alpha = 0.5f),
                        hoverColor = c.textDim,
                    ),
                )
            }
        }
    }
}
