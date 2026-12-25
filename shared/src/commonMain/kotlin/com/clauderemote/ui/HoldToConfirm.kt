package com.clauderemote.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One countdown for the finger, the mouse and the keyboard. Measured on frame times, so "animations off" can't shorten it. */
private class HoldCountdown(private val scope: CoroutineScope, private val holdMs: Int, private val onHeld: () -> Unit) {
    var progress by mutableFloatStateOf(0f)
        private set
    /** Let go too early: the button says how long to hold. */
    var hint by mutableStateOf(false)
        private set
    private var hold: Job? = null
    private var decay: Job? = null

    fun press() {
        if (hold != null) return
        decay?.cancel()
        hint = false
        hold = scope.launch {
            val start = withFrameNanos { it }
            do {
                progress = withFrameNanos { ((it - start) / 1_000_000f / holdMs).coerceIn(0f, 1f) }
            } while (progress < 1f)
            hold = null
            progress = 0f
            onHeld()
        }
    }

    fun release(tooEarly: Boolean = true) {
        val h = hold ?: return
        hold = null
        h.cancel()
        hint = tooEarly
        decay = scope.launch {
            animate(progress, 0f, animationSpec = tween(150)) { v, _ -> progress = v }
            delay(HINT_MS)
            hint = false
        }
    }

    private companion object {
        const val HINT_MS = 2_000L
    }
}

/**
 * Approve a risky permission only by holding for [holdMs] (D2): a tap, a brush or a pocket press
 * does nothing but say so. The fill shows how far the hold got; letting go early resets it. Space or Enter held on the
 * focused button counts the same; a screen reader gets it as the long-press action, deliberate by itself.
 */
@Composable
internal fun HoldToConfirmButton(label: String, enabled: Boolean, holdMs: Int = 1_500, onConfirmed: () -> Unit) {
    val c = CRTheme.colors
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val confirm by rememberUpdatedState(onConfirmed)
    val countdown = remember(holdMs) {
        HoldCountdown(scope, holdMs) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            confirm()
        }
    }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) countdown.release(tooEarly = false) }
    val fill = c.approval.copy(alpha = 0.35f)
    val shape = RoundedCornerShape(20.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (enabled) c.tintOrange else c.surface2)
            .border(1.5.dp, if (focused) c.approval else Color.Transparent, shape)
            .drawBehind { drawRect(fill, size = Size(size.width * countdown.progress, size.height)) }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                if (enabled) onLongClick(label) { confirm(); true } else disabled()
            }
            .onFocusChanged {
                if (focused && !it.isFocused) countdown.release()
                focused = it.isFocused
            }
            .onKeyEvent { e ->
                if (!enabled || e.key != Key.Spacebar && e.key != Key.Enter && e.key != Key.NumPadEnter) return@onKeyEvent false
                // A held key repeats its KeyDown: the running countdown ignores it.
                if (e.type == KeyEventType.KeyDown) countdown.press() else if (e.type == KeyEventType.KeyUp) countdown.release()
                true
            }
            .focusable(enabled)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(onPress = {
                    countdown.press()
                    try { tryAwaitRelease() } finally { countdown.release() }
                })
            }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        val color = if (enabled) c.approval else c.textDim
        // Keeps its place under the hint, so the button doesn't change its width.
        Text(label, style = CRType.cardTitle, color = color, modifier = Modifier.alpha(if (countdown.hint) 0f else 1f))
        if (countdown.hint) Text("Drž ${"%.1f".format(java.util.Locale.ROOT, holdMs / 1000f).replace('.', ',')} s", style = CRType.cardTitle, color = color)
    }
}
