package com.clauderemote.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.layout.Layout
import kotlinx.coroutines.flow.drop
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.CommandFetcher
import com.clauderemote.session.SlashCommand
import com.clauderemote.session.status.RemoteSessionStatus
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.components.ServerGlyph
import com.clauderemote.ui.components.StatusIndicator
import com.clauderemote.ui.components.color
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.ui.theme.LocalCRTerminalView
import kotlinx.coroutines.launch




@Composable
internal fun CRControlBar(
    session: ClaudeSession,
    activity: com.clauderemote.model.SessionActivity? = null,
    onSendCommand: (String) -> Unit,
    onSendEscape: () -> Unit,
    /** The Esc button; "n" stays [onSendEscape] (it answers a dialog). */
    onEsc: () -> Unit = onSendEscape,
    onPageUp: () -> Unit = {},
    onPageDown: () -> Unit = {},
    onSwitchModel: (ClaudeModel) -> Unit,
    onSwitchEffort: ((com.clauderemote.model.ClaudeEffort) -> Unit)? = null,
    onOpenCommands: () -> Unit,
    /** Model id of the session's newest answer, see [liveModel]. */
    liveModelId: String? = null,
    /** Id of that answer: a new one by the same model means that a /model did not take. */
    newestAnswerId: String? = null,
) {
    val c = CRTheme.colors
    val awaiting = activity == com.clauderemote.model.SessionActivity.APPROVAL_NEEDED

    // y/n and Enter take each other's places while a finger may be on its way to what stood there before.
    var armed by remember(awaiting, session.id) { mutableStateOf(false) }
    LaunchedEffect(awaiting, session.id) {
        kotlinx.coroutines.delay(ANSWER_GUARD_MS)
        armed = true
    }

    // The model picked here, until an answer tells the live one: /model is only typed into the session.
    var asked by remember(session.id) { mutableStateOf<ClaudeModel?>(null) }
    val answeredBy by rememberUpdatedState(liveModelId to newestAnswerId)
    LaunchedEffect(session.id) {
        snapshotFlow { answeredBy }.drop(1).collect { asked = null }
    }
    val current = liveModel(session, liveModelId)

    // Sessions whose mode was stepped here: Claude does not say which mode it is in now.
    var steppedModes by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val modeKnown = session.id !in steppedModes

    var showModePop by remember { mutableStateOf(false) }
    var showEffortPop by remember { mutableStateOf(false) }
    var showModelPop by remember { mutableStateOf(false) }

    // the popups stand above the bar: one laid over it had its last rows under the chips
    Column(modifier = Modifier.fillMaxWidth()) {
        // Mode popup
        if (showModePop) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                color = c.surface,
                shape = RoundedCornerShape(12.dp),
                tonalElevation = 8.dp,
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Text("MODE", style = CRType.sectionH, color = c.textDim,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    // Shift+Tab only steps to the next mode, so no list to pick from. In a dialog it is an answer
                    // ("Yes, and switch to accept edits"), so then it is off.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                enabled = !awaiting,
                            ) {
                                showModePop = false
                                steppedModes = (steppedModes - session.id + session.id).takeLast(200)
                                onSendCommand("\u001B[Z")
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(NEXT_MODE_LABEL, style = CRType.bodyDim,
                            color = if (awaiting) c.textDim else c.text,
                            modifier = Modifier.weight(1f))
                        if (awaiting) Text("Claude čeká na odpověď", style = CRType.monoTiny, color = c.textDim)
                    }
                }
            }
        }

        // Model popup
        if (showModelPop) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                color = c.surface,
                shape = RoundedCornerShape(12.dp),
                tonalElevation = 8.dp,
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Text("MODEL", style = CRType.sectionH, color = c.textDim,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    ClaudeModel.switchable.forEach { model ->
                        val isActive = asked == null && current == model
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (isActive) c.tintAccent else Color.Transparent,
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    showModelPop = false
                                    asked = model.takeIf { it != current }
                                    onSwitchModel(model)
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(model.displayName, style = CRType.bodyDim,
                                color = if (isActive) c.accent else c.text,
                                modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        // Effort popup. No "active" highlight — unlike mode/model, effort
        // isn't tracked on ClaudeSession (Claude doesn't echo it back in any
        // form this app parses), so there's nothing to compare against.
        if (showEffortPop && onSwitchEffort != null && !awaiting) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                color = c.surface,
                shape = RoundedCornerShape(12.dp),
                tonalElevation = 8.dp,
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Text("EFFORT", style = CRType.sectionH, color = c.textDim,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    com.clauderemote.model.ClaudeEffort.entries.forEach { effort ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    showEffortPop = false
                                    onSwitchEffort(effort)
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(effort.displayName, style = CRType.bodyDim, color = c.text,
                                modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        // Actual bar
        ControlBarRow(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.surface)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            chips = {
            // Mode chip
            val modeColor = when (session.mode) {
                ClaudeMode.YOLO -> c.modeYolo
                ClaudeMode.AUTO -> c.modeAuto
                ClaudeMode.PLAN -> c.modePlan
                ClaudeMode.AUTO_ACCEPT -> c.modeAuto
                ClaudeMode.NORMAL -> c.modeNormal
            }
            val modeShort = when (session.mode) {
                ClaudeMode.YOLO -> "YOLO"
                ClaudeMode.AUTO -> "AUTO"
                ClaudeMode.PLAN -> "PLAN"
                ClaudeMode.AUTO_ACCEPT -> "EDIT"
                ClaudeMode.NORMAL -> "NORM"
            }
            Surface(
                onClick = { showModePop = !showModePop; showModelPop = false; showEffortPop = false },
                color = if (modeKnown) modeColor.copy(alpha = 0.12f) else c.surface2,
                shape = RoundedCornerShape(6.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("mode", style = CRType.monoTiny, color = c.textDim)
                    if (modeKnown) Text(modeShort, style = CRType.pill, color = modeColor, maxLines = 1)
                }
            }

            // Model chip
            Surface(
                onClick = { showModelPop = !showModelPop; showModePop = false; showEffortPop = false },
                color = c.tintAccent,
                shape = RoundedCornerShape(6.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("model", style = CRType.monoTiny, color = c.textDim)
                    Text(
                        asked?.let { "${it.displayName}…" } ?: modelLabel(session, liveModelId).uppercase(),
                        style = CRType.pill, color = c.accent, maxLines = 1,
                    )
                }
            }

            // Effort chip — no per-session "current" state to show (see the
            // popup's kdoc), just a launcher for the picker.
            if (onSwitchEffort != null && !awaiting) {
                Surface(
                    onClick = { showEffortPop = !showEffortPop; showModePop = false; showModelPop = false },
                    color = c.surface2,
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text("effort", style = CRType.monoTiny, color = c.textDim)
                    }
                }
            }

            },
            // Claude 2.1.32x's dialogs have no y/n keys: Enter takes the focused option, Escape says no.
            // `n\r` was ignored but its Enter picked the focused "1. Yes" — "n" APPROVED (2026-11-11).
            answer = if (awaiting) {
                {
                    CtrlButton("y", emphasized = true) { if (armed) onSendCommand("\r") }
                    CtrlButton("n", emphasized = true) { if (armed) onSendEscape() }
                }
            } else null,
            keys = {
            // /cmd
            Surface(
                onClick = onOpenCommands,
                color = c.surface2,
                shape = RoundedCornerShape(6.dp),
            ) {
                Text("/cmd", style = CRType.pill, color = c.textDim,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }

            // Scroll the tmux pane via copy-mode (NOT stdin)
            CtrlButton("PgUp") { onPageUp() }
            CtrlButton("PgDn") { onPageDown() }
            // Esc
            CtrlButton("Esc") { onEsc() }
            // C-c
            CtrlButton("C-c") { onSendCommand("") }
            // no dialog, no y/n: Escape would interrupt the work and Enter send what is typed under a "yes"
            if (!awaiting) CtrlButton("Enter") { if (armed) onSendCommand("\r") }
            },
        )
    }
}

/** How long a tap on y, n or Enter is ignored after the button appeared. */
internal const val ANSWER_GUARD_MS = 600L

/**
 * [chips] at the left, [keys] at the right, scrolling when they do not fit. The [answer] to a dialog stands before the
 * keys and always whole; then the chips scroll too.
 */
@Composable
private fun ControlBarRow(
    modifier: Modifier,
    chips: @Composable () -> Unit,
    answer: (@Composable () -> Unit)?,
    keys: @Composable () -> Unit,
) {
    @Composable
    fun Group(scrolls: Boolean, content: @Composable () -> Unit) = Row(
        modifier = if (scrolls) Modifier.horizontalScroll(rememberScrollState()) else Modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }

    Layout(content = { Group(true, chips); Group(false) { answer?.invoke() }; Group(true, keys) }, modifier = modifier) { (left, middle, right), constraints ->
        val gap = 6.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val width = constraints.maxWidth
        val m = middle.measure(loose)
        val middleWidth = if (answer == null) 0 else m.width + gap
        // the keys keep a visible piece to scroll by
        val piece = 56.dp.roundToPx()
        val l = left.measure(loose.copy(maxWidth = (width - middleWidth - gap - piece).coerceAtLeast(0)))
        val r = right.measure(loose.copy(maxWidth = (width - middleWidth - gap - l.width).coerceAtLeast(0)))
        val height = maxOf(l.height, m.height, r.height)
        layout(width, height) {
            l.placeRelative(0, (height - l.height) / 2)
            r.placeRelative(width - r.width, (height - r.height) / 2)
            m.placeRelative(width - r.width - middleWidth, (height - m.height) / 2)
        }
    }
}

// ---------------------------------------------------------------------------
// SESSION SIDE PANEL — redesigned (CRCard + group-by-server)
// ---------------------------------------------------------------------------

