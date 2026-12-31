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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.voice.assistant.VoiceAnswerState
import com.clauderemote.voice.assistant.VoiceDoc
import com.clauderemote.voice.assistant.VoicePhase

/** What the question for the wiki can be done with. */
internal interface VoiceWikiActs {
    /** The running dictation is a question. */
    fun asQuestion()
    /** Type it instead, starting from what was [heard]. */
    fun type(heard: String)
    fun ask(text: String)
    fun askAgain()
    /** A new question by voice. */
    fun byVoice()
    fun open(url: String)
}

internal object NoVoiceWiki : VoiceWikiActs {
    override fun asQuestion() {}
    override fun type(heard: String) {}
    override fun ask(text: String) {}
    override fun askAgain() {}
    override fun byVoice() {}
    override fun open(url: String) {}
}

/** A question being said ([VoicePhase.Listening]) or typed ([VoicePhase.Question]): one field for both. */
@Composable
internal fun VoiceQuestionView(
    phase: VoicePhase, forms: VoiceCardForms, acts: VoiceWikiActs,
    onFinish: () -> Unit, onCancel: () -> Unit, onClose: () -> Unit,
) = Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
    val c = CRTheme.colors
    val heard = phase as? VoicePhase.Listening
    if (heard != null) Row(verticalAlignment = Alignment.CenterVertically) {
        VoiceTitle(if (heard.finishing) "Dopisuju…" else "Poslouchám otázku", Modifier.weight(1f))
        VoiceTimer(running = !heard.finishing)
    } else VoiceTitleBar("Otázka pro wiki", onClose)
    (phase as? VoicePhase.Question)?.note?.let {
        Text(it, style = CRType.bodyDim, color = c.textDim, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    val value = heard?.heard ?: forms.question
    OutlinedTextField(
        value, { if (heard == null) forms.question = it },
        placeholder = { Text(if (heard != null) "Řekni otázku, nebo ji napiš." else "Na co se chceš zeptat?", style = CRType.bodyDim) },
        textStyle = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), colors = voiceFieldColors(), maxLines = 6,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { acts.ask(value) }),
        modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 96.dp).semantics { contentDescription = "Otázka" }
            // a finger in the field: the microphone stops and what it heard is there to be written on
            .onFocusChanged { if (it.isFocused && heard != null && !heard.finishing) acts.type(heard.heard) },
    )
    VoiceActions {
        if (heard != null) {
            VoiceAction("Zrušit", onCancel, color = c.textDim)
            VoiceAction("Hotovo", onFinish, style = VoiceButtonStyle.FILLED, icon = Icons.Default.Check, enabled = !heard.finishing)
        } else {
            VoiceAction("Nadiktovat", acts::byVoice, style = VoiceButtonStyle.OUTLINED, icon = Icons.Default.Mic)
            VoiceAction("Zeptat se", { acts.ask(value) }, style = VoiceButtonStyle.FILLED, enabled = value.isNotBlank())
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
                VoiceActions { VoiceAction("Zkusit znovu", acts::askAgain, style = VoiceButtonStyle.FILLED) }
            }
        }
        ask?.answer?.let { answer ->
            SelectionContainer {
                Text(
                    answer, style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal, lineHeight = CRType.cardTitle.fontSize * 1.45f), color = c.text,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            val cited = ask.cites.mapNotNull { ask.docs.getOrNull(it) }.filter { it.title.isNotBlank() }
            if (cited.isNotEmpty()) Column {
                Text("Podle", style = CRType.monoTiny, color = c.textDim)
                cited.forEach { d ->
                    val url = d.url
                    if (url == null) Text(d.title, style = CRType.cardTitle, color = c.textDim)
                    else VoiceCite(d.title) { acts.open(url) }
                }
            }
        }
        if (ask != null) {
            val docs = ask.docs.filter { it.title.isNotBlank() || it.url != null }
            if (docs.isEmpty()) Text("Nenašel jsem žádný dokument.", style = CRType.bodyDim, color = c.textDim)
            else {
                Text("Dokumenty", style = CRType.monoTiny, color = c.textDim)
                docs.forEach { VoiceDocCard(it, clock(), acts::open) }
            }
        }
    }
    VoiceActions(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        VoiceAction("Napsat otázku", { acts.type("") })
        VoiceAction("Další otázka", acts::byVoice, style = VoiceButtonStyle.OUTLINED, icon = Icons.Default.Mic)
    }
}

/** A source of the answer: a line of its own, as high as a finger. */
@Composable
private fun VoiceCite(title: String, onOpen: () -> Unit) = Box(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClickLabel = "Otevřít ve wiki", onClick = onOpen)
        .heightIn(min = VOICE_TOUCH).padding(vertical = 4.dp),
    contentAlignment = Alignment.CenterStart,
) { Text(title, style = CRType.cardTitle, color = CRTheme.colors.accent) }

@Composable
private fun VoiceDocCard(doc: VoiceDoc, now: Long, onOpen: (String) -> Unit) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(12.dp)
    val url = doc.url
    Column(
        Modifier.fillMaxWidth().clip(shape).background(c.surface2).border(1.dp, c.border, shape)
            .then(if (url == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = "Otevřít ve wiki") { onOpen(url) })
            .heightIn(min = VOICE_TOUCH).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(doc.title.ifBlank { "Bez názvu" }, style = CRType.cardTitle, color = if (url == null) c.text else c.accent)
        if (doc.excerpt.isNotBlank()) Text(doc.excerpt, style = CRType.bodyDim, color = c.textDim)
        doc.updatedMs?.let { Text("upraveno ${VoiceTime.whenText(it, true, now)}", style = CRType.monoTiny, color = c.textDim) }
    }
}
