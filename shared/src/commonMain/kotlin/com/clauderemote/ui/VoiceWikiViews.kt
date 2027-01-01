package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.SideEffect
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Close
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.voice.assistant.VoiceAnswerState
import com.clauderemote.voice.assistant.VoiceDoc
import com.clauderemote.voice.assistant.VoicePhase
import com.clauderemote.voice.assistant.joinWritten

/** What the field and the questions for the wiki can be done with. */
internal interface VoiceWikiActs {
    /** What is written and not sent. */
    var draft: String
    val enterSaves: Boolean
    /** An input method is composing in the field. */
    var composing: Boolean
    /** The running dictation is a question. */
    fun asQuestion()
    /** The field for a question; [asked] fills an empty one. */
    fun write(asked: String?)
    /** From the microphone to the field; [typed] = as a key has left it. */
    fun writeInstead(typed: String?)
    fun save()
    fun ask(text: String)
    fun askAgain()
    /** From the field back to the microphone. */
    fun byVoice()
    /** A new question. */
    fun another()
    /** [heading] = of the passage the answer used. */
    fun open(url: String, heading: String? = null)
    /** To the wiki screen; null = the server cannot be read from. */
    val browse: (() -> Unit)? get() = null
}

internal object NoVoiceWiki : VoiceWikiActs {
    override var draft: String
        get() = ""
        set(_) {}
    override val enterSaves = false
    override var composing: Boolean
        get() = false
        set(_) {}
    override fun asQuestion() {}
    override fun write(asked: String?) {}
    override fun writeInstead(typed: String?) {}
    override fun save() {}
    override fun ask(text: String) {}
    override fun askAgain() {}
    override fun byVoice() {}
    override fun another() {}
    override fun open(url: String, heading: String?) {}
}

/** What a hardware key does in the field. */
internal enum class VoiceFieldKey { SAVE, NEW_LINE, CLOSE }

/** null = the field's own. The Enter or Escape that ends a composition (a dead key, an input method) belongs to the input method. */
internal fun voiceFieldKey(key: Key, shift: Boolean, composing: Boolean): VoiceFieldKey? = when {
    key == Key.Escape -> VoiceFieldKey.CLOSE.takeIf { !composing }
    key != Key.Enter && key != Key.NumPadEnter || composing -> null
    shift -> VoiceFieldKey.NEW_LINE
    else -> VoiceFieldKey.SAVE
}

/** The field, and a question being said into it: one field for both, also for what is not a question. */
@Composable
internal fun VoiceQuestionView(
    phase: VoicePhase, acts: VoiceWikiActs, offerWiki: Boolean,
    onFinish: () -> Unit, onCancel: () -> Unit, onClose: () -> Unit,
) = Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    val c = CRTheme.colors
    val heard = phase as? VoicePhase.Listening
    val writing = phase as? VoicePhase.Writing
    val question = writing?.question ?: true
    // the microphone takes over from the field: with the focus left there a tap in it would not close the microphone
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = remember { FocusRequester() }
    LaunchedEffect(heard != null) {
        if (heard != null) focus.clearFocus()
        // writing starts at once, with the keyboard up
        else { requester.requestFocus(); keyboard?.show() }
    }
    if (heard != null) VoiceListeningTitle(heard, "Poslouchám otázku")
    else Row(verticalAlignment = Alignment.CenterVertically) {
        VoiceTitle(if (question) "Otázka pro wiki" else "Napsat", Modifier.weight(1f))
        VoiceBrowseIcon(acts)
        IconButton(onClick = acts::byVoice) { Icon(Icons.Default.Mic, contentDescription = "Nadiktovat", tint = c.accent) }
        IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = "Zavřít", tint = c.textDim) }
    }
    writing?.note?.let {
        Text(it, style = CRType.bodyDim, color = c.textDim, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    val value = if (heard != null) joinWritten(heard.before, heard.heard) else acts.draft
    var held by remember { mutableStateOf(TextFieldValue(value, TextRange(value.length))) }
    // another text than the field's own: the caret goes to its end
    val field = if (held.text == value) held else TextFieldValue(value, TextRange(value.length))
    SideEffect { held = field; acts.composing = field.composition != null }
    DisposableEffect(Unit) { onDispose { acts.composing = false } }
    OutlinedTextField(
        field,
        // a key while it listens means "I will write it"
        {
            val changed = it.text != value
            held = it
            if (changed) { if (heard == null) acts.draft = it.text else acts.writeInstead(it.text) }
        },
        placeholder = {
            Text(if (heard != null) "Řekni otázku, nebo ji napiš." else if (question) "Na co se chceš zeptat?" else "Poznámka, úkol, připomínka, vzkaz…", style = CRType.bodyDim)
        },
        textStyle = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), colors = voiceFieldColors(), maxLines = 6,
        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 72.dp).focusRequester(requester)
            .semantics { contentDescription = "Text" }
            // a finger in the field: the microphone stops and what it heard is there to be written on
            .onFocusChanged { if (it.isFocused && heard != null && !heard.finishing) acts.writeInstead(null) }
            .onPreviewKeyEvent { e ->
                if (!acts.enterSaves || heard != null) return@onPreviewKeyEvent false
                val act = voiceFieldKey(e.key, e.isShiftPressed, composing = held.composition != null)
                if (act != null && e.type == KeyEventType.KeyDown) when (act) {
                    VoiceFieldKey.CLOSE -> onClose()
                    // the highlighted button; the key is spent: whatever comes to the front next must not get its repeats
                    VoiceFieldKey.SAVE -> { VoiceEnter.spend(System.currentTimeMillis()); if (question && offerWiki) acts.ask(acts.draft) else acts.save() }
                    VoiceFieldKey.NEW_LINE -> {
                        val at = held.selection
                        held = TextFieldValue(held.text.replaceRange(at.min, at.max, "\n"), TextRange(at.min + 1))
                        acts.draft = held.text
                    }
                }
                act != null
            },
    )
    if (heard != null) {
        if (value.isBlank() && acts.draft.isNotBlank()) Text("Rozepsaný text tu zůstal, ťukni do pole.", style = CRType.bodyDim, color = c.textDim)
        VoiceLevelRow(heard) { acts.writeInstead(null) }
    }
    VoiceActions {
        if (heard != null) {
            VoiceAction("Zrušit", onCancel, color = c.textDim)
            VoiceAction("Hotovo", onFinish, style = VoiceButtonStyle.FILLED, icon = Icons.Default.Check, enabled = !heard.finishing)
        } else {
            val any = value.isNotBlank()
            if (offerWiki) VoiceAction(
                "Zeptat se wiki", { acts.ask(value) }, style = if (question) VoiceButtonStyle.FILLED else VoiceButtonStyle.OUTLINED,
                icon = Icons.Default.Search, enabled = any,
            )
            VoiceAction("Uložit", acts::save, style = if (question && offerWiki) VoiceButtonStyle.OUTLINED else VoiceButtonStyle.FILLED, enabled = any)
        }
    }
}

/** A question on its way and what the wiki says. Everything from the wiki and the model is shown as plain text. */
@Composable
internal fun VoiceWikiView(phase: VoicePhase.Wiki, clock: () -> Long, acts: VoiceWikiActs, onClose: () -> Unit) = Column(Modifier.fillMaxWidth()) {
    val c = CRTheme.colors
    val ask = phase.ask
    val answered = ask?.state == VoiceAnswerState.ANSWERED
    VoiceTitleBar(if (answered) "Odpověď z wiki" else "Otázka pro wiki", onClose, Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp))
    Column(
        Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SelectionContainer { Text("„${phase.text}“", style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), color = c.textDim) }
        val status = when {
            ask == null -> if (phase.problem == null) "Hledám ve wiki…" else null
            ask.state == VoiceAnswerState.FOUND -> if (phase.problem == null) "Hledám odpověď…" else null
            ask.state == VoiceAnswerState.UNKNOWN -> "Tohle ve wiki není."
            ask.state == VoiceAnswerState.FAILED -> "Odpověď se nepodařilo sestavit." + if (ask.docs.isNotEmpty()) " Dokumenty níž můžou pomoct." else ""
            else -> null
        }
        if (status != null) Text(status, style = CRType.cardTitle, color = c.text, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (phase.problem == null && (ask == null || ask.state == VoiceAnswerState.FOUND)) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { VoiceBars(4, moving = true) }
        }
        phase.problem?.let { problem ->
            val shape = RoundedCornerShape(12.dp)
            Column(Modifier.fillMaxWidth().clip(shape).background(c.bg).border(1.dp, c.disconnected, shape).padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(problem, style = CRType.cardTitle, color = c.text)
                VoiceActions { VoiceAction(if (phase.lost) "Zkusit znovu" else "Zeptat se znovu", acts::askAgain, style = VoiceButtonStyle.FILLED) }
            }
        }
        if (phase.problem == null && ask?.state == VoiceAnswerState.FAILED) {
            VoiceActions { VoiceAction("Zeptat se znovu", acts::askAgain, style = VoiceButtonStyle.FILLED) }
        }
        // the answer marks its sources [1], [2]…: the place of the document in the list, so none is renumbered
        fun titled(i: Int, d: VoiceDoc) = "${i + 1}. ${d.title.ifBlank { "Bez názvu" }}"
        ask?.answer?.let { answer ->
            SelectionContainer {
                Text(
                    answer, style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal, lineHeight = CRType.cardTitle.fontSize * 1.45f), color = c.text,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            val cited = ask.cites.sorted().mapNotNull { i -> ask.docs.getOrNull(i)?.takeIf { it.title.isNotBlank() }?.let { i to it } }
            if (cited.isNotEmpty()) Column {
                Text("Podle", style = CRType.monoTiny, color = c.textDim)
                cited.forEach { (i, d) ->
                    val url = d.url
                    if (url == null) Text(titled(i, d), style = CRType.cardTitle, color = c.textDim)
                    else VoiceCite(titled(i, d)) { acts.open(url, d.heading) }
                }
            }
        }
        if (ask != null) {
            val docs = ask.docs.withIndex().filter { it.value.title.isNotBlank() || it.value.url != null }
            if (docs.isEmpty()) Text("Nenašel jsem žádný dokument.", style = CRType.bodyDim, color = c.textDim)
            else {
                Text("Dokumenty", style = CRType.monoTiny, color = c.textDim)
                docs.forEach { (i, d) -> VoiceDocCard(d, titled(i, d), clock()) { acts.open(it, d.heading) } }
            }
        }
    }
    VoiceActions(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        VoiceAction("Napsat otázku", { acts.write(phase.text) })
        acts.browse?.let { VoiceAction("Procházet wiki", it, color = c.textDim) }
        VoiceAction("Další otázka", acts::another, style = VoiceButtonStyle.OUTLINED, icon = Icons.Default.Mic)
    }
}

@Composable
internal fun VoiceBrowseIcon(acts: VoiceWikiActs) {
    acts.browse?.let { IconButton(onClick = it) { Icon(Icons.AutoMirrored.Filled.LibraryBooks, contentDescription = "Wiki", tint = CRTheme.colors.accent) } }
}

/** A source of the answer: a line of its own, as high as a finger. */
@Composable
private fun VoiceCite(title: String, onOpen: () -> Unit) = Box(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClickLabel = "Otevřít ve wiki", onClick = onOpen)
        .heightIn(min = VOICE_TOUCH).padding(vertical = 4.dp),
    contentAlignment = Alignment.CenterStart,
) { Text(title, style = CRType.cardTitle, color = CRTheme.colors.accent) }

@Composable
private fun VoiceDocCard(doc: VoiceDoc, title: String, now: Long, onOpen: (String) -> Unit) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(12.dp)
    val url = doc.url
    Column(
        Modifier.fillMaxWidth().clip(shape).background(c.surface2).border(1.dp, c.border, shape)
            .then(if (url == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = "Otevřít ve wiki") { onOpen(url) })
            .heightIn(min = VOICE_TOUCH).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, style = CRType.cardTitle, color = if (url == null) c.text else c.accent)
        if (doc.excerpt.isNotBlank()) Text(doc.excerpt, style = CRType.bodyDim, color = c.textDim)
        doc.updatedMs?.let { Text("upraveno ${VoiceTime.whenText(it, true, now)}", style = CRType.monoTiny, color = c.textDim) }
    }
}
