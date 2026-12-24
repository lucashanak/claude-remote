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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.CommandFetcher
import com.clauderemote.session.SlashCommand
import com.clauderemote.session.status.RemoteSessionStatus
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.voice.MicButton
import com.clauderemote.voice.WakeWordListener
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




private val PROMPT_TEMPLATES = listOf(
    "Fix bug in ",
    "Explain ",
    "Write tests for ",
    "Refactor ",
    "Add feature: ",
    "Review and improve ",
    "Create a ",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PromptInputBar(
    commands: List<SlashCommand>,
    onSend: (String) -> Unit,
    onSendCommand: (String) -> Unit,
    onAttachFile: (suspend () -> List<String>?)? = null,
    inputFocusRequester: FocusRequester? = null,
    onExpand: (() -> Unit)? = null,
    onSendChatCommand: (String) -> Unit = { onSendCommand(it + "\r") },
    /** A message the user takes back from [OutgoingStrip]: joins the draft, then [onRestored]. */
    restored: String? = null,
    onRestored: () -> Unit = {},
    /** The session's own draft ([PromptDrafts]); without one the bar keeps a single draft of its own. */
    draft: PromptDraft? = null,
    /**
     * Send with an empty field presses Enter in Claude. True as long as the caller does not say: over the terminal it confirms
     * what is on the screen. A caller that also shows the chat has to pass false there (TerminalScreen: true only in the Raw
     * view), because Enter approves a dialog the user may not see.
     */
    emptySendsEnter: Boolean = true,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics

    val promptScope = rememberCoroutineScope()
    val draft = draft ?: rememberSaveable(saver = remember { PromptDraft.saver(promptScope) }) { PromptDraft(promptScope) }
    var expanded by remember { mutableStateOf(false) }

    // Wake-word → dictation. The wake word listens on the same mic as
    // dictation, so pause it (via [dictating]) while a dictation is running;
    // each wake bumps [wakeSignal], which the MicButton picks up to start
    // listening hands-free into the input field below. Both belong to one
    // MicButton: a new one (another draft, back from the expanded editor)
    // must not start on an old wake.
    var dictating by remember(draft, expanded) { mutableStateOf(false) }
    var wakeSignal by remember(draft, expanded) { mutableStateOf(0) }
    val onWake by rememberUpdatedState { wakeSignal++ }
    WakeWordListener(
        paused = dictating,
        onWake = { onWake() },
    )

    // Another draft has a field of its own (below): it takes the focus over if the old one had it, else the phone would
    // open its keyboard on every switch. A bar that comes to the screen takes the focus.
    val fieldFocused = remember { booleanArrayOf(true) }
    val takeFocus = remember(draft) { fieldFocused[0] }
    LaunchedEffect(draft) {
        if (takeFocus) try { inputFocusRequester?.requestFocus() } catch (_: Exception) {}
    }

    // Power saving: a caret that does not blink, one per field (each tracks its own focus).
    val caretExpanded = rememberSteadyCaret(c.accent)
    val caretCompact = rememberSteadyCaret(c.accent)
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(restored) {
        if (restored != null) {
            draft.setInput(com.clauderemote.session.service.ChatOutbound.restoredInto(draft.text.text, restored))
            onRestored()
        }
    }
    var showTemplates by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }

    val suggestions = if (draft.text.text.startsWith("/") && draft.text.text.length > 1 && !draft.text.text.contains("\n")) {
        commands.filter { it.command.contains(draft.text.text.trim(), ignoreCase = true) }.take(5)
    } else emptyList()

    val canSend = !draft.uploading && (emptySendsEnter || draft.message() != null)
    val sendColors = ButtonDefaults.buttonColors(
        containerColor = c.accent, contentColor = c.accentInk,
        disabledContainerColor = c.surface2, disabledContentColor = c.textDim,
    )

    fun buildAndSend() {
        if (draft.uploading) return // the message would go without the file
        val message = draft.message()
        if (message == null) {
            if (emptySendsEnter) onSendCommand("\r")
            return
        }
        onSend(message)
        draft.sent(message)
        expanded = false
    }

    // Full-screen expanded editor
    if (expanded) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = c.surface,
            tonalElevation = 4.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { expanded = false }) { Text("Collapse", color = c.textDim) }
                        TextButton(onClick = { showTemplates = !showTemplates }) { Text("Templates", color = c.textDim) }
                        TextButton(onClick = { showHistory = !showHistory }) { Text("History", color = c.textDim) }
                    }
                    Text("${draft.text.text.length} chars", style = CRType.monoTiny, color = c.textDim)
                }

                if (showTemplates) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        PROMPT_TEMPLATES.forEach { tmpl ->
                            AssistChip(
                                onClick = { draft.setInput(tmpl); showTemplates = false },
                                label = { Text(tmpl.trimEnd(), style = CRType.pill) }
                            )
                        }
                    }
                }

                if (showHistory && draft.history.isNotEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 150.dp).verticalScroll(rememberScrollState())
                    ) {
                        draft.history.take(10).forEach { item ->
                            Text(
                                text = if (item.length > 60) item.take(57) + "..." else item,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { draft.setInput(item); showHistory = false }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                style = CRType.bodyDim, color = c.text
                            )
                            HorizontalDivider(color = c.border)
                        }
                    }
                }

                DraftAttachments(draft)

                key(draft) {
                    BasicTextField(
                        value = draft.text,
                        onValueChange = { draft.text = it },
                        modifier = caretExpanded.trackFocus(Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 280.dp)
                            .padding(horizontal = 8.dp))
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown &&
                                    event.key == Key.Enter &&
                                    (event.isCtrlPressed || event.isMetaPressed)) {
                                    buildAndSend(); true
                                } else false
                            },
                        textStyle = CRType.bodyDim.copy(color = c.text),
                        cursorBrush = caretExpanded.brush(SolidColor(c.accent)),
                        onTextLayout = caretExpanded::onTextLayout,
                        decorationBox = { innerTextField ->
                            OutlinedTextFieldDefaults.DecorationBox(
                                value = draft.text.text,
                                innerTextField = { Box(caretExpanded.drawOn(draft.text.selection, windowFocused), propagateMinConstraints = true) { innerTextField() } },
                                enabled = true,
                                singleLine = false,
                                visualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
                                interactionSource = remember { MutableInteractionSource() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                placeholder = { Text("Type your message...\n\nEnter = new line\nSend button = submit", style = CRType.bodyDim, color = c.textDim) },
                                container = {
                                    OutlinedTextFieldDefaults.ContainerBox(
                                        enabled = true, isError = false,
                                        interactionSource = remember { MutableInteractionSource() },
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedContainerColor = c.surface,
                                            unfocusedContainerColor = c.surface
                                        )
                                    )
                                }
                            )
                        }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (onAttachFile != null) {
                            IconButton(
                                onClick = { draft.attach(onAttachFile) },
                                modifier = Modifier.size(36.dp), enabled = !draft.uploading
                            ) {
                                if (draft.uploading) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = c.accent)
                                else Icon(Icons.Default.Add, "Attach", tint = c.textDim, modifier = Modifier.size(20.dp))
                            }
                        }
                        if (draft.text.text.isNotBlank()) {
                            IconButton(onClick = { draft.setInput("") }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Default.Close, "Clear", tint = c.textDim, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                    Button(
                        onClick = { buildAndSend() },
                        contentPadding = PaddingValues(horizontal = 24.dp),
                        colors = sendColors, enabled = canSend
                    ) { Text("Send") }
                }
            }
        }
        return
    }

    // ── Compact mode (default) ───────────────────────────────────────────────
    Surface(color = c.surface, tonalElevation = 0.dp) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Slash suggestions
            if (suggestions.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    suggestions.forEach { cmd ->
                        AssistChip(
                            onClick = { onSendChatCommand(cmd.command); draft.setInput("") },
                            label = { Text(cmd.command, style = CRType.mono, maxLines = 1, softWrap = false) }
                        )
                    }
                }
            }

            // Compact input row
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onAttachFile != null) {
                    IconButton(
                        onClick = { draft.attach(onAttachFile) },
                        modifier = Modifier.size(32.dp), enabled = !draft.uploading
                    ) {
                        if (draft.uploading) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = c.accent)
                        else Icon(Icons.Default.Add, "Attach", tint = c.textDim, modifier = Modifier.size(18.dp))
                    }
                }

                // One field per draft: undo and the IME composition never cross sessions.
                key(draft) {
                    BasicTextField(
                        value = draft.text,
                        onValueChange = { draft.text = it },
                        modifier = caretCompact.trackFocus(Modifier.weight(1f).padding(horizontal = 4.dp))
                            .onFocusChanged { fieldFocused[0] = it.isFocused }
                            .then(if (inputFocusRequester != null) Modifier.focusRequester(inputFocusRequester) else Modifier)
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown &&
                                    event.key == Key.Enter &&
                                    (event.isCtrlPressed || event.isMetaPressed)) {
                                    buildAndSend(); true
                                } else false
                            },
                        textStyle = CRType.bodyDim.copy(color = c.text),
                        cursorBrush = caretCompact.brush(SolidColor(c.accent)),
                        onTextLayout = caretCompact::onTextLayout,
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.None),
                        decorationBox = { innerTextField ->
                            OutlinedTextFieldDefaults.DecorationBox(
                                value = draft.text.text,
                                innerTextField = { Box(caretCompact.drawOn(draft.text.selection, windowFocused), propagateMinConstraints = true) { innerTextField() } },
                                enabled = true,
                                singleLine = false,
                                visualTransformation = androidx.compose.ui.text.input.VisualTransformation.None,
                                interactionSource = remember { MutableInteractionSource() },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                placeholder = { Text("Message or /command...", style = CRType.bodyDim, color = c.textDim) },
                                container = {
                                    OutlinedTextFieldDefaults.ContainerBox(
                                        enabled = true, isError = false,
                                        interactionSource = remember { MutableInteractionSource() },
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedContainerColor = c.surface2,
                                            unfocusedContainerColor = c.surface2
                                        )
                                    )
                                }
                            )
                        }
                    )
                }

                // Clear the whole input — quick escape when dictation garbles
                // it. Only shown when there's something to clear.
                if (draft.text.text.isNotEmpty()) {
                    IconButton(onClick = { draft.setInput("") }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Close, "Clear input", tint = c.textDim, modifier = Modifier.size(18.dp))
                    }
                }

                // Dictation (cs-CZ STT) — no-op on platforms without speech
                // support. Also started hands-free by the wake word: a wake
                // bumps wakeSignal, which begins dictation into this field
                // (the user reviews the text and sends it manually).
                // Its own per draft: words still on their way belong where they were said.
                key(draft) {
                    MicButton(
                        value = draft.text,
                        onValueChange = { draft.text = it },
                        modifier = Modifier.size(32.dp),
                        tint = c.textDim,
                        autoStartSignal = wakeSignal,
                        onListeningChange = { dictating = it },
                    )
                }

                // Expand
                IconButton(onClick = { if (onExpand != null) onExpand() else expanded = true }, modifier = Modifier.size(32.dp)) {
                    Text("⤢", style = MaterialTheme.typography.titleMedium, color = c.textDim)
                }

                // History
                if (draft.history.isNotEmpty()) {
                    IconButton(onClick = { showHistory = !showHistory }, modifier = Modifier.size(32.dp)) {
                        Text("↑", style = MaterialTheme.typography.titleMedium, color = c.textDim)
                    }
                }

                Button(
                    onClick = { buildAndSend() },
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    colors = sendColors, enabled = canSend
                ) { Text("Send") }
            }

            // History popup
            if (showHistory && draft.history.isNotEmpty()) {
                Surface(
                    tonalElevation = 8.dp,
                    color = c.surface2,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                ) {
                    Column(modifier = Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
                        draft.history.take(8).forEach { item ->
                            Text(
                                text = if (item.length > 50) item.take(47) + "..." else item,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { draft.setInput(item); showHistory = false }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                style = CRType.bodyDim, color = c.text
                            )
                            HorizontalDivider(color = c.border)
                        }
                    }
                }
            }

            DraftAttachments(draft)
        }
    }
}

// ---------------------------------------------------------------------------
// Mini helpers
// ---------------------------------------------------------------------------

/** The draft's files as chips (the row scrolls: each of them can be taken away), the upload under way, what did not upload. */
@Composable
private fun DraftAttachments(draft: PromptDraft) {
    val c = CRTheme.colors
    if (draft.files.isNotEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            draft.files.forEachIndexed { idx, path ->
                InputChip(
                    selected = true, onClick = {},
                    label = {
                        Text(
                            path.substringAfterLast('/').replace('\n', ' '), style = CRType.pill, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp),
                        )
                    },
                    trailingIcon = {
                        Box(
                            Modifier.size(32.dp).clickable { draft.files = draft.files.filterIndexed { i, _ -> i != idx } },
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Default.Close, "Remove", modifier = Modifier.size(14.dp)) }
                    },
                    modifier = Modifier.height(32.dp)
                )
            }
        }
    }
    if (draft.uploading) DraftNotice("Nahrává se příloha", c.textDim, "Zrušit") { draft.cancelUpload() }
    if (draft.failed.isNotEmpty()) {
        DraftNotice("Nepodařilo se nahrát: ${draft.failed.joinToString(", ")}", c.disconnected, "Zavřít") { draft.failed = emptyList() }
    }
}

@Composable
private fun DraftNotice(text: String, color: Color, action: String, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = CRType.pill, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text(
            action, style = CRType.pill, color = CRTheme.colors.accent,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onAction).padding(horizontal = 8.dp, vertical = 8.dp),
        )
    }
}
