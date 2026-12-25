package com.clauderemote.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.clauderemote.model.ClaudeEffort
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.RemoteSession
import com.clauderemote.model.ServerHealth
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.model.SshServer
import com.clauderemote.model.TmuxNameParser
import com.clauderemote.model.durationText
import com.clauderemote.ui.components.ActivityHeatmap
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.components.ServerGlyph
import com.clauderemote.ui.components.StatusIndicator
import com.clauderemote.ui.theme.CRStatusViz
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LauncherScreen(
    servers: List<SshServer>,
    activeSessions: List<ClaudeSession>,
    sessionActivities: Map<String, SessionActivity> = emptyMap(),
    remoteSessions: List<RemoteSession> = emptyList(),
    remoteSessionsLoading: Boolean = false,
    /** Names of the servers whose last scan did not answer: their rows are from before. */
    silentServers: List<String> = emptyList(),
    /** Held by the caller, so that the place in the list outlives the screen. */
    listState: LazyListState = rememberLazyListState(),
    onRefreshRemote: (() -> Unit)? = null,
    onConnectAll: (() -> Unit)? = null,
    onSwitchModelAll: ((ClaudeModel) -> Unit)? = null,
    onSwitchEffortAll: ((ClaudeEffort) -> Unit)? = null,
    /**
     * Restart Claude in every eligible session — the Claude Code upgrade case.
     * Receives nothing and reports nothing back; the confirm below is what
     * makes it deliberate.
     */
    onRestartAllSessions: (() -> Unit)? = null,
    onAttachRemote: ((RemoteSession) -> Unit)? = null,
    onConnectServer: (SshServer) -> Unit,
    /** A recent-folder chip: connect with that folder filled in; null = the chip does what the card does. */
    onConnectFolder: ((SshServer, String) -> Unit)? = null,
    onQuickConnect: ((SshServer) -> Unit)? = null,
    onAddServer: () -> Unit,
    onEditServer: (SshServer) -> Unit,
    onDuplicateServer: ((SshServer) -> Unit)? = null,
    /** Asks to delete: the caller shows the confirmation. */
    onDeleteServer: (SshServer) -> Unit,
    onToggleFavorite: ((SshServer) -> Unit)? = null,
    onResumeSession: (ClaudeSession) -> Unit,
    onSessionLongPress: ((ClaudeSession) -> Unit)? = null,
    onServerLongPress: ((SshServer) -> Unit)? = null,
    onSettings: () -> Unit,
    onViewLog: () -> Unit = {},
    onHistory: (() -> Unit)? = null,
    /** Opens the Velín (all sessions by project, and what waits for you). */
    onVelin: (() -> Unit)? = null,
    /** The top-bar Jarvis button (long press / right click: [onVelin]); null hides it. */
    onJarvis: (() -> Unit)? = null,
    onUsageDashboard: (() -> Unit)? = null,
    onCheckUpdate: (() -> Unit)? = null,
    serverHealth: Map<String, ServerHealth> = emptyMap(),
    onProbeServers: (Boolean) -> Unit = {},
    /** A small badge per tab id ("od Jarvise", "obnoveno": a parked tab adopted from the server, §15.4). */
    sessionBadges: Map<String, String> = emptyMap(),
    /** "Nedávno zavřené" between Sessions and Servers (§3.9); null = not shown. */
    recentlyClosed: (@Composable () -> Unit)? = null,
    /** Priority sessions (★) per server: serverId → tmux names; shown in their own section ([LauncherPriority]). */
    priorities: Map<String, Set<String>> = emptyMap(),
    /** Mark / unmark an un-attached session (it has no context menu); a tab's mark is in [onSessionLongPress]'s menu. */
    onTogglePriority: ((serverId: String, tmuxName: String) -> Unit)? = null,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val sortedServers = servers.sortedByDescending { it.favorite }

    // Probe server reachability on first composition (debounced); pull-to-refresh forces.
    LaunchedEffect(Unit) { onProbeServers(false) }

    // "Switch all to…" waits here for its confirmation: what it switches to, and the switch itself.
    var switchAll by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    switchAll?.let { (target, run) ->
        SwitchAllDialog(
            target, switchAllCounts(activeSessions, sessionActivities),
            onConfirm = { switchAll = null; run() }, onDismiss = { switchAll = null },
        )
    }
    var confirmRestartAll by remember { mutableStateOf(false) }
    if (confirmRestartAll) {
        // The heaviest of the confirmed ones: this one kills and respawns every pane. The count is in the question
        // because "all sessions" does not convey that it is forty of them.
        val eligible = com.clauderemote.session.RestartTargets
            .eligible(activeSessions).size
        AlertDialog(
            onDismissRequest = { confirmRestartAll = false },
            title = { Text("Restart Claude everywhere?", color = c.text) },
            text = {
                Text(
                    if (eligible == 0)
                        "No session can be restarted right now — it needs to be " +
                            "connected and have a conversation to resume."
                    else
                        "Restarts Claude in $eligible session(s), one after another. " +
                            "Each conversation is resumed, so nothing is lost — but " +
                            "anything Claude is working on right now is interrupted.",
                    color = c.textDim,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmRestartAll = false; onRestartAllSessions?.invoke() },
                    enabled = eligible > 0,
                ) { Text("Restart", color = if (eligible > 0) c.accent else c.textDim) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestartAll = false }) {
                    Text("Cancel", color = c.textDim)
                }
            },
            containerColor = c.surface,
        )
    }

    Scaffold(
        containerColor = c.bg,
        topBar = { BoxWithConstraints {
            // The bar cuts what does not fit off at its end, which is where Settings is: the rarest go to a menu then.
            val buttons = 1 + listOf(onJarvis, onConnectAll, onSwitchModelAll, onSwitchEffortAll, onRestartAllSessions, onUsageDashboard, onCheckUpdate).count { it != null }
            val rare = buildList {
                onCheckUpdate?.let { add(BarAction("Check for update", Icons.Default.SystemUpdate, it)) }
                onUsageDashboard?.let { add(BarAction("Usage", Icons.Default.DateRange, it)) }
                onRestartAllSessions?.let { add(BarAction("Restart Claude in all sessions", Icons.Default.RestartAlt) { confirmRestartAll = true }) }
            }
            val room = ((maxWidth - 8.dp) / 48.dp).toInt()
            val hidden = if (buttons <= room) emptyList() else rare.take(buttons - room + 1)
            TopAppBar(
                title = {
                    if (hidden.isEmpty()) Text(
                        "Claude Remote",
                        style = CRType.cardTitle.copy(fontSize = 17.sp, color = c.accent),
                        maxLines = 1,
                        softWrap = false,
                    )
                },
                actions = {
                    if (onJarvis != null) {
                        JarvisButton(onJarvis = onJarvis, onVelin = onVelin, tint = c.accent, size = 48.dp, iconSize = 22.dp)
                    }
                    if (onConnectAll != null) {
                        IconButton(onClick = onConnectAll) {
                            Icon(
                                Icons.Default.PlayArrow,
                                contentDescription = "Connect all sessions",
                                tint = c.accent,
                            )
                        }
                    }
                    if (onSwitchModelAll != null) {
                        var showModelMenu by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { showModelMenu = true }) {
                                Icon(
                                    Icons.Default.SwapHoriz,
                                    contentDescription = "Switch model for all sessions",
                                    tint = c.textDim,
                                )
                            }
                            DropdownMenu(expanded = showModelMenu, onDismissRequest = { showModelMenu = false }) {
                                ClaudeModel.switchable.filter { it != ClaudeModel.DEFAULT }.forEach { model ->
                                    DropdownMenuItem(
                                        text = { Text("Switch all to ${model.displayName}") },
                                        onClick = {
                                            showModelMenu = false
                                            switchAll = model.displayName to { onSwitchModelAll(model) }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    if (onSwitchEffortAll != null) {
                        var showEffortMenu by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { showEffortMenu = true }) {
                                Icon(
                                    Icons.Default.Speed,
                                    contentDescription = "Switch effort for all sessions",
                                    tint = c.textDim,
                                )
                            }
                            DropdownMenu(expanded = showEffortMenu, onDismissRequest = { showEffortMenu = false }) {
                                ClaudeEffort.entries.forEach { effort ->
                                    DropdownMenuItem(
                                        text = { Text("Switch all to ${effort.displayName}") },
                                        onClick = {
                                            showEffortMenu = false
                                            switchAll = "${effort.displayName} effort" to { onSwitchEffortAll(effort) }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    rare.reversed().filter { it !in hidden }.forEach { a ->
                        IconButton(onClick = a.onClick) { Icon(a.icon, contentDescription = a.label, tint = c.textDim) }
                    }
                    if (hidden.isNotEmpty()) {
                        var showMore by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { showMore = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = "More", tint = c.textDim)
                            }
                            DropdownMenu(expanded = showMore, onDismissRequest = { showMore = false }) {
                                hidden.reversed().forEach { a ->
                                    DropdownMenuItem(
                                        text = { Text(a.label) },
                                        leadingIcon = { Icon(a.icon, contentDescription = null) },
                                        onClick = { showMore = false; a.onClick() },
                                    )
                                }
                            }
                        }
                    }
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings", tint = c.textDim)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = c.surface,
                    scrolledContainerColor = c.surface,
                ),
            )
        } },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onAddServer,
                containerColor = c.accent,
                contentColor = c.accentInk,
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add Server")
            }
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = remoteSessionsLoading,
            onRefresh = {
                onProbeServers(true)
                onRefreshRemote?.invoke()
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = m.sectionPad, end = m.sectionPad, top = 0.dp, bottom = 80.dp),
                verticalArrangement = Arrangement.spacedBy(m.cardGap),
            ) {
                // ── Needs attention (pinned) ──────────────────────────
                // Active sessions awaiting approval from the user only.
                val needsAttention: List<ClaudeSession> = activeSessions
                    .filter { sessionActivities[it.id] == SessionActivity.APPROVAL_NEEDED }
                    .sortedWith(compareBy({ it.server.name.lowercase() }, { it.alias.lowercase() }, { it.id }))
                val needsAttentionIds = needsAttention.map { it.id }.toSet()

                if (needsAttention.isNotEmpty()) {
                    item(key = "header_attention") {
                        LauncherSectionHeader(
                            title = "Needs attention · ${needsAttention.size}",
                            modifier = Modifier.padding(top = m.sectionTopGap, bottom = 4.dp),
                        )
                    }
                    items(needsAttention, key = { "attention_" + it.id }) { s ->
                        SessionLauncherCard(
                            session = s,
                            activity = sessionActivities[s.id],
                            onClick = { onResumeSession(s) },
                            // Passed through unconditionally: SessionRow itself
                            // decides mobile long-press vs desktop right-click.
                            onLongPress = onSessionLongPress?.let { lp -> { lp(s) } },
                            badge = sessionBadges[s.id],
                        )
                    }
                }

                // ── Prioritní (pinned, below attention) ──────────────
                // Global here, per server in the drawer and the side panel: this list has no server sections.
                val connectedTmuxNames = activeSessions.map { it.tmuxSessionName }.toSet()
                val filteredRemote = remoteSessions
                    .filter { it.tmuxSession.name !in connectedTmuxNames }
                    .distinctBy { "${it.server.id}:${it.tmuxSession.name}" }
                val priority = LauncherPriority.select(activeSessions, filteredRemote, needsAttentionIds, priorities)
                val priorityTabIds = priority.tabs.map { it.id }.toSet()
                if (!priority.isEmpty()) {
                    item(key = "header_priority") {
                        LauncherSectionHeader(
                            title = "Prioritní · ${priority.size}",
                            modifier = Modifier.padding(top = m.sectionTopGap, bottom = 4.dp),
                        )
                    }
                    items(priority.tabs, key = { "priority_" + it.id }) { s ->
                        SessionLauncherCard(
                            session = s,
                            activity = sessionActivities[s.id],
                            onClick = { onResumeSession(s) },
                            onLongPress = onSessionLongPress?.let { lp -> { lp(s) } },
                            badge = sessionBadges[s.id],
                            priority = true,
                        )
                    }
                    items(priority.remotes, key = { "priority_remote_" + it.server.id + ":" + it.tmuxSession.name }) { r ->
                        RemoteSessionCard(
                            remote = r,
                            onClick = { onAttachRemote?.invoke(r) },
                            priority = true,
                            onTogglePriority = onTogglePriority?.let { t -> { t(r.server.id, r.tmuxSession.name) } },
                        )
                    }
                }

                // ── Sessions section (active + remote merged) ─────────
                val totalSessionCount = activeSessions.size + remoteSessions.count {
                    it.tmuxSession.name !in activeSessions.map { a -> a.tmuxSessionName }.toSet()
                }
                val sectionTitle = if (totalSessionCount == 0) "Sessions"
                    else "Sessions · $totalSessionCount"

                item(key = "header_active") {
                    LauncherSectionHeader(
                        title = sectionTitle,
                        modifier = Modifier.padding(top = m.sectionTopGap, bottom = 4.dp),
                        trailing = if (onHistory != null || onUsageDashboard != null || onVelin != null) {
                            {
                                FlowRow(horizontalArrangement = Arrangement.End) {
                                    if (onVelin != null) {
                                        TextButton(onClick = onVelin) {
                                            Text("Velín ›", style = CRType.bodyDim, color = c.textDim)
                                        }
                                    }
                                    if (onHistory != null) {
                                        TextButton(onClick = onHistory) {
                                            Text("History ›", style = CRType.bodyDim, color = c.textDim)
                                        }
                                    }
                                    if (onUsageDashboard != null) {
                                        TextButton(onClick = onUsageDashboard) {
                                            Text("Usage ›", style = CRType.bodyDim, color = c.textDim)
                                        }
                                    }
                                }
                            }
                        } else null,
                    )
                }

                if (silentServers.isNotEmpty()) {
                    item(key = "silent_servers") {
                        SilentServersLine(silentServers, onRetry = onRefreshRemote)
                    }
                }

                // Compact activity roll-up over all active sessions, omitting
                // zero buckets. Derived purely from sessionActivities (no polling).
                if (activeSessions.isNotEmpty()) {
                    item(key = "activity_rollup") {
                        ActivityRollup(activityCounts(activeSessions, sessionActivities), modifier = Modifier.padding(bottom = 4.dp))
                    }
                }

                // Unified list: actives + un-attached remotes merged
                // and sorted by (server, folder, alias) regardless of
                // connectedness. Section headers are kept separate
                // only for visual grouping by server.

                data class LauncherEntry(
                    val serverKey: String,
                    val folderKey: String,
                    val aliasKey: String,
                    val active: ClaudeSession?,
                    val remote: RemoteSession?,
                )
                val merged: List<LauncherEntry> = buildList {
                    activeSessions.filter { it.id !in needsAttentionIds && it.id !in priorityTabIds }.forEach { s ->
                        add(LauncherEntry(
                            serverKey = s.server.name.lowercase(),
                            folderKey = s.folder.trimEnd('/').substringAfterLast('/').lowercase(),
                            aliasKey = s.alias.lowercase(),
                            active = s,
                            remote = null,
                        ))
                    }
                    filteredRemote.filter { it !in priority.remotes }.forEach { r ->
                        val parsed = TmuxNameParser.parse(r.tmuxSession.name, r.server.name)
                        add(LauncherEntry(
                            serverKey = r.server.name.lowercase(),
                            folderKey = parsed.folder.trimEnd('/').substringAfterLast('/').lowercase(),
                            aliasKey = parsed.alias.lowercase(),
                            active = null,
                            remote = r,
                        ))
                    }
                }.sortedWith(
                    compareBy(
                        { it.serverKey },
                        { it.folderKey },
                        { it.aliasKey },
                    )
                )

                if (merged.isEmpty()) {
                    // Every session may be in the sections above: that is not "no sessions".
                    if (totalSessionCount == 0) item(key = "empty_active") {
                        CRCard(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                if (remoteSessionsLoading) "Loading sessions…" else "No sessions. Connect to a server to start.",
                                style = CRType.bodyDim,
                                color = c.textDim,
                                modifier = Modifier.padding(4.dp),
                            )
                        }
                    }
                } else {
                    items(
                        items = merged,
                        key = { e ->
                            e.active?.id
                                ?: ("remote_" + (e.remote?.server?.id ?: "") + ":" + (e.remote?.tmuxSession?.name ?: ""))
                        },
                    ) { e ->
                        val s = e.active
                        val r = e.remote
                        if (s != null) {
                            SessionLauncherCard(
                                session = s,
                                activity = sessionActivities[s.id],
                                onClick = { onResumeSession(s) },
                                // Passed through unconditionally: SessionRow itself
                                // decides mobile long-press vs desktop right-click.
                                onLongPress = onSessionLongPress?.let { lp -> { lp(s) } },
                                badge = sessionBadges[s.id],
                            )
                        } else if (r != null) {
                            RemoteSessionCard(
                                remote = r,
                                onClick = { onAttachRemote?.invoke(r) },
                                onTogglePriority = onTogglePriority?.let { t -> { t(r.server.id, r.tmuxSession.name) } },
                            )
                        }
                    }
                }

                if (recentlyClosed != null) {
                    item(key = "recently_closed") { recentlyClosed() }
                }

                // ── Servers section ──────────────────────────────────
                item(key = "header_servers") {
                    LauncherSectionHeader(
                        title = if (servers.isEmpty()) "Servers" else "Servers · ${servers.size}",
                        modifier = Modifier.padding(top = m.sectionTopGap, bottom = 4.dp),
                    )
                }

                if (servers.isEmpty()) {
                    item(key = "empty_servers") {
                        CRCard(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                "No servers yet. Tap + to add your first server.",
                                style = CRType.bodyDim,
                                color = c.textDim,
                                modifier = Modifier.padding(4.dp),
                            )
                        }
                    }
                } else {
                    items(sortedServers, key = { it.id }) { server ->
                        val activeCount = activeSessions.count {
                            it.server.id == server.id && it.status == SessionStatus.ACTIVE
                        }
                        ServerLauncherCard(
                            server = server,
                            activeSessionCount = activeCount,
                            health = serverHealth[server.id] ?: ServerHealth.UNKNOWN,
                            onConnect = { onConnectServer(server) },
                            onConnectFolder = onConnectFolder?.let { cf -> { folder -> cf(server, folder) } },
                            onQuickConnect = onQuickConnect?.let { qc -> { qc(server) } },
                            // Long-press (mobile) or right-click (desktop) opens
                            // the server context menu (Edit / Quick connect /
                            // Delete) instead of firing Quick Connect directly
                            // — so Edit is reachable either way. ServerLauncherCard
                            // itself decides which gesture applies per platform.
                            onLongPress = onServerLongPress?.let { lp -> { lp(server) } },
                            onEdit = { onEditServer(server) },
                            onDuplicate = onDuplicateServer?.let { dup -> { dup(server) } },
                            onDelete = { onDeleteServer(server) },
                            onToggleFavorite = onToggleFavorite?.let { toggle -> { toggle(server) } },
                        )
                    }
                }
            }
        }
    }
}

/** A top bar button that can move into the "More" menu. */
private class BarAction(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val onClick: () -> Unit)

// ── Section header ────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LauncherSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    val c = CRTheme.colors
    // What does not fit beside the title goes below it: a cut title lost its count.
    FlowRow(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            title.uppercase(),
            style = CRType.sectionH,
            color = c.textDim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
        trailing?.invoke()
    }
}

/** Some servers did not answer the last scan: their sessions below may be gone, or new ones missing. */
@Composable
private fun SilentServersLine(names: List<String>, onRetry: (() -> Unit)?) {
    val c = CRTheme.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "${names.joinToString(", ")} neodpověděl${if (names.size > 1) "y" else ""}, seznam může být starý",
            style = CRType.bodyDim, color = c.textDim, modifier = Modifier.weight(1f),
        )
        if (onRetry != null) TextButton(onClick = onRetry) { Text("Zkusit znovu", style = CRType.bodyDim, color = c.accent) }
    }
}

// ── Activity roll-up strip ────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActivityRollup(counts: ActivityCounts, modifier: Modifier = Modifier) {
    val c = CRTheme.colors
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (counts.needYou > 0) ActivityRollupItem("⚠ ${counts.needYou} need you", c.approval)
        if (counts.working > 0) ActivityRollupItem("▶ ${counts.working} working", c.working)
        if (counts.ready > 0) ActivityRollupItem("✓ ${counts.ready} ready", c.ready)
        if (counts.idle > 0) ActivityRollupItem("• ${counts.idle} idle", c.idle)
        if (counts.offline > 0) ActivityRollupItem("○ ${counts.offline} offline", c.disconnected)
    }
}

@Composable
private fun ActivityRollupItem(label: String, color: Color) {
    Text(
        text = label,
        style = CRType.monoTiny,
        color = color,
        maxLines = 1,
        softWrap = false,
    )
}

// ── Session launcher card ─────────────────────────────────────────────────────

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun SessionLauncherCard(
    session: ClaudeSession,
    activity: SessionActivity?,
    onClick: () -> Unit,
    onLongPress: (() -> Unit)? = null,
    badge: String? = null,
    /** In the priority section: a ★ (the toggle is in the context menu). */
    priority: Boolean = false,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics

    val folderBasename = session.folder.trimEnd('/').substringAfterLast('/').ifBlank { session.folder }
    val sessionAlias = session.alias.ifBlank { null }
    val showHeatmap = m.showHeatmap && session.history.isNotEmpty() // without samples it is a blank strip

    SessionRow(
        serverName = session.server.name,
        folderBasename = folderBasename,
        alias = sessionAlias,
        pill = {
            PriorityStar(priority, onToggle = null)
            ModePillSmall(mode = session.mode)
        },
        badge = badge,
        statusDot = { mod, viz ->
            StatusIndicator(status = launcherStatus(session.status, activity), modifier = mod, viz = viz ?: CRTheme.statusViz)
        },
        trailingTime = session.durationText,
        onClick = onClick,
        onLongPress = onLongPress,
        extraContent = if (m.showPreviewLine || showHeatmap) {
            {
                if (m.showPreviewLine) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "› ${session.folder}",
                        style = CRType.mono,
                        color = c.textDim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (showHeatmap) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ActivityHeatmap(
                            values = session.history,
                            modifier = Modifier.weight(1f).height(14.dp),
                            color = c.accent,
                        )
                    }
                }
            }
        } else null,
    )
}

// ── Shared session row (active + remote sessions render identically) ─────────

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun SessionRow(
    serverName: String,
    folderBasename: String,
    alias: String?,
    pill: (@Composable () -> Unit)?,
    /** Next to the pills in the one-line card, else on a line of its own: beside them it took the name's whole room. */
    badge: String? = null,
    /** The viz is null where the user's own setting applies. */
    statusDot: @Composable (Modifier, CRStatusViz?) -> Unit,
    trailingTime: String,
    onClick: () -> Unit,
    onLongPress: (() -> Unit)? = null,
    extraContent: (@Composable () -> Unit)? = null,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics

    CRCard(
        modifier = Modifier
            // Long-press-to-open-menu is a mobile gesture only — a mouse
            // press-and-hold isn't something anyone tries, so desktop stays
            // silent here and gets the menu via secondaryClick below instead.
            .combinedClickable(onClick = onClick, onLongClick = if (isMobile) onLongPress else null)
            .secondaryClick(enabled = onLongPress != null) { onLongPress?.invoke() },
    ) {
        if (m.sessionCardOneLine) {
            // Dense: single row — folder · alias (folder first)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Dense row is one line — always a dot, regardless of statusViz
                // (a Pill has no room for its text here).
                statusDot(Modifier.size(8.dp), CRStatusViz.Dot)
                NameAndDetail(serverName, Modifier.weight(1f)) {
                    Text(
                        if (alias != null) "$folderBasename · $alias" else folderBasename,
                        style = CRType.cardTitle,
                        color = c.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                pill?.invoke()
                badge?.let { Pill(text = it, singleLine = true) }
                Text(
                    trailingTime,
                    style = CRType.monoTiny,
                    color = c.textDim,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        } else {
            // Regular / Compact: folder as title, alias as subtitle secondary. In a Column: CRCard itself is a Box.
            Column(Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ServerGlyph(name = serverName, modifier = Modifier.size(36.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            folderBasename,
                            style = CRType.cardTitle,
                            color = c.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        pill?.invoke()
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        buildString {
                            append(serverName)
                            if (alias != null) { append(" · "); append(alias) }
                        },
                        style = CRType.mono,
                        color = c.textDim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    badge?.let { Pill(text = it, modifier = Modifier.padding(top = 4.dp), singleLine = true) }
                }

                Column(horizontalAlignment = Alignment.End) {
                    statusDot(Modifier, null)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        trailingTime,
                        style = CRType.monoTiny,
                        color = c.textDim,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            extraContent?.invoke()
            }
        }
    }
}

/**
 * One line of a dense card: [name] at the start, [detail] at the end. A text is cut only when the two do not fit
 * together; then [detail] keeps at most [DETAIL_SHARE] of the line, or what the name leaves if that is more.
 */
@Composable
private fun NameAndDetail(detail: String, modifier: Modifier, name: @Composable () -> Unit) {
    val c = CRTheme.colors
    Layout(
        content = {
            Box { name() }
            Text(detail, style = CRType.monoTiny, color = c.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        modifier = modifier,
    ) { (first, second), constraints ->
        val width = constraints.maxWidth
        val room = (width - 8.dp.roundToPx()).coerceAtLeast(0)
        val left = room - first.maxIntrinsicWidth(constraints.maxHeight)
        val end = second.measure(Constraints(maxWidth = maxOf(left, (room * DETAIL_SHARE).toInt())))
        val start = first.measure(Constraints(maxWidth = room - end.width))
        val height = maxOf(start.height, end.height)
        layout(width, height) {
            start.placeRelative(0, (height - start.height) / 2)
            end.placeRelative(width - end.width, (height - end.height) / 2)
        }
    }
}

private const val DETAIL_SHARE = 0.35f

// ── Mode pill (compact, uppercase label) ─────────────────────────────────────

@Composable
private fun ModePillSmall(mode: ClaudeMode) {
    val c = CRTheme.colors
    val (bg, fg, label) = when (mode) {
        ClaudeMode.YOLO        -> Triple(c.tintRed,    c.modeYolo,   "YOLO")
        ClaudeMode.AUTO        -> Triple(c.tintAccent, c.modeAuto,   "AUTO")
        ClaudeMode.PLAN        -> Triple(c.tintPurple, c.modePlan,   "PLAN")
        ClaudeMode.AUTO_ACCEPT -> Triple(c.tintGreen,  c.modeAuto,   "EDIT")
        ClaudeMode.NORMAL      -> Triple(c.surface2,   c.modeNormal, "NORM")
    }
    Pill(text = label, background = bg, foreground = fg, singleLine = true)
}

@Composable
private fun YoloPillSmall() {
    val c = CRTheme.colors
    Pill(text = "YOLO", background = c.tintRed, foreground = c.modeYolo, singleLine = true)
}

// ── Server launcher card ──────────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ServerLauncherCard(
    server: SshServer,
    activeSessionCount: Int = 0,
    health: ServerHealth = ServerHealth.UNKNOWN,
    onConnect: () -> Unit,
    onConnectFolder: ((String) -> Unit)? = null,
    onQuickConnect: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    onEdit: () -> Unit,
    onDuplicate: (() -> Unit)? = null,
    onDelete: () -> Unit,
    onToggleFavorite: (() -> Unit)? = null,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics

    // Long-press opens the context menu on mobile; otherwise it falls back to
    // Quick Connect (desktop's old press-and-hold gesture / its buttons).
    // Desktop reaches the actual context menu via right-click instead, wired
    // below with secondaryClick — onLongPress itself is no longer mobile-gated
    // by the caller, so it must be gated here to keep this fallback intact.
    val mobileLongClick = if (isMobile) onLongPress else null
    val longClick = mobileLongClick ?: onQuickConnect
    val clickModifier = if (longClick != null) {
        Modifier.combinedClickable(onClick = onConnect, onLongClick = longClick)
    } else {
        Modifier.clickable(onClick = onConnect)
    }.secondaryClick(enabled = onLongPress != null) { onLongPress?.invoke() }

    CRCard(modifier = clickModifier) {
        if (m.sessionCardOneLine) {
            // Dense layout
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ServerHealthDot(health)
                ServerGlyph(name = server.name, modifier = Modifier.size(18.dp))
                NameAndDetail(server.displayAddress, Modifier.weight(1f)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            server.name,
                            style = CRType.cardTitle,
                            color = c.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (server.favorite) Text("★", color = c.working, style = CRType.bodyDim)
                    }
                }
                if (health == ServerHealth.OFFLINE) {
                    Text("offline", style = CRType.monoTiny, color = c.disconnected, maxLines = 1, softWrap = false)
                }
                if (activeSessionCount > 0) {
                    Pill(
                        text = "$activeSessionCount",
                        background = c.tintGreen,
                        foreground = c.ready,
                        singleLine = true,
                    )
                }
                // Edit (server settings) — the dense layout previously had no
                // way to reach it, so long-press (quick connect) was the only
                // gesture and editing was impossible.
                IconButton(onClick = onEdit, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit", tint = c.textDim, modifier = Modifier.size(15.dp))
                }
                OutlinedButton(
                    onClick = onConnect,
                    modifier = Modifier.height(28.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text("▶", style = CRType.monoTiny, color = c.accent)
                }
            }
        } else {
            // Regular / Compact layout
            val actions: @Composable () -> Unit = {
                if (onToggleFavorite != null) {
                    IconButton(onClick = onToggleFavorite, modifier = Modifier.size(32.dp)) {
                        Text(
                            if (server.favorite) "★" else "☆",
                            color = if (server.favorite) c.working else c.textDim,
                        )
                    }
                }
                OutlinedButton(
                    onClick = { onConnect() },
                    modifier = Modifier.height(32.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                ) {
                    Text("Connect", style = CRType.bodyDim, color = c.accent)
                }
                IconButton(onClick = onEdit, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit", tint = c.textDim, modifier = Modifier.size(16.dp))
                }
                if (onDuplicate != null) {
                    IconButton(onClick = onDuplicate, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.Add, contentDescription = "Duplicate", tint = c.textDim, modifier = Modifier.size(16.dp))
                    }
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete", tint = c.textDim, modifier = Modifier.size(16.dp))
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Beside each other the controls take ~230 dp: on a phone that is the name's room, so they go below it.
            val wide = maxWidth >= 480.dp
            Column(Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ServerGlyph(name = server.name, modifier = Modifier.size(36.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ServerHealthDot(health)
                        Text(
                            server.name,
                            style = CRType.cardTitle,
                            color = c.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (server.favorite) {
                            Text("★", color = c.working, style = CRType.bodyDim)
                        }
                        if (activeSessionCount > 0) {
                            Pill(
                                text = "$activeSessionCount live",
                                background = c.tintGreen,
                                foreground = c.ready,
                                singleLine = true,
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Row {
                        Text(
                            server.displayAddress,
                            style = CRType.mono,
                            color = c.textDim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        val state = when (health) {
                            ServerHealth.OFFLINE -> " · offline" to c.disconnected
                            ServerHealth.CHECKING -> " · checking…" to c.textDim
                            else -> null
                        }
                        state?.let { (text, color) -> Text(text, style = CRType.mono, color = color, maxLines = 1, softWrap = false) }
                    }
                }

                if (wide) actions()
            }
            if (!wide) {
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) { actions() }
            }

            // Recent folders chips
            if (server.recentFolders.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    server.recentFolders.take(3).forEach { folder ->
                        val label = folder.trimEnd('/').substringAfterLast('/').ifBlank { folder }
                        val shape = RoundedCornerShape(6.dp)
                        Text(
                            label,
                            style = CRType.mono,
                            color = c.textDim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .widthIn(max = 200.dp)
                                .clip(shape)
                                .background(c.surface2)
                                .border(1.dp, c.border, shape)
                                .clickable { if (onConnectFolder != null) onConnectFolder(folder) else onConnect() }
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }
            }
            }
        }
    }
}

/**
 * Small colored reachability dot for a server, mirroring the session activity
 * dot styling. ONLINE→green, OFFLINE→red, CHECKING→amber, UNKNOWN→dim grey.
 */
@Composable
private fun ServerHealthDot(health: ServerHealth) {
    val c = CRTheme.colors
    val color: Color = when (health) {
        ServerHealth.ONLINE -> c.ready
        ServerHealth.OFFLINE -> c.disconnected
        ServerHealth.CHECKING -> c.working
        ServerHealth.UNKNOWN -> c.idle
    }
    Box(
        Modifier
            .semantics { contentDescription = health.name.lowercase() }
            .size(8.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(color),
    )
}

// ── Remote session card ───────────────────────────────────────────────────────

@Composable
private fun RemoteSessionCard(
    remote: RemoteSession,
    onClick: () -> Unit,
    priority: Boolean = false,
    /** Tapping the ★/☆ marks or unmarks it (a session with no tab here has no context menu). */
    onTogglePriority: (() -> Unit)? = null,
) {
    val c = CRTheme.colors
    val parsed = TmuxNameParser.parse(remote.tmuxSession.name, remote.server.name)
    val alias = parsed.alias.ifBlank { null }

    SessionRow(
        serverName = remote.server.name,
        folderBasename = parsed.folder,
        alias = alias,
        pill = {
            PriorityStar(priority, onTogglePriority)
            if (parsed.isYolo) YoloPillSmall()
            if (remote.tmuxSession.attached) Pill(text = "attached", background = c.surface2, foreground = c.textDim, singleLine = true)
        },
        statusDot = { mod, viz ->
            // All that is known without a tab: it runs. "Ready" is about Claude, not about somebody being attached.
            StatusIndicator(status = CRStatus.Idle, modifier = mod, viz = viz ?: CRTheme.statusViz)
        },
        trailingTime = remote.durationText,
        onClick = onClick,
    )
}
