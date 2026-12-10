package com.clauderemote.ui

import androidx.compose.animation.core.animateFloat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp

/**
 * The app-wide power-saving switch ([com.clauderemote.storage.AppSettings.powerSaving]) as snapshot state, so every
 * pulsing indicator and caret follows a change in Settings at once. An idle window must not draw: on Linux each
 * frame is a full-window copy through XWayland (2026-12-03, N100 laptop: Xwayland 30–40 % with the window idle).
 */
object PowerSaving {
    var enabled: Boolean by mutableStateOf(false)

    /** [com.clauderemote.storage.AppSettings.terminalMaxFps] as snapshot state: the desktop terminal follows a change at once. */
    var terminalMaxFps: Int by mutableStateOf(com.clauderemote.storage.AppSettings.DEFAULT_TERMINAL_FPS)

    /** Frame cap while the desktop window is watched but not worked in (unfocused, or no input for 5 min). */
    const val WATCH_FPS = 10

    /** Frame cap while the window is neither focused nor touched for 5 min. */
    const val AWAY_FPS = 3

    /**
     * The desktop terminal's frame cap for the window's state. Drawing the terminal (JediTerm through Java2D/Metal)
     * was ~40 % of the Mac app's CPU, ~34 ms per frame of a 246×75 terminal, and it drew at the full cap whether
     * anyone looked or not (2026-12-10: 22–27 % of a core while a turn streamed). The setting while the user works in
     * the window; at most [WATCH_FPS] while it is still plausibly watched (a turn on a second screen, a user reading
     * without touching); at most [AWAY_FPS] when neither. A minimized window does not draw at all (paused elsewhere).
     */
    fun terminalFpsFor(setting: Int, focused: Boolean, present: Boolean): Int = when {
        focused && present -> setting
        focused || present -> minOf(setting, WATCH_FPS)
        else -> minOf(setting, AWAY_FPS)
    }.coerceAtLeast(1)

    /**
     * Whether the desktop app counts as in the background ([com.clauderemote.session.SessionOrchestrator.setBackgroundMode]:
     * the 60 s keepalive, the slower pollers and reconnects the phone uses): only while nothing of it can be seen —
     * minimized, or the screen locked. Never for "no input for 5 min": that counts input to this app only, so a
     * window watched on a second screen while the user works elsewhere would get a 3-minute dead-link detection, a
     * Chat view polled every 30 s and frozen status chips.
     */
    fun desktopBackground(minimized: Boolean, screenLocked: Boolean): Boolean = minimized || screenLocked
}

/**
 * Alpha of a pulsing indicator: pulses between [from] and [to] only while [active], the window has focus and power
 * saving is off; otherwise a steady [steady] without any running animation (an infinite transition asks for a frame
 * every vsync — 60–96 full-window redraws a second for a dot).
 */
@androidx.compose.runtime.Composable
internal fun pulseAlpha(active: Boolean, from: Float, to: Float, periodMs: Int, steady: Float = to, label: String = "pulse"): Float {
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    if (!active || PowerSaving.enabled || !windowFocused) return steady
    val t = androidx.compose.animation.core.rememberInfiniteTransition(label = label)
    return t.animateFloat(
        initialValue = from,
        targetValue = to,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            animation = androidx.compose.animation.core.tween(periodMs),
            repeatMode = androidx.compose.animation.core.RepeatMode.Reverse,
        ),
        label = label,
    ).value
}

/**
 * A caret that does not blink, for a multi-line `BasicTextField(TextFieldValue)` in power saving. Compose 1.7's own
 * caret blinks for as long as the field has focus (a full-window frame every 500 ms) and has no switch for it, so the
 * field gets an unspecified brush (Compose then runs no blink at all) and this draws a steady bar instead.
 *
 * Only while the text fits its field: an old-API field does not expose its scroll offset, and unscrolled is the one
 * case where the layout's caret rectangle is exactly where the caret is. A longer text keeps Compose's blinking caret.
 *
 * Use: [brush] as `cursorBrush`, [onTextLayout] as `onTextLayout`, [trackFocus] on the field's modifier and
 * [drawOn] around `innerTextField()` in the decoration box.
 */
internal class SteadyCaret {
    /** The caret colour; set on every composition (a theme change), read when drawing. */
    var color: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified
    private var layout by mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null)
    private var viewportHeight by mutableStateOf(0)
    private var focused by mutableStateOf(false)

    /** Read in composition (it picks the brush); the layout and viewport come from measure, the caret from draw. */
    private val fits: Boolean
        get() = layout?.let { viewportHeight > 0 && it.size.height <= viewportHeight } ?: false

    /** Composition reads only this boolean, not the layout written on every measure. */
    private val activeState = androidx.compose.runtime.derivedStateOf { PowerSaving.enabled && fits }
    val active: Boolean get() = activeState.value

    fun brush(normal: androidx.compose.ui.graphics.Brush): androidx.compose.ui.graphics.Brush =
        if (active) androidx.compose.ui.graphics.SolidColor(androidx.compose.ui.graphics.Color.Unspecified) else normal

    fun onTextLayout(result: androidx.compose.ui.text.TextLayoutResult) { layout = result }

    fun trackFocus(modifier: androidx.compose.ui.Modifier): androidx.compose.ui.Modifier =
        modifier.then(androidx.compose.ui.Modifier.onFocusChanged { focused = it.isFocused })

    /** Wrap the decoration box's `innerTextField()` in a Box with this modifier; the box's origin is the text's. */
    fun drawOn(
        selection: androidx.compose.ui.text.TextRange,
        windowFocused: Boolean,
    ): androidx.compose.ui.Modifier = androidx.compose.ui.Modifier
        .onSizeChanged { viewportHeight = it.height }
        .drawWithContent {
            drawContent()
            val l = layout ?: return@drawWithContent
            if (!active || !focused || !windowFocused || !selection.collapsed) return@drawWithContent
            val offset = selection.start.coerceIn(0, l.layoutInput.text.length)
            val r = l.getCursorRect(offset)
            val w = 2.dp.toPx()
            val x = (r.left + w / 2).coerceIn(w / 2, (size.width - w / 2).coerceAtLeast(w / 2))
            drawLine(color, androidx.compose.ui.geometry.Offset(x, r.top), androidx.compose.ui.geometry.Offset(x, r.bottom), w)
        }
}

@androidx.compose.runtime.Composable
internal fun rememberSteadyCaret(color: androidx.compose.ui.graphics.Color): SteadyCaret {
    return androidx.compose.runtime.remember { SteadyCaret() }.also { it.color = color }
}
