package com.clauderemote.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.components.FloatingSheet
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceCapture
import com.clauderemote.voice.assistant.VoiceItem
import com.clauderemote.voice.assistant.VoicePhase
import com.clauderemote.voice.assistant.VoiceSendState
import kotlinx.coroutines.delay

/** A window at least this wide shows the panel in its corner, over a screen that stays in use; a narrower one at its bottom. */
private val WIDE = 840.dp

/** Whether an input method is composing in the panel's field. */
private class Composition { var on = false }

/** The height of the panel in a window of its own: it grows with its content, and a long dictation must not push its buttons off a small screen. */
private val OWN_WINDOW = 560.dp

/** The window of a question: the same for saying and for writing it. */
private val QUESTION_WINDOW = 440.dp

/** Sorting that takes longer than this is explained. */
private const val SLOW_MS = 3_000L

/**
 * The voice assistant over whatever screen is shown: nothing while it is idle, else the dictation, the sorting, the card or
 * what went wrong. Closing it loses nothing: what waits stays in the inbox. [overTerminal] = a raw terminal covers what is
 * drawn in the window, so the panel gets a window of its own.
 */
@Composable
internal fun VoicePanel(
    assistant: VoiceAssistant,
    capture: VoiceCapture,
    targets: List<VoiceTarget>,
    acts: VoiceCardActs,
    onTasks: () -> Unit,
    overTerminal: Boolean = false,
    clock: () -> Long = System::currentTimeMillis,
    /** Opens a link of an answer; null = the platform's own way. */
    onOpenUrl: ((String) -> Unit)? = null,
    /** A hardware keyboard: Enter in the field is Uložit, Shift+Enter a new line, Escape closes. */
    enterSaves: Boolean = false,
    /** The wiki screen; null = the app has none. */
    onWiki: (() -> Unit)? = null,
    /** A document of the wiki, read in the app. */
    onWikiDoc: (url: String, heading: String?) -> Unit = { _, _ -> },
) {
    val phase by assistant.phase.collectAsState()
    if (phase == VoicePhase.Idle) return
    val sends by assistant.sends.collectAsState()
    val busy by assistant.busy.collectAsState()
    val overview by assistant.overview.collectAsState()
    val uri = LocalUriHandler.current
    // above both forms of the panel: a terminal that comes to the front by itself must not throw away what is being written
    val forms = remember((phase as? VoicePhase.Card)?.dictation?.id) { VoiceCardForms() }
    val composition = remember { Composition() }
    val wiki = object : VoiceWikiActs {
        override var draft by assistant::draft
        override val enterSaves = enterSaves
        override var composing
            get() = composition.on
            set(value) { composition.on = value }
        override fun asQuestion() = assistant.asQuestion()
        override fun write(asked: String?) = assistant.write(question = true, asked = asked)
        override fun writeInstead(typed: String?) = assistant.write(typed = typed)
        override fun save() = assistant.save()
        override fun ask(text: String) = assistant.ask(text)
        override fun askAgain() = assistant.askAgain()
        override fun byVoice() = assistant.speakMore(capture)
        override fun another() = assistant.askByVoice(capture)
        override val browse = onWiki?.takeIf { overview?.wikiRead == true }?.let { go -> { assistant.dismiss(); go() } }
        override fun open(url: String, heading: String?) {
            if (overview?.wikiRead == true && onWiki != null && wikiTarget(url, overview?.wikiUrl) is WikiLinkTarget.Doc) return onWikiDoc(url, heading)
            // no browser to open it: the app must not fall over that
            runCatching { if (onOpenUrl != null) onOpenUrl(url) else uri.openUri(url) }
        }
    }
    val body: @Composable () -> Unit = {
        VoicePanelBody(
            phase, sends, busy, targets, clock, assistant::undoLeftMs, acts,
            onFinish = assistant::finish, onCancel = assistant::cancel, onClose = assistant::dismiss,
            onDictate = { assistant.dismiss(); assistant.dictate(capture) },
            onSpeak = { assistant.dismiss(); assistant.speak(capture) },
            onTryAgain = { p -> if (p.queued && p.id != null) assistant.tryAgain(p.id) else p.text?.let(assistant::submitText) },
            onTasks = { assistant.dismiss(); onTasks() }, forms = forms, wiki = wiki, offerWiki = overview?.wiki == true,
        )
    }
    // Leaving is never "throw it away": only "Zrušit" is. What was said so far is sorted.
    val leave = { if (phase is VoicePhase.Listening) assistant.finish() else assistant.dismiss() }
    if (overTerminal) {
        // a window is packed to its content once, so each phase gets its own; a question said and written is one, its field
        // keeps the focus
        // Uložit keeps the window too: a replaced one could hand the next key to the terminal under it
        val question = phase is VoicePhase.Writing || phase is VoicePhase.Sorting || (phase as? VoicePhase.Listening)?.question == true
        androidx.compose.runtime.key(if (question) VoicePhase.Writing::class else phase::class) {
            // the window's own Escape: during a composition it is the input method's
            FloatingSheet(onDismiss = { if (!composition.on) leave() }, theme = CRThemeSnapshot.current(), maxWidth = 440.dp, widthFraction = 1f) { card ->
                val shape = RoundedCornerShape(16.dp)
                // the card grows when an item asks for something: room for that from the start
                val size = when {
                    phase is VoicePhase.Card || phase is VoicePhase.Wiki -> Modifier.height(OWN_WINDOW)
                    question -> Modifier.height(QUESTION_WINDOW)
                    else -> Modifier.heightIn(max = OWN_WINDOW)
                }
                Box(card.then(size).panel(shape), contentAlignment = Alignment.TopCenter) { body() }
            }
        }
        return
    }
    PlatformBackHandler(enabled = true, onBack = leave)
    VoicePanelFrame(dismissable = phase !is VoicePhase.Listening, onDismiss = assistant::dismiss) { body() }
}

@Composable
private fun Modifier.panel(shape: Shape): Modifier = CRTheme.colors.let { c ->
    // opaque in the Glass look too
    clip(shape).background(c.surface.compositeOver(c.bg)).border(1.dp, c.border, shape)
}

/** Where the panel stands: the bottom of a narrow screen with the rest dimmed, or the corner of a wide one. */
@Composable
internal fun VoicePanelFrame(dismissable: Boolean, onDismiss: () -> Unit, content: @Composable () -> Unit) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val insets = Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.ime))
    val high = maxHeight
    if (maxWidth >= WIDE) {
        val shape = RoundedCornerShape(16.dp)
        Box(
            Modifier.align(Alignment.BottomEnd).then(insets).padding(end = 24.dp, bottom = 96.dp, top = 16.dp).width(440.dp)
                .shadow(12.dp, shape).panel(shape).swallowTaps(),
        ) { content() }
        return@BoxWithConstraints
    }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).swallowTaps { if (dismissable) onDismiss() })
    val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    Box(
        Modifier.align(Alignment.BottomCenter).fillMaxWidth().heightIn(max = high * 0.92f).panel(shape).swallowTaps().then(insets),
    ) { content() }
}

/** What is under the panel takes no taps through it. */
private fun Modifier.swallowTaps(onTap: () -> Unit = {}) = pointerInput(onTap) { detectTapGestures { onTap() } }

/** The panel's inside, from its state alone. */
@Composable
internal fun VoicePanelBody(
    phase: VoicePhase,
    sends: Map<String, VoiceSendState>,
    busy: Set<String>,
    targets: List<VoiceTarget>,
    clock: () -> Long,
    undoLeftMs: (VoiceItem) -> Long,
    acts: VoiceCardActs,
    onFinish: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
    onDictate: () -> Unit,
    onSpeak: () -> Unit,
    onTryAgain: (VoicePhase.Problem) -> Unit,
    onTasks: () -> Unit,
    forms: VoiceCardForms = remember { VoiceCardForms() },
    wiki: VoiceWikiActs = NoVoiceWiki,
    /** The server can answer from the wiki. */
    offerWiki: Boolean = false,
) {
    val c = CRTheme.colors
    // one place for both forms of the question, so its field stays the same when typing takes over from the microphone
    if (phase is VoicePhase.Writing || phase is VoicePhase.Listening && phase.question) {
        VoiceQuestionView(phase, wiki, offerWiki, onFinish, onCancel, onClose)
        return
    }
    when (phase) {
        VoicePhase.Idle, is VoicePhase.Writing -> {}
        is VoicePhase.Wiki -> VoiceWikiView(phase, clock, wiki, onClose)
        is VoicePhase.Listening -> Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            VoiceListeningTitle(phase, "Poslouchám")
            val scroll = rememberScrollState()
            LaunchedEffect(phase.heard) { scroll.scrollTo(scroll.maxValue) }
            val shown = com.clauderemote.voice.assistant.joinWritten(phase.before, phase.heard)
            Box(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 150.dp).verticalScroll(scroll)) {
                Text(
                    shown.ifBlank { "Mluv. Poznámka, úkol, připomínka, vzkaz pro session nebo pro Jarvise." },
                    style = CRType.cardTitle.copy(fontSize = CRType.h2, lineHeight = CRType.h2 * 1.4f, fontWeight = FontWeight.Normal),
                    color = if (shown.isBlank()) c.textDim else c.text,
                )
            }
            VoiceLevelRow(phase) { wiki.writeInstead(null) }
            if (offerWiki) VoiceAction(
                "Zeptat se wiki", wiki::asQuestion, Modifier.fillMaxWidth(), style = VoiceButtonStyle.OUTLINED, icon = Icons.Default.Search, enabled = !phase.finishing,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                VoiceAction("Zrušit", onCancel, color = c.textDim)
                Spacer(Modifier.weight(1f))
                VoiceAction("Hotovo", onFinish, style = VoiceButtonStyle.FILLED, icon = Icons.Default.Check, enabled = !phase.finishing)
            }
        }

        is VoicePhase.Sorting -> Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            VoiceTitleBar("Třídím…", onClose)
            Quoted(phase.text, Modifier.weight(1f, fill = false))
            // a model that was not loaded needs some ten seconds
            var slow by remember(phase.id) { mutableStateOf(false) }
            LaunchedEffect(phase.id) { delay(SLOW_MS); slow = true }
            Text(
                if (slow) "Načítám model, chvilku to potrvá. Klidně to zavři, přepis je uložený a roztřídím ho i tak." else "Přepis je uložený, nic se neztratí.",
                style = CRType.monoTiny, color = c.textDim, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { VoiceBars(4, moving = true) }
        }

        is VoicePhase.Card -> Column(Modifier.fillMaxWidth()) {
            // "zítra" and what has passed are read when the card opens or changes
            var now by remember(phase.dictation) { mutableLongStateOf(clock()) }
            LaunchedEffect(phase.dictation) { while (true) { delay(30_000); now = clock() } }
            VoiceTitleBar(voiceCardTitle(phase.dictation, sends), onClose, Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp))
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp)) {
                VoiceCard(phase.dictation, sends, busy, targets, now, undoLeftMs, acts, forms = forms)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                VoiceAction("Úkoly a poznámky", onTasks, Modifier.weight(1f, fill = false))
                VoiceBrowseIcon(wiki)
                VoiceAction("Další", onDictate, style = VoiceButtonStyle.OUTLINED, icon = Icons.Default.Mic)
            }
        }

        is VoicePhase.Problem -> Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val lost = phase.text != null && !phase.queued
            VoiceTitleBar(if (lost) "Diktát se neuložil" else if (phase.queued) "Diktát čeká" else "Nic nemám", onClose)
            val shape = RoundedCornerShape(12.dp)
            Column(
                Modifier.fillMaxWidth().clip(shape).background(c.bg).border(1.dp, c.disconnected, shape).padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(phase.message, style = CRType.cardTitle, color = c.text)
                if (phase.queued) Text(
                    "Roztřídím ho, až to půjde. Zprávu pro session sám neodešlu.", style = CRType.bodyDim, color = c.textDim,
                )
                if (lost) Text("Zkus to znovu, nebo si text zkopíruj.", style = CRType.bodyDim, color = c.textDim)
            }
            phase.text?.let { Quoted(it, Modifier.weight(1f, fill = false)) }
            VoiceActions {
                VoiceAction("Zavřít", onClose, color = c.textDim)
                // without a microphone there is no listening view to offer it from
                if (offerWiki && phase.text == null) VoiceAction("Zeptat se wiki", { wiki.write(null) }, icon = Icons.Default.Search)
                if (phase.text == null) VoiceAction("Napsat", { wiki.writeInstead(null) }, icon = Icons.Default.Keyboard)
                if (phase.text == null) VoiceAction("Diktovat znovu", onSpeak, style = VoiceButtonStyle.FILLED, icon = Icons.Default.Mic)
                else VoiceAction("Zkusit znovu", { onTryAgain(phase) }, style = VoiceButtonStyle.FILLED)
            }
        }
    }
}

@Composable
internal fun VoiceTitle(text: String, modifier: Modifier = Modifier) = Text(
    text, style = CRType.cardTitle.copy(fontSize = CRType.xl), color = CRTheme.colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
    modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
)

@Composable
internal fun VoiceTitleBar(text: String, onClose: () -> Unit, modifier: Modifier = Modifier) = Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    VoiceTitle(text, Modifier.weight(1f))
    IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = "Zavřít", tint = CRTheme.colors.textDim) }
}

@Composable
private fun Quoted(text: String, modifier: Modifier = Modifier) = SelectionContainer(modifier.verticalScroll(rememberScrollState())) {
    Text("„$text“", style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), color = CRTheme.colors.textDim)
}

@Composable
internal fun VoiceTimer(running: Boolean) {
    var seconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(running) { while (running) { delay(1_000); seconds++ } }
    Text("${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}", style = CRType.mono, color = CRTheme.colors.textDim)
}

/** "Poslouchám" with a microphone that pulses while it records, and the time. */
@Composable
internal fun VoiceListeningTitle(phase: VoicePhase.Listening, listening: String) = Row(
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
) {
    val c = CRTheme.colors
    val recording = phase.open && !phase.finishing
    // power saving or not: the panel is up for seconds, and whoever speaks must see that it hears
    val beat = if (recording) rememberInfiniteTransition().animateFloat(0f, 1f, infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Restart)) else null
    Box(
        Modifier.size(40.dp).semantics { contentDescription = if (recording) "Mikrofon nahrává" else "Mikrofon nenahrává" },
        contentAlignment = Alignment.Center,
    ) {
        if (beat != null) Box(
            Modifier.size(40.dp).graphicsLayer { val at = beat.value; scaleX = 0.6f + 0.4f * at; scaleY = 0.6f + 0.4f * at; alpha = 1f - at }
                .background(c.accent, CircleShape),
        )
        Box(Modifier.size(28.dp).background(if (recording) c.accent else c.surface2, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Mic, contentDescription = null, tint = if (recording) c.accentInk else c.textDim, modifier = Modifier.size(18.dp))
        }
    }
    // the time under the title: beside it a large font would break the word on a narrow phone
    Column(Modifier.weight(1f)) {
        VoiceTitle(if (phase.finishing) "Dopisuju…" else listening)
        VoiceTimer(running = !phase.finishing)
    }
}

/** Large bars that move while the microphone records; flat and grey before and after. No level: the engines report none. */
@Composable
internal fun VoiceLevel(recording: Boolean) {
    val c = CRTheme.colors
    val beat = if (recording) rememberInfiniteTransition().animateFloat(0f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart)) else null
    Row(
        Modifier.fillMaxWidth().height(40.dp).semantics { contentDescription = "Hlasové proužky" },
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(15) { i ->
            Box(
                Modifier.size(width = 7.dp, height = 40.dp).graphicsLayer {
                    scaleY = if (beat == null) 0.12f else 0.2f + 0.8f * kotlin.math.abs(kotlin.math.sin((beat.value + i * 0.17f) * Math.PI)).toFloat()
                }.clip(RoundedCornerShape(4.dp)).background(if (recording) c.accent else c.border),
            )
        }
    }
}

/** The bars, and beside them the way to the field; there the height of the title is not given up to it. */
@Composable
internal fun VoiceLevelRow(phase: VoicePhase.Listening, onWrite: () -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.weight(1f)) { VoiceLevel(recording = phase.open && !phase.finishing) }
    IconButton(onClick = onWrite, enabled = !phase.finishing) {
        Icon(Icons.Default.Keyboard, contentDescription = "Napsat", tint = CRTheme.colors.accent)
    }
}

/** Says "it runs", not how loud: the engines report no level. Still in power saving. */
@Composable
internal fun VoiceBars(n: Int, moving: Boolean) {
    val c = CRTheme.colors
    val beat = if (moving && !PowerSaving.enabled) rememberInfiniteTransition().animateFloat(0f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart)) else null
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(n) { i ->
            Box(
                Modifier.size(width = 4.dp, height = 20.dp).graphicsLayer {
                    val at = beat?.value ?: 0.25f
                    scaleY = 0.3f + 0.7f * kotlin.math.abs(kotlin.math.sin((at + i * 0.17f) * Math.PI)).toFloat()
                }.clip(RoundedCornerShape(2.dp)).background(if (moving) c.accent else c.border),
            )
        }
    }
}
