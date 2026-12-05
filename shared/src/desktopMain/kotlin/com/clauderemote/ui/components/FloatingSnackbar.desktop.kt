package com.clauderemote.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberDialogState
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.reprovide
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent

private const val MARGIN = 12

/**
 * An undecorated, non-focusable DialogWindow owned by the main window (so it stays above it and leaves with it),
 * kept at the main window's bottom-left corner as that window moves or resizes, and sized to what [content]
 * measures. The owner is read from the dialog itself (`window.owner`, which DialogWindow sets to the calling
 * window) because Compose keeps its own LocalWindow internal. AWT window coordinates and Compose window dp are
 * the same unit on desktop, which is why the owner's bounds go straight into [WindowPosition]. The dialog stays
 * invisible until it has been placed once, so it never flashes at the platform's default spot.
 *
 * Modeless: DialogWindow always makes a DOCUMENT_MODAL dialog (Compose 1.7.3), which blocked the main window for as
 * long as the snackbar showed and most likely kept a Mac from delivering the pointer Exit that ends its hover
 * pause. The modality is set while the dialog is still hidden (it is packed, so its content composes, before it is
 * shown): AWT reads it when the dialog is shown.
 *
 * Excluded from modal blocking (APPLICATION_EXCLUDE): with the main window usable during the countdown, a
 * FloatingDialog (DOCUMENT_MODAL) opened meanwhile would otherwise block the snackbar too (no "Vrátit", no hover)
 * and the close would happen behind the dialog. AWT checks the exclusion when a modal dialog is shown and when
 * this window is shown, so it is set at the same point as the modality. A toolkit that does not support it keeps
 * NO_EXCLUDE (AWT falls back silently).
 */
@Composable
actual fun FloatingSnackbar(
    visible: Boolean,
    theme: CRThemeSnapshot,
    content: @Composable () -> Unit,
) {
    if (!visible) return
    if (DesktopWindowing.inWindowSurfaces) {
        // Native Wayland: a non-focusable popup layer at the window's bottom-left corner (see DesktopWindowing).
        val margin = with(LocalDensity.current) { MARGIN.dp.roundToPx() }
        androidx.compose.ui.window.Popup(
            popupPositionProvider = remember(margin) {
                object : androidx.compose.ui.window.PopupPositionProvider {
                    override fun calculatePosition(
                        anchorBounds: androidx.compose.ui.unit.IntRect,
                        windowSize: androidx.compose.ui.unit.IntSize,
                        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
                        popupContentSize: androidx.compose.ui.unit.IntSize,
                    ) = androidx.compose.ui.unit.IntOffset(margin, windowSize.height - popupContentSize.height - margin)
                }
            },
            properties = androidx.compose.ui.window.PopupProperties(focusable = false),
        ) {
            theme.reprovide { content() }
        }
        return
    }
    var size by remember { mutableStateOf(DpSize(420.dp, 72.dp)) }
    var anchor by remember { mutableStateOf<Pair<java.awt.Rectangle, java.awt.Insets>?>(null) }
    val state = rememberDialogState(size = size)
    val a = anchor
    LaunchedEffect(a, size) {
        if (a == null) return@LaunchedEffect
        val (b, ins) = a
        state.position = WindowPosition(
            (b.x + ins.left + MARGIN).dp,
            (b.y + b.height - ins.bottom - MARGIN).dp - size.height,
        )
        state.size = size
    }
    DialogWindow(
        onCloseRequest = {},
        state = state,
        visible = a != null,
        title = "Claude Remote",
        undecorated = true,
        resizable = false,
        focusable = false,
    ) {
        val owner = window.owner
        DisposableEffect(owner) {
            window.modalityType = java.awt.Dialog.ModalityType.MODELESS
            window.modalExclusionType = java.awt.Dialog.ModalExclusionType.APPLICATION_EXCLUDE
            if (owner == null) return@DisposableEffect onDispose {}
            anchor = owner.bounds to owner.insets
            val follow = object : ComponentAdapter() {
                override fun componentMoved(e: ComponentEvent) { anchor = owner.bounds to owner.insets }
                override fun componentResized(e: ComponentEvent) { anchor = owner.bounds to owner.insets }
            }
            owner.addComponentListener(follow)
            onDispose { owner.removeComponentListener(follow) }
        }
        val density = LocalDensity.current
        theme.reprovide {
            // Unbounded so the content reports its own size, not the window's, and the window follows it.
            Box(
                Modifier
                    .wrapContentSize(Alignment.TopStart, unbounded = true)
                    .onSizeChanged { px -> with(density) { size = DpSize(px.width.toDp(), px.height.toDp()) } },
            ) {
                content()
            }
        }
    }
}
