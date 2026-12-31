package com.clauderemote.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.clauderemote.storage.VoiceButtonPlace
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.voice.assistant.VoicePhase
import kotlin.math.roundToInt

internal val VOICE_BUTTON_SIZE = 56.dp
private val BUTTON = VOICE_BUTTON_SIZE
private val EDGE = 16.dp

/** Its own place in the Launcher, above the "+", in the chat, and in the terminal, above Claude's input: so far from the bottom edge. */
internal val VOICE_BUTTON_LAUNCHER = 84.dp
internal val VOICE_BUTTON_CHAT = 8.dp
internal val VOICE_BUTTON_TERMINAL = 120.dp

/**
 * The empty space the chat keeps under its last message for the button, so that the newest answer is never under it. None when the
 * user has put the button higher: what it covers there can be scrolled down.
 */
internal fun voiceButtonRoom(place: VoiceButtonPlace?): Dp = if (place == null || place.y > 0.8f) VOICE_BUTTON_CHAT + VOICE_BUTTON_SIZE + 8.dp else 0.dp

/** The on-screen keyboard is up. */
@Composable
internal fun keyboardOpen(): Boolean = WindowInsets.ime.getBottom(LocalDensity.current) > 0

/**
 * Whether the voice button may stand over the screen: never over a dialog of Claude or its own panel. [keyboard] = the keyboard is
 * up on a screen that gives the button no place above it (the Launcher's search); in a session it stays, above the keyboard.
 */
internal fun voiceButtonShown(on: Boolean, serverOff: Boolean, phase: VoicePhase, keyboard: Boolean, dialog: Boolean): Boolean =
    on && !serverOff && phase == VoicePhase.Idle && !keyboard && !dialog

/**
 * The voice assistant's button over the whole of the parent: a tap dictates, a long press talks with Jarvis, dragging
 * moves it. Let go, it settles at the nearer side; [place] is what [onPlace] got, null = its own place, bottom right,
 * [home] above the edge. In that corner it never goes below [home], where the screen has another button.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VoiceButton(
    place: VoiceButtonPlace?,
    onPlace: (VoiceButtonPlace) -> Unit,
    onDictate: () -> Unit,
    onJarvis: () -> Unit,
    modifier: Modifier = Modifier,
    home: Dp = 8.dp,
) {
    val c = CRTheme.colors
    val haptic = LocalHapticFeedback.current
    BoxWithConstraints(modifier.fillMaxSize().padding(horizontal = EDGE, vertical = 8.dp)) {
        // in a strip above the keyboard too low for its own place it would slide down onto the input
        if (maxHeight < BUTTON * 2 || maxHeight < home - 8.dp + BUTTON) return@BoxWithConstraints
        val density = LocalDensity.current
        val free = with(density) { Offset((maxWidth - BUTTON).toPx().coerceAtLeast(0f), (maxHeight - BUTTON).toPx().coerceAtLeast(0f)) }
        val floor = (free.y - with(density) { (home - 8.dp).toPx() }).coerceAtLeast(0f)
        // where the finger has it now; null = not being dragged
        var dragged by remember { mutableStateOf<Offset?>(null) }
        val rest = if (place == null) Offset(free.x, floor)
        else Offset(if (place.x < 0.5f) 0f else free.x, (place.y * free.y).coerceAtMost(if (place.x < 0.5f) free.y else floor))
        val at = dragged ?: rest
        val now by rememberUpdatedState(rest)
        val put by rememberUpdatedState(onPlace)
        // a long press that then moves is still the long press
        var held by remember { mutableStateOf(false) }
        Box(
            Modifier
                .offset { IntOffset(at.x.roundToInt(), at.y.roundToInt()) }
                .size(BUTTON)
                .shadow(6.dp, CircleShape)
                .clip(CircleShape)
                // opaque also in the Glass look: a text under it would make it unreadable
                .background(c.surface.compositeOver(c.bg))
                .border(2.dp, c.accent, CircleShape)
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = "Diktovat",
                    onLongClickLabel = "Hovor s Jarvisem",
                    onLongClick = { held = true; haptic.performHapticFeedback(HapticFeedbackType.LongPress); onJarvis() },
                    onClick = onDictate,
                )
                .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false); held = false } }
                // inside the clickable: once past the slop the press is a drag and no tap
                .pointerInput(free, floor) {
                    detectDragGestures(
                        onDragCancel = { dragged = null },
                        onDragEnd = {
                            dragged?.let { d ->
                                val left = d.x < free.x / 2
                                put(VoiceButtonPlace(if (left) 0f else 1f, if (free.y > 0) (d.y.coerceAtMost(if (left) free.y else floor) / free.y).coerceIn(0f, 1f) else 1f))
                            }
                            dragged = null
                        },
                    ) { change, by ->
                        change.consume()
                        if (held) return@detectDragGestures
                        val d = (dragged ?: now) + by
                        dragged = Offset(d.x.coerceIn(0f, free.x), d.y.coerceIn(0f, free.y))
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.Mic, contentDescription = "Diktovat. Podržením hovor s Jarvisem.", tint = c.accent, modifier = Modifier.size(26.dp))
        }
    }
}
