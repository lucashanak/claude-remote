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
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics

    // Wake-word → dictation. The wake word listens on the same mic as
    // dictation, so pause it (via [dictating]) while a dictation is running;
    // each wake bumps [wakeSignal], which the MicButton picks up to start
    // listening hands-free into the input field below.
    var dictating by remember { mutableStateOf(false) }
    var wakeSignal by remember { mutableStateOf(0) }
    WakeWordListener(
        paused = dictating,
        onWake = { wakeSignal++ },
    )

    LaunchedEffect(Unit) {
        try { inputFocusRequester?.requestFocus() } catch (_: Exception) {}
    }

    // TextFieldValue (not a plain String) so programmatic text changes
    // (dictation, prompt templates, history pick) can place the cursor at the
    // END. With the String overload, Compose preserves the prior selection
    // offset, so setting text while the field was empty left the caret stuck
    // at position 0 — reported after voice dictation.
    var text by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    // Power saving: a caret that does not blink, one per field (each tracks its own focus).
    val caretExpanded = rememberSteadyCaret(c.accent)
    val caretCompact = rememberSteadyCaret(c.accent)
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    // Set the field content and move the caret to the end — for every
    // non-typing update (typing goes through onValueChange, which keeps the
    // user's own caret).
    fun setInput(s: String) { text = TextFieldValue(s, TextRange(s.length)) }
    LaunchedEffect(restored) {
        if (restored != null) {
            setInput(com.clauderemote.session.service.ChatOutbound.restoredInto(text.text, restored))
            onRestored()
        }
    }
    // Joined by NUL, the one character no file name holds (a newline may be in one).
    var attachedFilesRaw by rememberSaveable { mutableStateOf("") }
    val attachedFiles: List<String> = if (attachedFilesRaw.isBlank()) emptyList() else attachedFilesRaw.split("\u0000")
    var uploading by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var showTemplates by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    val promptScope = rememberCoroutineScope()

    var historyRaw by rememberSaveable { mutableStateOf("") }
    val history: List<String> = if (historyRaw.isBlank()) emptyList()
    // "\u0000" as an ESCAPE, never a literal NUL byte in the source: a raw NUL
    // makes ripgrep classify this file as binary and skip it silently, so every
    // code search in the repo quietly misses it (MicButton's only call site is
    // in here — it read as "dead code" until someone searched with -a).
    else historyRaw.split("\u0000").filter { it.isNotBlank() }

    val suggestions = if (text.text.startsWith("/") && text.text.length > 1 && !text.text.contains("\n")) {
        commands.filter { it.command.contains(text.text.trim(), ignoreCase = true) }.take(5)
    } else emptyList()

    fun addToHistory(msg: String) {
        if (msg.isBlank()) return
        val updated = (listOf(msg) + history.filter { it != msg }).take(50)
        historyRaw = updated.joinToString("\u0000")
    }

    fun buildAndSend() {
        val userText = text.text.trim()
        if (attachedFiles.isEmpty() && userText.isNotBlank()) {
            addToHistory(userText)
            onSend(userText)
        } else if (attachedFiles.isNotEmpty()) {
            val fileRefs = attachedFiles.joinToString(" ") { "\"$it\"" }
            val prompt = if (userText.isNotBlank()) "Read $fileRefs — $userText" else "Read and analyze $fileRefs"
            addToHistory(prompt)
            onSend(prompt)
        } else {
            onSendCommand("\r")
            return
        }
        setInput("")
        attachedFilesRaw = ""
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
                    Text("${text.text.length} chars", style = CRType.monoTiny, color = c.textDim)
                }

                if (showTemplates) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        PROMPT_TEMPLATES.forEach { tmpl ->
                            AssistChip(
                                onClick = { setInput(tmpl); showTemplates = false },
                                label = { Text(tmpl.trimEnd(), style = CRType.pill) }
                            )
                        }
                    }
                }

                if (showHistory && history.isNotEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 150.dp).verticalScroll(rememberScrollState())
                    ) {
                        history.take(10).forEach { item ->
                            Text(
                                text = if (item.length > 60) item.take(57) + "..." else item,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { setInput(item); showHistory = false }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                style = CRType.bodyDim, color = c.text
                            )
                            HorizontalDivider(color = c.border)
                        }
                    }
                }

                if (attachedFiles.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        attachedFiles.forEachIndexed { idx, path ->
                            InputChip(
                                selected = true, onClick = {},
                                label = { Text(path.substringAfterLast('/'), style = CRType.pill) },
                                trailingIcon = {
                                    Icon(Icons.Default.Close, "Remove",
                                        modifier = Modifier.size(14.dp).clickable {
                                            attachedFilesRaw = attachedFiles.filterIndexed { i, _ -> i != idx }.joinToString("\u0000")
                                        })
                                },
                                modifier = Modifier.height(26.dp)
                            )
                        }
                    }
                }

                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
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
                            value = text.text,
                            innerTextField = { Box(caretExpanded.drawOn(text.selection, windowFocused), propagateMinConstraints = true) { innerTextField() } },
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

                Row(
                    modifier = Modifier.fillMaxWidth().padding(8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (onAttachFile != null) {
                            IconButton(
                                onClick = {
                                    if (!uploading) {
                                        uploading = true
                                        promptScope.launch {
                                            try {
                                                val paths = onAttachFile.invoke()
                                                if (paths != null) attachedFilesRaw = (attachedFiles + paths).joinToString("\u0000")
                                            } finally { uploading = false }
                                        }
                                    }
                                },
                                modifier = Modifier.size(36.dp), enabled = !uploading
                            ) {
                                if (uploading) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = c.accent)
                                else Icon(Icons.Default.Add, "Attach", tint = c.textDim, modifier = Modifier.size(20.dp))
                            }
                        }
                        if (text.text.isNotBlank()) {
                            IconButton(onClick = { setInput("") }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Default.Close, "Clear", tint = c.textDim, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                    Button(
                        onClick = { buildAndSend() },
                        contentPadding = PaddingValues(horizontal = 24.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.accentInk)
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
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    suggestions.forEach { cmd ->
                        AssistChip(
                            onClick = { onSendChatCommand(cmd.command); setInput("") },
                            label = { Text(cmd.command, style = CRType.mono) }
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
                        onClick = {
                            if (!uploading) {
                                uploading = true
                                promptScope.launch {
                                    try {
                                        val paths = onAttachFile.invoke()
                                        if (paths != null) attachedFilesRaw = (attachedFiles + paths).joinToString("\u0000")
                                    } finally { uploading = false }
                                }
                            }
                        },
                        modifier = Modifier.size(32.dp), enabled = !uploading
                    ) {
                        if (uploading) CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = c.accent)
                        else Icon(Icons.Default.Add, "Attach", tint = c.textDim, modifier = Modifier.size(18.dp))
                    }
                }

                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = caretCompact.trackFocus(Modifier.weight(1f).padding(horizontal = 4.dp))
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
                            value = text.text,
                            innerTextField = { Box(caretCompact.drawOn(text.selection, windowFocused), propagateMinConstraints = true) { innerTextField() } },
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

                // Clear the whole input — quick escape when dictation garbles
                // it. Only shown when there's something to clear.
                if (text.text.isNotEmpty()) {
                    IconButton(onClick = { setInput("") }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Close, "Clear input", tint = c.textDim, modifier = Modifier.size(18.dp))
                    }
                }

                // Dictation (cs-CZ STT) — no-op on platforms without speech
                // support. Also started hands-free by the wake word: a wake
                // bumps wakeSignal, which begins dictation into this field
                // (the user reviews the text and sends it manually).
                MicButton(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.size(32.dp),
                    tint = c.textDim,
                    autoStartSignal = wakeSignal,
                    onListeningChange = { dictating = it },
                )

                // Expand
                IconButton(onClick = { if (onExpand != null) onExpand() else expanded = true }, modifier = Modifier.size(32.dp)) {
                    Text("⤢", style = MaterialTheme.typography.titleMedium, color = c.textDim)
                }

                // History
                if (history.isNotEmpty()) {
                    IconButton(onClick = { showHistory = !showHistory }, modifier = Modifier.size(32.dp)) {
                        Text("↑", style = MaterialTheme.typography.titleMedium, color = c.textDim)
                    }
                }

                Button(
                    onClick = { buildAndSend() },
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.accentInk)
                ) { Text("Send") }
            }

            // History popup
            if (showHistory && history.isNotEmpty()) {
                Surface(
                    tonalElevation = 8.dp,
                    color = c.surface2,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                ) {
                    Column(modifier = Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState())) {
                        history.take(8).forEach { item ->
                            Text(
                                text = if (item.length > 50) item.take(47) + "..." else item,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { setInput(item); showHistory = false }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                style = CRType.bodyDim, color = c.text
                            )
                            HorizontalDivider(color = c.border)
                        }
                    }
                }
            }

            // Attached files
            if (attachedFiles.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    attachedFiles.forEachIndexed { idx, path ->
                        InputChip(
                            selected = true, onClick = {},
                            label = { Text(path.substringAfterLast('/'), style = CRType.pill) },
                            trailingIcon = {
                                Icon(Icons.Default.Close, "Remove",
                                    modifier = Modifier.size(14.dp).clickable {
                                        attachedFilesRaw = attachedFiles.filterIndexed { i, _ -> i != idx }.joinToString("\u0000")
                                    })
                            },
                            modifier = Modifier.height(24.dp)
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Mini helpers
// ---------------------------------------------------------------------------

