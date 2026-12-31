@file:OptIn(ExperimentalLayoutApi::class)

package com.clauderemote.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.FloatingDialog
import com.clauderemote.ui.components.color
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType
import com.clauderemote.voice.assistant.VoiceOverview
import java.time.LocalDate

/** A session a dictated text can go to: open in the app on Jarvis' server. [name] = tmux. */
internal data class VoiceTarget(val name: String, val label: String, val status: CRStatus)

internal fun voiceStatusText(s: CRStatus): String = when (s) {
    CRStatus.Working -> "pracuje"
    CRStatus.Ready -> "čeká na zadání"
    CRStatus.Approval -> "čeká na odpověď"
    CRStatus.Idle -> "nečinná"
    CRStatus.Disconnected -> "bez spojení"
    CRStatus.Crashed -> "spadla"
}

/** The smallest thing a finger has to hit in the voice assistant's screens. */
internal val VOICE_TOUCH = 48.dp

internal enum class VoiceButtonStyle { TEXT, OUTLINED, FILLED }

/** The buttons of the voice assistant: one line, as high as a finger. */
@Composable
internal fun VoiceAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: VoiceButtonStyle = VoiceButtonStyle.TEXT,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    color: Color = CRTheme.colors.accent,
) {
    val c = CRTheme.colors
    val m = modifier.heightIn(min = VOICE_TOUCH)
    val padding = PaddingValues(horizontal = 14.dp)
    val content: @Composable () -> Unit = {
        if (icon != null) { Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
        Text(label, style = CRType.cardTitle, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
    when (style) {
        VoiceButtonStyle.TEXT -> TextButton(onClick, m, enabled, colors = ButtonDefaults.textButtonColors(contentColor = color), contentPadding = PaddingValues(horizontal = 10.dp)) { content() }
        VoiceButtonStyle.OUTLINED -> OutlinedButton(
            onClick, m, enabled, border = BorderStroke(1.dp, c.border), colors = ButtonDefaults.outlinedButtonColors(contentColor = color), contentPadding = padding,
        ) { content() }
        VoiceButtonStyle.FILLED -> Button(
            onClick, m, enabled, contentPadding = padding,
            colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.accentInk, disabledContainerColor = c.surface2, disabledContentColor = c.textDim),
        ) { content() }
    }
}

/** Buttons at the right edge; what does not fit goes on a next line. */
@Composable
internal fun VoiceActions(modifier: Modifier = Modifier, content: @Composable () -> Unit) = FlowRow(
    modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(4.dp),
) { content() }

/** A choice to tap ("Zítra 9:00", a session). */
@Composable
internal fun VoiceChoice(label: String, onClick: () -> Unit) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(24.dp)
    Box(
        Modifier.clip(shape).background(c.surface2).border(1.dp, c.border, shape).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = VOICE_TOUCH).padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, style = CRType.cardTitle, color = c.text) }
}

@Composable
internal fun voiceFieldColors() = CRTheme.colors.let { c ->
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = c.text, unfocusedTextColor = c.text, focusedBorderColor = c.accent, unfocusedBorderColor = c.border, cursorColor = c.accent,
        focusedLabelColor = c.accent, unfocusedLabelColor = c.textDim, focusedPlaceholderColor = c.textDim, unfocusedPlaceholderColor = c.textDim,
    )
}

/** "Úkoly a poznámky" of the Launcher and the Velín: what is due and how much waits for a decision. */
@Composable
internal fun VoiceTasksRow(overview: VoiceOverview?, pending: Int, now: Long, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(CRTheme.metrics.cardRadius)
    val waiting = voiceWaiting(overview, pending)
    Row(
        modifier.fillMaxWidth().clip(shape).background(c.tintAccent).clickable(role = Role.Button, onClick = onOpen)
            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Default.Checklist, contentDescription = null, tint = c.accent, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f)) {
            Text("Úkoly a poznámky", style = CRType.cardTitle, color = c.text)
            Text(voiceSummary(overview, now), style = CRType.monoTiny, color = c.textDim)
        }
        if (waiting > 0) Text(
            "$waiting", style = CRType.pill, color = c.accentInk, textAlign = TextAlign.Center,
            modifier = Modifier.semantics { contentDescription = czech(waiting, "věc čeká na tebe", "věci čekají na tebe", "věcí čeká na tebe") }
                .background(c.approval, CircleShape).padding(horizontal = 7.dp, vertical = 3.dp),
        )
        Icon(Icons.Default.ChevronRight, contentDescription = null, tint = c.accent, modifier = Modifier.size(20.dp))
    }
}

/** A session with what it does, one of a list. */
@Composable
internal fun VoiceTargetList(targets: List<VoiceTarget>, selected: String?, onPick: (VoiceTarget) -> Unit, modifier: Modifier = Modifier) {
    val c = CRTheme.colors
    var search by remember { mutableStateOf("") }
    val shown = targets.filter { search.isBlank() || search.trim().lowercase() in it.label.lowercase() }
    Column(modifier) {
        if (targets.isEmpty()) Text("Na serveru s Jarvisem nemáš v aplikaci otevřenou žádnou session.", style = CRType.bodyDim, color = c.textDim)
        if (targets.size > 8) OutlinedTextField(
            search, { search = it }, singleLine = true, placeholder = { Text("Hledat session", style = CRType.bodyDim) },
            textStyle = CRType.cardTitle, colors = voiceFieldColors(), modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
        )
        LazyColumn(Modifier.heightIn(max = 260.dp)) {
            items(shown, key = { it.name }) { t ->
                val on = t.name == selected
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (on) c.tintAccent else Color.Transparent)
                        .selectable(on, role = Role.RadioButton) { onPick(t) }.heightIn(min = VOICE_TOUCH).padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(8.dp).background(t.status.color(), CircleShape))
                    Column(Modifier.weight(1f)) {
                        Text(t.label, style = CRType.cardTitle, color = if (on) c.accent else c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(voiceStatusText(t.status), style = CRType.monoTiny, color = t.status.color())
                    }
                }
            }
        }
    }
}

/** "Jiná…" and the target chip of a message: which session it goes to. Picking sends nothing. */
@Composable
internal fun VoiceTargetDialog(targets: List<VoiceTarget>, selected: String?, onPick: (VoiceTarget) -> Unit, onDismiss: () -> Unit) = FloatingDialog(
    visible = true, onDismiss = onDismiss, theme = CRThemeSnapshot.current(),
    title = { Text("Komu to má jít", style = CRType.cardTitle.copy(fontSize = CRType.xl), color = CRTheme.colors.text) },
    text = { VoiceTargetList(targets, selected, onPick) },
    confirmButton = { VoiceAction("Zrušit", onDismiss, color = CRTheme.colors.textDim) },
)

/** What a dialog of the voice assistant was given back as a time; [ms] null = without one. */
internal data class VoiceWhen(val ms: Long?, val allDay: Boolean)

/** A day of a month and an hour. [hourNeeded] = a reminder; else an empty hour means the whole day. */
@Composable
internal fun VoiceWhenDialog(start: VoiceWhen, now: Long, hourNeeded: Boolean, onPick: (VoiceWhen) -> Unit, onDismiss: () -> Unit) {
    val today = VoiceTime.date(now)
    // a reminder is offered for the next nine o'clock, never for one that has passed
    val first = if (hourNeeded && now >= VoiceTime.ms(today, java.time.LocalTime.of(9, 0))) today.plusDays(1) else today
    var day by remember { mutableStateOf(start.ms?.let(VoiceTime::date)?.takeIf { !it.isBefore(today) } ?: first) }
    var hour by remember { mutableStateOf(if (start.ms != null && !start.allDay) VoiceTime.clock(VoiceTime.time(start.ms)) else if (hourNeeded) "9:00" else "") }
    val time = VoiceTime.parseClock(hour)
    val whole = hour.isBlank() && !hourNeeded
    val ms = if (time != null || whole) VoiceTime.ms(day, time) else null
    val problem = when {
        ms == null -> "Napiš hodinu, třeba 9:30."
        !whole && ms <= now -> "Tenhle čas už byl."
        else -> null
    }
    val c = CRTheme.colors
    FloatingDialog(
        visible = true, onDismiss = onDismiss, theme = CRThemeSnapshot.current(),
        title = { Text(VoiceTime.whenText(ms ?: VoiceTime.ms(day, null), allDay = ms == null || whole, now), style = CRType.cardTitle.copy(fontSize = CRType.xl), color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                VoiceMonth(day, today, onDay = { day = it })
                OutlinedTextField(
                    hour, { hour = it.take(5) }, singleLine = true, isError = problem != null, label = { Text(if (hourNeeded) "Hodina" else "Hodina (nemusí být)") },
                    supportingText = problem?.let { p -> { Text(p, color = c.disconnected) } },
                    keyboardOptions = plainKeyboard(KeyboardType.Number), colors = voiceFieldColors(), modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { VoiceAction("Nastavit", { onPick(VoiceWhen(ms, whole)) }, enabled = problem == null) },
        dismissButton = {
            if (!hourNeeded) VoiceAction("Bez termínu", { onPick(VoiceWhen(null, false)) }, color = c.textDim)
            VoiceAction("Zrušit", onDismiss, color = c.textDim)
        },
    )
}

@Composable
private fun VoiceMonth(day: LocalDate, today: LocalDate, onDay: (LocalDate) -> Unit) {
    val c = CRTheme.colors
    var month by remember { mutableStateOf(day.withDayOfMonth(1)) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { month = month.minusMonths(1) }, enabled = month.isAfter(today)) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Předchozí měsíc", tint = if (month.isAfter(today)) c.text else c.border)
            }
            Text("${VoiceTime.MONTHS[month.monthValue - 1]} ${month.year}", style = CRType.cardTitle, color = c.text, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
            IconButton(onClick = { month = month.plusMonths(1) }) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Další měsíc", tint = c.text) }
        }
        Row {
            listOf("po", "út", "st", "čt", "pá", "so", "ne").forEach {
                Text(it, style = CRType.monoTiny, color = c.textDim, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
            }
        }
        val before = month.dayOfWeek.value - 1
        // six weeks always, so the dialog does not jump
        for (week in 0 until 6) Row {
            for (i in 0 until 7) {
                val n = week * 7 + i - before + 1
                val d = if (n in 1..month.lengthOfMonth()) month.withDayOfMonth(n) else null
                val on = d == day
                val may = d != null && !d.isBefore(today)
                Box(
                    Modifier.weight(1f).heightIn(min = 40.dp).clip(RoundedCornerShape(8.dp)).background(if (on) c.accent else Color.Transparent)
                        .then(if (may) Modifier.selectable(on, role = Role.RadioButton) { onDay(d!!) } else Modifier),
                    contentAlignment = Alignment.Center,
                ) {
                    if (d != null) Text(
                        "$n", style = CRType.cardTitle, fontWeight = if (d == today) FontWeight.W800 else null,
                        color = if (on) c.accentInk else if (d == today) c.accent else if (may) c.text else c.border,
                    )
                }
            }
        }
    }
}

/** What is being written in a [VoiceEditDialog]: kept outside it, it outlives the dialog's window. */
internal class VoiceEditDraft(text: String, at: VoiceWhen) {
    var words by mutableStateOf(text)
    var at by mutableStateOf(at)
}

/** Text and time of an item, a todo or a reminder. [hourNeeded] null = it has no time (a note, a message). */
@Composable
internal fun VoiceEditDialog(
    title: String, draft: VoiceEditDraft, hourNeeded: Boolean?, now: Long, onSave: (String, VoiceWhen) -> Unit, onDismiss: () -> Unit,
) {
    val c = CRTheme.colors
    var picking by remember { mutableStateOf(false) }
    FloatingDialog(
        visible = true, onDismiss = onDismiss, theme = CRThemeSnapshot.current(),
        title = { Text(title, style = CRType.cardTitle.copy(fontSize = CRType.xl), color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    draft.words, { draft.words = it }, minLines = 2, maxLines = 8, textStyle = CRType.cardTitle.copy(fontWeight = FontWeight.Normal),
                    colors = voiceFieldColors(), modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Text" },
                )
                if (hourNeeded != null) VoiceAction(
                    draft.at.ms?.let { VoiceTime.whenText(it, draft.at.allDay, now) } ?: "bez termínu", { picking = true }, style = VoiceButtonStyle.OUTLINED, icon = Icons.Default.CalendarToday,
                )
            }
        },
        confirmButton = { VoiceAction("Uložit", { onSave(draft.words.trim(), draft.at) }, enabled = draft.words.isNotBlank() && !(hourNeeded == true && (draft.at.ms == null || draft.at.allDay))) },
        dismissButton = { VoiceAction("Zrušit", onDismiss, color = c.textDim) },
    )
    if (picking) VoiceWhenDialog(draft.at, now, hourNeeded == true, onPick = { draft.at = it; picking = false }, onDismiss = { picking = false })
}
