package com.clauderemote.ui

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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.voice.assistant.WikiEntry
import com.clauderemote.voice.assistant.WikiPage
import com.clauderemote.voice.assistant.WikiReader
import kotlinx.coroutines.launch

/** The wiki: the search, or the document that was opened. [wikiUrl] = the configured wiki, [openOutside] = the app's way to the browser. */
@Composable
internal fun WikiScreen(
    reader: WikiReader, wikiUrl: String?, onBack: () -> Unit, openOutside: (String) -> Unit,
    clock: () -> Long = System::currentTimeMillis,
) {
    val entry = reader.current
    if (entry == null) WikiSearch(reader, onBack, clock)
    else WikiDocumentPane(reader, entry, wikiUrl, onBack, openOutside, Modifier.fillMaxSize(), clock)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun wikiBarColors() = CRTheme.colors.let { c ->
    TopAppBarDefaults.topAppBarColors(containerColor = c.surface, titleContentColor = c.text, navigationIconContentColor = c.textDim)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WikiSearch(reader: WikiReader, onBack: () -> Unit, clock: () -> Long) {
    val c = CRTheme.colors
    LaunchedEffect(reader) { reader.refresh() }
    Scaffold(
        containerColor = c.bg,
        topBar = {
            TopAppBar(
                colors = wikiBarColors(),
                title = { Text("Wiki", style = CRType.cardTitle) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zpět") } },
            )
        },
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = WIKI_WIDTH).fillMaxSize()) {
                OutlinedTextField(
                    reader.query, reader::type, singleLine = true,
                    placeholder = { Text("Hledat ve wiki", style = CRType.bodyDim) },
                    leadingIcon = { Icon(Icons.Default.Search, null, tint = c.textDim) },
                    trailingIcon = if (reader.query.isEmpty()) null else ({
                        IconButton(onClick = { reader.type("") }) { Icon(Icons.Default.Close, "Smazat hledání", tint = c.textDim) }
                    }),
                    textStyle = CRType.cardTitle, colors = voiceFieldColors(),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).semantics { contentDescription = "Hledání" },
                )
                if (reader.searching) LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.surface2)
                reader.problem?.let { WikiNotice(it, "Zkusit znovu", reader::refresh) }
                val found = reader.found
                val typed = reader.query.isNotBlank()
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!typed && reader.recent.isNotEmpty()) {
                        item { WikiSection("Naposledy otevřené") }
                        items(reader.recent) { ref -> WikiRow(ref.title, "", null) { reader.open(ref.id) } }
                    }
                    // what was found for nothing typed is what changed last; under a typed question it is not shown as its answer
                    if (found != null && typed == reader.foundFor.isNotEmpty()) {
                        item {
                            WikiSection(if (typed) "Nalezeno" else "Naposledy změněné")
                            if (typed && found.words) Text("Model byl zaneprázdněný, hledáno jen podle slov.", style = CRType.bodyDim, color = c.textDim)
                        }
                        if (found.docs.isEmpty() && !reader.searching) item { Text("Nic jsem nenašel.", style = CRType.bodyDim, color = c.textDim) }
                        items(found.docs) { d ->
                            WikiRow(d.title, d.excerpt, d.updatedMs?.let { "upraveno ${VoiceTime.whenText(it, true, clock())}" }) { reader.open(d.id, d.heading) }
                        }
                    }
                }
            }
        }
    }
}

private val WIKI_WIDTH = 760.dp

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
private fun WikiNotice(text: String, action: String? = null, onAction: () -> Unit = {}) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).clip(shape).background(c.surface)
            .border(1.dp, c.border, shape).padding(12.dp).semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(text, style = CRType.cardTitle, color = c.text)
        if (action != null) VoiceActions { VoiceAction(action, onAction, style = VoiceButtonStyle.FILLED) }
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
) {
    val c = CRTheme.colors
    val page = entry.page
    val loaded = page as? WikiPage.Loaded
    val scope = rememberCoroutineScope()
    var contents by remember(entry) { mutableStateOf(false) }
    var menu by remember(entry) { mutableStateOf(false) }
    // item 0 is the title, the blocks follow
    fun itemOf(heading: String) = loaded?.let { headingBlock(it.parts, heading) }?.plus(1)
    val links = object : UriHandler {
        override fun openUri(uri: String) {
            when (val to = wikiTarget(uri, wikiUrl ?: loaded?.doc?.url)) {
                is WikiLinkTarget.Doc -> reader.follow(to)
                is WikiLinkTarget.Anchor -> itemOf(to.name)?.let { scope.launch { entry.list.scrollToItem(it) } }
                is WikiLinkTarget.Outside -> openOutside(to.url)
                WikiLinkTarget.Refused -> {}
            }
        }
    }
    val own = loaded?.doc?.url?.let { wikiTarget(it, wikiUrl) }.let { (it as? WikiLinkTarget.Doc)?.url ?: (it as? WikiLinkTarget.Outside)?.url }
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
                    if (own != null) Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Další volby", tint = c.textDim) }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Otevřít v prohlížeči") }, { menu = false; openOutside(own) })
                        }
                    }
                },
            )
        },
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner), contentAlignment = Alignment.TopCenter) {
            when (page) {
                WikiPage.Loading -> Column(Modifier.fillMaxWidth()) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = c.accent, trackColor = c.surface2)
                    Text("Načítám dokument…", style = CRType.bodyDim, color = c.textDim, modifier = Modifier.padding(16.dp))
                }
                is WikiPage.Gone -> Box(Modifier.widthIn(max = WIKI_WIDTH)) { WikiNotice(page.say) }
                is WikiPage.Failed -> Box(Modifier.widthIn(max = WIKI_WIDTH)) { WikiNotice(page.say, "Zkusit znovu") { reader.retry(entry) } }
                is WikiPage.Loaded -> {
                    LaunchedEffect(entry, entry.jump) {
                        val wanted = entry.jump ?: return@LaunchedEffect
                        itemOf(wanted)?.let { entry.list.scrollToItem(it) }
                        entry.jump = null
                    }
                    CompositionLocalProvider(LocalUriHandler provides links) {
                        LazyColumn(
                            Modifier.widthIn(max = WIKI_WIDTH).fillMaxSize(), state = entry.list,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            item {
                                Column {
                                    SelectionContainer { Text(page.doc.title.ifBlank { "Bez názvu" }, style = CRType.cardTitle, color = c.text) }
                                    page.doc.updatedMs?.let { Text("upraveno ${VoiceTime.whenText(it, true, clock())}", style = CRType.monoTiny, color = c.textDim) }
                                }
                            }
                            // a selection scope of its own per block: one over a lazy list loses what scrolls away
                            items(page.parts.blocks) { block -> SelectionContainer { RichBody(block) } }
                            if (page.doc.cut) item { WikiNotice("Dokument je zkrácený, konec je jen v prohlížeči.", own?.let { "Otevřít v prohlížeči" }) { own?.let(openOutside) } }
                        }
                    }
                }
            }
            if (contents && loaded != null) {
                PlatformBackHandler(enabled = true) { contents = false }
                Box(Modifier.fillMaxSize().background(c.bg.copy(alpha = 0.6f)).clickable(onClickLabel = "Zavřít obsah") { contents = false })
                val shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
                LazyColumn(
                    Modifier.align(Alignment.BottomCenter).widthIn(max = WIKI_WIDTH).fillMaxWidth().heightIn(max = 420.dp)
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
