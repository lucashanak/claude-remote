@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.clauderemote.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.RemoteSession
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.service.ReplyGuard
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.Segmented
import com.clauderemote.ui.components.color
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Přehled and Čeká (F0); Úkoly and Jarvis (F3). */
internal enum class VelinTab { PREHLED, CEKA, UKOLY, JARVIS }

internal fun VelinState.crStatus(): CRStatus = when (this) {
    VelinState.APPROVAL, VelinState.QUESTION -> CRStatus.Approval
    VelinState.CRASHED -> CRStatus.Crashed
    VelinState.WORKING -> CRStatus.Working
    VelinState.READY -> CRStatus.Ready
    VelinState.OFFLINE -> CRStatus.Disconnected
    VelinState.IDLE -> CRStatus.Idle
}

/** How long a "už vyřízeno jinde" note stays in the inbox. */
private const val GONE_NOTE_MS = 5_000L

/**
 * Velín (F0): every session at a glance, grouped by project, and an inbox of what waits for the
 * user — built only from what the app already tracks. A reply from the inbox goes through
 * [SessionOrchestrator.sendReplyAsync], the same checked path as Ano/Ne and "Odpovědět" of the
 * notification (ReplyGuard on the phone, the prompt's hook event re-checked on the server).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VelinScreen(
    tabs: List<ClaudeSession>,
    remoteSessions: List<RemoteSession>,
    remoteSessionsLoading: Boolean,
    sessionOrchestrator: SessionOrchestrator,
    accountTags: Map<String, AccountTag>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOpenSession: (ClaudeSession) -> Unit,
    onAttachRemote: (RemoteSession) -> Unit,
    onAccountUsage: () -> Unit,
    /** Ask once whether the app should open here (R16); null hides the strip. */
    onStartOffer: ((Boolean) -> Unit)?,
    /** The top-bar Jarvis button; null hides it. */
    onJarvis: (() -> Unit)? = null,
    /** This device's alert routing (Jarvis tab's switch) and where a change goes. */
    alertRouting: com.clauderemote.session.service.AlertRouting = com.clauderemote.session.service.AlertRouting.PER_SESSION,
    onAlertRouting: (com.clauderemote.session.service.AlertRouting) -> Unit = {},
    /** The tab to open on (the merged Jarvis notification opens the Jarvis tab). */
    initialTab: VelinTab = VelinTab.PREHLED,
    /** Goes up each time something opens the Velín: [initialTab] is shown again even when it is the same one. */
    openSeq: Int = 0,
    /** Drafts and results of the inbox; App keeps them while the Velín is closed. */
    replies: VelinReplies,
    onNotice: (String) -> Unit = {},
    /** "Úkoly a poznámky" of the voice assistant, on top of the overview; null = not shown. */
    voiceTasks: (@Composable () -> Unit)? = null,
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val scope = rememberCoroutineScope()

    val activities by sessionOrchestrator.sessionActivities.collectAsState()
    val shown by sessionOrchestrator.shownPrompts.collectAsState()
    val endedAt by sessionOrchestrator.claudeEndedAt.collectAsState()
    val buckets by sessionOrchestrator.usageBuckets.collectAsState()
    val fiveHour by sessionOrchestrator.sessionUsagePercents.collectAsState()
    val week by sessionOrchestrator.weekUsagePercents.collectAsState()

    // Ages, the crash grace and the transcript's last message are read on this tick: none of them
    // is a flow, and a few seconds of lag in "12 min" costs nothing.
    // Every 5 s while the window has focus (30 s in power saving: ages read in minutes), every 60 s while it does not (still visible on another screen, it keeps
    // ages and crash marks moving, but each tick is a whole-window redraw).
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    val powerSaving = PowerSaving.enabled
    LaunchedEffect(windowFocused, powerSaving) {
        if (windowFocused) now = System.currentTimeMillis()
        while (true) {
            delay(if (!windowFocused) 60_000 else if (powerSaving) 30_000 else 5_000)
            now = System.currentTimeMillis()
        }
    }

    val priorities by sessionOrchestrator.favorites.state.collectAsState()
    val rows = remember(tabs, remoteSessions, activities, shown, endedAt, now, priorities) {
        Velin.rowsOf(
            tabs, remoteSessions, now,
            activityOf = { activities[it] },
            promptKindOf = { shown[it]?.current?.prompt?.kind },
            endedAtOf = { endedAt[it] },
            sinceOf = { sessionOrchestrator.activitySinceMs(it) },
            priorityOf = { serverId, name -> name in priorities[serverId].orEmpty() },
        )
    }
    val inbox = remember(rows, shown, now) {
        Velin.sortInbox(rows.mapNotNull { r ->
            val id = r.sessionId ?: return@mapNotNull null
            val p = shown[id]
            Velin.inboxItemFor(
                sessionId = id,
                title = r.title,
                state = r.state,
                prompt = p?.current?.prompt,
                promptText = p?.current?.text,
                promptAtMs = p?.atMs,
                hookNamed = p?.current?.hookEvent() != null,
                lastAssistantText = if (r.state == VelinState.READY) sessionOrchestrator.lastAssistantText(id) else null,
                readyPrompt = if (r.state == VelinState.READY) sessionOrchestrator.currentPrompt(id) else null,
                sinceMs = r.sinceMs,
            )
        })
    }

    val gone = remember { mutableStateListOf<Pair<InboxItem, Long>>() }
    var previousInbox by remember { mutableStateOf(inbox) }
    LaunchedEffect(inbox) {
        val live = rows.filter { it.sessionId != null && it.state != VelinState.OFFLINE && it.state != VelinState.CRASHED }
            .mapTo(HashSet()) { it.sessionId!! }
        val left = Velin.goneElsewhere(previousInbox, inbox, replies.answeredHere.toSet(), live)
        val t = System.currentTimeMillis()
        left.forEach { gone.add(it to t + GONE_NOTE_MS) }
        replies.inboxIs(inbox.mapTo(HashSet()) { it.wait })
        previousInbox = inbox
    }
    LaunchedEffect(tabs) { replies.keepOnly(tabs.mapTo(HashSet()) { it.id }) }
    LaunchedEffect(gone.size) {
        while (gone.isNotEmpty()) {
            delay(1_000)
            val t = System.currentTimeMillis()
            gone.removeAll { it.second <= t }
        }
    }

    fun answer(item: InboxItem, reply: ReplyGuard.Reply, text: String) {
        // The orchestrator's scope, not this screen's: leaving the Velín mid-exec must not cancel
        // a reply whose keys may already be on their way.
        replies.answer(item, reply) { done -> sessionOrchestrator.sendReplyAsync(item.sessionId, item.prompt, reply, text, done) }
    }

    var tab by remember(initialTab, openSeq) { mutableStateOf(initialTab) }
    val feed by sessionOrchestrator.jarvisAlerts.state.collectAsState()
    val undoing by sessionOrchestrator.jarvisUndoInFlight.state.collectAsState()
    val jarvis = remember(sessionOrchestrator) {
        JarvisPanelState({ sessionOrchestrator.installId }) { server, cmd, totalMs -> sessionOrchestrator.jarvisRun(server, cmd, totalMs) }
    }
    val jarvisServer = remember(tabs, remoteSessions, feed.serverId) { sessionOrchestrator.jarvisServer(tabs, remoteSessions) }
    val expandedTasks = remember { mutableStateListOf<String>() }
    // Reads on entering a tab (and the refresh below): Jarvis' state changes on his schedule, not the app's.
    LaunchedEffect(tab, jarvisServer?.id) {
        when (tab) {
            VelinTab.UKOLY -> jarvis.loadTasks(jarvisServer)
            VelinTab.JARVIS -> {
                jarvis.noteNews(feed.pending + feed.said) // read right here
                jarvis.loadJarvis(jarvisServer)
            }
            else -> {}
        }
    }
    // Something new from Jarvis while his tab is open: a proposal may have come with it. In the screen's scope, since
    // acknowledging the alert below changes this effect's key right away.
    LaunchedEffect(tab, feed.pending, feed.said) {
        if (tab == VelinTab.JARVIS) scope.launch { jarvis.onNews(feed.pending + feed.said, jarvisServer) }
    }
    // The Jarvis tab shows what was pending when it opened and what came since; being shown is being seen, but only
    // while the user is at the device (a minimized desktop window shows nobody anything). `now` re-checks presence.
    LaunchedEffect(tab, feed.pending, feed.said, now) {
        if (tab != VelinTab.JARVIS) return@LaunchedEffect
        // F5c: what he said in his own words is listed whether or not it was seen elsewhere; newest on top
        jarvis.recentAlerts = JarvisPanelState.mergeRecent(feed.pending, feed.said, jarvis.recentAlerts)
        if (feed.pending.isNotEmpty()) sessionOrchestrator.jarvisAlerts.acknowledgeIfPresent()
    }
    val refresh: () -> Unit = {
        onRefresh()
        when (tab) {
            VelinTab.UKOLY -> scope.launch { jarvis.taskMail.clear(); jarvis.loadTasks(jarvisServer) }
            VelinTab.JARVIS -> scope.launch { jarvis.loadJarvis(jarvisServer) }
            else -> {}
        }
    }
    val openTmux: (String?, String) -> Unit = { serverId, tmux ->
        if (!openTmuxTarget(tabs, remoteSessions, serverId, tmux, onOpenSession, onAttachRemote)) {
            onNotice(if (remoteSessionsLoading) "Seznam sessions se ještě načítá, zkus to za chvíli" else "Session ${shortName(tmux)} už neběží")
        }
    }
    val tabsById = remember(tabs) { tabs.associateBy { it.id } }
    val remotesByKey = remember(remoteSessions) {
        remoteSessions.associateBy { "remote:${it.server.id}:${it.tmuxSession.name}" }
    }
    val open: (VelinRow) -> Unit = { r ->
        val s = r.sessionId?.let { tabsById[it] }
        if (s != null) onOpenSession(s) else remotesByKey[r.key]?.let(onAttachRemote)
    }

    // The waiting item tapped in the overview: scrolled to once Čeká is the list (the tabs share one LazyColumn).
    val listState = rememberLazyListState()
    var showItem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(tab, showItem) {
        val key = showItem ?: return@LaunchedEffect
        if (tab != VelinTab.CEKA) return@LaunchedEffect
        val at = inbox.indexOfFirst { it.key == key }
        if (at >= 0) listState.scrollToItem(at)
        showItem = null
    }

    Scaffold(
        containerColor = c.bg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = c.surface,
                    titleContentColor = c.text,
                    navigationIconContentColor = c.textDim,
                ),
                title = { Text("Velín", style = CRType.cardTitle) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Zpět", tint = c.textDim)
                    }
                },
                actions = {
                    if (onJarvis != null) {
                        JarvisButton(onJarvis = onJarvis, onVelin = null, tint = c.accent, size = 48.dp, iconSize = 22.dp)
                    }
                    IconButton(onClick = refresh) {
                        Icon(Icons.Default.Refresh, "Obnovit", tint = c.textDim)
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
        Column(
            Modifier.padding(start = m.sectionPad, end = m.sectionPad, top = 8.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(m.cardGap),
        ) {
            if (onStartOffer != null) StartOfferStrip(onStartOffer)
            Segmented(
                options = VelinTab.entries.toList(),
                selected = tab,
                onSelect = { tab = it },
                label = {
                    when (it) {
                        VelinTab.PREHLED -> "Přehled"
                        VelinTab.CEKA -> "Čeká ${inbox.size}"
                        VelinTab.UKOLY -> "Úkoly"
                        VelinTab.JARVIS -> if (feed.pending.isEmpty()) "Jarvis" else "Jarvis ${feed.pending.size}"
                    }
                },
            )
        }
        if (tab == VelinTab.JARVIS) {
            JarvisPane(
                state = jarvis, feed = feed, routing = alertRouting, onRouting = onAlertRouting,
                server = jarvisServer, orch = sessionOrchestrator, scope = scope,
                onRefresh = { onRefresh(); jarvis.loadJarvis(jarvisServer) },
                jarvisTab = jarvisTabOf(tabs, feed.serverId), now = now,
                onOpenTmux = { sid, t -> openTmux(sid, t) },
                onOpenJarvis = onJarvis,
                undoing = undoing,
                onUndoClose = { al -> al.tmux?.let { t -> sessionOrchestrator.jarvisUndoRequests.value = com.clauderemote.session.JarvisUndoRequest(al.serverId, t) } },
                modifier = Modifier.padding(start = m.sectionPad, end = m.sectionPad, bottom = 8.dp),
            )
        } else
        PullToRefreshBox(
            isRefreshing = remoteSessionsLoading || (tab == VelinTab.UKOLY && jarvis.tasksLoading),
            onRefresh = refresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = m.sectionPad, end = m.sectionPad, top = 4.dp, bottom = 48.dp),
                verticalArrangement = Arrangement.spacedBy(m.cardGap),
            ) {
                when (tab) {
                    VelinTab.PREHLED -> {
                      if (voiceTasks != null) item(key = "voice_tasks") { voiceTasks() }
                      overview(
                        rows = rows, inbox = inbox, tabs = tabs, now = now, loading = remoteSessionsLoading,
                        accountTags = accountTags,
                        usageOf = { serverId, slug ->
                            val key = sessionOrchestrator.usageKeyFor(serverId, slug)
                            val b = buckets[key].orEmpty()
                            val five = b.firstOrNull { it.key == com.clauderemote.model.UsageBucket.KEY_FIVE_HOUR }?.percent ?: fiveHour[key]
                            val wk = b.firstOrNull { it.key == com.clauderemote.model.UsageBucket.KEY_SEVEN_DAY }?.percent ?: week[key]
                            five to wk
                        },
                        onOpen = open,
                        onShowInbox = { key -> tab = VelinTab.CEKA; showItem = key },
                        onAccountUsage = onAccountUsage,
                      )
                    }
                    VelinTab.CEKA -> inboxList(
                        inbox = inbox, gone = gone.map { it.first }, now = now, replies = replies,
                        rest = Velin.restOf(rows, inbox.size, remoteSessionsLoading, inbox = true),
                        onAnswer = ::answer,
                        onOpen = { id -> tabsById[id]?.let(onOpenSession) },
                    )
                    VelinTab.UKOLY -> tasksList(
                        state = jarvis, now = now, expanded = expandedTasks.toSet(),
                        onToggle = { t ->
                            if (!expandedTasks.remove(t.id)) {
                                expandedTasks.add(t.id)
                                if (t.id !in jarvis.taskMail) scope.launch { jarvis.loadTaskMail(jarvisServer, t.id) }
                            }
                        },
                        onOpenTarget = { tmux -> openTmux(jarvisServer?.id, tmux) },
                    )
                    VelinTab.JARVIS -> {}
                }
            }
        }
        }
    }
}

@Composable
private fun StartOfferStrip(onAnswer: (Boolean) -> Unit) {
    val c = CRTheme.colors
    CRCard(background = c.tintAccent) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Otevírat aplikaci rovnou tady?", style = CRType.bodyDim, color = c.text, modifier = Modifier.weight(1f))
            TextButton(onClick = { onAnswer(true) }) { Text("Ano", color = c.accent) }
            TextButton(onClick = { onAnswer(false) }) { Text("Ne", color = c.textDim) }
        }
    }
}

// ── Přehled ────────────────────────────────────────────────────────────────

private fun androidx.compose.foundation.lazy.LazyListScope.overview(
    rows: List<VelinRow>,
    inbox: List<InboxItem>,
    tabs: List<ClaudeSession>,
    now: Long,
    loading: Boolean,
    accountTags: Map<String, AccountTag>,
    usageOf: (serverId: String, slug: String?) -> Pair<Int?, Int?>,
    onOpen: (VelinRow) -> Unit,
    /** With the key of the item to show, null = the whole inbox. */
    onShowInbox: (String?) -> Unit,
    onAccountUsage: () -> Unit,
) {
    // One line per login in play (server + account of the open tabs): what the pollers have
    // already published, no fetch of its own (the endpoint's quota is shared, see AccountUsageScreen).
    val logins = tabs.map { it.server.id to it.accountSlug?.ifBlank { null } }.distinct()
    if (logins.isNotEmpty()) {
        item(key = "usage") {
            CRCard(modifier = Modifier.clickable(onClick = onAccountUsage)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    logins.forEach { (serverId, slug) ->
                        val (five, wk) = usageOf(serverId, slug)
                        val tag = accountTags[slug ?: com.clauderemote.model.ClaudeAccount.DEFAULT_SLUG]
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (tag != null) AccountTagChip(tag)
                            else Text(slug ?: "default", style = CRType.monoTiny, color = CRTheme.colors.textDim)
                            if (five != null) MiniBar("5h", five)
                            if (wk != null) MiniBar("7d", wk)
                            if (five == null && wk == null) Text("bez dat", style = CRType.monoTiny, color = CRTheme.colors.textDim)
                        }
                    }
                }
            }
        }
    }

    item(key = "rollup") { RollupLine(Velin.rollup(rows), if (rows.isEmpty() && loading) null else Velin.restOf(rows, inbox.size, loading, inbox = false)) }

    if (inbox.isNotEmpty()) {
        item(key = "waiting_header") {
            SectionHeader("Čeká na tebe · ${inbox.size}", trailing = "vše ›", onTrailing = { onShowInbox(null) })
        }
        items(inbox.take(3), key = { "w_" + it.key }) { item ->
            val glyph = if (item.kind == InboxKind.PERMISSION) VelinState.APPROVAL.glyph else VelinState.QUESTION.glyph
            Row(
                Modifier.fillMaxWidth().clickable { onShowInbox(item.key) }.padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(glyph, style = CRType.mono, color = CRTheme.colors.approval)
                Text(item.title, style = CRType.cardTitle, color = CRTheme.colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp))
                Text(item.text.ifBlank { "—" }, style = CRType.bodyDim, color = CRTheme.colors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(Velin.formatAge(item.sinceMs, now), style = CRType.monoTiny, color = CRTheme.colors.textDim)
            }
        }
    }

    if (rows.isEmpty()) {
        item(key = "empty") {
            CRCard {
                Text(if (loading) "Načítám sessions…" else "Žádné sessions. Připoj server.", style = CRType.bodyDim, color = CRTheme.colors.textDim)
            }
        }
        return
    }

    Velin.projects(rows).forEach { project ->
        item(key = "p_" + project.key) { ProjectBlock(project, now, accountTags, onOpen) }
    }
}

@Composable
private fun RollupLine(rollup: List<Pair<VelinState, Int>>, rest: Velin.Rest?) {
    val c = CRTheme.colors
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (rest != null) Text(rest.text, style = CRType.monoTiny, color = if (rest.known) c.ready else c.textDim)
        rollup.forEach { (state, n) ->
            Text("${state.glyph} $n ${state.label}", style = CRType.monoTiny, color = state.crStatus().color())
        }
    }
}

@Composable
private fun SectionHeader(
    title: String, trailing: String? = null, onTrailing: (() -> Unit)? = null, onClick: (() -> Unit)? = null,
    /** After the title, never squeezed by it: a long title is the one that gets cut. */
    extra: @Composable RowScope.() -> Unit = {},
    /** At the right edge. */
    end: @Composable () -> Unit = {},
) {
    val c = CRTheme.colors
    Row(
        Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(onClick = onClick) else it }.padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title.uppercase(), style = CRType.sectionH, color = c.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            extra()
        }
        end()
        if (trailing != null && onTrailing != null) {
            TextButton(onClick = onTrailing) { Text(trailing, style = CRType.bodyDim, color = c.textDim) }
        }
    }
}

@Composable
private fun ProjectBlock(project: VelinProject, now: Long, accountTags: Map<String, AccountTag>, onOpen: (VelinRow) -> Unit) {
    val c = CRTheme.colors
    // Collapsing is explicit only (SessionGrouping's rule): nothing folds by itself, except that a
    // project's idle rows sit behind one "• N nečinných" line until opened.
    var collapsed by remember(project.key) { mutableStateOf(false) }
    var idleOpen by remember(project.key) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        SectionHeader(
            title = project.label,
            onClick = { collapsed = !collapsed },
            extra = {
                Text("· ${project.rows.size}", style = CRType.sectionH, color = c.textDim)
                project.rollup.filter { it.first != VelinState.IDLE }.forEach { (s, n) ->
                    Text("${s.glyph}$n", style = CRType.monoTiny, color = s.crStatus().color())
                }
            },
            end = { Text(if (collapsed) "▸" else "▾", style = CRType.monoTiny, color = c.textDim) },
        )
        if (collapsed) return@Column
        val (idle, active) = Velin.splitIdle(project.rows)
        active.forEach { SessionLine(it, now, accountTags, onOpen) }
        if (idle.isNotEmpty()) {
            val single = active.isEmpty() && idle.size == 1
            if (idleOpen && !single) IdleToggle("${VelinState.IDLE.glyph} skrýt nečinné") { idleOpen = false }
            if (idleOpen || single) {
                idle.forEach { SessionLine(it, now, accountTags, onOpen) }
            } else {
                IdleToggle("${VelinState.IDLE.glyph} … ${Velin.idleCount(idle.size)} ›") { idleOpen = true }
            }
        }
    }
}

@Composable
private fun IdleToggle(text: String, onClick: () -> Unit) = Text(
    text, style = CRType.monoTiny, color = CRTheme.colors.idle,
    modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp, horizontal = 4.dp),
)

@Composable
private fun SessionLine(row: VelinRow, now: Long, accountTags: Map<String, AccountTag>, onOpen: (VelinRow) -> Unit) {
    val c = CRTheme.colors
    val color = row.state.crStatus().color()
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable { onOpen(row) }.padding(vertical = 6.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(row.state.glyph, style = CRType.mono, color = color)
        Text(row.title, style = CRType.cardTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        PriorityStar(row.priority, onToggle = null)
        row.accountKey?.let { accountTags[it] }?.let { AccountTagChip(it) }
        Text(if (row.sessionId == null) "není otevřená" else row.state.label, style = CRType.bodyDim, color = if (row.sessionId == null) c.textDim else color)
        Text(Velin.formatAge(row.sinceMs, now), style = CRType.monoTiny, color = c.textDim, modifier = Modifier.widthIn(min = 44.dp))
    }
}

// ── Čeká ───────────────────────────────────────────────────────────────────

private fun androidx.compose.foundation.lazy.LazyListScope.inboxList(
    inbox: List<InboxItem>,
    gone: List<InboxItem>,
    now: Long,
    replies: VelinReplies,
    rest: Velin.Rest?,
    onAnswer: (InboxItem, ReplyGuard.Reply, String) -> Unit,
    onOpen: (String) -> Unit,
) {
    if (rest != null && gone.isEmpty()) {
        item(key = "inbox_empty") {
            CRCard {
                Text(rest.text, style = CRType.cardTitle, color = if (rest.known) CRTheme.colors.ready else CRTheme.colors.textDim)
            }
        }
    }
    items(inbox, key = { "i_" + it.key }) { item ->
        InboxCard(item, now, replies, onAnswer, onOpen)
    }
    items(gone, key = { "g_" + it.key }) { item ->
        CRCard {
            Text("${item.title}: už vyřízeno jinde", style = CRType.bodyDim, color = CRTheme.colors.textDim)
        }
    }
}

@Composable
private fun InboxCard(
    item: InboxItem,
    now: Long,
    replies: VelinReplies,
    onAnswer: (InboxItem, ReplyGuard.Reply, String) -> Unit,
    onOpen: (String) -> Unit,
) {
    val c = CRTheme.colors
    val outcome = replies.outcomes[item.wait]
    val busy = outcome == ReplyOutcome.Sending || outcome == ReplyOutcome.Sent
    CRCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(item.title, style = CRType.cardTitle, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(Velin.formatAge(item.sinceMs, now), style = CRType.monoTiny, color = c.textDim)
            }
            val glyph = when (item.kind) {
                InboxKind.PERMISSION -> VelinState.APPROVAL.glyph
                InboxKind.QUESTION -> VelinState.QUESTION.glyph
                InboxKind.STOP_QUESTION -> VelinState.READY.glyph
            }
            when (item.kind) {
                InboxKind.QUESTION -> {
                    val questions = Velin.parseAsk(item.text)
                    if (questions.isEmpty()) PromptText(glyph, "Otázka (text neznámý)")
                    questions.forEach { q ->
                        PromptText(glyph, q.question)
                        if (q.options.isNotEmpty()) {
                            // The labels only, for reading: picking one means moving the selector,
                            // which no checked reply path does.
                            Text("volby: " + q.options.joinToString(" · "), style = CRType.bodyDim, color = c.textDim)
                        }
                    }
                }
                InboxKind.PERMISSION -> PromptText(glyph, item.text.ifBlank { "Povolení (text neznámý)" }, cut = Velin.looksCut(item.text))
                InboxKind.STOP_QUESTION -> PromptText(glyph, item.text)
            }
            val approval = Velin.approvalMode(item)
            val risky = item.kind == InboxKind.PERMISSION && item.risk?.risky != false
            if (risky) {
                Text("⚠ RIZIKOVÉ — ${item.risk?.reason ?: "neznámý příkaz"}", style = CRType.monoTiny, color = c.approval)
            }
            when (outcome) {
                ReplyOutcome.Sending -> Text("odesílám…", style = CRType.bodyDim, color = c.textDim)
                ReplyOutcome.Sent -> Text("odesláno · čekám na potvrzení", style = CRType.bodyDim, color = c.ready)
                is ReplyOutcome.Refused -> Text(outcome.why.message, style = CRType.bodyDim, color = c.disconnected)
                null -> {}
            }
            if (item.prompt == null) {
                Text("Odpověď jen v aplikaci — dialog nepotvrdil žádný hook.", style = CRType.bodyDim, color = c.textDim)
            }
            if (approval == ApprovalMode.NO_ONLY) {
                Text("Povolit jde jen v session: odsud nejde ověřit, na co se Claude ptá.", style = CRType.bodyDim, color = c.textDim)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (approval != ApprovalMode.NONE) {
                    OutlinedButton(enabled = !busy, onClick = { onAnswer(item, ReplyGuard.Reply.APPROVE, "n") }) {
                        Text(if (approval == ApprovalMode.HOLD) "Zamítnout" else "Ne")
                    }
                    when (approval) {
                        ApprovalMode.HOLD ->
                            HoldToConfirmButton("Podržet pro schválení", enabled = !busy) { onAnswer(item, ReplyGuard.Reply.APPROVE, "y") }
                        ApprovalMode.TAP ->
                            Button(enabled = !busy, onClick = { onAnswer(item, ReplyGuard.Reply.APPROVE, "y") }) { Text("Ano") }
                        ApprovalMode.NO_ONLY, ApprovalMode.NONE -> {}
                    }
                }
                TextButton(onClick = { onOpen(item.sessionId) }) { Text("Otevřít ›", color = c.accent) }
            }
            if (item.prompt != null && item.kind != InboxKind.PERMISSION) {
                TextReply(
                    text = replies.draft(item), onText = { replies.setDraft(item, it) },
                    leftover = if (busy) null else replies.leftover(item), onLeftover = { replies.takeLeftover(item) },
                    enabled = !busy,
                ) { text -> onAnswer(item, ReplyGuard.Reply.TEXT, text) }
            }
        }
    }
}

@Composable
internal fun PromptText(glyph: String, text: String, /** The end may be missing already in what the hook sent. */ cut: Boolean = false) {
    val c = CRTheme.colors
    var expanded by remember(text) { mutableStateOf(false) }
    var overflows by remember(text) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(glyph, style = CRType.mono, color = c.approval)
        Column {
            Text(
                text, style = CRType.mono, color = c.text, maxLines = if (expanded) Int.MAX_VALUE else 6, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow },
            )
            if (overflows && !expanded) TextButton(onClick = { expanded = true }, contentPadding = PaddingValues(0.dp)) { Text("Zobrazit celé", color = c.accent) }
            if (cut) Text("zkráceno, celé v terminálu", style = CRType.monoTiny, color = c.textDim)
        }
    }
}

@Composable
private fun TextReply(
    text: String, onText: (String) -> Unit,
    /** An unsent answer to an earlier question of this session. */
    leftover: String?, onLeftover: () -> Unit,
    enabled: Boolean, onSend: (String) -> Unit,
) {
    val c = CRTheme.colors
    if (leftover != null) {
        TextButton(onClick = onLeftover, contentPadding = PaddingValues(0.dp)) {
            Text("Vložit rozepsané: „$leftover“", style = CRType.bodyDim, color = c.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = onText,
            enabled = enabled,
            placeholder = { Text("Odpověď pro Claude…", style = CRType.bodyDim, color = c.textDim) },
            textStyle = CRType.bodyDim.copy(color = c.text),
            singleLine = false,
            maxLines = 4,
            modifier = Modifier.weight(1f),
        )
        TextButton(enabled = enabled && text.isNotBlank(), onClick = { onSend(text.trim()) }) {
            Text("Odeslat", color = if (enabled && text.isNotBlank()) c.accent else c.textDim)
        }
    }
}
