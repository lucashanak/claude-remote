package com.clauderemote.ui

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clauderemote.session.DialogView
import com.clauderemote.session.service.DialogAct
import com.clauderemote.session.service.DialogCardState
import com.clauderemote.session.service.DialogCardState.Phase
import com.clauderemote.session.service.DialogCards
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlinx.coroutines.delay

/** The dialog card of one chat. [hides] = the tool whose unanswered call the transcript leaves out: the card shows the same. */
class DialogCardSlot(val hides: String?, val content: @Composable () -> Unit)

/** The card for [state], or null when there is none to show (the chat then keeps its plain "open the terminal" one). */
internal fun dialogCardSlot(
    state: DialogCardState?, online: Boolean, onAct: (DialogCardState.Open, DialogAct) -> Unit, onOpenTerminal: () -> Unit,
): DialogCardSlot? {
    if (state !is DialogCardState.Open) return null
    val hides = when (state.view) {
        is DialogView.Question, is DialogView.Review -> "AskUserQuestion"
        is DialogView.Plan -> "ExitPlanMode"
        else -> null
    }
    return DialogCardSlot(hides) { DialogCard(state, online, { onAct(state, it) }, onOpenTerminal) }
}

/** Reads the dialogs of [ids] as long as they are on the display. */
@Composable
internal fun WatchDialogs(cards: DialogCards, ids: Set<String>) {
    for (id in ids) key(id) { LaunchedEffect(cards) { cards.watch(id) } }
}

private val MONO_LINE = 17.sp
private const val MONO_ROWS = 12

/** Claude's text field for an own answer takes no more over the script's way (11 000 characters of base64). */
private const val MAX_ANSWER_BYTES = 8_000

/** A dialog that has just taken the place of another one takes no answer yet: the tap was meant for the other. */
private const val FRESH_MS = 500L

/** The titles whose content the rules can read; anything else (`Tool use`: MCP and the rest) is approved by a hold. */
private val KNOWN_TOOLS = setOf("Bash command", "Edit file", "Create file", "Overwrite file", "Read file", "Fetch")

private val CHANGES_FILE = setOf("Edit file", "Create file", "Overwrite file")

/** Files that run by themselves, or say what runs. */
private val RUN_FILES = Regex(
    """(^|/)((\.git/(modules/.+/)?|\.claude/)hooks/|\.githooks/|\.config/(git/config$|fish/)|profile\.d/|\.ssh/(authorized_keys|config|rc)$|\.husky/|\.config/autostart/|\.(bashrc|zshrc|profile|bash_profile|bash_login|bash_logout|bash_aliases|zlogout|zshenv|zprofile|zlogin|gitconfig|envrc)$|\.mcp\.json$|\.git/config$|crontab$|cron(\.[a-z]+|/crontabs|tabs)/|spool/cron/|systemd/(system|user)/|\.claude/settings[^/]*\.json$)|\.(service|timer|socket|path|mount)$""",
)

private const val WARNED = "Claude upozorňuje"

/** The commands a tap may approve: each only reads, whatever its options are. */
private val READING = setOf("ls", "pwd", "cat", "head", "tail", "wc", "grep", "stat", "du", "df", "whoami", "id", "uname", "which")

/** More than one command in it, or a word the shell reads otherwise than it looks. A pipe is looked at apart. */
private val SHELL_SIGNS = Regex("[;&<>`$\\\\(){}!#\\p{Cntrl}]")

/**
 * Is [rows] one short command that only reads (also piped into others that do)? A command of more rows may be wrapped or have more
 * lines, which the screen does not tell apart: no.
 */
internal fun onlyReads(rows: List<String>): Boolean {
    val command = rows.singleOrNull() ?: return false
    if (SHELL_SIGNS.containsMatchIn(command)) return false
    return command.split('|').all { part ->
        val words = part.trim().split(Regex(" +"))
        words[0] in READING || words == listOf("git", "status")
    }
}

/**
 * Why a permission needs a hold and not a tap, or null. The rules look at what the screen shows, in both readings of a wrapped row
 * (its end may be a line's end or not), and at Claude's description. They only name what is known to be dangerous, so a command they
 * say nothing about is still tapped only when it is one of the few that [onlyReads]. For the other tools the rules decide alone:
 * the card shows the whole file change, path or address.
 */
internal fun permissionRisk(p: DialogView.Permission): String? {
    val readings = listOf("\n", "", " ").map { p.rows.joinToString(it) }
    return (readings + p.note).firstNotNullOfOrNull { t -> PermRisk.classify(t).takeIf { it.risky && t.isNotBlank() }?.reason }
        ?: "neznámý příkaz".takeIf { p.title !in KNOWN_TOOLS || p.rows.all { it.isBlank() } }
        // a wrapped path is one word again without the blanks between its rows
        ?: "soubor, který se sám spouští".takeIf { p.title in CHANGES_FILE && listOf(p.note, p.note.replace(" ", "")).any { RUN_FILES.containsMatchIn(it) } }
        ?: WARNED.takeIf { p.warning.isNotEmpty() }
        ?: "příkaz, který může něco změnit".takeIf { p.title == "Bash command" && !onlyReads(p.rows) }
}

/** What tells the dialog of one card from the next: all of it but what the user does in it (the focus, the ticks, a typed answer). */
internal fun dialogIdentity(state: DialogCardState.Open): Any = when (val v = state.view) {
    is DialogView.Question -> listOf(
        state.token.event, state.token.pane, v.header, v.tabs.map { it.name }, v.tabs.indexOfFirst { it.current }, v.question, v.multi,
        v.options.map { listOf(it.n, it.label, it.note) },
    )
    else -> state.token
}

/** Another dialog is another card from the ground up: a finger held on the button of the last one must not confirm this one. */
@Composable
internal fun DialogCard(state: DialogCardState.Open, online: Boolean, onAct: (DialogAct) -> Unit, onOpenTerminal: () -> Unit) {
    // ticking a box or moving in the terminal is still the same question, and what is written for it stays
    key(dialogIdentity(state)) { DialogCardOf(state, online, onAct, onOpenTerminal) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DialogCardOf(state: DialogCardState.Open, online: Boolean, onAct: (DialogAct) -> Unit, onOpenTerminal: () -> Unit) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val view = state.view
    var fresh by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { delay(FRESH_MS); fresh = false }
    val ready = online && !fresh
    val enabled = ready && state.phase == Phase.IDLE
    CRCard(
        modifier = Modifier.fillMaxWidth(),
        background = c.surface,
        borderColor = c.approval,
        padding = PaddingValues(horizontal = m.cardPadH, vertical = m.cardPadV),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Header(view)
            var seen by remember { mutableStateOf(false) }
            when (view) {
                is DialogView.Permission -> {
                    Column {
                        Text(view.title, style = CRType.cardTitle, color = c.text)
                        if (view.note.isNotEmpty()) Text(view.note, style = CRType.bodyDim, color = c.textDim)
                    }
                    ScreenText(view.rows.joinToString("\n")) { seen = true }
                    if (view.warning.isNotEmpty()) Text(view.warning, style = CRType.bodyDim, color = c.approval)
                    Text(view.question, style = CRType.bodyDim, color = c.text)
                    val noYes = view.noYes
                    if (noYes != null) Text(whyUnknown(noYes) + ONLY_NO, style = CRType.bodyDim, color = c.approval)
                    else {
                        permissionRisk(view)?.takeIf { it != WARNED }?.let { Text("⚠ $it", style = CRType.monoTiny, color = c.approval) }
                        if (view.repeats) Text("The same line stands in it twice, so check it and hold.", style = CRType.bodyDim, color = c.textDim)
                    }
                }
                is DialogView.Question -> QuestionBody(view, enabled, onAct)
                is DialogView.Review -> view.answers.forEach { (question, answer) ->
                    Column {
                        Text(question, style = CRType.monoTiny, color = c.textDim)
                        Text(answer, style = CRType.cardTitle, color = c.text)
                    }
                }
                is DialogView.Plan -> ScreenText(view.text) {}
                is DialogView.Unknown -> {
                    Text(whyUnknown(view.why) + if (view.refusable) ONLY_NO else "", style = CRType.bodyDim, color = c.text)
                    if (view.text.isNotBlank()) ScreenText(view.text) {}
                }
                DialogView.Gone -> Unit
            }
            Notice(state, online)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (state.phase != Phase.MAYBE && state.phase != Phase.TYPED) {
                    if (state.answers) OutlinedButton(
                        enabled = ready && (state.phase == Phase.IDLE || state.phase == Phase.STUCK), onClick = { onAct(DialogAct.No) },
                    ) {
                        Text(if (view is DialogView.Permission || view is DialogView.Unknown) "No" else if (view is DialogView.Plan) "Reject" else "Dismiss")
                    }
                    when (view) {
                        is DialogView.Permission -> if (view.noYes == null) Box(Modifier.align(Alignment.CenterVertically)) {
                            AllowOnce(tap = seen && !view.repeats && permissionRisk(view) == null, enabled) { onAct(DialogAct.Yes) }
                        }
                        is DialogView.Question -> if (view.multi) Button(
                            enabled = enabled && (view.tabs.isNotEmpty() || view.options.any { it.checked == true }), onClick = { onAct(DialogAct.Done) },
                        ) { Text(if (view.tabs.isEmpty()) "Send answer" else "Next") }
                        is DialogView.Review -> Button(enabled = enabled, onClick = { onAct(DialogAct.Submit) }) { Text("Send answers") }
                        else -> Unit
                    }
                }
                TextButton(onClick = onOpenTerminal) {
                    Text(if (view is DialogView.Plan) "Approve in the terminal" else "Open terminal", color = c.accent)
                }
            }
        }
    }
}

@Composable
private fun Header(view: DialogView) {
    val c = CRTheme.colors
    val (title, place) = when (view) {
        is DialogView.Permission -> "Claude asks for permission" to view.queue
        is DialogView.Question -> "Claude is asking" to
            view.tabs.indexOfFirst { it.current }.takeIf { it >= 0 && view.tabs.size > 1 }?.let { "${it + 1} of ${view.tabs.size}" }
        is DialogView.Review -> "Check your answers" to null
        is DialogView.Plan -> "Claude has a plan" to null
        else -> "Claude waits in the terminal" to null
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val alpha = pulseAlpha(active = true, from = 0.4f, to = 1f, periodMs = 800, label = "dialog")
        Box(Modifier.size(8.dp).alpha(alpha).background(c.approval, CircleShape))
        Text(title, style = CRType.mono, color = c.approval, modifier = Modifier.weight(1f))
        if (place != null) Text(place, style = CRType.monoTiny, color = c.textDim)
    }
}

/** What the terminal shows, twelve rows at once; [onEnd] when its last row has been on the display. */
@Composable
private fun ScreenText(text: String, onEnd: () -> Unit) {
    val c = CRTheme.colors
    val scroll = rememberScrollState()
    val max = with(LocalDensity.current) { MONO_LINE.toDp() } * MONO_ROWS + 16.dp
    LaunchedEffect(text, scroll.canScrollForward) { if (scroll.maxValue != Int.MAX_VALUE && !scroll.canScrollForward) onEnd() }
    Column {
        Box(
            Modifier.fillMaxWidth().heightIn(max = max).clip(RoundedCornerShape(6.dp)).background(c.bg)
                .border(1.dp, c.border, RoundedCornerShape(6.dp)).verticalScroll(scroll).padding(8.dp),
        ) {
            Text(text, style = CRType.mono.copy(lineHeight = MONO_LINE), color = c.text)
        }
        if (scroll.canScrollForward) Text("↓ scroll for the rest", style = CRType.monoTiny, color = c.textDim)
    }
}

@Composable
private fun AllowOnce(tap: Boolean, enabled: Boolean, onYes: () -> Unit) {
    if (tap) Button(enabled = enabled, onClick = onYes) { Text("Allow once") }
    else HoldToConfirmButton("Hold to allow once", enabled = enabled, onConfirmed = onYes)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionBody(view: DialogView.Question, enabled: Boolean, onAct: (DialogAct) -> Unit) {
    val c = CRTheme.colors
    if (view.header.isNotEmpty()) Text(view.header, style = CRType.monoTiny, color = c.textDim)
    if (view.tabs.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        view.tabs.forEach { t ->
            Text(if (t.answered) "${t.name} ✔" else t.name, style = CRType.monoTiny, color = if (t.current) c.approval else c.textDim)
        }
    }
    Text(view.question, style = CRType.cardTitle, color = c.text)
    DisableSelection {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            view.options.forEach { o -> OptionRow(o, enabled) { onAct(if (view.multi) DialogAct.Toggle(o.n) else DialogAct.Pick(o.n)) } }
        }
        val own = view.ownAnswer
        if (own != null) {
            var text by rememberSaveable { mutableStateOf("") }
            val message = sendableText(text)
            val fits = message.encodeToByteArray().size <= MAX_ANSWER_BYTES
            val newLine = DialogCards.endsWithBackslash(message)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, enabled = enabled, maxLines = 6,
                    placeholder = { Text("Your own answer…", style = CRType.bodyDim, color = c.textDim) },
                    textStyle = CRType.bodyDim.copy(color = c.text), modifier = Modifier.weight(1f),
                )
                TextButton(enabled = enabled && fits && !newLine && message.isNotBlank(), onClick = { onAct(DialogAct.Say(own, message)) }) { Text("Send") }
            }
            if (!fits) Text("Too long for this dialog.", style = CRType.bodyDim, color = c.disconnected)
            if (newLine) Text("Claude would take a backslash at the end for a new line.", style = CRType.bodyDim, color = c.disconnected)
        }
    }
}

@Composable
private fun OptionRow(o: DialogView.Option, enabled: Boolean, onClick: () -> Unit) {
    val c = CRTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (o.checked == true) c.tintOrange else c.surface2)
            .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (o.checked != null) Checkbox(checked = o.checked, onCheckedChange = null, enabled = enabled)
        Column {
            Text(o.label, style = CRType.cardTitle, color = if (enabled) c.text else c.textDim)
            if (o.note.isNotEmpty()) Text(o.note, style = CRType.bodyDim, color = c.textDim)
        }
    }
}

@Composable
private fun Notice(state: DialogCardState.Open, online: Boolean) {
    val c = CRTheme.colors
    val (text, color) = when {
        state.phase == Phase.SENDING -> "Sending…" to c.textDim
        state.phase == Phase.MAYBE -> "It may have gone through. Check the terminal." to c.approval
        state.phase == Phase.TYPED -> "Your answer is typed in the terminal, but not sent. Finish it there." to c.approval
        !online && state.answers -> "Not connected" to c.disconnected
        state.changed -> "The dialog changed, this is the new one." to c.approval
        else -> state.message.orEmpty() to c.disconnected
    }
    if (text.isNotEmpty()) Text(text, style = CRType.bodyDim, color = color)
}

private const val ONLY_NO = " It can only be refused here."

private fun whyUnknown(why: DialogView.Why): String = when (why) {
    DialogView.Why.CUT -> "Only a part of it fits the terminal."
    DialogView.Why.WITHHELD -> "Claude does not show all of it."
    DialogView.Why.BIG -> "It is too big to be checked again right before the answer."
    DialogView.Why.POINTER -> "Its text holds a second ❯, so the choice cannot be checked right before the answer."
    DialogView.Why.DRAFT -> "A message is half written in the terminal. Send it or clear it there, then Claude takes an answer."
    DialogView.Why.NO_HOOKS -> "The hooks are off on this server, so an answer from here cannot be checked."
    DialogView.Why.SHAPE -> "This can be answered only there."
}
