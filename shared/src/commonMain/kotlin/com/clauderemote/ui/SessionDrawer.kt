package com.clauderemote.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtMost
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SshServer
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.components.ServerGlyph
import com.clauderemote.ui.components.StatusIndicator
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.clauderemote.ui.components.label
import com.clauderemote.ui.theme.CRStatusViz
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

/**
 * Vertical session drawer — groups sessions by server, slide-in from left.
 *
 * Not wired into navigation yet; callers control [open]/[onClose].
 */
/** Stable list key for a remote pane — its tmux name is unique per server. */
private fun rowId(serverId: String, r: RemoteSession): String =
    "remote_${serverId}_" + r.tmuxSession.name

/**
 * Status filter above the list. Deliberately three states, not a chip per
 * activity: with 44 sessions the question is almost always "what is waiting on
 * me" or "what is still running", and every extra chip costs a row of the list
 * it is meant to make findable.
 */
private enum class DrawerStatusFilter(val label: String) {
    All("Vše"),
    NeedsYou("Čeká"),
    Running("Běží");

    fun accepts(activity: SessionActivity?): Boolean = when (this) {
        All -> true
        NeedsYou -> activity == SessionActivity.APPROVAL_NEEDED
        Running -> activity == SessionActivity.WORKING
    }

    /**
     * Un-attached tmux sessions have no activity of their own — the app isn't
     * reading their screen — so they can only ever answer "unknown". Showing
     * them under a status filter would be a guess presented as a fact.
     */
    val acceptsRemote: Boolean get() = this == All
}

/** One server's worth of prepared rows, built before the list so the key order is known. */
private data class DrawerSection(
    val server: SshServer,
    val entryCount: Int,
    val rows: List<SessionGrouping.Row>,
    val activeById: Map<String, ClaudeSession>,
    val remoteById: Map<String, RemoteSession>,
)

/**
 * The LazyColumn key for a row. Single source of truth: the restore looks an
 * anchor up in a list built from this, and the list DSL keys items with it — if
 * the two ever disagreed, restoring would land on the wrong row.
 */
private fun rowKeyOf(serverId: String, row: SessionGrouping.Row): String = when (row) {
    is SessionGrouping.Row.AttentionHeader -> "attention_$serverId"
    is SessionGrouping.Row.PriorityHeader -> "priority_$serverId"
    is SessionGrouping.Row.OtherHeader -> "other_$serverId"
    is SessionGrouping.Row.FolderHeader -> "folder_${row.key}"
    is SessionGrouping.Row.Item -> row.entry.id
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SessionDrawer(
    open: Boolean,
    sessions: List<ClaudeSession>,
    activities: Map<String, SessionActivity> = emptyMap(),
    activeId: String = "",
    remoteSessions: List<RemoteSession> = emptyList(),
    onPick: (id: String) -> Unit = {},
    onAttachRemote: ((RemoteSession) -> Unit)? = null,
    onNew: () -> Unit = {},
    onClose: () -> Unit = {},
    onLongPressSession: ((id: String) -> Unit)? = null,
    onLogin: (() -> Unit)? = null,
    // Owned by TerminalScreen so the drawer and the side panel cannot hold two
    // private copies that overwrite each other. Persisted there.
    collapsedGroups: Set<String> = emptySet(),
    onToggleGroup: ((String) -> Unit)? = null,
    /** Replaces the whole collapsed set at once — the collapse/expand-all button. */
    onSetCollapsedGroups: ((Set<String>) -> Unit)? = null,
    /**
     * Hoisted so the scroll position survives closing the drawer. Held inside,
     * it died with the composition every time the drawer slid shut and every
     * reopen started at the top of 44 sessions.
     */
    listState: LazyListState = rememberLazyListState(),
    /**
     * Row key to scroll to on the FIRST open of an app run — [listState] covers
     * every later open on its own. Ignored once the user has scrolled, and
     * silently dropped when the row no longer exists.
     */
    restoreAnchor: String? = null,
    /** Reports the top visible row key when the drawer closes, for [restoreAnchor]. */
    onAnchorChange: ((String) -> Unit)? = null,
    /**
     * The mode new sessions get. Rows matching it show NO mode pill: with YOLO
     * as the default every row carried an identical red "YOLO" tag, which is
     * 44 pills of pure noise hiding the handful that differ.
     */
    defaultMode: ClaudeMode = ClaudeMode.YOLO,
    /** Account chip per slug; empty hides it (single account). */
    accountTags: Map<String, AccountTag> = emptyMap(),
    /** Sessions answering with Fable get a small badge. */
    fableSessionIds: Set<String> = emptySet(),
    /** Priority sessions (★) per server: serverId → tmux names. Hoisted into "Prioritní" under each server. */
    priorities: Map<String, Set<String>> = emptyMap(),
    /**
     * Mark or unmark a REMOTE row (a session with no tab here has no context menu): its ★/☆ is tappable. A tab's
     * mark is toggled from its context menu ([onLongPressSession]); null leaves every ★ a plain indicator.
     */
    onTogglePriority: ((serverId: String, tmuxName: String) -> Unit)? = null,
    /** Reads the servers' session lists again (attaches nothing); null hides the button. */
    onRefresh: (() -> Unit)? = null,
    refreshing: Boolean = false,
) {
    if (!open && sessions.isEmpty() && remoteSessions.isEmpty()) return  // skip composition when not needed

    // Android's Back closes the drawer, not the terminal under it.
    PlatformBackHandler(enabled = open) { onClose() }

    val c = CRTheme.colors
    var query by remember { mutableStateOf("") }
    // Status filter. Kept across opens on purpose (unlike the text query): it
    // is a working mode — "show me only what's waiting on me" — not a one-off
    // lookup, and re-picking it on every open would defeat the point.
    var statusFilter by remember { mutableStateOf(DrawerStatusFilter.All) }

    // Reset filter when drawer closes
    LaunchedEffect(open) { if (!open) query = "" }

    Box(Modifier.fillMaxSize()) {
        // Backdrop
        AnimatedVisibility(
            visible = open,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(200)),
        ) {
            // Open or still fading out: over the desktop terminal (see TerminalOverlays).
            TerminalOverlays.Covering()
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.65f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClose,
                    ),
            )
        }

        // Drawer panel
        AnimatedVisibility(
            visible = open,
            enter = slideInHorizontally(tween(250)) { -it } + fadeIn(tween(200)),
            exit  = slideOutHorizontally(tween(250)) { -it } + fadeOut(tween(200)),
        ) {
            // The panel's exit outlasts the backdrop's: it counts for itself.
            TerminalOverlays.Covering()
            BoxWithConstraints {
                val drawerWidth: Dp = (maxWidth * 0.86f).coerceAtMost(320.dp)

                val drawerBrush = if (CRTheme.variant == com.clauderemote.ui.theme.CRVariant.Glass) {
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
                    Modifier
                        .width(drawerWidth)
                        .fillMaxHeight()
                        .background(drawerBrush)
                        .border(1.dp, c.border, RoundedCornerShape(0.dp)),
                ) {
                    // Every folder that could be collapsed, from the UNFILTERED
                    // lists: "collapse all" means all of them, not just the ones
                    // the current query happens to show.
                    val allGroupKeys = remember(sessions, remoteSessions) {
                        buildSet {
                            sessions.forEach { s ->
                                val leaf = s.folder.trimEnd('/').substringAfterLast('/').ifBlank { s.folder }
                                add(SessionGrouping.groupKey(s.server.id, leaf.lowercase()))
                            }
                            remoteSessions.forEach { r ->
                                val parsed = TmuxNameParser.parse(r.tmuxSession.name, r.server.name)
                                val leaf = parsed.folder.trimEnd('/').substringAfterLast('/')
                                    .ifBlank { parsed.folder }
                                add(SessionGrouping.groupKey(r.server.id, leaf.lowercase()))
                            }
                        }
                    }
                    val allCollapsed = allGroupKeys.isNotEmpty() && collapsedGroups.containsAll(allGroupKeys)
                    val statusCounts = remember(sessions, activities) {
                        DrawerStatusFilter.entries.associateWith { f ->
                            if (f == DrawerStatusFilter.All) sessions.size
                            else sessions.count { f.accepts(activities[it.id]) }
                        }
                    }

                    DrawerHeader(
                        count = sessions.size,
                        onClose = onClose,
                        allCollapsed = allCollapsed,
                        onToggleAll = onSetCollapsedGroups?.let { set ->
                            { set(if (allCollapsed) emptySet() else allGroupKeys) }
                        },
                    )
                    HorizontalDivider(color = c.border, thickness = 1.dp)
                    DrawerSearch(query = query, onQuery = { query = it })
                    DrawerStatusChips(
                        selected = statusFilter,
                        counts = statusCounts,
                        onSelect = { statusFilter = it },
                    )
                    HorizontalDivider(color = c.border, thickness = 1.dp)

                    val filteredActive = filterSessions(sessions, query)
                        .filter { statusFilter.accepts(activities[it.id]) }
                    val attachedTmuxByServer: Map<String, Set<String>> =
                        sessions.groupBy { it.server.id }
                            .mapValues { (_, list) -> list.map { it.tmuxSessionName }.toSet() }
                    val filteredRemote = if (!statusFilter.acceptsRemote) emptyList() else filterRemote(
                        remoteSessions.filter { rs ->
                            rs.tmuxSession.name !in (attachedTmuxByServer[rs.server.id] ?: emptySet())
                        },
                        query
                    )
                    // Last activity for the ATTACHED sessions too: the app only
                    // knows when it connected to them (identical for every
                    // session after a restore-on-boot), while the tmux listing
                    // carries the real thing for all of them, attached or not.
                    val activityByTmuxName = remember(remoteSessions) {
                        remoteSessions.associate { it.tmuxSession.name to it.tmuxSession.lastActivity }
                    }

                    val activeByServer = filteredActive.groupBy { it.server.id }
                    val remoteByServer = filteredRemote.groupBy { it.server.id }
                    val serverIds = (activeByServer.keys + remoteByServer.keys).toList()
                    val serverById: Map<String, SshServer> = (
                        filteredActive.map { it.server } + filteredRemote.map { it.server }
                    ).associateBy { it.id }
                    val sortedServerIds = serverIds.sortedBy {
                        serverById[it]?.name?.lowercase() ?: it
                    }
                    val totalItems = filteredActive.size + filteredRemote.size

                    // Sections are built OUTSIDE the LazyColumn so the ordered
                    // key list is known up front — the anchor restore needs to
                    // turn a key back into an index, and the list DSL can't be
                    // asked after the fact.
                    val sections = sortedServerIds.mapNotNull { sid ->
                        val server = serverById[sid] ?: return@mapNotNull null
                        // Grouping, ordering and the "needs attention" hoist all
                        // live in SessionGrouping — the same rules the side panel
                        // uses, so the two lists cannot drift apart again.
                        val activeList = activeByServer[sid] ?: emptyList()
                        val remoteList = remoteByServer[sid] ?: emptyList()
                        val entries = buildList {
                            activeList.forEach { s ->
                                val leaf = s.folder.trimEnd('/').substringAfterLast('/').ifBlank { s.folder }
                                add(SessionGrouping.Entry(
                                    id = s.id,
                                    serverId = server.id,
                                    folderKey = leaf.lowercase(),
                                    folderLabel = leaf,
                                    alias = s.alias,
                                    searchText = listOf(
                                        s.alias, s.folder, server.name,
                                        s.mode.name, s.tmuxSessionName,
                                    ).joinToString(" ").lowercase(),
                                    // Same definition the launcher uses: only an
                                    // approval prompt is really waiting on the user.
                                    needsAttention = activities[s.id] == SessionActivity.APPROVAL_NEEDED,
                                    isActive = s.id == activeId,
                                    activityAt = activityByTmuxName[s.tmuxSessionName] ?: 0L,
                                    priority = s.tmuxSessionName in priorities[server.id].orEmpty(),
                                ))
                            }
                            remoteList.forEach { r ->
                                val parsed = TmuxNameParser.parse(r.tmuxSession.name, server.name)
                                val leaf = parsed.folder.trimEnd('/').substringAfterLast('/')
                                    .ifBlank { parsed.folder }
                                add(SessionGrouping.Entry(
                                    id = rowId(server.id, r),
                                    serverId = server.id,
                                    folderKey = leaf.lowercase(),
                                    folderLabel = leaf,
                                    alias = parsed.alias,
                                    searchText = listOf(
                                        parsed.alias, parsed.folder,
                                        server.name, r.tmuxSession.name,
                                    ).joinToString(" ").lowercase(),
                                    needsAttention = false,
                                    isActive = false,
                                    activityAt = r.tmuxSession.lastActivity,
                                    priority = r.tmuxSession.name in priorities[server.id].orEmpty(),
                                ))
                            }
                        }
                        // The entries are already filtered by
                        // filterSessions/filterRemote above, which match more
                        // fields than this model would — so it only gets told to
                        // go flat, never to filter again.
                        DrawerSection(
                            server = server,
                            entryCount = entries.size,
                            rows = SessionGrouping.build(
                                entries, collapsedGroups,
                                // a filter too: a folded folder must not hide what it found
                                flat = query.isNotBlank() || statusFilter != DrawerStatusFilter.All,
                                sortByRecency = true,
                            ),
                            activeById = activeList.associateBy { it.id },
                            remoteById = remoteList.associateBy { rowId(server.id, it) },
                        )
                    }

                    val showServerHeaders = query.isBlank()
                    val rowKeys = remember(sections, showServerHeaders) {
                        buildList {
                            sections.forEach { section ->
                                if (showServerHeaders) add("group_${section.server.id}")
                                section.rows.forEach { row -> add(rowKeyOf(section.server.id, row)) }
                            }
                        }
                    }

                    // Restore once per app run: [listState] already carries the
                    // position across open/close, so this only has to cover the
                    // cold start. Guarded on being at the very top so it can
                    // never yank a list the user has already scrolled.
                    var anchorRestored by remember { mutableStateOf(false) }
                    LaunchedEffect(open, rowKeys) {
                        if (!open || anchorRestored || rowKeys.isEmpty()) return@LaunchedEffect
                        anchorRestored = true
                        val key = restoreAnchor?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
                        if (listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0) {
                            return@LaunchedEffect
                        }
                        val index = rowKeys.indexOf(key)
                        if (index > 0) listState.scrollToItem(index)
                    }

                    // Remember where we were when the drawer closes. Reading the
                    // FIRST VISIBLE row (not the index) is what makes the restore
                    // survive sessions appearing and dying in between.
                    LaunchedEffect(open) {
                        if (open) return@LaunchedEffect
                        val topKey = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key as? String
                        if (topKey != null) onAnchorChange?.invoke(topKey)
                    }

                    if (totalItems == 0) {
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            val filtered = query.isBlank() && statusFilter != DrawerStatusFilter.All
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    when {
                                        query.isNotBlank() -> "No sessions match \"$query\""
                                        statusFilter == DrawerStatusFilter.NeedsYou -> "Nikdo na tebe nečeká"
                                        statusFilter == DrawerStatusFilter.Running -> "Teď nic neběží"
                                        else -> "No sessions"
                                    },
                                    style = CRType.bodyDim,
                                    color = c.textDim,
                                )
                                if (filtered) TextButton(onClick = { statusFilter = DrawerStatusFilter.All }) {
                                    Text("Zobrazit vše", style = CRType.bodyDim, color = c.accent)
                                }
                            }
                        }
                    } else {
                        LazyColumn(Modifier.weight(1f), state = listState) {
                            sections.forEach { section ->
                                val server = section.server
                                if (showServerHeaders) {
                                    stickyHeader(key = "group_${server.id}") {
                                        DrawerGroupLabel(server = server, count = section.entryCount)
                                    }
                                }
                                section.rows.forEach { row ->
                                    val key = rowKeyOf(server.id, row)
                                    when (row) {
                                        // Every section header sticks, so the
                                        // pinned one always names the section
                                        // you are actually inside.
                                        is SessionGrouping.Row.AttentionHeader ->
                                            stickyHeader(key = key) {
                                                DrawerSectionHeader("Needs attention \u00b7 ${row.count}", accent = true)
                                            }
                                        is SessionGrouping.Row.PriorityHeader ->
                                            stickyHeader(key = key) {
                                                DrawerSectionHeader("Prioritní \u00b7 ${row.count}", color = c.working)
                                            }
                                        is SessionGrouping.Row.OtherHeader ->
                                            stickyHeader(key = key) {
                                                DrawerSectionHeader("Other \u00b7 ${row.count}")
                                            }
                                        is SessionGrouping.Row.FolderHeader ->
                                            stickyHeader(key = key) {
                                                DrawerFolderHeader(
                                                    row = row,
                                                    onToggle = { onToggleGroup?.invoke(row.key) },
                                                )
                                            }
                                        is SessionGrouping.Row.Item -> item(key = key) {
                                            val s = section.activeById[row.entry.id]
                                            val r = section.remoteById[row.entry.id]
                                            if (s != null) {
                                                DrawerItem(
                                                    session = s,
                                                    activity = activities[s.id] ?: SessionActivity.IDLE,
                                                    selected = s.id == activeId,
                                                    // Under a folder header the
                                                    // folder is already on
                                                    // screen; showing it again
                                                    // is what truncated the
                                                    // alias.
                                                    aliasOnly = row.inGroup,
                                                    defaultMode = defaultMode,
                                                    accountTag = accountTags[s.accountKey],
                                                    fable = s.id in fableSessionIds,
                                                    priority = row.entry.priority,
                                                    onClick = {
                                                        onPick(s.id)
                                                        onClose()
                                                    },
                                                    // Passed through unconditionally: DrawerItem
                                                    // itself decides mobile long-press vs desktop
                                                    // right-click.
                                                    onLongPress = onLongPressSession?.let { lp -> { lp(s.id) } },
                                                )
                                            } else if (r != null) {
                                                DrawerRemoteItem(
                                                    remote = r,
                                                    aliasOnly = row.inGroup,
                                                    defaultMode = defaultMode,
                                                    priority = row.entry.priority,
                                                    onTogglePriority = onTogglePriority?.let { t ->
                                                        { t(server.id, r.tmuxSession.name) }
                                                    },
                                                    onClick = {
                                                        onAttachRemote?.invoke(r)
                                                        onClose()
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = c.border, thickness = 1.dp)
                    DrawerFooter(
                        onNew = { onNew(); onClose() },
                        onRefresh = onRefresh,
                        refreshing = refreshing,
                        onLogin = onLogin?.let { cb -> { cb(); onClose() } },
                    )
                }
            }
        }
    }
}

// ── Header ────────────────────────────────────────────────────────────────────

@Composable
private fun DrawerHeader(
    count: Int,
    onClose: () -> Unit,
    allCollapsed: Boolean = false,
    /** Null hides the button — a caller that can't own the whole collapsed set. */
    onToggleAll: (() -> Unit)? = null,
) {
    val c = CRTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "Sessions",
            style = if (isMobile) CRType.cardTitle else CRType.cardTitle.copy(fontSize = 16.sp),
            color = c.text,
            modifier = Modifier.weight(1f),
        )
        Text(
            "$count",
            style = CRType.pill,
            color = c.textDim,
        )
        if (onToggleAll != null) {
            // One tap turns ten folders into a ten-row index and back. The icon
            // is the same chevron the folder headers use, so it reads as "do
            // that to all of them".
            IconButton(onClick = onToggleAll, modifier = Modifier.size(32.dp)) {
                Icon(
                    if (allCollapsed) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowRight,
                    contentDescription = if (allCollapsed) "Rozbalit vše" else "Sbalit vše",
                    tint = c.textDim,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        IconButton(onClick = onClose, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Default.Close, contentDescription = "Close", tint = c.textDim, modifier = Modifier.size(16.dp))
        }
    }
}

// ── Search field ──────────────────────────────────────────────────────────────

@Composable
private fun DrawerStatusChips(
    selected: DrawerStatusFilter,
    counts: Map<DrawerStatusFilter, Int>,
    onSelect: (DrawerStatusFilter) -> Unit,
) {
    val c = CRTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DrawerStatusFilter.entries.forEach { filter ->
            val count = counts[filter] ?: 0
            val isSelected = filter == selected
            // A filter that would empty the list is disabled rather than hidden:
            // a chip that appears and vanishes as sessions change state is a
            // moving target, and "Čeká 0" is itself the answer to the question.
            val enabled = count > 0 || filter == DrawerStatusFilter.All
            Pill(
                text = if (filter == DrawerStatusFilter.All) filter.label else "${filter.label} $count",
                background = if (isSelected) c.tintAccent else c.surface2,
                foreground = when {
                    isSelected -> c.accent
                    enabled -> c.textDim
                    else -> c.textDim.copy(alpha = 0.4f)
                },
                modifier = Modifier.clickable(enabled = enabled) { onSelect(filter) },
            )
        }
    }
}

// ── Search field ──────────────────────────────────────────────────────────────

@Composable
private fun DrawerSearch(query: String, onQuery: (String) -> Unit) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(8.dp)
    BasicTextField(
        value = query,
        onValueChange = onQuery,
        singleLine = true,
        textStyle = CRType.bodyDim.copy(color = c.text),
        cursorBrush = SolidColor(c.accent),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .clip(shape)
            .background(c.surface2)
            .border(1.dp, c.border, shape)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        decorationBox = { innerTextField ->
            if (query.isEmpty()) {
                Text("Filter…", style = CRType.bodyDim, color = c.textDim)
            }
            innerTextField()
        },
    )
}

// ── Group label ───────────────────────────────────────────────────────────────

@Composable
private fun DrawerSectionHeader(title: String, accent: Boolean = false, color: Color? = null) {
    val c = CRTheme.colors
    Text(
        title,
        style = CRType.sectionH,
        color = color ?: if (accent) c.accent else c.textDim,
        modifier = Modifier
            .fillMaxWidth()
            .background(c.bg)
            .padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 4.dp),
    )
}

/**
 * Sticky so the folder you are scrolling through stays named. The opaque
 * background is required, not decorative: rows sliding under a transparent
 * sticky header are unreadable.
 */
@Composable
private fun DrawerFolderHeader(
    row: SessionGrouping.Row.FolderHeader,
    onToggle: () -> Unit,
) {
    val c = CRTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.bg)
            .clickable(onClick = onToggle)
            .padding(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 4.dp),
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
            style = CRType.sectionH,
            color = c.textDim,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        // Counts sessions hoisted into "Needs attention" too, so a collapsed
        // folder never under-reports.
        Text(
            if (row.hoisted > 0) "${row.total} · ${row.hoisted}!" else "${row.total}",
            style = CRType.monoTiny,
            color = c.textDim,
        )
    }
}

@Composable
private fun DrawerGroupLabel(server: SshServer, count: Int) {
    val c = CRTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            // Opaque: this is a stickyHeader, and rows sliding under a
            // transparent one are unreadable.
            .background(c.bg)
            .padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ServerGlyph(name = server.name, modifier = Modifier.size(14.dp))
        Text(
            server.name,
            style = if (isMobile) CRType.sectionH else CRType.sectionH.copy(fontSize = 13.sp),
            color = c.textDim,
            modifier = Modifier.weight(1f),
        )
        Text(
            "$count",
            style = CRType.bodyDim,
            color = c.textDim,
        )
    }
}

/** The state as a dot whatever the "Status" setting says: a row has no room for a pill. A screen reader gets its name. */
@Composable
private fun StatusDot(status: CRStatus) {
    val label = status.label()
    StatusIndicator(
        status = status,
        modifier = Modifier.size(8.dp).semantics { contentDescription = label },
        viz = CRStatusViz.Dot,
    )
}

// ── Session item ──────────────────────────────────────────────────────────────

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun DrawerItem(
    session: ClaudeSession,
    activity: SessionActivity,
    selected: Boolean,
    /**
     * Under a folder header the folder path is already on screen, so the row
     * drops its second line and the title (which is the alias) gets the room.
     */
    aliasOnly: Boolean = false,
    /** Sessions in this mode show no pill — see [SessionDrawer]'s parameter. */
    defaultMode: ClaudeMode = ClaudeMode.YOLO,
    accountTag: AccountTag? = null,
    fable: Boolean = false,
    /** A priority session: a ★ by the age (the toggle is in the context menu). */
    priority: Boolean = false,
    onClick: () -> Unit,
    onLongPress: (() -> Unit)? = null,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val bg = if (selected) c.tintAccent else Color.Transparent
    // The second line earns its place only when it says something the title
    // doesn't. Without an alias the title IS the folder leaf, so the old
    // condition drew the same word twice on every unaliased row.
    val leaf = session.folder.trimEnd('/').substringAfterLast('/').ifBlank { session.folder }
    val subtitle = session.folder.takeIf {
        !aliasOnly && it.isNotBlank() && it != session.displayLabel && leaf != session.displayLabel
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            // Long-press-to-open-menu is a mobile gesture only; desktop opens
            // the same menu via right-click (secondaryClick below) instead —
            // Android never reports a secondary button, so that's inert there.
            .combinedClickable(onClick = onClick, onLongClick = if (isMobile) onLongPress else null)
            .secondaryClick(enabled = onLongPress != null) { onLongPress?.invoke() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left accent bar for active item
        Box(
            Modifier
                .width(3.dp)
                // Row height and padding come from the Appearance → Density
                // setting (Dense 38dp / Compact 48dp / Regular 56dp) instead of
                // a constant, so the existing control finally reaches the list
                // that most needs it — at 44 sessions Dense shows ~25% more
                // rows per screen.
                .height(m.rowHeight)
                .background(if (selected) c.accent else Color.Transparent),
        )

        Row(
            Modifier
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = m.cardPadV),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatusDot(activity.toCRStatus())

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    session.displayLabel,
                    style = if (isMobile) CRType.cardTitle else CRType.cardTitle.copy(fontSize = 16.sp),
                    color = if (selected) c.accent else c.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) Text(
                    subtitle,
                    style = CRType.monoTiny,
                    color = c.textDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // One line, not a stacked pair: the age is what distinguishes rows,
            // and the pill only appears when the mode is NOT the default — so
            // the column is usually just "4w" instead of a red tag plus a date.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (priority) Text("★", style = CRType.monoTiny, color = c.working)
                if (session.mode != defaultMode) DrawerModePill(mode = session.mode)
                if (fable) FableBadge()
                if (accountTag != null) AccountTagChip(accountTag)
                Text(
                    session.durationText,
                    style = CRType.monoTiny,
                    color = c.textDim,
                )
            }
        }
    }
}

// ── Remote (un-attached) session row ──────────────────────────────────────────

@Composable
private fun DrawerRemoteItem(
    remote: RemoteSession,
    /** Under a folder header the folder is already on screen — see [DrawerItem]. */
    aliasOnly: Boolean = false,
    defaultMode: ClaudeMode = ClaudeMode.YOLO,
    priority: Boolean = false,
    /** Tap on the ★/☆ toggles the mark; null shows only a ★ of a marked row. */
    onTogglePriority: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val parsed = TmuxNameParser.parse(remote.tmuxSession.name, remote.server.name)
    val leaf = parsed.folder.trimEnd('/').substringAfterLast('/').ifBlank { parsed.folder }
    val label = parsed.alias.ifBlank { leaf }
    val subtitle = parsed.folder.takeIf { !aliasOnly && it.isNotBlank() && it != label && leaf != label }
    val mode = if (parsed.isYolo) ClaudeMode.YOLO else ClaudeMode.NORMAL

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).height(m.rowHeight))

        Row(
            Modifier
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = m.cardPadV),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatusDot(CRStatus.Idle)

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    label,
                    style = CRType.cardTitle,
                    color = c.textDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) Text(
                    subtitle,
                    style = CRType.monoTiny,
                    color = c.textDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (mode != defaultMode) DrawerModePill(mode = mode)
                // Only the noteworthy half of the pair: "detached" is the normal
                // state of a session this device hasn't opened, so labelling it
                // added a word to every remote row and said nothing. "attached"
                // means another client holds it — that's worth a glance.
                if (remote.tmuxSession.attached) {
                    Text("attached", style = CRType.monoTiny, color = c.textDim)
                }
                PriorityStar(priority, onTogglePriority)
            }
        }
    }
}

// ── Mode mini-pill in drawer ──────────────────────────────────────────────────

@Composable
private fun DrawerModePill(mode: ClaudeMode) {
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

// ── Footer ────────────────────────────────────────────────────────────────────

@Composable
private fun DrawerFooter(onNew: () -> Unit, onRefresh: (() -> Unit)?, refreshing: Boolean, onLogin: (() -> Unit)? = null) {
    val c = CRTheme.colors
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier
                .weight(1f)
                .clip(shape)
                .border(1.dp, c.border, shape)
                .clickable(onClick = onNew)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Default.Add, contentDescription = null, tint = c.accent, modifier = Modifier.size(14.dp))
            Text("New session", style = CRType.bodyDim, color = c.accent)
        }

        if (onLogin != null) {
            Row(
                Modifier
                    .clip(shape)
                    .border(1.dp, c.border, shape)
                    .clickable(onClick = onLogin)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Default.AccountCircle, contentDescription = "Přihlásit", tint = c.textDim, modifier = Modifier.size(14.dp))
                Text("Přihlásit", style = CRType.bodyDim, color = c.textDim)
            }
        }

        if (onRefresh != null) IconButton(
            onClick = onRefresh,
            enabled = !refreshing,
            modifier = Modifier
                .size(36.dp)
                .clip(shape)
                .border(1.dp, c.border, shape),
        ) {
            if (refreshing) CircularProgressIndicator(Modifier.size(16.dp), color = c.accent, strokeWidth = 2.dp)
            else Icon(Icons.Default.Refresh, contentDescription = "Obnovit seznam", tint = c.textDim, modifier = Modifier.size(16.dp))
        }
    }
}

// ── Filter helper ─────────────────────────────────────────────────────────────

private fun filterSessions(sessions: List<ClaudeSession>, query: String): List<ClaudeSession> {
    if (query.isBlank()) return sessions
    return sessions.filter { s -> TextMatch.matches(query, s.folder, s.alias, s.server.name, s.mode.name) }
}

private fun filterRemote(remote: List<RemoteSession>, query: String): List<RemoteSession> {
    if (query.isBlank()) return remote
    return remote.filter { r ->
        val parsed = TmuxNameParser.parse(r.tmuxSession.name, r.server.name)
        TextMatch.matches(query, parsed.folder, parsed.alias, r.server.name, r.tmuxSession.name)
    }
}

// ── SessionActivity → CRStatus mapping ───────────────────────────────────────

private fun SessionActivity.toCRStatus(): CRStatus = when (this) {
    SessionActivity.WORKING            -> CRStatus.Working
    SessionActivity.WAITING_FOR_INPUT  -> CRStatus.Ready
    SessionActivity.APPROVAL_NEEDED    -> CRStatus.Approval
    SessionActivity.IDLE               -> CRStatus.Idle
    SessionActivity.DISCONNECTED       -> CRStatus.Disconnected
}
