@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.components.FloatingDialog
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType
import com.clauderemote.voice.assistant.PendingDictation
import com.clauderemote.voice.assistant.VoiceAssistant
import com.clauderemote.voice.assistant.VoiceDictation
import com.clauderemote.voice.assistant.VoiceItemState
import com.clauderemote.voice.assistant.VoiceKind
import com.clauderemote.voice.assistant.VoiceNote
import com.clauderemote.voice.assistant.VoiceNoteState
import com.clauderemote.voice.assistant.VoicePhase
import com.clauderemote.voice.assistant.VoiceReminder
import com.clauderemote.voice.assistant.VoiceSendState
import com.clauderemote.voice.assistant.VoiceTodo
import com.clauderemote.voice.assistant.mayBeThere
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class VoiceTab(val title: String) { TODAY("Dnes"), TODOS("Úkoly"), INBOX("Schránka"), NOTES("Poznámky") }

/** "Úkoly a poznámky": what the assistant keeps on the server, and the dictations that still wait in this device. */
@Composable
internal fun VoiceTasksScreen(
    assistant: VoiceAssistant,
    targets: List<VoiceTarget>,
    onBack: () -> Unit,
    onDictate: () -> Unit,
    /** Show a session (tmux name). */
    onLook: (String) -> Unit,
    start: VoiceTab = VoiceTab.TODAY,
    /** The wiki screen. */
    onWiki: (() -> Unit)? = null,
    clock: () -> Long = System::currentTimeMillis,
) {
    val c = CRTheme.colors
    val overview by assistant.overview.collectAsState()
    val pending by assistant.pending.collectAsState()
    val busy by assistant.busy.collectAsState()
    val sends by assistant.sends.collectAsState()
    val serverOff by assistant.serverOff.collectAsState()
    var tab by rememberSaveable { mutableStateOf(start) }
    var now by remember { mutableLongStateOf(clock()) }
    // null = not asked yet, false = the last question got no answer
    var answered by remember { mutableStateOf<Boolean?>(null) }
    var asked by remember { mutableIntStateOf(0) }
    val away by com.clauderemote.session.AppBackground.background.collectAsState()
    // once for each look, never on a timer: a recurring read would cost the phone its battery and the server a channel
    // and once when a card opens or closes over it: what it saved or took back is in these lists
    val phase by assistant.phase.collectAsState()
    val card = phase is VoicePhase.Card
    LaunchedEffect(assistant, asked, away, card) {
        if (away) return@LaunchedEffect
        now = clock()
        answered = assistant.refresh(quiet = true).await()
    }
    LaunchedEffect(Unit) { while (true) { delay(30_000); now = clock() } }
    var editing by remember { mutableStateOf<VoiceEdited?>(null) }
    var handing by remember { mutableStateOf<VoiceTodo?>(null) }
    var dropping by remember { mutableStateOf<PendingDictation?>(null) }
    val lists = remember(overview, now) { VoiceLists(overview, now) }
    val uri = LocalUriHandler.current
    val waiting = voiceWaiting(overview, pending.size)

    Scaffold(
        containerColor = c.bg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = c.surface, titleContentColor = c.text, navigationIconContentColor = c.textDim),
                title = { Text("Úkoly a poznámky", style = CRType.cardTitle) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zpět") } },
                actions = {
                    if (onWiki != null && overview?.wikiRead == true) {
                        IconButton(onClick = onWiki) { Icon(Icons.AutoMirrored.Filled.LibraryBooks, "Wiki", tint = c.textDim) }
                    }
                    // the newest note the server wrote: its own link, never one made up here
                    overview?.notes?.firstNotNullOfOrNull { it.url }?.let { url ->
                        IconButton(onClick = { uri.openUri(url) }) { Icon(Icons.AutoMirrored.Filled.MenuBook, "Otevřít poslední poznámku ve wiki", tint = c.textDim) }
                    }
                },
            )
        },
        bottomBar = {
            if (tab != VoiceTab.INBOX && !serverOff) AddBar(tab == VoiceTab.NOTES, tab == VoiceTab.TODAY, now, onDictate) { text, at ->
                if (tab == VoiceTab.NOTES) assistant.add(VoiceKind.NOTE, text).await()
                else assistant.add(VoiceKind.TODO, text, at.ms, at.allDay).await().also { ok ->
                    // where it can be seen: it is not one of today's
                    if (ok && tab == VoiceTab.TODAY && at.ms?.let(VoiceTime::date) != VoiceTime.date(clock())) tab = VoiceTab.TODOS
                }
            }
        },
    ) { inner ->
        Column(Modifier.fillMaxSize().padding(inner), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                Tabs(tab, mapOf(VoiceTab.INBOX to waiting), onTab = { tab = it })
                when {
                    serverOff -> Notice("Hlasový asistent je na serveru vypnutý.", c.approval)
                    answered == false -> Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Notice(if (overview == null) "Server neodpověděl." else "Server neodpověděl, tohle je poslední známý stav.", c.approval, Modifier.weight(1f))
                        VoiceAction("Znovu", { answered = null; asked++ })
                    }
                }
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp)) {
                    val row: @Composable (VoiceTodo) -> Unit = { t ->
                        TodoRow(t, now, t.id !in busy, sends[VoiceAssistant.handOffKey(t.id)],
                            onDone = { if (t.done) assistant.reopen(t) else assistant.done(t) },
                            onEdit = { editing = VoiceEdited(t.id, t.text, VoiceWhen(t.dueMs, t.allDay), hourNeeded = false) },
                            onHandOff = { handing = t }, onDelete = { assistant.delete(t.id) })
                    }
                    val reminder: @Composable (VoiceReminder) -> Unit = { r ->
                        ReminderRow(r, now, r.id !in busy,
                            onEdit = { editing = VoiceEdited(r.id, r.text, VoiceWhen(r.whenMs, false), hourNeeded = true) }, onDelete = { assistant.delete(r.id) })
                    }
                    if (overview == null && tab != VoiceTab.INBOX) {
                        if (answered == null) item { Empty("Načítám…") }
                        return@LazyColumn
                    }
                    when (tab) {
                        VoiceTab.TODAY -> {
                            group("Po termínu", lists.late, { it.id }, late = true) { row(it) }
                            group("Dnes", lists.dueToday, { it.id }) { row(it) }
                            group("Připomínky", lists.todayReminders, { it.id }) { reminder(it) }
                            if (lists.late.isEmpty() && lists.dueToday.isEmpty() && lists.todayReminders.isEmpty()) item { Empty("Na dnes nic nemáš.") }
                        }
                        VoiceTab.TODOS -> {
                            group("Otevřené", lists.open, { it.id }) { row(it) }
                            if (lists.open.isEmpty()) item { Empty("Žádný otevřený úkol.") }
                            group("Připomínky", lists.reminders, { it.id }) { reminder(it) }
                            group("Hotové", lists.done, { it.id }) { row(it) }
                        }
                        VoiceTab.INBOX -> {
                            group("Jen v tomhle zařízení", pending, { "p-" + it.id }) { d ->
                                PendingRow(d, now, serverOff, onSort = { assistant.tryAgain(d.id) }, onDrop = { dropping = d })
                            }
                            group("Čeká na tebe", overview?.inbox.orEmpty(), { it.id }) { d -> InboxRow(d, now) { assistant.open(d) } }
                            if (pending.isEmpty() && overview?.inbox.orEmpty().isEmpty()) item { Empty("Nic nečeká, všechno je roztříděné.") }
                        }
                        VoiceTab.NOTES -> {
                            val notes = overview?.notes.orEmpty()
                            items(notes, key = { it.id }) { n -> NoteRow(n, now, n.id !in busy, onOpen = n.url?.let { u -> { uri.openUri(u) } }, onDelete = { assistant.delete(n.id) }) }
                            if (notes.isEmpty()) item { Empty("Zatím žádná poznámka. Zapisují se do tvé wiki.") }
                        }
                    }
                }
            }
        }
    }

    editing?.let { e ->
        VoiceEditDialog(
            if (e.hourNeeded) "Upravit připomínku" else "Upravit úkol", e.draft, e.hourNeeded, now,
            onSave = { text, at -> editing = null; assistant.edit(e.id, text, at.ms, at.allDay) }, onDismiss = { editing = null },
        )
    }
    handing?.let { t -> VoiceHandOffDialog(assistant, t, targets, onLook = { handing = null; onLook(it) }, onDismiss = { handing = null }) }
    dropping?.let { d ->
        FloatingDialog(
            visible = true, onDismiss = { dropping = null }, theme = CRThemeSnapshot.current(),
            title = { Text("Zahodit diktát?", style = CRType.cardTitle.copy(fontSize = CRType.xl), color = c.text) },
            text = { Text("Nikde jinde není: „${d.text}“", style = CRType.bodyDim, color = c.textDim, maxLines = 8, overflow = TextOverflow.Ellipsis) },
            confirmButton = { VoiceAction("Zahodit", { dropping = null; assistant.drop(d.id) }, color = c.disconnected) },
            dismissButton = { VoiceAction("Nechat", { dropping = null }, color = c.textDim) },
        )
    }
}

private class VoiceEdited(val id: String, text: String, at: VoiceWhen, val hourNeeded: Boolean) { val draft = VoiceEditDraft(text, at) }

private fun <T> LazyListScope.group(title: String, of: List<T>, key: (T) -> Any, late: Boolean = false, row: @Composable (T) -> Unit) {
    if (of.isEmpty()) return
    item(key = "h-$title") {
        Text(
            title, style = CRType.cardTitle, color = if (late) CRTheme.colors.disconnected else CRTheme.colors.textDim,
            modifier = Modifier.padding(start = 4.dp, top = 16.dp, bottom = 4.dp),
        )
    }
    items(of, key = key) { row(it) }
}

@Composable
private fun Empty(text: String) = Text(text, style = CRType.bodyDim, color = CRTheme.colors.textDim, modifier = Modifier.padding(horizontal = 4.dp, vertical = 24.dp))

@Composable
private fun Notice(text: String, color: Color, modifier: Modifier = Modifier.fillMaxWidth()) =
    Text(text, style = CRType.bodyDim, color = color, modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp))

/** Four of the same width; two and two when the text is too big for one row. */
@Composable
private fun Tabs(selected: VoiceTab, counts: Map<VoiceTab, Int>, onTab: (VoiceTab) -> Unit) = BoxWithConstraints {
    val c = CRTheme.colors
    val inRow = if (maxWidth < 385.dp * LocalDensity.current.fontScale) 2 else 4
    val shape = RoundedCornerShape(10.dp)
    Column(Modifier.fillMaxWidth().padding(12.dp).clip(shape).background(c.surface)) {
        VoiceTab.entries.chunked(inRow).forEach { row ->
            Row {
                row.forEach { t ->
                    val on = t == selected
                    val n = counts[t] ?: 0
                    Row(
                        Modifier.weight(1f).clip(shape).background(if (on) c.tintAccent else Color.Transparent)
                            .selectable(on, role = Role.Tab) { onTab(t) }.heightIn(min = VOICE_TOUCH).padding(horizontal = 2.dp),
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(t.title, style = CRType.cardTitle.copy(fontSize = CRType.sm), color = if (on) c.accent else c.textDim, maxLines = 1, softWrap = false)
                        if (n > 0) Text("$n", style = CRType.monoTiny, color = c.approval, modifier = Modifier.padding(start = 4.dp))
                    }
                }
            }
        }
    }
}

/** What to add by hand; [onAdd] true = the server has it, and only then the field empties. [today] = for today, until the user says otherwise. */
@Composable
private fun AddBar(note: Boolean, today: Boolean, now: Long, onDictate: () -> Unit, onAdd: suspend (String, VoiceWhen) -> Boolean) {
    val c = CRTheme.colors
    val scope = rememberCoroutineScope()
    var text by rememberSaveable(note) { mutableStateOf("") }
    // null = the user has not chosen a time
    var chosen by remember(note) { mutableStateOf<VoiceWhen?>(null) }
    val at = chosen ?: if (today) VoiceWhen(VoiceTime.ms(VoiceTime.date(now), null), true) else VoiceWhen(null, false)
    var picking by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    val add = {
        if (text.isNotBlank() && !adding) {
            adding = true
            val words = text
            scope.launch {
                try {
                    if (onAdd(words.trim(), at)) { if (text == words) text = ""; chosen = null }
                } finally { adding = false }
            }
        }
    }
    Box(Modifier.fillMaxWidth().background(c.surface), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 720.dp).padding(horizontal = 8.dp, vertical = 6.dp)) {
            if (at.ms != null) VoiceAction(VoiceTime.whenText(at.ms!!, at.allDay, now), { picking = true }, icon = Icons.Default.CalendarToday)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    text, { text = it }, singleLine = !note, maxLines = if (note) 4 else 1, textStyle = CRType.cardTitle.copy(fontWeight = FontWeight.Normal),
                    placeholder = { Text(if (note) "Nová poznámka" else "Nový úkol", style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), maxLines = 1) },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = if (note) ImeAction.Default else ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { add() }), colors = voiceFieldColors(), modifier = Modifier.weight(1f),
                )
                if (!note) IconButton(onClick = { picking = true }) { Icon(Icons.Default.CalendarToday, "Termín", tint = c.textDim) }
                if (text.isBlank()) IconButton(onClick = onDictate) { Icon(Icons.Default.Mic, "Diktovat", tint = c.accent) }
                else IconButton(onClick = add, enabled = !adding) { Icon(Icons.Default.Add, "Přidat", tint = if (adding) c.textDim else c.accent) }
            }
        }
    }
    if (picking) VoiceWhenDialog(at, now, hourNeeded = false, onPick = { chosen = it; picking = false }, onDismiss = { picking = false })
}

@Composable
private fun RowMenu(of: String, enabled: Boolean, actions: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }, enabled = enabled) { Icon(Icons.Default.MoreVert, "Další možnosti: ${of.take(40)}", tint = CRTheme.colors.textDim) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            actions.forEach { (label, act) ->
                DropdownMenuItem(text = { Text(label, color = if (label == "Smazat") CRTheme.colors.disconnected else CRTheme.colors.text) }, onClick = { open = false; act() })
            }
        }
    }
}

@Composable
private fun TodoRow(
    t: VoiceTodo, now: Long, enabled: Boolean, handOff: VoiceSendState?, onDone: () -> Unit, onEdit: () -> Unit, onHandOff: () -> Unit, onDelete: () -> Unit,
) {
    val c = CRTheme.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(VOICE_TOUCH).clip(CircleShape).toggleable(t.done, enabled, Role.Checkbox) { onDone() }.semantics { contentDescription = "Hotovo: ${t.text.take(60)}" },
            contentAlignment = Alignment.Center,
        ) { Icon(if (t.done) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, null, tint = if (t.done) c.ready else c.textDim, modifier = Modifier.size(24.dp)) }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(
                t.text, style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), color = if (t.done) c.textDim else c.text, maxLines = 6, overflow = TextOverflow.Ellipsis,
                textDecoration = if (t.done) TextDecoration.LineThrough else null,
            )
            if (t.dueMs != null && !t.done) Text(VoiceTime.whenText(t.dueMs, t.allDay, now), style = CRType.monoTiny, color = if (VoiceTime.date(t.dueMs) < VoiceTime.date(now)) c.disconnected else c.textDim)
            when (handOff) {
                VoiceSendState.Sent -> Text("předáno session", style = CRType.monoTiny, color = c.ready)
                VoiceSendState.Unknown -> Text("předání nejisté", style = CRType.monoTiny, color = c.approval)
                VoiceSendState.Typed -> Text("ve vstupu session, neodesláno", style = CRType.monoTiny, color = c.approval)
                else -> {}
            }
        }
        RowMenu(t.text, enabled, listOfNotNull("Upravit" to onEdit, ("Předat session…" to onHandOff).takeIf { !t.done }, "Smazat" to onDelete))
    }
}

@Composable
private fun ReminderRow(r: VoiceReminder, now: Long, enabled: Boolean, onEdit: () -> Unit, onDelete: () -> Unit) {
    val c = CRTheme.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(VOICE_TOUCH), contentAlignment = Alignment.Center) { Icon(Icons.Default.Notifications, null, tint = c.working, modifier = Modifier.size(22.dp)) }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(r.text, style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), color = c.text, maxLines = 6, overflow = TextOverflow.Ellipsis)
            if (r.whenMs != null) Text(VoiceTime.whenText(r.whenMs, false, now), style = CRType.monoTiny, color = c.textDim)
        }
        RowMenu(r.text, enabled, listOf("Upravit" to onEdit, "Smazat" to onDelete))
    }
}

@Composable
private fun PendingRow(d: PendingDictation, now: Long, off: Boolean, onSort: () -> Unit, onDrop: () -> Unit) {
    val c = CRTheme.colors
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(12.dp)).background(c.surface).padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 4.dp)) {
        Text(d.text, style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), color = c.text, maxLines = 6, overflow = TextOverflow.Ellipsis)
        Text("nadiktováno ${VoiceTime.saidAt(d.atMs, now)}, server ho ještě nemá", style = CRType.monoTiny, color = c.approval)
        VoiceActions {
            VoiceAction("Zahodit", onDrop, color = c.textDim)
            VoiceAction("Roztřídit teď", onSort, enabled = !off)
        }
    }
}

@Composable
private fun InboxRow(d: VoiceDictation, now: Long, onOpen: () -> Unit) {
    val c = CRTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(12.dp)).background(c.surface).clickable(role = Role.Button, onClickLabel = "Otevřít", onClick = onOpen)
            .heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(d.text, style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), color = c.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
            val kinds = d.items.filter { it.state == VoiceItemState.WAITING }.map { it.kind.title() }.distinct().joinToString(" · ")
            Text(listOfNotNull(kinds.ifEmpty { null }, d.atMs?.let { VoiceTime.saidAt(it, now) }).joinToString(" · "), style = CRType.monoTiny, color = c.textDim)
        }
        Spacer(Modifier.width(8.dp))
        Icon(Icons.Default.ChevronRight, null, tint = c.textDim)
    }
}

@Composable
private fun NoteRow(n: VoiceNote, now: Long, enabled: Boolean, onOpen: (() -> Unit)?, onDelete: () -> Unit) {
    val c = CRTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).then(if (onOpen != null) Modifier.clickable(role = Role.Button, onClickLabel = "Otevřít ve wiki", onClick = onOpen) else Modifier)
            .heightIn(min = 56.dp).padding(start = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(n.text, style = CRType.cardTitle.copy(fontWeight = FontWeight.Normal), color = c.text, maxLines = 6, overflow = TextOverflow.Ellipsis)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                n.atMs?.let { Text(VoiceTime.saidAt(it, now), style = CRType.monoTiny, color = c.textDim) }
                val (word, color) = when (n.state) {
                    VoiceNoteState.WRITTEN -> "ve wiki" to c.ready
                    VoiceNoteState.PENDING -> "čeká na zápis" to c.textDim
                    VoiceNoteState.FAILED -> "zápis selhal, zkusí se znovu" to c.approval
                }
                Text(word, style = CRType.monoTiny, color = color)
                n.message?.let { Text(it, style = CRType.monoTiny, color = c.textDim) }
            }
        }
        // the wiki is only added to: what is there is changed there
        if (n.state != VoiceNoteState.WRITTEN) RowMenu(n.text, enabled, listOf("Smazat" to onDelete))
    }
}

/** "Předat session": the text as it will go, which session, and one tap that sends it. */
@Composable
internal fun VoiceHandOffDialog(assistant: VoiceAssistant, todo: VoiceTodo, targets: List<VoiceTarget>, onLook: (String) -> Unit, onDismiss: () -> Unit) {
    val c = CRTheme.colors
    val sends by assistant.sends.collectAsState()
    val state = sends[VoiceAssistant.handOffKey(todo.id)]
    val scope = rememberCoroutineScope()
    // how an earlier hand-over of this todo went is no answer to this one
    var tapped by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(todo.text) }
    var to by remember { mutableStateOf<VoiceTarget?>(null) }
    val sending = waiting || state == VoiceSendState.Sending
    val unknown = state.mayBeThere()
    FloatingDialog(
        visible = true, onDismiss = onDismiss, theme = CRThemeSnapshot.current(),
        title = { Text("Předat session", style = CRType.cardTitle.copy(fontSize = CRType.xl), color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    text, { text = it }, enabled = !sending, minLines = 2, maxLines = 5, textStyle = CRType.cardTitle.copy(fontWeight = FontWeight.Normal),
                    colors = voiceFieldColors(), modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Zpráva pro session" },
                )
                VoiceTargetList(targets, to?.name, onPick = { if (!sending) to = it })
                if (state == VoiceSendState.Typed) Text("Text stojí ve vstupu session, neodeslaný. Dokonči to tam.", style = CRType.bodyDim, color = c.approval)
                else if (unknown) Text("Nevím, jestli předchozí předání odešlo. Podívej se do session, než to pošleš znovu.", style = CRType.bodyDim, color = c.approval)
                else if (tapped && !sending && state is VoiceSendState.Refused) Text(state.message, style = CRType.bodyDim, color = c.disconnected)
                else Text("Úkol zůstane otevřený, odškrtneš ho sám.", style = CRType.monoTiny, color = c.textDim)
            }
        },
        confirmButton = {
            val t = to
            VoiceAction(
                if (sending) "Odesílám…" else if (t == null) "Vyber session" else if (unknown) "Odeslat znovu" else "Odeslat",
                {
                    if (t != null && !waiting) {
                        tapped = true
                        waiting = true
                        val going = assistant.handOff(todo, t.name, text.trim(), again = unknown)
                        scope.launch { if (going.await() == VoiceSendState.Sent) onDismiss(); waiting = false }
                    }
                },
                enabled = t != null && text.isNotBlank() && !sending, style = VoiceButtonStyle.FILLED,
            )
        },
        dismissButton = {
            val t = to
            if (unknown && t != null) VoiceAction("Zkontrolovat", { onLook(t.name) })
            VoiceAction("Zrušit", onDismiss, color = c.textDim)
        },
    )
}
