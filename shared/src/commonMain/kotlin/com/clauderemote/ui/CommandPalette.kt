package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.session.SlashCommand
import com.clauderemote.ui.components.FloatingSheet
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRThemeSnapshot
import com.clauderemote.ui.theme.CRType

/** Claude has no key for a mode of choice, only the step to the next one. */
internal const val NEXT_MODE_LABEL = "Další režim (Shift+Tab)"

data class PaletteAction(
    val id: String,
    val label: String,
    val category: String,
    val shortcutHint: String = "",
    /** Found by typing, not shown: a session's folder and server. */
    val searchText: String = "",
    val onExecute: () -> Unit
)

/**
 * Build a unified list of palette actions from current state.
 */
fun buildPaletteActions(
    tabs: List<ClaudeSession>,
    activeTabId: String?,
    slashCommands: List<SlashCommand>,
    onSendCommand: (String) -> Unit,
    onTabSwitch: (String) -> Unit,
    onTabClose: (String) -> Unit,
    onNewTab: () -> Unit,
    onReconnect: ((String) -> Unit)?,
    onSwitchModel: (ClaudeModel) -> Unit,
    onSendEscape: () -> Unit,
    onNavigate: (String) -> Unit, // "settings", "dashboard", "logs", "jarvis", "velin", "launcher"
    /** Effort entries, so Ctrl+Shift+E has something to land on. Null hides them. */
    onSwitchEffort: ((com.clauderemote.model.ClaudeEffort) -> Unit)? = null,
    /** "Obnovit zavřenou" rows (label → restore), newest first; the category is what typing "obnovit" finds. */
    restoreClosed: List<Pair<String, () -> Unit>> = emptyList(),
    /** Claude waits in a dialog: Shift+Tab would answer it, so the entry is left out. */
    dialogOpen: Boolean = false,
    /** A slash command as a chat message, checked like one; without it the command and Enter are typed as they are. */
    onSendChatCommand: (String) -> Unit = { onSendCommand(it + "\r") },
    /** Sessions the servers list; those without a tab here are offered last, so no known query changes its first hit. */
    remoteSessions: List<RemoteSession> = emptyList(),
    onAttachRemote: ((RemoteSession) -> Unit)? = null,
): List<PaletteAction> {
    val actions = mutableListOf<PaletteAction>()

    // Claude slash commands
    slashCommands.forEach { cmd ->
        val label = if (cmd.description.isNotBlank()) "${cmd.command} — ${cmd.description}" else cmd.command
        actions.add(PaletteAction(
            id = "cmd_${cmd.command}",
            label = label,
            category = cmd.category,
            onExecute = { onSendChatCommand(cmd.command) }
        ))
    }

    // Mode switching
    if (!dialogOpen) actions.add(PaletteAction("mode_toggle", NEXT_MODE_LABEL, "Mode", "Shift+Tab") {
        onSendCommand("\u001B[Z")
    })

    // Model switching
    ClaudeModel.switchable.filter { it != ClaudeModel.DEFAULT }.forEach { model ->
        actions.add(PaletteAction("model_${model.name}", "Switch to ${model.displayName}", "Model") {
            onSwitchModel(model)
        })
    }

    // Effort — category "Effort" is what the Ctrl+Shift+E pre-filter matches.
    if (onSwitchEffort != null) {
        com.clauderemote.model.ClaudeEffort.entries.forEach { effort ->
            actions.add(PaletteAction("effort_${effort.name}", "Effort: ${effort.displayName}", "Effort") {
                onSwitchEffort(effort)
            })
        }
    }

    // Session actions
    tabs.forEach { tab ->
        if (tab.id != activeTabId) {
            actions.add(PaletteAction("switch_${tab.id}", "Switch to: ${tab.tabTitle}", "Sessions", searchText = "${tab.alias} ${tab.folder} ${tab.server.name}") {
                onTabSwitch(tab.id)
            })
        }
    }
    activeTabId?.let { id ->
        actions.add(PaletteAction("close_active", "Close current session", "Sessions") {
            onTabClose(id)
        })
        if (onReconnect != null) {
            actions.add(PaletteAction("reconnect", "Reconnect current session", "Sessions") {
                onReconnect(id)
            })
        }
    }
    actions.add(PaletteAction("new_session", "New session", "Sessions", AppShortcut.NEW_SESSION.keys) {
        onNewTab()
    })
    // The list with details (who closed it, title) and its own retry: a dialog of the app.
    actions.add(PaletteAction("restore_closed_list", "Obnovit zavřenou…", "Obnovit zavřenou") { onNavigate("recently-closed") })
    restoreClosed.forEachIndexed { i, (label, run) ->
        actions.add(PaletteAction("restore_closed_$i", "Obnovit: $label", "Obnovit zavřenou", if (i == 0) AppShortcut.REOPEN_CLOSED.keys else "") { run() })
    }

    // Terminal controls
    actions.add(PaletteAction("escape", "Send Escape", "Terminal", "Esc") { onSendEscape() })
    actions.add(PaletteAction("ctrl_c", "Send Ctrl+C", "Terminal") { onSendCommand("") })
    actions.add(PaletteAction("clear", "Clear terminal", "Terminal") { onSendCommand("c") })
    // Enter = the dialog's focused option, Escape = no (Claude 2.1.32x has no y/n keys; `n\r` approved)
    actions.add(PaletteAction("approve_yes", "Approve (Enter)", "Terminal") { onSendCommand("\r") })
    actions.add(PaletteAction("approve_no", "Reject (Esc)", "Terminal") { onSendEscape() })

    // Navigation
    actions.add(PaletteAction("nav_settings", "Open Settings", "Navigation") { onNavigate("settings") })
    actions.add(PaletteAction("nav_dashboard", "Open Usage Dashboard", "Navigation") { onNavigate("dashboard") })
    actions.add(PaletteAction("nav_account_usage", "Open Usage by Account", "Navigation") { onNavigate("account-usage") })
    actions.add(PaletteAction("nav_logs", "Open Logs", "Navigation") { onNavigate("logs") })
    actions.add(PaletteAction("nav_jarvis", "Jarvis", "Navigation", AppShortcut.JARVIS.keys) { onNavigate("jarvis") })
    actions.add(PaletteAction("nav_velin", "Open Velín", "Navigation", AppShortcut.VELIN.keys) { onNavigate("velin") })
    actions.add(PaletteAction("nav_launcher", "Back to Launcher", "Navigation") { onNavigate("launcher") })

    if (onAttachRemote != null) {
        val open = tabs.mapTo(HashSet()) { it.server.id to it.tmuxSessionName }
        remoteSessions.filter { (it.server.id to it.tmuxSession.name) !in open }.forEach { r ->
            val parsed = TmuxNameParser.parse(r.tmuxSession.name, r.server.name)
            val name = parsed.alias.ifBlank { parsed.folder.trimEnd('/').substringAfterLast('/').ifBlank { parsed.folder } }
            actions.add(PaletteAction(
                "attach_${r.server.id}_${r.tmuxSession.name}", "Attach: $name · ${r.server.name}", "Not open here",
                searchText = "${parsed.folder} ${r.tmuxSession.name}",
            ) { onAttachRemote(r) })
        }
    }

    return actions
}

internal fun filterPalette(actions: List<PaletteAction>, filter: String): List<PaletteAction> =
    if (filter.isBlank()) actions else actions.filter { TextMatch.matches(filter, it.label, it.category, it.searchText) }

/**
 * Fuzzy-searchable command palette overlay, styled with CRTheme.
 *
 * Rendered as an in-window Box overlay (not a system Dialog) to avoid
 * Compose Desktop / skiko window-layering issues where Dialog content
 * never renders on macOS. Over the raw terminal of the desktop, which would
 * cover the overlay, it is a [FloatingSheet] ([asWindow]).
 */
@Composable
fun CommandPaletteDialog(
    actions: List<PaletteAction>,
    onDismiss: () -> Unit,
    /**
     * Pre-typed query, so a shortcut can open the palette already narrowed
     * (Ctrl+Shift+M → "model"). It is ordinary text in the field: the user can
     * edit or clear it like anything they typed.
     */
    initialFilter: String = "",
    asWindow: Boolean = false,
) {
    if (!asWindow) {
        // Android's Back closes the palette, not the terminal under it.
        PlatformBackHandler(enabled = true) { onDismiss() }
        // An in-window overlay, over the desktop terminal (see TerminalOverlays).
        TerminalOverlays.Covering()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.6f))
                .pointerInput(Unit) { detectTapGestures(onTap = { onDismiss() }) },
            contentAlignment = Alignment.TopCenter
        ) {
            PalettePanel(
                actions, onRun = { it(); onDismiss() }, onDismiss, initialFilter,
                Modifier.padding(top = 64.dp, start = 20.dp, end = 20.dp).widthIn(min = 360.dp, max = 680.dp).heightIn(max = 520.dp),
            )
        }
        return
    }
    // An action may open another window: run it only once this one is gone. Disposed last, for it is remembered first.
    val chosen = remember { arrayOfNulls<() -> Unit>(1) }
    DisposableEffect(Unit) { onDispose { chosen[0]?.invoke() } }
    FloatingSheet(onDismiss = onDismiss, theme = CRThemeSnapshot.current(), maxWidth = 680.dp, widthFraction = 0.9f) { card ->
        // a fixed height: the window is packed once, and the list changes with the filter
        PalettePanel(actions, onRun = { chosen[0] = it; onDismiss() }, onDismiss, initialFilter, card.height(520.dp))
    }
}

/** The search field and the results; [onRun] gets the action the user picked. */
@Composable
private fun PalettePanel(
    actions: List<PaletteAction>,
    onRun: (() -> Unit) -> Unit,
    onDismiss: () -> Unit,
    initialFilter: String,
    modifier: Modifier,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics

    // Keyed on the filter: Ctrl+Shift+E pressed while the palette is already
    // open (narrowed to "model") must re-narrow it, not be silently ignored.
    var filter by remember(initialFilter) { mutableStateOf(initialFilter) }
    var selectedIndex by remember { mutableStateOf(0) }

    val filtered = remember(actions, filter) { filterPalette(actions, filter) }

    LaunchedEffect(filter) { selectedIndex = 0 }

    // Run the currently highlighted result (top match after typing). Shared by
    // the hardware Key.Enter path and the soft-keyboard IME action below.
    fun runSelected() {
        if (filtered.isNotEmpty() && selectedIndex in filtered.indices) {
            onRun(filtered[selectedIndex].onExecute)
        }
    }

        val panelShape = RoundedCornerShape(m.cardRadius * 2)
        Box(
            modifier = modifier
                .background(c.surface, panelShape)
                .border(1.dp, c.border, panelShape)
                .pointerInput(Unit) { detectTapGestures { /* swallow taps inside panel */ } }
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // ── Search row ────────────────────────────────────────────
                val filterFocus = remember { FocusRequester() }
                LaunchedEffect(Unit) { filterFocus.requestFocus() }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(c.surface)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = filter,
                        onValueChange = { filter = it },
                        placeholder = { Text("Search actions…", style = CRType.cardTitle, color = c.textDim) },
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(filterFocus)
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown) {
                                    when (event.key) {
                                        Key.DirectionDown -> {
                                            selectedIndex = (selectedIndex + 1).coerceAtMost(filtered.size - 1)
                                            true
                                        }
                                        Key.DirectionUp -> {
                                            selectedIndex = (selectedIndex - 1).coerceAtLeast(0)
                                            true
                                        }
                                        Key.Enter -> { runSelected(); true }
                                        Key.Escape -> { onDismiss(); true }
                                        else -> false
                                    }
                                } else false
                            },
                        singleLine = true,
                        // Soft keyboards deliver Enter as an IME action, not a
                        // Key.Enter event — wire "Go" to run the top result so
                        // type-then-Enter works on Android too.
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { runSelected() }),
                        textStyle = CRType.cardTitle,
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedBorderColor = c.border,
                            focusedBorderColor = c.accent,
                            cursorColor = c.accent,
                            unfocusedTextColor = c.text,
                            focusedTextColor = c.text,
                            unfocusedContainerColor = c.surface,
                            focusedContainerColor = c.surface,
                        )
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, "Close", tint = c.textDim)
                    }
                }

                HorizontalDivider(color = c.border)

                // ── Results ───────────────────────────────────────────────
                val listState = rememberLazyListState()
                LaunchedEffect(selectedIndex) {
                    if (selectedIndex in filtered.indices) {
                        listState.animateScrollToItem(selectedIndex)
                    }
                }

                val categoryStarts = remember(filtered) {
                    val starts = mutableSetOf<Int>()
                    var prev = ""
                    filtered.forEachIndexed { i, action ->
                        if (action.category != prev) { starts.add(i); prev = action.category }
                    }
                    starts
                }

                if (filtered.isEmpty()) {
                    Box(
                        Modifier.fillMaxWidth().padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("No results for \"$filter\"", style = CRType.bodyDim, color = c.textDim)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        state = listState,
                        contentPadding = PaddingValues(bottom = 8.dp),
                    ) {
                        itemsIndexed(filtered) { index, action ->
                            if (index in categoryStarts) {
                                Text(
                                    action.category.uppercase(),
                                    style = CRType.sectionH,
                                    color = c.textDim,
                                    modifier = Modifier
                                        .padding(horizontal = 16.dp)
                                        .padding(top = 12.dp, bottom = 4.dp)
                                )
                            }
                            val isSelected = index == selectedIndex
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        if (isSelected) c.tintAccent else Color.Transparent
                                    )
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                    ) {
                                        onRun(action.onExecute)
                                    }
                                    .padding(horizontal = 16.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    action.label,
                                    style = CRType.cardTitle,
                                    color = if (isSelected) c.accent else c.text,
                                    modifier = Modifier.weight(1f),
                                )
                                if (action.shortcutHint.isNotBlank()) {
                                    Spacer(Modifier.width(8.dp))
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(c.surface2)
                                            .border(1.dp, c.border, RoundedCornerShape(4.dp))
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            action.shortcutHint,
                                            style = CRType.keyboardKey,
                                            color = c.textDim,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
}
