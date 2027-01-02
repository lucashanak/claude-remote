package com.clauderemote.ui

import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.runtime.key
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.material3.TextButton
import com.clauderemote.voice.assistant.WikiFile
import com.clauderemote.voice.assistant.WikiSending
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Toc
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.voice.assistant.WikiEntry
import com.clauderemote.voice.assistant.WikiPage
import com.clauderemote.voice.assistant.WikiReader
import com.clauderemote.voice.assistant.WikiUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The wiki: the search, or the document that was opened. [wikiUrl] = the configured wiki, [openOutside] = the app's way to the browser. */
@Composable
internal fun WikiScreen(
    reader: WikiReader, wikiUrl: String?, onBack: () -> Unit, openOutside: (String) -> Unit,
    clock: () -> Long = System::currentTimeMillis,
    sessions: WikiSessions? = null,
    /** Set in the panel beside a session. */
    onClose: (() -> Unit)? = null,
    /** Grows to let go of what is selected in the document. */
    selectionEpoch: Int = 0,
) {
    val ui by reader.state.collectAsState()
    val entry = ui.current
    if (entry == null) WikiSearch(reader, ui, wikiUrl, onBack, clock, onClose, sessions, ui.send)
    else WikiDocumentPane(reader, entry, wikiUrl, onBack, openOutside, Modifier.fillMaxSize(), clock, sessions, ui.send, onClose, selectionEpoch)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun wikiBarColors() = CRTheme.colors.let { c ->
    TopAppBarDefaults.topAppBarColors(containerColor = c.surface, titleContentColor = c.text, navigationIconContentColor = c.textDim)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WikiSearch(
    reader: WikiReader, ui: WikiUi, wikiUrl: String?, onBack: () -> Unit, clock: () -> Long,
    onClose: (() -> Unit)?, sessions: WikiSessions?, sending: WikiSending?,
) {
    val c = CRTheme.colors
    // back from a document the typed question keeps what it found, also by meaning; the list of the changed ones is read again
    LaunchedEffect(reader) { if (ui.query.isBlank() || ui.found == null) reader.refresh() }
    Scaffold(
        containerColor = c.bg,
        topBar = {
            TopAppBar(
                colors = wikiBarColors(),
                title = { Text("Wiki", style = CRType.cardTitle) },
                navigationIcon = { if (onClose == null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zpět") } },
                actions = { if (onClose != null) IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Zavřít panel wiki", tint = c.textDim) } },
            )
        },
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = WIKI_WIDTH).fillMaxSize()) {
                // the field's own state: one that comes back from elsewhere a frame late loses keys and an input method's composition
                var field by remember { mutableStateOf(TextFieldValue(ui.query, TextRange(ui.query.length))) }
                OutlinedTextField(
                    field, { field = it; reader.type(it.text) }, singleLine = true,
                    placeholder = { Text("Hledat ve wiki", style = CRType.bodyDim) },
                    leadingIcon = { Icon(Icons.Default.Search, null, tint = c.textDim) },
                    trailingIcon = if (field.text.isEmpty()) null else ({
                        IconButton(onClick = { field = TextFieldValue(""); reader.type("") }) { Icon(Icons.Default.Close, "Smazat hledání", tint = c.textDim) }
                    }),
                    textStyle = CRType.cardTitle, colors = voiceFieldColors(),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).onPreviewKeyEvent {
                        // Escape empties the field before it goes further
                        if (it.key != Key.Escape || field.text.isEmpty()) false
                        else {
                            if (it.type == KeyEventType.KeyDown) {
                                field = TextFieldValue("")
                                reader.type("")
                            }
                            true
                        }
                    }.semantics { contentDescription = "Hledání" },
                )
                if (sending != null && sessions != null) WikiSend(reader, sending, sessions)
                if (ui.searching) LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.surface2)
                ui.problem?.let { WikiNotice(it, "Zkusit znovu", reader::refresh) }
                val found = ui.found
                val typed = ui.query.isNotBlank()
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!typed && ui.recent.isNotEmpty()) {
                        item { WikiSection("Naposledy otevřené") }
                        items(ui.recent) { ref -> WikiRow(ref.title, "", null) { reader.open(ref.id) } }
                    }
                    // what was found for nothing typed is what changed last; under a typed question it is not shown as its answer
                    if (found != null && typed == ui.foundFor.isNotEmpty()) {
                        item {
                            WikiSection(if (typed) "Nalezeno" else "Naposledy změněné")
                            if (typed && found.words) Column {
                                Text("Hledáno podle slov.", style = CRType.bodyDim, color = c.textDim)
                                if (ui.deepening) {
                                    Text("Hledám i podle významu, může to trvat…", style = CRType.bodyDim, color = c.text, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.surface2)
                                } else {
                                    ui.deepSay?.let { Text(it, style = CRType.bodyDim, color = c.text, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                                    // a button of its own: the label goes to a second line on a narrow screen with large letters
                                    OutlinedButton(reader::deeper, enabled = !ui.searching && ui.foundFor == ui.query.trim(), modifier = Modifier.heightIn(min = VOICE_TOUCH)) {
                                        Text("Hledat i podle významu", style = CRType.cardTitle, color = c.accent)
                                    }
                                }
                            }
                        }
                        if (found.docs.isEmpty() && !ui.searching) item { Text("Nic jsem nenašel.", style = CRType.bodyDim, color = c.textDim) }
                        items(found.docs) { d ->
                            WikiRow(d.title, d.excerpt, d.updatedMs?.let { "upraveno ${VoiceTime.whenText(it, true, clock())}" }) { reader.open(d.id, d.heading, d.url) }
                        }
                    }
                }
            }
        }
    }
}

private val WIKI_WIDTH = 760.dp
private const val NOTE_MS = 4_000L
private const val NO_HEADING = "Nadpis v dokumentu není."

@Composable
private fun WikiSection(title: String) = Text(title, style = CRType.monoTiny, color = CRTheme.colors.textDim, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))

@Composable
private fun WikiRow(title: String, excerpt: String, updated: String?, onOpen: () -> Unit) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(c.surface2).border(1.dp, c.border, shape)
            .clickable(role = Role.Button, onClickLabel = "Otevřít", onClick = onOpen).heightIn(min = VOICE_TOUCH).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Text(title.ifBlank { "Bez názvu" }, style = CRType.cardTitle, color = c.accent)
        if (excerpt.isNotBlank()) Text(excerpt, style = CRType.bodyDim, color = c.textDim, maxLines = 4, overflow = TextOverflow.Ellipsis)
        updated?.let { Text(it, style = CRType.monoTiny, color = c.textDim) }
    }
}

@Composable
private fun WikiNotice(text: String, action: String? = null, onAction: () -> Unit = {}, second: String? = null, onSecond: () -> Unit = {}) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).clip(shape).background(c.surface)
            .border(1.dp, c.border, shape).padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(text, style = CRType.cardTitle, color = c.text)
        if (action != null || second != null) VoiceActions {
            second?.let { VoiceAction(it, onSecond, style = VoiceButtonStyle.OUTLINED) }
            action?.let { VoiceAction(it, onAction, style = VoiceButtonStyle.FILLED) }
        }
    }
}

/**
 * One document, with its own bar and contents sheet, all inside [modifier]: it can stand as a screen or as a panel.
 * Everything in it is data: nothing is loaded or run, and a link leads only where [wikiTarget] lets it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WikiDocumentPane(
    reader: WikiReader, entry: WikiEntry, wikiUrl: String?, onBack: () -> Unit, openOutside: (String) -> Unit,
    modifier: Modifier = Modifier, clock: () -> Long = System::currentTimeMillis,
    sessions: WikiSessions? = null, sending: WikiSending? = null, onClose: (() -> Unit)? = null, selectionEpoch: Int = 0,
) {
    val c = CRTheme.colors
    val page = entry.page
    val loaded = page as? WikiPage.Loaded
    val scope = rememberCoroutineScope()
    var contents by remember(entry.key) { mutableStateOf(false) }
    var menu by remember(entry.key) { mutableStateOf(false) }
    // item 0 is the title, the blocks follow
    fun itemOf(heading: String) = loaded?.let { headingBlock(it.parts, heading) }?.plus(1)
    var note by remember(entry.key) { mutableStateOf<String?>(null) }
    LaunchedEffect(note) { if (note != null) { delay(NOTE_MS); note = null } }
    val links = object : UriHandler {
        override fun openUri(uri: String) {
            when (val to = wikiTarget(uri, wikiUrl ?: loaded?.doc?.url)) {
                is WikiLinkTarget.Doc -> reader.follow(to)
                is WikiLinkTarget.Anchor -> itemOf(to.name).let { at -> if (at == null) note = NO_HEADING else scope.launch { entry.list.scrollToItem(at) } }
                is WikiLinkTarget.Outside -> openOutside(to.url)
                WikiLinkTarget.Refused -> note = "Tenhle odkaz appka neotvírá."
            }
        }
    }
    val own = (loaded?.doc?.url ?: entry.link)?.let { wikiTarget(it, wikiUrl) }
        .let { (it as? WikiLinkTarget.Doc)?.url ?: (it as? WikiLinkTarget.Outside)?.url }
    val browser = own?.let { "Otevřít v prohlížeči" }
    Scaffold(
        modifier = modifier,
        containerColor = c.bg,
        topBar = {
            TopAppBar(
                colors = wikiBarColors(),
                title = { Text(loaded?.doc?.title ?: "Wiki", style = CRType.cardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zpět") } },
                actions = {
                    if (loaded != null && loaded.parts.headings.isNotEmpty()) {
                        IconButton(onClick = { contents = !contents }) { Icon(Icons.AutoMirrored.Filled.Toc, "Obsah", tint = c.textDim) }
                    }
                    if (loaded != null && (own != null || sessions != null)) Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Další volby", tint = c.textDim) }
                        DropdownMenu(menu, { menu = false }) {
                            if (sessions != null) DropdownMenuItem({ Text("Poslat do session") }, { menu = false; reader.send(loaded.doc.id, sessions.server, sessions.beside) })
                            if (own != null) DropdownMenuItem({ Text("Otevřít v prohlížeči") }, { menu = false; openOutside(own) })
                        }
                    }
                    if (onClose != null) IconButton(onClick = onClose) { Icon(Icons.Default.Close, "Zavřít panel wiki", tint = c.textDim) }
                },
            )
        },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner)) {
        if (sending != null && sessions != null) WikiSend(reader, sending, sessions)
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
            when (page) {
                WikiPage.Loading -> Column(Modifier.fillMaxWidth()) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.surface2)
                    Text("Načítám dokument…", style = CRType.bodyDim, color = c.textDim, modifier = Modifier.padding(16.dp))
                }
                is WikiPage.Gone -> Box(Modifier.widthIn(max = WIKI_WIDTH)) {
                    WikiNotice(page.say, own?.let { "Otevřít v prohlížeči" }, onAction = { own?.let(openOutside) })
                }
                is WikiPage.Failed -> Box(Modifier.widthIn(max = WIKI_WIDTH)) {
                    WikiNotice(page.say, "Zkusit znovu", { reader.retry(entry) }, own?.let { "Otevřít v prohlížeči" }, onSecond = { own?.let(openOutside) })
                }
                is WikiPage.Loaded -> {
                    LaunchedEffect(entry.key, entry.jump) {
                        val wanted = entry.jump ?: return@LaunchedEffect
                        val at = itemOf(wanted)
                        if (at == null) note = NO_HEADING else entry.list.scrollToItem(at)
                        reader.jumped(entry.key)
                    }
                    CompositionLocalProvider(LocalUriHandler provides links) {
                        LazyColumn(
                            // behind the contents sheet a screen reader has nothing to read
                            Modifier.widthIn(max = WIKI_WIDTH).fillMaxSize().then(if (contents) Modifier.clearAndSetSemantics {} else Modifier),
                            state = entry.list,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            item {
                                Column {
                                    SelectionContainer { Text(page.doc.title.ifBlank { "Bez názvu" }, style = CRType.cardTitle, color = c.text) }
                                    page.doc.updatedMs?.let { Text("upraveno ${VoiceTime.whenText(it, true, clock())}", style = CRType.monoTiny, color = c.textDim) }
                                }
                            }
                            // a selection scope of its own per block: one over a lazy list loses what scrolls away
                            itemsIndexed(page.parts.blocks) { i, block ->
                                Column(Modifier.padding(start = 16.dp * (page.parts.depths[i] ?: 0))) {
                                    CompositionLocalProvider(LocalWikiTable provides page.parts.tables[i]) { key(selectionEpoch) { SelectionContainer { RichBody(block, writtenNumbers = true) } } }
                                    if (i in page.parts.cut) WikiNotice("Tady je text zkrácený, zbytek je jen v prohlížeči.", browser, onAction = { own?.let(openOutside) })
                                }
                            }
                            if (page.doc.cut) item { WikiNotice("Dokument je zkrácený, konec je jen v prohlížeči.", browser, onAction = { own?.let(openOutside) }) }
                        }
                    }
                }
            }
            note?.let {
                Box(Modifier.align(Alignment.BottomCenter).widthIn(max = WIKI_WIDTH)) { WikiNotice(it) }
            }
            if (contents && loaded != null) {
                PlatformBackHandler(enabled = true) { contents = false }
                // Escape closes the sheet first: it takes the focus for that
                val sheet = remember { FocusRequester() }
                LaunchedEffect(Unit) { runCatching { sheet.requestFocus() } }
                Box(Modifier.fillMaxSize().background(c.bg.copy(alpha = 0.6f)).clickable(onClickLabel = "Zavřít obsah") { contents = false })
                val shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
                LazyColumn(
                    Modifier.align(Alignment.BottomCenter).widthIn(max = WIKI_WIDTH).fillMaxWidth().heightIn(max = 420.dp)
                        .focusRequester(sheet).onKeyEvent {
                            if (it.key != Key.Escape || it.type != KeyEventType.KeyDown) false
                            else {
                                contents = false
                                true
                            }
                        }.focusable()
                        .clip(shape).background(c.surface).border(1.dp, c.border, shape),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    item { Text("Obsah", style = CRType.monoTiny, color = c.textDim, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
                    itemsIndexed(loaded.parts.headings) { _, h ->
                        Box(
                            Modifier.fillMaxWidth().clickable(role = Role.Button) {
                                contents = false
                                scope.launch { entry.list.scrollToItem(h.block + 1) }
                            }.heightIn(min = VOICE_TOUCH).padding(start = 16.dp + 16.dp * (h.level - 1).coerceIn(0, 4), end = 16.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) { Text(h.text, style = CRType.cardTitle, color = c.accent) }
                    }
                }
            }
        }
        }
    }
}

/** Where a document can be sent: the running sessions of the tabs, and the one the reader stands [beside]. */
internal class WikiSessions(
    /** The server the wiki is on. */
    val server: String?,
    val beside: String?,
    val list: List<WikiSession>,
    val put: (sessionId: String, line: String) -> Unit,
    val open: (sessionId: String) -> Unit,
)

internal class WikiSession(val id: String, val label: String, val server: String)

/** What is written into a message of [sessions] from a file that has arrived. */
internal fun putWikiFile(sessions: WikiSessions, id: String, file: WikiFile) = sessions.put(id, wikiLine(file.title, file.path))

/**
 * The file that arrived for a press beside a session goes into its message, whatever is on the screen by then, and once.
 * Nothing is switched; [said] gets what to tell. A session that is gone leaves the choice to the user.
 */
internal fun deliverWikiFile(reader: WikiReader, sending: WikiSending?, sessions: WikiSessions, said: (String) -> Unit) {
    val file = sending?.file ?: return
    if (sending.into != null) return
    val beside = sending.beside ?: return
    val session = sessions.list.firstOrNull { it.id == beside && it.server == sending.server }
    if (!reader.delivered(sending, session?.id) || session == null) return
    putWikiFile(sessions, session.id, file)
    said(wikiPut(session.label))
}

internal fun wikiPut(label: String) = "Odkaz je v rozepsané zprávě session $label"

/** What "Poslat do session" is doing, above the reader. */
@Composable
private fun WikiSend(reader: WikiReader, sending: WikiSending, sessions: WikiSessions) {
    val c = CRTheme.colors
    val file = sending.file
    // a session of another server has no such file
    val there = sessions.list.filter { it.server == sending.server }
    when {
        sending.busy -> Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.surface2)
            Text("Ukládám dokument pro session…", style = CRType.bodyDim, color = c.text, modifier = Modifier.padding(12.dp))
        }
        file == null -> WikiNotice(sending.problem.orEmpty(), "Zkusit znovu", { reader.sendDone(); reader.send(sending.docId, sending.server, sending.beside) }, "Zrušit", reader::sendDone)
        sending.into != null -> WikiNotice(
            wikiPut(sessions.list.firstOrNull { it.id == sending.into }?.label.orEmpty()),
            "Otevřít", { reader.sendDone(); sessions.open(sending.into) }, "Zavřít hlášku", reader::sendDone,
        )
        // on its way into the message beside
        sending.beside != null -> {}
        else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp).background(c.surface), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
            item {
                Text(if (there.isEmpty()) "Na serveru s wiki teď neběží žádná session." else "Do které session?", style = CRType.cardTitle, color = c.text)
            }
            items(there, key = { it.id }) { s ->
                Box(Modifier.fillMaxWidth().clickable {
                    putWikiFile(sessions, s.id, file)
                    reader.sendDone()
                    sessions.open(s.id)
                }.heightIn(min = VOICE_TOUCH), contentAlignment = Alignment.CenterStart) {
                    Text(s.label, style = CRType.cardTitle, color = c.accent)
                }
            }
            item { TextButton(reader::sendDone) { Text("Zrušit", color = c.textDim) } }
        }
    }
}
