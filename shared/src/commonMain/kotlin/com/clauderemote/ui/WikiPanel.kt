package com.clauderemote.ui

import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.focusable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import kotlinx.coroutines.delay

/** The width of the window from which the wiki stands beside the session, on every platform. */
internal const val WIKI_SIDE_FROM = 840
internal const val WIKI_PANEL_MIN = 320
internal const val WIKI_SESSION_MIN = 420
internal const val WIKI_PANEL_DEFAULT = 400
private const val HANDLE = 14

/** The panel's width in a window [total] dp wide: neither side under its minimum. */
internal fun wikiPanelWidth(total: Int, wanted: Int): Int =
    wanted.coerceIn(WIKI_PANEL_MIN, maxOf(WIKI_PANEL_MIN, total - WIKI_SESSION_MIN - HANDLE))

internal enum class WikiMove { NONE, TO_PANEL, TO_SCREEN }

/**
 * What a change of the window's width does with the wiki that is looked at: full screen goes beside the session when there
 * is room and a session to stand beside, a panel goes full screen when the room is gone. A hidden one stays hidden.
 */
internal fun wikiMove(wide: Boolean, fullScreen: Boolean, panelShown: Boolean, session: Boolean): WikiMove = when {
    wide && fullScreen && session -> WikiMove.TO_PANEL
    !wide && panelShown -> WikiMove.TO_SCREEN
    else -> WikiMove.NONE
}

/** The line a document leaves in a message: its title and where the session finds it. */
internal fun wikiLine(title: String, path: String): String =
    "Dokument z wiki „${title.replace(Regex("\\s+"), " ").trim().ifEmpty { "Bez názvu" }}“: $path"

/** [line] behind what is written already, on a line of its own. */
internal fun wikiDraft(existing: String, line: String): String =
    if (existing.isBlank()) line else existing.trimEnd('\n') + "\n" + line

/** Which side of an open panel has the keys: the one clicked last. The desktop reads it in its AWT listeners too. */
class SideKeys {
    var panel by mutableStateOf(false)

    /** A key on its way to the terminal while the panel has the keys goes nowhere. */
    fun swallows(inTerminal: Boolean) = panel && inTerminal

    /** A press on a terminal the platform draws itself, which Compose does not see. */
    fun pressedTerminal() { panel = false }
}

private fun Modifier.onPress(act: () -> Unit) = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) act()
    }
}

/**
 * [content] and, right of it, [panel]. [content] stays where it is in the composition whether the panel shows or not, so a
 * terminal in it is only made narrower. [onWidth] gets the width of the whole, [onPress] whether the panel was pressed.
 * The side with the keys ([keysPanel]) has a line at its top.
 */
@Composable
internal fun WikiBeside(
    show: Boolean,
    wanted: Int,
    onWanted: (Int) -> Unit,
    onWidth: (Int) -> Unit,
    panel: @Composable () -> Unit,
    keysPanel: Boolean = false,
    onPress: (panel: Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val total = maxWidth.value.toInt()
        SideEffect { onWidth(total) }
        val press by rememberUpdatedState(onPress)
        val shown by rememberUpdatedState(show)
        // where the handle is being dragged to, as a width; nothing is resized until it is let go
        var target by remember { mutableStateOf<Float?>(null) }
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight().onPress { if (shown) press(false) }) {
                content()
                if (show && !keysPanel) KeysLine("Klávesy má session")
            }
            if (show) {
                val width = wikiPanelWidth(total, wanted)
                WikiHandle(width, total, onWanted) { target = it }
                Box(Modifier.width(width.dp).fillMaxHeight().onPress { press(true) }) {
                    panel()
                    if (keysPanel) KeysLine("Klávesy má wiki")
                }
            }
        }
        if (show) target?.let {
            Box(Modifier.offset(x = (total - wikiPanelWidth(total, it.toInt()) - HANDLE / 2).dp).width(3.dp).fillMaxHeight().background(CRTheme.colors.accent))
        }
    }
}

@Composable
private fun BoxScope.KeysLine(says: String) =
    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(2.dp).background(CRTheme.colors.accent).semantics { contentDescription = says })

@Composable
private fun WikiHandle(width: Int, total: Int, onWanted: (Int) -> Unit, onTarget: (Float?) -> Unit) {
    val density = LocalDensity.current.density
    val shown by rememberUpdatedState(width)
    val all by rememberUpdatedState(total)
    val write by rememberUpdatedState(onWanted)
    var target by remember { mutableStateOf(0f) }
    val drag = rememberDraggableState { px ->
        target -= px / density
        onTarget(target)
    }
    Box(
        Modifier.width(HANDLE.dp).fillMaxHeight().background(CRTheme.colors.surface)
            .draggable(drag, Orientation.Horizontal, onDragStarted = { target = shown.toFloat() }, onDragStopped = {
                write(wikiPanelWidth(all, target.toInt()))
                onTarget(null)
            })
            .semantics { contentDescription = "Šířka panelu wiki" },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(CRTheme.colors.textDim.copy(alpha = 0.4f)))
    }
}

/**
 * The reader as a panel while it has the keys ([keys]): they stay in it. Escape goes one step, and what is selected is
 * let go first; no other key reaches anything but the app's shortcuts ([onShortcut]).
 */
@Composable
internal fun WikiPanelKeys(
    keys: Boolean,
    onShortcut: (AppShortcut) -> Unit,
    onEscape: () -> Unit,
    content: @Composable (selectionEpoch: Int) -> Unit,
) {
    val focus = remember { FocusRequester() }
    var inside by remember { mutableStateOf(false) }
    var presses by remember { mutableStateOf(0) }
    // the library does not say whether anything is selected: a drag over the text is taken for a selection
    var selected by remember { mutableStateOf(false) }
    var epoch by remember { mutableStateOf(0) }
    // a selection let go takes the focus with it: asked for again
    LaunchedEffect(keys, presses, epoch) {
        if (!keys) return@LaunchedEffect
        delay(60)
        if (!inside) runCatching { focus.requestFocus() }
    }
    Box(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    var from = Offset.Zero
                    var at0 = 0L
                    var again = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        val at = event.changes.firstOrNull()?.position ?: continue
                        if (event.type == PointerEventType.Press) {
                            // a second press at the same place in time: a double click has selected a word
                            val now = event.changes.first().uptimeMillis
                            again = at0 != 0L && now - at0 < viewConfiguration.doubleTapTimeoutMillis &&
                                (at - from).getDistance() <= viewConfiguration.touchSlop
                            at0 = now
                            from = at
                        }
                        if (event.type == PointerEventType.Release) {
                            selected = again || (at - from).getDistance() > viewConfiguration.touchSlop
                            presses++
                        }
                    }
                }
            }
            .focusRequester(focus)
            .onFocusChanged { inside = it.hasFocus }
            .onPreviewKeyEvent {
                val shortcut = AppShortcuts.match(it)
                when {
                    shortcut != null -> { onShortcut(shortcut); true }
                    it.key == Key.Escape && selected -> {
                        if (it.type == KeyEventType.KeyDown) {
                            epoch++
                            selected = false
                        }
                        true
                    }
                    else -> false
                }
            }
            .onKeyEvent {
                when {
                    // the system's Back is no key of the session's
                    it.key == Key.Back -> false
                    it.key == Key.Escape -> {
                        if (it.type == KeyEventType.KeyDown) onEscape()
                        true
                    }
                    else -> true
                }
            }
            .focusable(),
    ) {
        content(epoch)
    }
}
