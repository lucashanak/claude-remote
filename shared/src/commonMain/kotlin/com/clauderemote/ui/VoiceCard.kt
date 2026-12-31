@file:OptIn(ExperimentalLayoutApi::class)

package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.StickyNote2
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.color
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.voice.assistant.VoiceChange
import com.clauderemote.voice.assistant.VoiceDictation
import com.clauderemote.voice.assistant.VoiceItem
import com.clauderemote.voice.assistant.VoiceItemState
import com.clauderemote.voice.assistant.VoiceKind
import com.clauderemote.voice.assistant.VoiceNeeds
import com.clauderemote.voice.assistant.VoiceSendState
import com.clauderemote.voice.assistant.VoiceSort
import com.clauderemote.voice.assistant.mayBeThere
import kotlinx.coroutines.delay

/** What the user decides on the card. Each call is one tap. */
internal interface VoiceCardActs {
    fun undo(item: VoiceItem)
    fun change(item: VoiceItem, change: VoiceChange)
    fun discard(item: VoiceItem)
    /** [again] = the user's own word after a send nobody knows about. */
    fun send(item: VoiceItem, again: Boolean = false)
    /** The text of such a send is in the session. */
    fun markSent(item: VoiceItem)
    /** Its session has a message field in the app. */
    fun hasDraft(item: VoiceItem): Boolean
    /** Put the text into that field and go there; the user sends it from there. */
    fun draft(item: VoiceItem)
    /** Show the session (tmux name), null = Jarvis. */
    fun look(session: String?)
    /** Carry out an [VoiceKind.OPEN] item. */
    fun open(item: VoiceItem)
    fun sortAgain(dictationId: String)
}

internal fun VoiceKind.title(): String = when (this) {
    VoiceKind.NOTE -> "Poznámka"
    VoiceKind.TODO -> "Úkol"
    VoiceKind.REMINDER -> "Připomínka"
    VoiceKind.PROMPT -> "Zpráva"
    VoiceKind.OPEN -> "Otevřít"
    VoiceKind.JARVIS -> "Pro Jarvise"
    VoiceKind.UNSORTED -> "Nezařazeno"
}

internal fun VoiceKind.icon(): ImageVector = when (this) {
    VoiceKind.NOTE -> Icons.AutoMirrored.Filled.StickyNote2
    VoiceKind.TODO -> Icons.Default.TaskAlt
    VoiceKind.REMINDER -> Icons.Default.Notifications
    VoiceKind.PROMPT -> Icons.AutoMirrored.Filled.Send
    VoiceKind.OPEN -> Icons.AutoMirrored.Filled.OpenInNew
    VoiceKind.JARVIS -> Icons.Default.SmartToy
    VoiceKind.UNSORTED -> Icons.AutoMirrored.Filled.HelpOutline
}

@Composable
private fun VoiceKind.colors(): Pair<Color, Color> = CRTheme.colors.let { c ->
    when (this) {
        VoiceKind.REMINDER -> c.working to c.tintYellow
        VoiceKind.TODO -> c.ready to c.tintGreen
        VoiceKind.NOTE -> c.modePlan to c.tintPurple
        VoiceKind.PROMPT, VoiceKind.OPEN -> c.accent to c.tintAccent
        VoiceKind.JARVIS -> c.approval to c.tintOrange
        VoiceKind.UNSORTED -> c.textDim to c.surface2
    }
}

/** The kinds an item can be turned into. */
private val CHOICES = listOf(VoiceKind.REMINDER, VoiceKind.TODO, VoiceKind.NOTE, VoiceKind.PROMPT, VoiceKind.JARVIS)

private fun waits(i: VoiceItem, sends: Map<String, VoiceSendState>) = i.state == VoiceItemState.WAITING && sends[i.id] != VoiceSendState.Sent

/** The sentence over the card: what is done and what still needs the user. */
internal fun voiceCardTitle(d: VoiceDictation, sends: Map<String, VoiceSendState>): String {
    if (d.state == VoiceSort.BLOCKED) return "Nic jsem neudělal"
    val saved = d.items.count { it.state == VoiceItemState.SAVED || it.state == VoiceItemState.DONE }
    val waiting = d.items.count { waits(it, sends) }
    return when {
        saved > 0 && waiting > 0 -> "Uloženo $saved · čeká na tebe $waiting"
        waiting > 0 -> "Čeká na tebe $waiting"
        saved > 0 -> "Uloženo $saved"
        else -> "Hotovo"
    }
}

/** What is open over one item of the card. */
internal class VoiceItemForm {
    var editing by mutableStateOf<VoiceEditDraft?>(null)
    var picking by mutableStateOf(false)
    var timing by mutableStateOf(false)
}

/** The forms of one card by item: held by the panel, they survive its move between the window and one of its own. */
internal class VoiceCardForms {
    /** The typed question for the wiki. */
    var question by mutableStateOf("")
    private val forms = HashMap<String, VoiceItemForm>()
    fun of(item: VoiceItem): VoiceItemForm = forms.getOrPut(item.id) { VoiceItemForm() }
}

/** The items of one dictation under each other, and what was heard. */
@Composable
internal fun VoiceCard(
    dictation: VoiceDictation,
    sends: Map<String, VoiceSendState>,
    busy: Set<String>,
    targets: List<VoiceTarget>,
    now: Long,
    undoLeftMs: (VoiceItem) -> Long,
    acts: VoiceCardActs,
    modifier: Modifier = Modifier,
    forms: VoiceCardForms = remember { VoiceCardForms() },
) {
    val c = CRTheme.colors
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (dictation.state == VoiceSort.BLOCKED) Frame(c.approval) {
            Text("Dialogy Claude hlasem neschvaluju.", style = CRType.cardTitle.copy(fontSize = CRType.lg), color = c.text)
            Text("Otevři session a odpověz přímo v dialogu.", style = CRType.bodyDim, color = c.textDim)
            targets.filter { it.status == CRStatus.Approval }.take(3).takeIf { it.isNotEmpty() }?.let { asking ->
                VoiceActions { asking.forEach { t -> VoiceAction("Otevřít ${t.label}", { acts.look(t.name) }, style = VoiceButtonStyle.OUTLINED) } }
            }
        }
        dictation.items.forEach { item ->
            androidx.compose.runtime.key(item.id) { ItemCard(dictation, item, sends[item.id], item.id in busy || dictation.id in busy, targets, now, undoLeftMs, acts, forms.of(item)) }
        }
        if (dictation.text.isNotBlank()) Heard(dictation.text)
    }
}

@Composable
private fun Heard(text: String) {
    val c = CRTheme.colors
    var whole by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClickLabel = if (whole) "Zkrátit" else "Ukázat celé") { whole = !whole }
            .heightIn(min = VOICE_TOUCH).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Slyšel jsem: „$text“", style = CRType.bodyDim, color = c.textDim, maxLines = if (whole) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(if (whole) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null, tint = c.textDim)
    }
}

@Composable
private fun Frame(border: Color, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(CRTheme.colors.bg).border(1.dp, border, shape).then(modifier).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) { content() }
}

@Composable
private fun ItemCard(
    dictation: VoiceDictation, item: VoiceItem, send: VoiceSendState?, busy: Boolean, targets: List<VoiceTarget>, now: Long,
    undoLeftMs: (VoiceItem) -> Long, acts: VoiceCardActs, form: VoiceItemForm,
) {
    val c = CRTheme.colors
    if (item.state == VoiceItemState.UNDONE || item.state == VoiceItemState.DISCARDED) {
        Text(
            (if (item.state == VoiceItemState.UNDONE) "Vráceno: " else "Zahozeno: ") + item.text, style = CRType.monoTiny, color = c.textDim,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
        return
    }
    val waiting = item.state == VoiceItemState.WAITING
    val sent = item.state == VoiceItemState.SENT || send == VoiceSendState.Sent
    val unknown = waiting && send.mayBeThere()
    val typed = waiting && send == VoiceSendState.Typed
    val refused = (send as? VoiceSendState.Refused)?.takeIf { waiting }
    val sending = waiting && send == VoiceSendState.Sending
    var left by remember(item) { mutableLongStateOf(undoLeftMs(item)) }
    LaunchedEffect(item) {
        while (left > 0) { delay(200); left = undoLeftMs(item) }
    }
    val edit = { form.editing = VoiceEditDraft(item.text, VoiceWhen(item.whenMs, item.allDay)) }
    val free = !busy && !sending

    Frame(
        border = if (refused != null) c.disconnected else if (unknown || waiting && item.needs != null) c.approval else c.border,
        modifier = if (left > 0) Modifier.drawWithContent {
            drawContent()
            val h = 3.dp.toPx()
            drawRect(c.accent, Offset(0f, size.height - h), Size(size.width * (left / UNDO_MS).coerceIn(0f, 1f), h))
        } else Modifier,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            KindChip(item.kind, enabled = free && !unknown && !sent && item.state != VoiceItemState.DONE && item.kind != VoiceKind.OPEN) { kind ->
                acts.change(item, VoiceChange(kind = kind))
            }
            Spacer(Modifier.weight(1f))
            val (word, color) = when {
                sending -> "odesílám…" to c.textDim
                sent -> "odesláno" to c.ready
                typed -> "ve vstupu" to c.approval
                unknown -> "nejisté" to c.approval
                refused != null -> "neodesláno" to c.disconnected
                item.state == VoiceItemState.SAVED -> "uloženo" to c.ready
                item.state == VoiceItemState.DONE -> "hotovo" to c.ready
                waiting && item.needs == VoiceNeeds.WHEN -> "neuloženo" to c.approval
                waiting && item.needs == VoiceNeeds.SESSION -> "vyber session" to c.approval
                waiting -> "čeká" to c.textDim
                else -> "" to c.textDim
            }
            Text(word, style = CRType.monoTiny, color = color)
        }
        Text(item.text, style = CRType.cardTitle.copy(fontSize = CRType.lg), color = c.text)

        when (item.kind) {
            VoiceKind.TODO -> Meta(Icons.Default.CalendarToday, item.whenMs?.let { VoiceTime.whenText(it, item.allDay, now) } ?: "bez termínu")
            VoiceKind.REMINDER -> if (item.needs != VoiceNeeds.WHEN && item.whenMs != null) Meta(Icons.Default.CalendarToday, VoiceTime.whenText(item.whenMs, item.allDay, now))
            VoiceKind.NOTE -> Meta(VoiceKind.NOTE.icon(), item.sessionLabel?.let { "do wiki · $it" } ?: "do wiki")
            VoiceKind.JARVIS -> Meta(VoiceKind.JARVIS.icon(), "přečte si to jako tvůj nadiktovaný vzkaz")
            VoiceKind.PROMPT -> if (item.session != null) {
                val t = targets.firstOrNull { it.name == item.session }
                TargetChip(t?.label ?: item.sessionLabel ?: item.session, t?.status, enabled = waiting && free && !unknown && !sent) { form.picking = true }
                if (waiting && !sent && t == null) Text("Session není v aplikaci otevřená, zprávu tam teď neodešlu.", style = CRType.bodyDim, color = c.approval)
            }
            VoiceKind.OPEN, VoiceKind.UNSORTED -> {}
        }

        when {
            sent || item.state == VoiceItemState.DONE || item.state == VoiceItemState.OTHER -> Spacer(Modifier.height(4.dp))

            item.state == VoiceItemState.SAVED -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                VoiceAction("Upravit", edit, enabled = free, color = c.textDim)
                if (left > 0) VoiceAction("Vrátit · ${(left + 999) / 1000} s", { acts.undo(item) }, enabled = free, style = VoiceButtonStyle.OUTLINED)
            }

            // it is there already: nothing here may put it there a second time
            typed -> {
                Text("Text stojí ve vstupu session, ale neodeslal se. Dokonči to tam.", style = CRType.bodyDim, color = c.approval)
                VoiceActions {
                    VoiceAction("Zahodit", { acts.discard(item) }, enabled = free, color = c.textDim)
                    VoiceAction("Už odesláno", { acts.markSent(item) }, enabled = free)
                    VoiceAction("Otevřít session", { acts.look(item.session.takeIf { item.kind == VoiceKind.PROMPT }) }, style = VoiceButtonStyle.FILLED)
                }
            }

            unknown -> {
                Text("Nevím, jestli to odešlo. Podívej se do session, znovu to sám nepošlu.", style = CRType.bodyDim, color = c.approval)
                VoiceActions {
                    VoiceAction("Odeslat znovu", { acts.send(item, again = true) }, enabled = free, color = c.textDim)
                    VoiceAction("Je tam", { acts.markSent(item) }, enabled = free)
                    VoiceAction("Zkontrolovat", { acts.look(item.session.takeIf { item.kind == VoiceKind.PROMPT }) }, style = VoiceButtonStyle.OUTLINED)
                }
            }

            item.needs == VoiceNeeds.WHEN -> {
                Text(
                    if (item.whenMs != null && !item.allDay) "Kdy? Tenhle čas už byl: ${VoiceTime.whenText(item.whenMs, false, now)}." else "Kdy ti to mám připomenout?",
                    style = CRType.bodyDim, color = c.approval,
                )
                Choices {
                    VoiceTime.quick(now).forEach { (label, ms) -> VoiceChoice(label) { if (free) acts.change(item, VoiceChange(whenMs = ms, allDay = false)) } }
                    VoiceChoice("Vybrat…") { form.timing = true }
                }
                VoiceActions {
                    VoiceAction("Zahodit", { acts.discard(item) }, enabled = free, color = c.textDim)
                    VoiceAction("Úkol bez času", { acts.change(item, VoiceChange(kind = VoiceKind.TODO, clearWhen = true, allDay = false)) }, enabled = free)
                }
            }

            item.kind == VoiceKind.PROMPT && item.session == null || item.needs == VoiceNeeds.SESSION -> {
                Text("Které session to mám poslat?", style = CRType.bodyDim, color = c.approval)
                Choices {
                    item.candidates.take(4).forEach { s -> VoiceChoice(s.label) { if (free) acts.change(item, VoiceChange(session = s.name)) } }
                    VoiceChoice(if (item.candidates.isEmpty()) "Vybrat session…" else "Jiná…") { form.picking = true }
                }
                VoiceActions { VoiceAction("Zahodit", { acts.discard(item) }, enabled = free, color = c.textDim) }
            }

            item.sendable -> {
                val toDraft = refused?.draft == true && acts.hasDraft(item)
                if (refused != null) {
                    Text(refused.message, style = CRType.bodyDim, color = c.disconnected)
                    if (toDraft) VoiceAction("Vložit do konceptu", { acts.draft(item) }, Modifier.fillMaxWidth(), VoiceButtonStyle.FILLED, enabled = free)
                }
                VoiceActions {
                    VoiceAction("Zahodit", { acts.discard(item) }, enabled = free, color = c.textDim)
                    VoiceAction("Upravit", edit, enabled = free)
                    VoiceAction(
                        "Odeslat", { acts.send(item) }, enabled = free, icon = Icons.AutoMirrored.Filled.Send,
                        style = if (toDraft) VoiceButtonStyle.OUTLINED else VoiceButtonStyle.FILLED,
                    )
                }
            }

            item.kind == VoiceKind.OPEN -> VoiceActions {
                VoiceAction("Zahodit", { acts.discard(item) }, enabled = free, color = c.textDim)
                VoiceAction(openLabel(item), { acts.open(item) }, enabled = free, style = VoiceButtonStyle.FILLED)
            }

            else -> {
                Text(
                    if (dictation.state == VoiceSort.UNSORTED) "Model neodpověděl. Vyber druh nahoře, nebo to zkus znovu." else "Nevím, co s tím. Vyber druh nahoře.",
                    style = CRType.bodyDim, color = c.textDim,
                )
                VoiceActions {
                    VoiceAction("Zahodit", { acts.discard(item) }, enabled = free, color = c.textDim)
                    VoiceAction("Upravit", edit, enabled = free)
                    if (dictation.state == VoiceSort.UNSORTED) VoiceAction("Zkusit znovu", { acts.sortAgain(dictation.id) }, enabled = free, style = VoiceButtonStyle.OUTLINED)
                }
            }
        }
    }

    form.editing?.let { draft ->
        VoiceEditDialog(
            title = "Upravit", draft = draft, now = now,
            hourNeeded = when (item.kind) { VoiceKind.TODO -> false; VoiceKind.REMINDER -> true; else -> null },
            onSave = { text, at ->
                form.editing = null
                val timed = item.kind == VoiceKind.TODO || item.kind == VoiceKind.REMINDER
                acts.change(item, if (timed) VoiceChange(text = text, whenMs = at.ms, allDay = at.allDay, clearWhen = at.ms == null) else VoiceChange(text = text))
            },
            onDismiss = { form.editing = null },
        )
    }
    if (form.picking) VoiceTargetDialog(targets, item.session, onPick = { form.picking = false; acts.change(item, VoiceChange(session = it.name)) }, onDismiss = { form.picking = false })
    if (form.timing) VoiceWhenDialog(
        VoiceWhen(null, false), now, hourNeeded = true, onPick = { form.timing = false; acts.change(item, VoiceChange(whenMs = it.ms, allDay = false)) }, onDismiss = { form.timing = false },
    )
}

private const val UNDO_MS = 10_000f

private fun openLabel(item: VoiceItem): String = when (item.screen) {
    "velin" -> "Otevřít Velín"
    "tasks" -> "Otevřít Úkoly a poznámky"
    "settings" -> "Otevřít nastavení"
    "history" -> "Otevřít historii"
    "launcher" -> "Otevřít úvodní obrazovku"
    else -> "Otevřít ${item.sessionLabel ?: "session"}"
}

@Composable
private fun Choices(content: @Composable () -> Unit) = FlowRow(
    Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
) { content() }

@Composable
private fun Meta(icon: ImageVector, text: String) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Icon(icon, contentDescription = null, tint = CRTheme.colors.textDim, modifier = Modifier.size(14.dp))
    Text(text, style = CRType.mono, color = CRTheme.colors.textDim)
}

/** Looks like a pill, takes a tap as high as a finger. */
@Composable
private fun KindChip(kind: VoiceKind, enabled: Boolean, onKind: (VoiceKind) -> Unit) {
    val (ink, tint) = kind.colors()
    var menu by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier.clip(RoundedCornerShape(24.dp)).clickable(enabled, role = Role.Button, onClickLabel = "Změnit druh") { menu = true }.heightIn(min = VOICE_TOUCH),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                Modifier.background(tint, CircleShape).padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(kind.icon(), contentDescription = null, tint = ink, modifier = Modifier.size(14.dp))
                Text(kind.title(), style = CRType.cardTitle.copy(fontSize = CRType.xs), color = ink, maxLines = 1)
                if (enabled) Icon(Icons.Default.ExpandMore, contentDescription = null, tint = ink, modifier = Modifier.size(14.dp))
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            CHOICES.filter { it != kind }.forEach { k ->
                DropdownMenuItem(
                    text = { Text(if (k == VoiceKind.PROMPT) "Zpráva pro session" else k.title()) },
                    leadingIcon = { Icon(k.icon(), contentDescription = null, tint = k.colors().first, modifier = Modifier.size(18.dp)) },
                    onClick = { menu = false; onKind(k) },
                )
            }
        }
    }
}

@Composable
private fun TargetChip(label: String, status: CRStatus?, enabled: Boolean, onClick: () -> Unit) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.clip(shape).border(1.dp, c.border, shape).clickable(enabled, role = Role.Button, onClickLabel = "Vybrat jinou session", onClick = onClick)
            .heightIn(min = VOICE_TOUCH).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).background(status?.color() ?: c.disconnected, CircleShape))
        Text(label, style = CRType.mono, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        if (enabled) Icon(Icons.Default.ExpandMore, contentDescription = null, tint = c.textDim, modifier = Modifier.size(16.dp))
    }
}
