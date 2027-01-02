package com.clauderemote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.model.SshServer
import com.clauderemote.session.AppBackground
import com.clauderemote.session.service.CommFlags
import com.clauderemote.session.service.crp.pair.ComparedWith
import com.clauderemote.session.service.crp.pair.NetAnswer
import com.clauderemote.session.service.crp.pair.NetCommands
import com.clauderemote.session.service.crp.pair.NetDevice
import com.clauderemote.session.service.crp.pair.NetInput
import com.clauderemote.session.service.crp.pair.NetPairingService
import com.clauderemote.session.service.crp.pair.NetPairingState
import com.clauderemote.session.service.crp.pair.NetPaired
import com.clauderemote.session.service.crp.pair.NetReason
import com.clauderemote.session.service.crp.pair.NetResult
import com.clauderemote.session.service.crp.pair.PairEnd
import com.clauderemote.session.service.crp.pair.PairTexts
import com.clauderemote.session.service.crp.pair.deviceName
import com.clauderemote.session.service.crp.path.NetPathWhy
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the user has to agree to first. */
private sealed interface NetConfirm {
    /** [seen] = the list on the screen as the question came up: whoever switched the entry off since then wins. */
    class Open(val addr: String, val seen: NetAnswer) : NetConfirm
    class Remove(val device: NetDevice, val own: Boolean) : NetConfirm
    data object Reset : NetConfirm
}

/**
 * Direct connections of one server: why crd is (not) reached directly, the comparison of the SSH key everything rests on, the server's
 * entry, this device's pairing and the list of all paired devices. Leaving the screen ends a pairing under way; commands for the
 * server go on in [commands]. The switch and the texts follow [NetPairingService.state] and the server's list, never
 * the result of a call alone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NetDevicesScreen(
    server: SshServer,
    service: NetPairingService?,
    commands: NetCommands?,
    onBack: () -> Unit,
    /** The type of the saved SSH key, shown beside its fingerprint. Blocks. */
    keyType: () -> String? = { null },
    thisDevice: () -> String = ::deviceName,
) {
    val c = CRTheme.colors
    Scaffold(
        containerColor = c.bg,
        topBar = {
            TopAppBar(
                title = { Text("Direct connection · ${server.name}", style = CRType.cardTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = c.textDim) } },
                actions = {
                    if (commands != null) {
                        val s by remember(commands) { commands.flow(server.id) }.collectAsState(commands.state(server.id))
                        if (s.reading > 0 || s.running != null) {
                            CircularProgressIndicator(Modifier.padding(horizontal = 15.dp).size(18.dp), strokeWidth = 2.dp, color = c.accent)
                        } else {
                            IconButton(onClick = { commands.refresh(server.id) }) { Icon(Icons.Default.Refresh, "Refresh", tint = c.textDim) }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = c.surface, scrolledContainerColor = c.surface),
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            if (service == null || commands == null) Dim("Not available: the app is still starting.")
            else key(service, commands) { NetDevices(server, service, commands, keyType, thisDevice) } // another orchestrator: everything is read again
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun NetDevices(server: SshServer, service: NetPairingService, commands: NetCommands, keyType: () -> String?, thisDevice: () -> String) {
    val c = CRTheme.colors
    val id = server.id
    val scope = rememberCoroutineScope()
    val flags by remember { CommFlags.effectiveFlow(id) }.collectAsState()
    val path by remember { service.path(id) }.collectAsState()
    val entry by remember { commands.flow(id) }.collectAsState(commands.state(id))
    val why = if (flags.crdNet) path.why else NetPathWhy.FLAG_OFF

    var now by remember { mutableStateOf<NetPairingState?>(null) }
    var type by remember { mutableStateOf<String?>(null) }
    /** Grows with everything done on this screen that [now] may show. */
    var turn by remember { mutableStateOf(0) }
    /** The pairing under way is saved: the rest of it cannot be cancelled. */
    var saved by remember { mutableStateOf(false) }
    LaunchedEffect(turn, entry, path, saved) {
        now = service.state(id)
        type = withContext(Dispatchers.IO) { keyType() }
    }
    // another machine at the address: the list tells whether it is a foreign network or a new key of the server
    // another device may have changed the entry while the app was away
    val away by AppBackground.background.collectAsState()
    LaunchedEffect(why == NetPathWhy.OTHER_KEY, away) { if (!away) commands.refresh(id) }
    LaunchedEffect(entry.done, away) { if (!away) commands.seen(id) }
    DisposableEffect(Unit) { onDispose { commands.left(id) } }

    var name by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { NetInput.cleanName(thisDevice()) }.let { if (name.isEmpty()) name = it } }
    var typed by remember { mutableStateOf<String?>(null) }

    var compareNote by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<Pair<String, NetTone>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pairing by remember { mutableStateOf<Job?>(null) }
    val asking = remember { PairAsking(scope.coroutineContext.minusKey(Job)) /* a cancelled pairing takes its question with it */ }
    var confirm by remember { mutableStateOf<NetConfirm?>(null) }

    /** A change on this device. [what] gives the text when it was not done; when it was, the screen shows it, or [done] says so. */
    fun change(done: String? = null, what: suspend () -> String?) {
        busy = true
        note = null
        scope.launch {
            try { note = what()?.let { it to NetTone.BAD } ?: done?.let { it to NetTone.GOOD } } finally { busy = false; turn++ }
        }
    }

    fun pair() {
        note = null
        asking.notCompared = false
        saved = false
        pairing = scope.launch {
            try {
                val end = service.pair(id, name, asking) { saved = true; commands.outdated(id) }
                note = when {
                    end == PairEnd.Cancelled && asking.notCompared -> PairTexts.COMPARE_NOT to NetTone.BAD
                    else -> PairTexts.of(end) to when (end) {
                        is PairEnd.Paired -> if (end.stays == null) NetTone.GOOD else NetTone.UNSURE
                        is PairEnd.Stopped -> toneOf(end.answer).takeIf { it != NetTone.GOOD } ?: NetTone.UNSURE
                        else -> NetTone.BAD
                    }
                }
            } catch (e: CancellationException) {
                if (!saved) note = PairTexts.of(PairEnd.Cancelled) to NetTone.UNSURE
                throw e
            } finally {
                pairing = null
                turn++
                if (scope.isActive) commands.refresh(id) // else the screen is gone; it reads the list when it is opened again
            }
        }
    }

    val list = entry.list?.list ?: entry.failed
    val lastKnown = entry.list != null && !entry.fresh
    val free = !busy && pairing == null
    val idle = entry.running == null && free

    CRCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(PairTexts.path(why, flags.crd, now), style = CRType.cardTitle, color = if (why == NetPathWhy.DIRECT) c.ready else c.text)
            if (mayTryAgain(why, entry.list.takeIf { entry.fresh })) {
                Dim("The server itself still has the key this device is paired with. You may be in another network.")
                Action("Try again", idle) { change { if (service.userDecided(id)) null else PairTexts.FORGET_FAILED } }
            }
        }
    }

    Step("1. Check the server")
    CRCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Dim(PairTexts.WHAT_IT_GIVES)
            val ssh = now?.ssh
            when {
                now == null -> {}
                ssh == null -> Dim(PairTexts.NO_SSH_KEY)
                else -> {
                    SelectionContainer { Text(listOfNotNull(type, ssh).joinToString(" "), style = CRType.monoTiny, color = c.text) }
                    if (entry.compare && entry.reading > 0) {
                        Busy("Reading the list…")
                    } else if (entry.compare) {
                        Comparison { with ->
                            compareNote = if (with == null) PairTexts.COMPARE_NOT else null
                            if (with != null) { service.compared(id, ssh, with); commands.outdated(id); commands.refresh(id) }
                        }
                        compareNote?.let { Note(it, NetTone.BAD) }
                    } else if (list != null && entry.reading == 0) { // a list on its way may still find another key saved
                        Dim("Compared.")
                    }
                }
            }
        }
    }

    Step("2. Entry on the server")
    CRCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (entry.compare) Dim(PairTexts.COMPARE_FIRST)
            else {
                Text(list?.let { (if (lastKnown) PairTexts.LAST_KNOWN else "") + PairTexts.entry(it) } ?: "Reading the list…", style = CRType.cardTitle, color = c.text)
                entry.failed?.let { Note(PairTexts.unread(it), toneOf(it)) }
                if (!flags.crdNet && list?.entry == "ready") Note(PairTexts.OPEN_UNUSED, NetTone.UNSURE)
            }
            entry.running?.let { Busy(runningText(it)) }
            entry.done?.takeIf { it.kind == NetCommands.Kind.ON || it.kind == NetCommands.Kind.OFF }?.let { Result(it) }
            if (!entry.compare && list != null) {
                val addr = typed ?: entryAddrOffered(list, server.host)
                val same = mayClose(list) && addr == list.addr // switched on there already, whatever else keeps it closed
                if (list.result == NetResult.LISTED) {
                    OutlinedTextField(
                        value = addr, onValueChange = { typed = it.trim() }, label = { Text("Address and port") }, placeholder = { Text("10.0.0.5:8443") },
                        singleLine = true, enabled = idle, modifier = Modifier.fillMaxWidth(),
                    )
                    val kind = EntryAddr.of(addr)
                    if (kind == EntryAddr.LOOPBACK) Note(PairTexts.ADDR_LOOPBACK, NetTone.BAD)
                    else if (kind == EntryAddr.BAD && addr.isNotEmpty()) Note(PairTexts.of(NetAnswer(NetResult.REFUSED, NetReason.BAD_ADDR)), NetTone.BAD)
                    if (!same) {
                        val usable = kind == EntryAddr.HOME || kind == EntryAddr.TAILSCALE
                        Action("Open the entry", idle && entry.fresh && flags.crdNet && usable) { confirm = NetConfirm.Open(addr, list) }
                        if (!flags.crdNet) Dim(PairTexts.NO_USE)
                    }
                }
            }
            // while it is not known how the entry stands, it can be closed; an opening under way does not hinder that either
            if (!entry.compare && (!entry.fresh || mayClose(list) || entry.running == NetCommands.Kind.ON)) {
                Action("Close the entry", free && (entry.running == null || entry.running == NetCommands.Kind.ON)) { commands.off(id) }
            }
        }
    }

    Step("3. This device")
    CRCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val state = now
            if (state == null) Dim("Reading the pairing…")
            else {
                val offers = offersOf(state)
                Text(PairTexts.pairing(state, entry.fresh), style = CRType.cardTitle, color = if (state.paired == NetPaired.YES && offers.switch == null) c.approval else c.text)
                offers.switch?.let { on ->
                    Row(
                        Modifier.fillMaxWidth().toggleable(on, enabled = idle, role = Role.Switch) { v -> change { PairTexts.of(service.setOn(id, v)) } },
                        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Use the direct connection", style = CRType.bodyDim, color = c.text, modifier = Modifier.weight(1f))
                        Switch(checked = on, enabled = idle, onCheckedChange = null)
                    }
                }
                if (pairing != null) {
                    Busy(if (!saved) "Pairing…" else if (flags.crdNet) PairTexts.PAIRED_MOVES else PairTexts.PAIRED_ENDS)
                    if (!saved) Action("Cancel", true) { if (!saved) pairing?.cancel() }
                } else offers.pair?.let { label ->
                    OutlinedTextField(
                        value = name, onValueChange = { name = it }, label = { Text("Name of this device") }, singleLine = true, enabled = idle,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val opens = entry.list?.list?.let(PairTexts::waits) == true
                    // without the flag only when it is certain that no port opens by it
                    val unused = !flags.crdNet && !entry.compare && (opens || !entry.fresh)
                    if (unused && opens) Dim(PairTexts.PAIR_UNUSED)
                    else if (opens) Note(PairTexts.pairOpens(list?.addr), NetTone.UNSURE)
                    else if (entry.failed != null) Dim(PairTexts.PAIR_UNREAD)
                    Action(label, idle && !unused && !entry.compare && state.ssh != null && name.isNotBlank()) { pair() }
                    if (entry.compare) Dim(PairTexts.COMPARE_FIRST)
                }
                note?.let { (text, tone) -> Note(text, tone) }
                if (offers.off) Action("Switch off", idle) { change("Switched off on this device.") { PairTexts.of(service.setOn(id, false)) } }
                if (offers.forget) {
                    Action("Forget on this device", idle) {
                        change { if (service.forget(id)) null.also { commands.refresh(id) } else PairTexts.FORGET_FAILED }
                    }
                    Dim(PairTexts.FORGET_NOTE)
                    if (!flags.crdNet && (!entry.fresh || mayClose(list))) Note(PairTexts.FORGET_LAST, NetTone.UNSURE)
                }
            }
        }
    }

    Step("4. Paired devices")
    CRCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (lastKnown) Dim(PairTexts.LAST_KNOWN.trim())
            when {
                entry.compare -> Dim(PairTexts.COMPARE_FIRST)
                list == null -> Dim("Reading the list…")
                !list.devicesKnown -> Note(PairTexts.LIST_UNREAD, NetTone.UNSURE)
                list.devices.isEmpty() -> Dim("No devices.")
                else -> list.devices.forEachIndexed { i, d ->
                    if (i > 0) HorizontalDivider(color = c.border.copy(alpha = 0.4f))
                    val own = d.pin == now?.ownPin
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(d.name, style = CRType.cardTitle, color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Dim((if (own) "This device · " else "") + addedOn(d.added))
                        }
                        TextButton(onClick = { confirm = NetConfirm.Remove(d, own) }, enabled = idle) { Text("Remove", color = if (idle) c.disconnected else c.textDim) }
                    }
                }
            }
            entry.done?.takeIf { it.kind == NetCommands.Kind.REVOKE || it.kind == NetCommands.Kind.RESET }?.let { Result(it) }
            if (!entry.compare) {
                var lost by remember { mutableStateOf(false) }
                TextButton(onClick = { lost = !lost }, contentPadding = PaddingValues(0.dp)) { Text("Lost a device?", color = c.accent) }
                if (lost) PairTexts.LOST_DEVICE.forEachIndexed { i, s -> Dim("${i + 1}. $s") }
            }
        }
    }
    if (!entry.compare && list != null) {
        CRCard {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Dim(PairTexts.RESET_WARNING)
                OutlinedButton(onClick = { confirm = NetConfirm.Reset }, enabled = idle) { Text("Reset direct connections", color = if (idle) c.disconnected else c.textDim) }
            }
        }
    }

    when (val q = confirm) {
        null -> {}
        is NetConfirm.Open -> {
            val wide = EntryAddr.of(q.addr) == EntryAddr.TAILSCALE
            var agreed by remember(q) { mutableStateOf(false) }
            Ask("Open the entry?", "Open", { commands.on(id, q.addr, q.seen) }, { confirm = null }, enabled = flags.crdNet && (!wide || agreed)) {
                Text(PairTexts.open(q.addr), color = c.text)
                if (q.seen.addr != null && q.seen.addr != q.addr && q.seen.devices.isNotEmpty()) Text(PairTexts.OPEN_MOVES, color = c.text)
                if (wide) {
                    Text(PairTexts.OPEN_TAILSCALE, color = c.approval)
                    Row(
                        Modifier.fillMaxWidth().toggleable(agreed, role = Role.Checkbox) { agreed = it }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(agreed, null, colors = CheckboxDefaults.colors(checkedColor = c.accent, uncheckedColor = c.border))
                        Text(PairTexts.OPEN_TAILSCALE_YES, color = c.text)
                    }
                }
            }
        }
        is NetConfirm.Remove -> Ask("Remove this device?", "Remove", { commands.revoke(id, q.device) }, { confirm = null }, danger = true) {
            Text(PairTexts.remove(q.device.name, q.own), color = c.text)
        }
        NetConfirm.Reset -> Ask("Reset direct connections?", "Reset", { commands.reset(id) }, { confirm = null }, danger = true) {
            Text(PairTexts.RESET_WARNING, color = c.text)
        }
    }
    asking.question?.let { PairQuestionDialog(it) }
}

private fun runningText(kind: NetCommands.Kind): String = when (kind) {
    NetCommands.Kind.ON -> "Opening the entry…"
    NetCommands.Kind.OFF -> "Closing the entry…"
    NetCommands.Kind.REVOKE -> "Removing the device…"
    NetCommands.Kind.RESET -> "Resetting…"
}

/** The question the whole pairing rests on: three answers of equal weight, none of them chosen beforehand, and no way to the terminal of this app. */
@Composable
private fun Comparison(onAnswer: (ComparedWith?) -> Unit) {
    val c = CRTheme.colors
    SelectionContainer { Text(PairTexts.COMPARE, style = CRType.bodyDim, color = c.text) }
    Dim(PairTexts.COMPARE_WHY)
    for ((label, answer) in listOf(PairTexts.COMPARED_CONSOLE to ComparedWith.CONSOLE, PairTexts.COMPARED_DEVICE to ComparedWith.DEVICE, PairTexts.COMPARED_NO to null)) {
        OutlinedButton(onClick = { onAnswer(answer) }, modifier = Modifier.fillMaxWidth()) { Text(label, color = c.text) }
    }
}

@Composable
private fun PairQuestionDialog(q: PairQuestion) {
    val c = CRTheme.colors
    when (q) {
        is PairQuestion.Compare -> AlertDialog(
            onDismissRequest = { q.answer.complete(null) }, containerColor = c.surface, title = { Text("Check the server", color = c.text) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectionContainer { Text(q.fingerprint, style = CRType.monoTiny, color = c.text) }
                    Comparison { q.answer.complete(it) }
                }
            },
            confirmButton = {},
        )
        is PairQuestion.NewKey -> YesNo("New device key?", PairTexts.NEW_KEY, "Make a new key", q.answer)
        is PairQuestion.PairAnyway -> YesNo("Pair all the same?", PairTexts.pairAnyway(q.now), "Pair", q.answer)
        is PairQuestion.Name -> {
            var name by remember(q) { mutableStateOf(q.name) }
            Ask("Another name", "Continue", { q.answer.complete(name) }, { q.answer.complete(null) }, enabled = NetInput.isName(name)) {
                Text(PairTexts.of(NetAnswer(NetResult.REFUSED, NetReason.BAD_NAME)), color = c.text)
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        }
        is PairQuestion.ReplacesOld -> AlertDialog(
            onDismissRequest = { q.answer.complete(null) }, containerColor = c.surface, title = { Text("“${q.old.name}”", color = c.text) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(PairTexts.REPLACES_OLD, color = c.text)
                    Dim(addedOn(q.old.added))
                    OutlinedButton(onClick = { q.answer.complete(true) }, modifier = Modifier.fillMaxWidth()) { Text(PairTexts.REPLACES_OLD_YES, color = c.text) }
                    OutlinedButton(onClick = { q.answer.complete(false) }, modifier = Modifier.fillMaxWidth()) { Text(PairTexts.REPLACES_OLD_NO, color = c.text) }
                    Dim(PairTexts.REPLACES_OLD_PAUSE)
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { q.answer.complete(null) }) { Text("Cancel", color = c.textDim) } },
        )
    }
}

@Composable
private fun YesNo(title: String, text: String, yes: String, answer: CompletableDeferred<Boolean>) =
    Ask(title, yes, { answer.complete(true) }, { answer.complete(false) }) { Text(text, color = CRTheme.colors.text) }

/** [onYes] comes before [onClose]; every other way out is only [onClose]. */
@Composable
private fun Ask(
    title: String, yes: String, onYes: () -> Unit, onClose: () -> Unit, enabled: Boolean = true, danger: Boolean = false, body: @Composable () -> Unit,
) {
    val c = CRTheme.colors
    AlertDialog(
        onDismissRequest = onClose, containerColor = c.surface, title = { Text(title, color = c.text) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { body() } },
        confirmButton = {
            TextButton(onClick = { onYes(); onClose() }, enabled = enabled) { Text(yes, color = if (!enabled) c.textDim else if (danger) c.disconnected else c.accent) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel", color = c.textDim) } },
    )
}

@Composable
private fun Result(done: NetCommands.Done) {
    val outcome = done.outcome
    if (outcome == null) Note(PairTexts.COMPARE_AGAIN, NetTone.BAD) else Note(PairTexts.of(outcome), toneOf(outcome))
}

/** The colour of a [Note] by its meaning, for the tests; no screen reader reads it. */
internal val NetToneKey = SemanticsPropertyKey<NetTone>("NetTone")

@Composable
private fun Note(text: String, tone: NetTone) {
    val c = CRTheme.colors
    Text(text, modifier = Modifier.semantics { set(NetToneKey, tone) }, style = CRType.bodyDim, color = when (tone) { NetTone.GOOD -> c.ready; NetTone.UNSURE -> c.approval; NetTone.BAD -> c.disconnected })
}

@Composable
private fun Dim(text: String) = Text(text, style = CRType.bodyDim, color = CRTheme.colors.textDim)

@Composable
private fun Action(label: String, enabled: Boolean, onClick: () -> Unit) =
    OutlinedButton(onClick = onClick, enabled = enabled) { Text(label, color = if (enabled) CRTheme.colors.accent else CRTheme.colors.textDim) }

@Composable
private fun Busy(text: String) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = CRTheme.colors.accent)
    Dim(text)
}

@Composable
private fun Step(title: String) =
    Text(title.uppercase(), style = CRType.sectionH, color = CRTheme.colors.textDim, modifier = Modifier.padding(start = 2.dp, top = 4.dp))
