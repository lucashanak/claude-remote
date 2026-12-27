package com.clauderemote.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Search
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.CommandFetcher
import com.clauderemote.session.SlashCommand
import com.clauderemote.session.status.RemoteSessionStatus
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.components.ServerGlyph
import com.clauderemote.ui.components.StatusIndicator
import com.clauderemote.ui.components.color
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.ui.theme.LocalCRTerminalView
import kotlinx.coroutines.launch




@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun SessionSidePanel(
    allSessions: Map<String, List<SessionItem>>,
    activeTabId: String?,
    sessionActivities: Map<String, com.clauderemote.model.SessionActivity> = emptyMap(),
    onTabSwitch: (String) -> Unit,
    onTabClose: (String) -> Unit,
    onNewTab: () -> Unit,
    onMenuOpen: () -> Unit,
    onAttachRemote: ((com.clauderemote.model.RemoteSession) -> Unit)?,
    onRenameSession: ((sessionId: String, newAlias: String) -> Unit)? = null,
    onSessionLongPress: ((String) -> Unit)? = null,
    collapsedGroups: Set<String> = emptySet(),
    onToggleGroup: ((String) -> Unit)? = null,
    /**
     * tmux `#{session_activity}` per (server id, tmux session name), for ordering rows by
     * what was last used. Supplied by the caller because an ATTACHED session's
     * stamp lives in the remote listing, which this panel doesn't see once the
     * two lists have been merged into [allSessions].
     */
    tmuxActivity: Map<Pair<String, String>, Long> = emptyMap(),
    /**
     * Mode new sessions get; rows in it show no pill. Same reasoning as the
     * drawer's parameter — with YOLO as the default the pill was on every row,
     * so it marked nothing and only crowded the one row that differs.
     */
    defaultMode: ClaudeMode = ClaudeMode.YOLO,
    /** Account chip per slug; empty hides it (single account). */
    accountTags: Map<String, AccountTag> = emptyMap(),
    /** Sessions answering with Fable get a small badge. */
    fableSessionIds: Set<String> = emptySet(),
    /** Priority sessions (★) per server: serverId → tmux names; hoisted into "Prioritní" under each server. */
    priorities: Map<String, Set<String>> = emptyMap(),
    /** Mark / unmark a remote row by its ★/☆ (a tab's mark is in its context menu); null = ★ only as an indicator. */
    onTogglePriority: ((serverId: String, tmuxName: String) -> Unit)? = null,
    /** Under the "New session" button: "Nedávno zavřené" (§3.9). */
    footer: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val dense = m.sessionCardOneLine
    var renamingItem by remember { mutableStateOf<SessionItem?>(null) }

    renamingItem?.tab?.let { tab ->
        RenameSessionDialog(
            initialAlias = tab.alias.ifBlank { tab.displayLabel }, // not the row's label: it ends with " ⚡"
            onConfirm = { alias -> renamingItem = null; onRenameSession?.invoke(tab.id, alias) },
            onDismiss = { renamingItem = null },
        )
    }

    // Re-group flat items by server id/name
    val allFlat: List<SessionItem> = remember(allSessions) { allSessions.values.flatten() }
    val byServer: Map<String, List<SessionItem>> = remember(allFlat) {
        allFlat.groupBy { item ->
            item.tab?.server?.id ?: item.remote?.server?.id ?: "unknown"
        }
    }

    val panelBrush = if (CRTheme.variant == com.clauderemote.ui.theme.CRVariant.Glass) {
        androidx.compose.ui.graphics.Brush.verticalGradient(
            listOf(
                c.surface.copy(alpha = 0.92f),
                c.bg.copy(alpha = 0.92f),
            ),
        )
    } else {
        androidx.compose.ui.graphics.SolidColor(c.bg)
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(panelBrush)
    ) {
        // ── Panel header ────────────────────────────────────────────────────
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onMenuOpen, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Menu, "Menu", tint = c.textDim, modifier = Modifier.size(18.dp))
            }
            Text(
                "Sessions",
                style = if (isMobile) CRType.cardTitle else CRType.cardTitle.copy(fontSize = 16.sp),
                color = c.text,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onNewTab, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Add, "New", tint = c.accent, modifier = Modifier.size(18.dp))
            }
        }
        HorizontalDivider(color = c.border, thickness = 1.dp)

        // ── Filter ──────────────────────────────────────────────────────────
        // A fleet this size is faster to type at than to scroll: "cita" beats
        // hunting through fifty rows. Kept above the list so it is the first
        // thing under the title.
        var query by rememberSaveable { mutableStateOf("") }
        var openFirst: () -> Boolean = { false }
        SidePanelFilter(query = query, onQueryChange = { query = it }, onEnter = { openFirst() })


        // ── Session list ────────────────────────────────────────────────────
        fun buildRows(serverItems: List<SessionItem>): List<SessionGrouping.Row> {
            val server = serverItems.first().tab?.server ?: serverItems.first().remote?.server
            val entries = serverItems.map { item ->
                val tab = item.tab
                val remote = item.remote
                val parsed = if (tab == null && remote != null) {
                    com.clauderemote.model.TmuxNameParser.parse(remote.tmuxSession.name, remote.server.name)
                } else null
                // item.folder, not tab.folder: SessionItem has already stripped
                // the -yolo suffix and mapped a blank cwd to "~", and it is what
                // the row itself displays — deriving the group from a different
                // string put a yolo worktree in a group whose rows named a
                // folder it never shows.
                val leaf = item.folder.trimEnd('/').substringAfterLast('/').ifBlank { item.folder }
                SessionGrouping.Entry(
                    id = item.id,
                    serverId = server?.id ?: "unknown",
                    folderKey = leaf.lowercase(),
                    folderLabel = leaf,
                    alias = tab?.alias ?: parsed?.alias.orEmpty(),
                    // The one haystack, used for both the filter and the empty
                    // state. Matches what the drawer's filter always matched.
                    searchText = listOfNotNull(
                        tab?.alias ?: parsed?.alias,
                        tab?.folder ?: item.folder,
                        server?.name,
                        tab?.mode?.name,
                        remote?.tmuxSession?.name,
                    ).joinToString(" ").lowercase(),
                    // Same definition the launcher uses: only an approval prompt
                    // is genuinely waiting on the user. Hoisting every "Ready"
                    // session would hoist most of the fleet.
                    needsAttention = tab != null &&
                        sessionActivities[tab.id] == com.clauderemote.model.SessionActivity.APPROVAL_NEEDED,
                    isActive = tab?.id == activeTabId,
                    // tmux's own last-activity stamp. For an attached tab it
                    // comes from the remote listing (see tmuxActivity), since
                    // the tab itself only knows when the APP connected — the
                    // same instant for everything after a restore-on-boot.
                    activityAt = remote?.tmuxSession?.lastActivity
                        ?: tab?.let { tmuxActivity[it.server.id to it.tmuxSessionName] }
                        ?: 0L,
                    priority = (tab?.tmuxSessionName ?: remote?.tmuxSession?.name)
                        ?.let { name -> server?.id?.let { name in priorities[it].orEmpty() } } == true,
                )
            }
            return SessionGrouping.build(entries, collapsedGroups, query, sortByRecency = true)
        }

        val sortedServers = byServer.entries.sortedBy { (_, items) ->
            (items.first().tab?.server?.name ?: items.first().remote?.server?.name ?: "").lowercase()
        }
        // Rows are built BEFORE the list so the empty state can be derived from
        // the very rows that will render. Re-deriving "did anything match" from
        // a second, hand-written haystack is how a matching row and a "no
        // matches" message ended up on screen together: that copy omitted a
        // remote pane's parsed alias, so a query for a multi-word alias like
        // "db prod" matched the row and missed the gate.
        val rowsByServer = sortedServers.map { (_, serverItems) -> serverItems to buildRows(serverItems) }
        val nothingMatched = rowsByServer.all { (_, rows) -> rows.isEmpty() }
        openFirst = {
            val first = rowsByServer.firstNotNullOfOrNull { (items, rows) ->
                rows.firstNotNullOfOrNull { row -> (row as? SessionGrouping.Row.Item)?.let { r -> items.firstOrNull { it.id == r.entry.id } } }
            }
            when {
                first?.tab != null -> { onTabSwitch(first.tab.id); true }
                first?.remote != null && onAttachRemote != null -> { onAttachRemote(first.remote); true }
                else -> false
            }
        }

        LazyColumn(modifier = Modifier.fillMaxSize()) {
            rowsByServer.forEach { (serverItems, rows) ->
                val server = serverItems.first().tab?.server ?: serverItems.first().remote?.server
                val byId = serverItems.associateBy { it.id }
                val serverId = server?.id ?: "unknown"
                if (server != null && query.isBlank()) {
                    stickyHeader(key = "server_${server.id}") {
                        SidePanelGroupLabel(serverName = server.name, count = serverItems.size)
                    }
                }
                rows.forEach { row ->
                    when (row) {
                        // Every section header sticks, so whatever is pinned at
                        // the top always names the section you are actually in.
                        is SessionGrouping.Row.AttentionHeader -> stickyHeader(key = "attention_$serverId") {
                            SidePanelSectionHeader("Needs attention · ${row.count}", accent = true)
                        }
                        is SessionGrouping.Row.PriorityHeader -> stickyHeader(key = "priority_$serverId") {
                            SidePanelSectionHeader("Prioritní · ${row.count}", color = c.working)
                        }
                        is SessionGrouping.Row.OtherHeader -> stickyHeader(key = "other_$serverId") {
                            SidePanelSectionHeader("Other · ${row.count}")
                        }
                        is SessionGrouping.Row.FolderHeader -> stickyHeader(key = "folder_${row.key}") {
                            SidePanelFolderHeader(
                                row = row,
                                onToggle = { onToggleGroup?.invoke(row.key) },
                            )
                        }
                        // Server-scoped key. A remote pane's SessionItem id is
                        // the bare tmux name, so two servers holding a session
                        // with the same name produced a duplicate LazyColumn
                        // key — which is a hard crash, not a glitch. (The
                        // drawer already prefixes; this side was missed.)
                        is SessionGrouping.Row.Item -> item(key = "${serverId}_${row.entry.id}") {
                            val item = byId[row.entry.id]
                            if (item != null) {
                                SidePanelSessionRow(
                                    item = item,
                                    isActive = item.tab?.id == activeTabId,
                                    activity = sessionActivities[item.id],
                                    dense = dense,
                                    // Under a folder header the folder is
                                    // already on screen, so the row shows the
                                    // alias alone and finally has the width for
                                    // it — "backendV2 · analyza_b…" was the
                                    // folder eating the name.
                                    aliasOnly = row.inGroup,
                                    defaultMode = defaultMode,
                                    // Only attached sessions know their account;
                                    // a bare tmux listing doesn't carry it.
                                    accountTag = item.tab?.let { accountTags[it.accountKey] },
                                    fable = item.tab?.id in fableSessionIds,
                                    priority = row.entry.priority,
                                    // a tab's mark is in its context menu; a remote row has none, so its ★ is the toggle
                                    onTogglePriority = if (item.tab == null && item.remote != null) {
                                        onTogglePriority?.let { t -> { t(serverId, item.remote.tmuxSession.name) } }
                                    } else null,
                                    onTabSwitch = onTabSwitch,
                                    onTabClose = onTabClose,
                                    onAttachRemote = onAttachRemote,
                                    onRename = if (onRenameSession != null) {
                                        { renamingItem = item }
                                    } else null,
                                    // Passed through unconditionally (still requires a tab):
                                    // SidePanelSessionRow itself decides mobile long-press
                                    // vs desktop right-click.
                                    onLongPress = if (item.tab != null) {
                                        onSessionLongPress?.let { lp -> { lp(item.tab.id) } }
                                    } else null,
                                )
                            }
                        }
                    }
                }
            }

            // A filter that matches nothing must say so. Without this the
            // panel renders its header, the filter box and the footer with a
            // void between them, which reads as "my sessions are gone".
            if (query.isNotBlank() && nothingMatched) {
                item(key = "empty") {
                    Text(
                        "No sessions match \"$query\"",
                        style = CRType.bodyDim,
                        color = c.textDim,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 16.dp),
                    )
                }
            }

            // Footer: new session button
            item(key = "footer") {
                HorizontalDivider(color = c.border, thickness = 1.dp)
                val shape = RoundedCornerShape(8.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                        .clip(shape)
                        .border(1.dp, c.border, shape)
                        .clickable(onClick = onNewTab)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(Icons.Default.Add, null, tint = c.accent, modifier = Modifier.size(14.dp))
                    Text("New session", style = CRType.bodyDim, color = c.accent)
                }
            }
            if (footer != null) item(key = "footer_closed") { footer() }
        }
    }
}

// ── Filter, section + folder headers ─────────────────────────────────────────

@Composable
private fun SidePanelFilter(
    query: String,
    onQueryChange: (String) -> Unit,
    /** Opens the first match; false = there is none. */
    onEnter: () -> Boolean,
) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .clip(shape)
            .border(1.dp, c.border, shape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Default.Search, null, tint = c.textDim, modifier = Modifier.size(14.dp))
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            textStyle = CRType.bodyDim.copy(color = c.text),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(c.accent),
            modifier = Modifier.weight(1f).onPreviewKeyEvent { e ->
                when {
                    e.type != KeyEventType.KeyDown || query.isEmpty() -> false
                    query.isNotBlank() && (e.key == Key.Enter || e.key == Key.NumPadEnter) -> {
                        if (onEnter()) onQueryChange("")
                        true
                    }
                    e.key == Key.Escape -> { onQueryChange(""); true }
                    else -> false
                }
            },
            decorationBox = { inner ->
                if (query.isEmpty()) Text("Filter", style = CRType.bodyDim, color = c.textDim)
                inner()
            },
        )
        if (query.isNotEmpty()) {
            Icon(
                Icons.Default.Close,
                "Clear filter",
                tint = c.textDim,
                modifier = Modifier.size(14.dp).clickable { onQueryChange("") },
            )
        }
    }
}

@Composable
private fun SidePanelSectionHeader(title: String, accent: Boolean = false, color: Color? = null) {
    val c = CRTheme.colors
    Text(
        title,
        style = if (isMobile) CRType.sectionH else CRType.sectionH.copy(fontSize = 13.sp),
        color = color ?: if (accent) c.accent else c.textDim,
        modifier = Modifier
            .fillMaxWidth()
            .background(c.bg)
            .padding(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 4.dp),
    )
}

/**
 * Sticky so you always know which folder you are inside while scrolling a long
 * fleet. Opaque background on purpose — a sticky header that lets rows show
 * through underneath is unreadable.
 */
@Composable
private fun SidePanelFolderHeader(
    row: SessionGrouping.Row.FolderHeader,
    onToggle: () -> Unit,
) {
    val c = CRTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.bg)
            .clickable(onClick = onToggle)
            .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            if (row.collapsed) Icons.Default.KeyboardArrowRight else Icons.Default.KeyboardArrowDown,
            if (row.collapsed) "Expand ${row.label}" else "Collapse ${row.label}",
            tint = c.textDim,
            modifier = Modifier.size(14.dp),
        )
        Text(
            row.label,
            style = if (isMobile) CRType.sectionH else CRType.sectionH.copy(fontSize = 13.sp),
            color = c.textDim,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        // The count includes any session hoisted into "Needs attention", so a
        // collapsed folder never under-reports what is inside it.
        Pill(
            text = if (row.hoisted > 0) "${row.total} · ${row.hoisted}!" else "${row.total}",
            background = c.surface2,
            foreground = c.textDim,
        )
    }
}

// ── Group label (mirrors DrawerGroupLabel) ────────────────────────────────────

@Composable
private fun SidePanelGroupLabel(serverName: String, count: Int) {
    val c = CRTheme.colors
    Row(
        modifier = Modifier
            // Opaque: this is a stickyHeader, and rows sliding under a
            // transparent one are unreadable.
            .fillMaxWidth()
            .background(c.bg)
            .padding(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ServerGlyph(name = serverName, modifier = Modifier.size(14.dp))
        Text(
            serverName,
            style = if (isMobile) CRType.sectionH else CRType.sectionH.copy(fontSize = 13.sp),
            color = c.textDim,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        Pill(
            text = "$count",
            background = c.surface2,
            foreground = c.textDim,
        )
    }
}

// ── Per-session row ───────────────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SidePanelSessionRow(
    item: SessionItem,
    isActive: Boolean,
    activity: com.clauderemote.model.SessionActivity?,
    dense: Boolean,
    /** Under a folder header the folder is redundant — show the alias alone. */
    aliasOnly: Boolean = false,
    defaultMode: ClaudeMode = ClaudeMode.YOLO,
    accountTag: AccountTag? = null,
    fable: Boolean = false,
    priority: Boolean = false,
    /** The ★/☆ toggles the mark (remote rows); null = a ★ only on a marked row. */
    onTogglePriority: (() -> Unit)? = null,
    onTabSwitch: (String) -> Unit,
    onTabClose: (String) -> Unit,
    onAttachRemote: ((com.clauderemote.model.RemoteSession) -> Unit)?,
    onRename: (() -> Unit)?,
    onLongPress: (() -> Unit)? = null,
) {
    val c = CRTheme.colors
    val crStatus = activity.sidePanelToCRStatus(item.isConnected)
    val mode = item.tab?.mode

    // Folder basename · alias label — or just the alias when a folder header
    // is already showing the folder. Repeating it was what pushed the alias
    // out of the row ("backendV2 · analyza_b…"); the alias is the half the
    // user actually reads.
    val folderBase = item.folder.trimEnd('/').substringAfterLast('/').ifBlank { item.folder }
    val alias = item.tab?.alias?.ifBlank { null }
    val rowLabel = when {
        // Only when there IS an alias: a session without one has nothing else
        // to show, and dropping the folder would leave the row blank.
        aliasOnly && alias != null -> alias
        // A session with no alias IS the folder, so it keeps the folder name
        // rather than rendering an empty row.
        aliasOnly -> folderBase
        alias != null -> "$folderBase · $alias"
        else -> folderBase
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (isActive) c.tintAccent else Color.Transparent)
            .combinedClickable(
                onClick = {
                    if (item.isConnected && item.tab != null) onTabSwitch(item.tab.id)
                    else if (item.remote != null) onAttachRemote?.invoke(item.remote)
                },
                // Long-press-to-open-menu is a mobile gesture only; desktop
                // opens the same menu via right-click (secondaryClick below).
                onLongClick = if (isMobile) onLongPress else null,
            )
            .secondaryClick(enabled = onLongPress != null) { onLongPress?.invoke() }
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 3 dp accent bar for active row
        Box(
            Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(if (isActive) c.accent else Color.Transparent),
        )

        if (dense) {
            // ── Dense: single line ──────────────────────────────────────────
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusIndicator(
                    status = crStatus,
                    modifier = Modifier.size(8.dp),
                    viz = com.clauderemote.ui.theme.CRStatusViz.Dot,
                )
                Text(
                    rowLabel,
                    style = if (isMobile) CRType.bodyDim else CRType.bodyDim.copy(fontSize = 14.sp),
                    color = if (isActive) c.text else c.textDim,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                PriorityStar(priority, onTogglePriority)
                if (!isActive) DraftBadge(item.tab?.id, small = true)
                if (fable) FableBadge()
                if (accountTag != null) AccountTagChip(accountTag)
                if (isActive && item.isConnected) {
                    IconButton(
                        onClick = { item.tab?.let { onTabClose(it.id) } },
                        modifier = Modifier.size(20.dp),
                    ) { Icon(Icons.Default.Close, "Close", tint = c.textDim, modifier = Modifier.size(12.dp)) }
                }
            }
        } else {
            // ── Regular / Compact: two-line with ServerGlyph ────────────────
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 8.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // ServerGlyph block
                val serverName = item.tab?.server?.name ?: item.remote?.server?.name ?: "?"
                ServerGlyph(name = serverName, modifier = Modifier.size(28.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        rowLabel,
                        style = if (isMobile) CRType.cardTitle else CRType.cardTitle.copy(fontSize = 16.sp),
                        color = if (isActive) c.text else c.textDim,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        StatusIndicator(
                            status = crStatus,
                            modifier = Modifier.size(8.dp),
                            viz = com.clauderemote.ui.theme.CRStatusViz.Dot,
                        )
                        PriorityStar(priority, onTogglePriority)
                        if (mode != null && mode != defaultMode) {
                            SidePanelModePill(mode = mode)
                        }
                        if (!isActive) DraftBadge(item.tab?.id)
                        if (fable) FableBadge()
                        if (accountTag != null) AccountTagChip(accountTag)
                    }
                }

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (isActive && onRename != null && item.isConnected) {
                        IconButton(
                            onClick = onRename,
                            modifier = Modifier.size(18.dp),
                        ) { Text("✎", style = CRType.monoTiny, color = c.textDim) }
                    }
                    if (isActive && item.isConnected) {
                        IconButton(
                            onClick = { item.tab?.let { onTabClose(it.id) } },
                            modifier = Modifier.size(18.dp),
                        ) { Icon(Icons.Default.Close, "Close", tint = c.textDim, modifier = Modifier.size(12.dp)) }
                    }
                }
            }
        }
    }
}

// ── Mode pill for side panel ──────────────────────────────────────────────────

@Composable
private fun SidePanelModePill(mode: ClaudeMode) {
    val c = CRTheme.colors
    val (bg, fg, label) = when (mode) {
        ClaudeMode.YOLO        -> Triple(c.tintRed,    c.modeYolo,   "YOLO")
        ClaudeMode.AUTO        -> Triple(c.tintAccent, c.modeAuto,   "AUTO")
        ClaudeMode.PLAN        -> Triple(c.tintPurple, c.modePlan,   "PLAN")
        ClaudeMode.AUTO_ACCEPT -> Triple(c.tintGreen,  c.modeAuto,   "EDIT")
        ClaudeMode.NORMAL      -> Triple(c.surface2,   c.modeNormal, "NORM")
    }
    Pill(text = label, background = bg, foreground = fg)
}

// ── SessionActivity → CRStatus for side panel ────────────────────────────────

private fun com.clauderemote.model.SessionActivity?.sidePanelToCRStatus(isConnected: Boolean): CRStatus {
    if (!isConnected) return CRStatus.Disconnected
    return when (this) {
        com.clauderemote.model.SessionActivity.WORKING           -> CRStatus.Working
        com.clauderemote.model.SessionActivity.WAITING_FOR_INPUT -> CRStatus.Ready
        com.clauderemote.model.SessionActivity.APPROVAL_NEEDED   -> CRStatus.Approval
        com.clauderemote.model.SessionActivity.IDLE              -> CRStatus.Idle
        com.clauderemote.model.SessionActivity.DISCONNECTED      -> CRStatus.Disconnected
        null                                                     -> CRStatus.Idle
    }
}

// ---------------------------------------------------------------------------
// PROMPT INPUT BAR (logic preserved, chrome restyled)
// ---------------------------------------------------------------------------

