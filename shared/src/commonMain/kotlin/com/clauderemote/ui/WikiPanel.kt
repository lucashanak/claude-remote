package com.clauderemote.ui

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
/** A drag resizes the session at most this often: a terminal is not resized at every pixel. */
private const val DRAG_STEP_MS = 120L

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

/**
 * [content] and, right of it, [panel]. [content] stays where it is in the composition whether the panel shows or not, so a
 * terminal in it is only made narrower. [onWidth] gets the width of the whole.
 */
@Composable
internal fun WikiBeside(
    show: Boolean,
    wanted: Int,
    onWanted: (Int) -> Unit,
    onWidth: (Int) -> Unit,
    panel: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val total = maxWidth.value.toInt()
        SideEffect { onWidth(total) }
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight()) { content() }
            if (show) {
                val width = wikiPanelWidth(total, wanted)
                WikiHandle(width, total, onWanted)
                Box(Modifier.width(width.dp).fillMaxHeight()) { panel() }
            }
        }
    }
}

@Composable
private fun WikiHandle(width: Int, total: Int, onWanted: (Int) -> Unit) {
    val density = LocalDensity.current.density
    val shown by rememberUpdatedState(width)
    val all by rememberUpdatedState(total)
    val write by rememberUpdatedState(onWanted)
    // where the pointer has got to, in dp; null = no drag
    var target by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(target != null) {
        while (target != null) {
            delay(DRAG_STEP_MS)
            target?.let { write(wikiPanelWidth(all, it.toInt())) }
        }
    }
    val drag = rememberDraggableState { px -> target = (target ?: shown.toFloat()) - px / density }
    Box(
        Modifier.width(HANDLE.dp).fillMaxHeight().background(CRTheme.colors.surface)
            .draggable(drag, Orientation.Horizontal, onDragStarted = { target = shown.toFloat() }, onDragStopped = {
                target?.let { write(wikiPanelWidth(all, it.toInt())) }
                target = null
            })
            .semantics { contentDescription = "Šířka panelu wiki" },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(if (target != null) 4.dp else 2.dp).fillMaxHeight().background(CRTheme.colors.textDim.copy(alpha = 0.4f)))
    }
}

/**
 * The reader as a panel. Keys belong to the session: after a click in the panel the focus goes back ([giveBack]), unless
 * the search field has it or something lies open over the document. Escape, while the panel has the focus, is [onEscape].
 */
@Composable
internal fun WikiPanelKeys(
    giveBack: () -> Unit,
    onEscape: () -> Unit,
    content: @Composable (searchFocus: (Boolean) -> Unit, holds: (Boolean) -> Unit) -> Unit,
) {
    var search by remember { mutableStateOf(false) }
    var held by remember { mutableStateOf(false) }
    var clicks by remember { mutableStateOf(0) }
    val back by rememberUpdatedState(giveBack)
    LaunchedEffect(clicks) {
        if (clicks == 0) return@LaunchedEffect
        delay(60)
        if (!search && !held) back()
    }
    // closed, or gone full screen: the session has the keys again
    DisposableEffect(Unit) { onDispose { back() } }
    Box(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) if (awaitPointerEvent(PointerEventPass.Final).type == PointerEventType.Release) clicks++
                }
            }
            .onKeyEvent {
                if (it.key != Key.Escape || it.type != KeyEventType.KeyDown) false
                else {
                    onEscape()
                    true
                }
            },
    ) {
        content({ search = it }, { open ->
            val closed = held && !open
            held = open
            if (closed) clicks++
        })
    }
}
