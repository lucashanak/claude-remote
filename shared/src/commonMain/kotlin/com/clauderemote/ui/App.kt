package com.clauderemote.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import com.clauderemote.model.ClaudeMode
import com.clauderemote.ui.theme.CRType
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import com.clauderemote.connection.TmuxManager
import com.clauderemote.model.*
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.takeEach
import com.clauderemote.session.service.crp.layer.CrpFirst
import com.clauderemote.session.service.crp.layer.TaggedExec
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.ServerStorage
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.util.FileLogger
import com.clauderemote.util.UpdateChecker
import com.clauderemote.util.UpdateInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Screen {
    LAUNCHER, CONNECT, TERMINAL, SETTINGS, LOG_VIEWER, USAGE_DASHBOARD, HISTORY, ACCOUNTS,
    ACCOUNT_USAGE, VELIN, VOICE_TASKS, WIKI, DIRECT_CONNECTION,
}

@Composable
fun App(
    serverStorage: ServerStorage,
    appSettings: AppSettings,
    tabManager: TabManager,
    sessionOrchestrator: SessionOrchestrator,
    // Multi-account: per-(server, folder) account policy. Constructed the
    // same way as serverStorage/appSettings (wrapping the platform `prefs`) —
    // see MainActivity.kt / Main.kt.
    folderPolicyStorage: com.clauderemote.storage.FolderPolicyStorage,
    accountColorStorage: com.clauderemote.storage.AccountColorStorage,
    appVersion: String = "1.0.0",
    onInstallUpdate: ((ByteArray, UpdateInfo) -> Unit)? = null,
    onGetCurrentApk: (() -> ByteArray)? = null,
    onShareLog: ((String) -> Unit)? = null,
    onTestNotification: (() -> Unit)? = null,
    // Whether the OS has notifications for this app switched off — surfaced as
    // a warning row in Settings. Android wires this; desktop keeps the default.
    notificationsBlocked: () -> Boolean = { false },
    // A notification setting changed. Android pushes it to the watch at once,
    // which otherwise learns it only from the next routine session push.
    onNotificationSettingsChange: () -> Unit = {},
    onTerminalScreenVisible: (() -> Unit)? = null,
    onPickKeyFile: ((callback: (String) -> Unit) -> Unit)? = null,
    onImportServers: (() -> Unit)? = null,
    onPickFile: ((callback: (List<Pair<ByteArray, String>>) -> Unit) -> Unit)? = null,
    /** The phone's camera, gallery and files, for a session; the platform puts what comes back into its draft. */
    onAttach: ((sessionId: String, com.clauderemote.session.AttachKind) -> Unit)? = null,
    onSaveFile: ((bytes: ByteArray, suggestedName: String) -> Unit)? = null,
    onOpenUrl: ((String) -> Unit)? = null,
    onApplyFontSize: ((Int) -> Unit)? = null,
    sshKeyManager: com.clauderemote.connection.SshKeyManager? = null,
    /** Android: puts the app away as the Home button does; the activity and its connections live on. */
    hideApp: (() -> Unit)? = null,
    onInvertColorsChanged: ((Boolean) -> Unit)? = null,
    terminalScrolledUp: Boolean = false,
    terminalPendingOutput: Boolean = false,
    onJumpToLatest: (() -> Unit)? = null,
    terminalContent: @Composable (modifier: Modifier) -> Unit,
    // #75: keep emulator composed under the Chat overlay so screenReader works in
    // Chat. Android single-pane passes true; desktop stays false (SwingPanel bleeds
    // through a Compose overlay).
    composeTerminalUnderTranscript: Boolean = false,
    /** Physical keyboard attached — enables keyboard mode in landscape. Android only. */
    hardwareKeyboard: Boolean = false,
    /** Shortcuts the platform caught before Compose did (Android terminal view hook). */
    externalShortcuts: kotlinx.coroutines.flow.Flow<AppShortcut>? = null,
    /** Keyboard mode started/stopped on the terminal screen (Android: system bars). */
    onKeyboardModeChange: ((Boolean) -> Unit)? = null,
    /** Move keyboard focus into the terminal view; false while it doesn't exist yet. */
    onFocusTerminal: (() -> Boolean)? = null,
    tabFocus: TabFocus? = null,
    /**
     * Quick-access requests from outside the composition (Android launcher shortcuts and the quick-settings tile):
     * App takes each non-null value, sets it back to null and opens Jarvis or the Velín. A StateFlow, so a request
     * made before the first composition (a cold start) waits here instead of being dropped.
     */
    quickAccessRequests: kotlinx.coroutines.flow.MutableStateFlow<com.clauderemote.session.QuickTarget?>? = null,
    /** The session of a tapped or clicked notification, once its tab exists: taken once, like [quickAccessRequests]. */
    openSessionRequests: kotlinx.coroutines.flow.MutableStateFlow<String?>? = null,
    /** This session's terminal is on screen with the app in front, so its alert has been seen. */
    onSessionShown: ((String) -> Unit)? = null,
    /** The voice assistant, one per process; null = this build has none. */
    voice: com.clauderemote.voice.assistant.VoiceAssistant? = null,
    /** Which side of an open wiki panel has the keys; the desktop passes its own to read it in AWT. */
    sideKeys: SideKeys? = null,
) {
    val scope = rememberCoroutineScope()
    // Which chat-mentioned paths the server confirmed are real files.
    val pathVerifyCache = remember { RemotePathCache() }

    remember { PowerSaving.enabled = appSettings.powerSaving; PowerSaving.terminalMaxFps = appSettings.terminalMaxFps }

    // The start screen is a setting (Launcher unless the user chose the Velín), read once here.
    val nav = remember { ScreenNav(if (appSettings.startScreen == AppSettings.START_VELIN) Screen.VELIN else Screen.LAUNCHER) }
    var currentScreen by nav
    // The Launcher's and History's scroll position outlives the screen: coming back lands where the user left.
    val launcherListState = rememberLazyListState()
    val historyListState = rememberLazyListState()
    val launcherSearch = remember { LauncherSearch() }
    // The Velín asks once whether the app should open there; answered, it never asks again.
    var velinStartOfferPending by remember { mutableStateOf(!appSettings.velinStartOffered) }
    // The Velín's tab to open on, and this device's alert routing (Jarvis F3).
    var velinTab by remember { mutableStateOf(VelinTab.PREHLED) }
    var velinOpenSeq by remember { mutableStateOf(0) }
    val velinReplies = rememberCoroutineScope().let { s -> remember { VelinReplies(s) } }
    var alertRouting by remember { mutableStateOf(appSettings.alertRouting) }
    // Which server's accounts the accounts screen is showing; set when opened
    // from that server's settings, which is the only way in.
    var accountsServerId by remember { mutableStateOf<String?>(null) }
    // Likewise for the screen of direct connections.
    var directServerId by remember { mutableStateOf<String?>(null) }
    var selectedServer by remember { mutableStateOf<SshServer?>(null) }
    var showServerDialog by remember { mutableStateOf(false) }
    var editingServer by remember { mutableStateOf<SshServer?>(null) }
    // The Connect screen's listing of the selected server: its sessions, whether it still runs, and the names a new
    // session must not take beyond the listed ones (see onConnectServer, ConnectListing)
    val connectListing = remember { ConnectListing() }
    // Kills on the Connect screen under way, by (server id, tmux name).
    var killingTmux by remember { mutableStateOf<Set<Pair<String, String>>>(emptySet()) }
    // The folder chip the Connect screen was opened from; null = the server's default folder.
    var connectInitialFolder by remember { mutableStateOf<String?>(null) }
    var appError by remember { mutableStateOf<AppError?>(null) }
    var exportServersAsked by remember { mutableStateOf(false) }
    // Long-press session context menu (mobile): which session it's open for.
    var sessionMenuId by remember { mutableStateOf<String?>(null) }
    // Long-press server context menu (mobile): which server it's open for.
    var serverMenuServer by remember { mutableStateOf<SshServer?>(null) }
    // Delete-server confirmation: which server is pending deletion. Both the
    // edit-dialog "Delete server" button and the long-press context menu's
    // "Delete" route here instead of calling deleteServer directly — losing a
    // saved server (host, key, tailscale config) with one accidental tap had
    // no undo.
    var serverDeleteConfirm by remember { mutableStateOf<SshServer?>(null) }
    // Rename dialog: which session is being renamed.
    var renameSessionId by remember { mutableStateOf<String?>(null) }
    var invertColors by remember { mutableStateOf(appSettings.invertColors) }
    // Font sizes live here as Compose state because AppSettings is a plain prefs
    // wrapper: writing the pref alone never recomposes anything, so a change made
    // in Settings used to reach the terminal/chat only by accident, on the next
    // unrelated recomposition. Both entry points (Settings sliders and the
    // in-terminal A−/A+ controls) funnel through the two lambdas below.
    var terminalFontSize by remember { mutableStateOf(appSettings.terminalFontSize) }
    var transcriptFontPercent by remember { mutableStateOf(appSettings.transcriptFontPercent) }
    val applyTerminalFontSize: (Int) -> Unit = { size ->
        appSettings.terminalFontSize = size
        // Read back so the state matches what was actually stored (clamped).
        terminalFontSize = appSettings.terminalFontSize
        onApplyFontSize?.invoke(terminalFontSize)
    }
    val applyTranscriptFontPercent: (Int) -> Unit = { percent ->
        appSettings.transcriptFontPercent = percent
        transcriptFontPercent = appSettings.transcriptFontPercent
    }

    // Sink for "hand this text to the user": Android puts it in the share sheet
    // (onShareLog), desktop has no share sheet so it falls back to the native
    // save dialog (onSaveFile). Desktop passes only the latter, which is why
    // Export servers used to be a dead button there and the log viewer's share
    // icon never showed up at all.
    val shareText: ((text: String, suggestedName: String) -> Unit)? =
        onShareLog?.let { share -> { text: String, _: String -> share(text) } }
            ?: onSaveFile?.let { save ->
                { text: String, name: String -> save(text.encodeToByteArray(), name) }
            }

    // Collect new StateFlows from orchestrator
    // crd installer per server (Settings): app-wide, so a run and its state outlive the Settings screen.
    val crdInstall = remember(sessionOrchestrator) {
        com.clauderemote.session.service.crp.install.CrdInstallService.forRegistry(sessionOrchestrator.connectionRegistry)
    }
    val sessionActivities by sessionOrchestrator.sessionActivities.collectAsState()
    val connectionLabels by sessionOrchestrator.connectionLabels.collectAsState()
    val hookActiveSessions by sessionOrchestrator.hookActiveSessions.collectAsState()
    val contextPercents by sessionOrchestrator.contextPercents.collectAsState()
    val activeModels by sessionOrchestrator.activeModels.collectAsState()
    val sessionUsagePercents by sessionOrchestrator.sessionUsagePercents.collectAsState()
    val weekUsagePercents by sessionOrchestrator.weekUsagePercents.collectAsState()
    val usageBuckets by sessionOrchestrator.usageBuckets.collectAsState()
    val sessionResetMin by sessionOrchestrator.sessionResetMin.collectAsState()
    val weekResetMin by sessionOrchestrator.weekResetMin.collectAsState()
    val latencies by sessionOrchestrator.latencies.collectAsState()
    val gitStatuses by sessionOrchestrator.gitStatuses.collectAsState()
    val serverHealth by sessionOrchestrator.serverHealth.collectAsState()
    val reconnectStatus by sessionOrchestrator.reconnectStatus.collectAsState()
    val outgoingMessages by sessionOrchestrator.chatOutbound.state.collectAsState()
    val loginFlow by sessionOrchestrator.loginFlow.collectAsState()
    val loginExpiryWarnings by sessionOrchestrator.loginExpiryWarnings.collectAsState()
    // Priority sessions (★): serverId → tmux names, shared through the server (FavoriteSessionsStore)
    val priorities by sessionOrchestrator.favorites.state.collectAsState()

    var serverList by remember { mutableStateOf(serverStorage.loadServers()) }
    val tabs by tabManager.tabs.collectAsState()
    val activeTabId by tabManager.activeTabId.collectAsState()
    // A closed tab waits out its undo window still in tabManager (connected, persisted, in the manifest), only
    // hidden; everything the user sees and picks from uses visibleTabs (PendingCloses).
    val pendingCloses = sessionOrchestrator.pendingCloses
    val pendingCloseState by pendingCloses.state.collectAsState()
    val visibleTabs = remember(tabs, pendingCloseState.pending) { pendingCloseState.visibleOf(tabs) }
    // A tab gone from tabManager behind the undo window's back (another device closed it, the dead-pane prune
    // forgot it): nothing left to close or bring back.
    LaunchedEffect(tabs) { pendingCloses.retain(tabs.mapTo(HashSet()) { it.id }) }
    // Server of the active tab — usage chips (5h/wk) are keyed by server.
    val activeServerId = tabs.firstOrNull { it.id == activeTabId }?.server?.id

    // Multi-account: accounts available on the active session's server, for
    // the "Switch account" entry in TerminalScreen's overflow menu.
    var terminalAccounts by remember { mutableStateOf<List<com.clauderemote.model.ClaudeAccount>>(emptyList()) }
    LaunchedEffect(activeServerId) {
        val id = activeServerId
        if (id == null) {
            terminalAccounts = emptyList()
            return@LaunchedEffect
        }
        // Retry while empty. The probe needs a live SSH transport, and on a
        // session RESTORED at app start there often isn't one yet — a single
        // attempt then failed silently and left the list empty for good, which
        // hides the account chip and the switcher on exactly those sessions.
        // (A session created through ConnectScreen re-triggered this effect by
        // changing the server, which is why new sessions looked fine.)
        repeat(ACCOUNTS_LOAD_TRIES) { attempt ->
            val loaded = try {
                sessionOrchestrator.listClaudeAccounts(id)
            } catch (_: Exception) {
                emptyList()
            }
            if (loaded.isNotEmpty()) {
                terminalAccounts = loaded
                // Pull the SHARED folder policies at the same time. They live on
                // the server so every client sees the same rules; the local store
                // is just a cache, and without this a rule set on another device
                // simply wouldn't exist here.
                try {
                    sessionOrchestrator.readFolderPolicies(id)?.let {
                        folderPolicyStorage.importFromServer(id, it)
                    }
                } catch (_: Exception) {}
                return@LaunchedEffect
            }
            kotlinx.coroutines.delay(ACCOUNTS_LOAD_RETRY_MS * (attempt + 1))
        }
    }

    // Correct the active session's account from the running process. The stored
    // slug can be stale (adopted from the server manifest, written by another
    // device, or persisted before the field existed) and the chip must not claim
    // an account the session isn't on.
    LaunchedEffect(activeTabId, terminalAccounts) {
        val id = activeTabId ?: return@LaunchedEffect
        try { sessionOrchestrator.resolveSessionAccount(id) } catch (_: Exception) {}
    }

    // What is written and not sent yet, per session; it goes with the session.
    val draftTabsSeen = remember(tabManager) { HashSet<String>() }
    LaunchedEffect(tabs, loginFlow?.sessionId) { PromptDrafts.shared.sync(tabs, draftTabsSeen, loginFlow?.sessionId) }

    // ── Pane grid (Phase 1, low-risk) ──────────────────────────────────────
    var gridLayout by remember { mutableStateOf(GridLayout.ONE) }
    var paneSessions by remember { mutableStateOf(listOf<String?>(null, null, null, null)) }
    // FIX 1: Focus is tracked by PANE INDEX, not session id match, so the
    // single shared raw terminal is guaranteed to be hosted in exactly one cell.
    var focusedPaneIndex by remember { mutableStateOf(0) }

    // FIX 3: Purge dead session ids when tabs change.
    LaunchedEffect(visibleTabs) {
        val validIds = visibleTabs.map { it.id }.toSet()
        paneSessions = paneSessions.map { sid -> if (sid != null && sid !in validIds) null else sid }
        // focusedPaneIndex is left wherever it is; that cell will show the picker.
    }
    // FIX 4: Reset grid entirely when tab count drops to 1 (can't split a
    // single session) — prevents stale TWO/QUAD resurfacing on next open.
    LaunchedEffect(visibleTabs.size) {
        if (visibleTabs.size <= 1) {
            gridLayout = GridLayout.ONE
            paneSessions = listOf(null, null, null, null)
            focusedPaneIndex = 0
        }
    }
    // FIX 6: every path that switches the active session (CrumbBar prev/next,
    // the session drawer/list, resuming from the launcher/history) must keep
    // the grid's own bookkeeping (paneSessions/focusedPaneIndex) in step with
    // activeTabId — mirrors onFocusPane/onAssignPane below. In single-pane
    // mode the whole screen already renders straight off activeTabId, so this
    // is a no-op there; in TWO/QUAD the focused *cell* (and its label) is
    // driven by paneSessions[focusedPaneIndex], which sessionOrchestrator
    // .switchTab() alone never touches — without this, switching sessions via
    // anything other than a direct pane tap silently desyncs which cell is
    // highlighted/labeled from what's actually shown underneath, or switches
    // to a session that isn't placed in any visible pane at all.
    fun switchActiveSession(id: String) {
        FileLogger.log("App", "switchActiveSession target=$id layout=$gridLayout focusedPane=$focusedPaneIndex targetStatus=${tabs.firstOrNull { it.id == id }?.status}")
        if (gridLayout != GridLayout.ONE) {
            val idx = paneSessions.indexOf(id)
            if (idx >= 0) {
                focusedPaneIndex = idx
            } else {
                val current = paneSessions.toMutableList()
                if (focusedPaneIndex in current.indices) current[focusedPaneIndex] = id
                paneSessions = current
            }
        }
        // Re-selecting the already-active tab is a no-op for pane bookkeeping,
        // but switchTab() itself is not free — it forces a transcript
        // re-subscribe and a 2 KB tail replay. onFocusPane already guards this;
        // match that here so switching to what's already active doesn't churn.
        if (id != activeTabId) sessionOrchestrator.switchTab(id)
    }

    // Hoisted over the screens: a session picked on another one gets the keys when the terminal's screen comes up.
    val focusMoves = remember(tabFocus) { tabFocus?.let { FocusMoves(it) } }
    fun openPicked(id: String) {
        focusMoves?.picked(id)
        switchActiveSession(id)
        currentScreen = Screen.TERMINAL
    }

    // Tabs by their last use, the latest first: a closed tab gives way to the one used before it.
    var recentTabs by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(activeTabId) {
        activeTabId?.let { id -> recentTabs = withRecent(recentTabs, id, tabManager.tabs.value.mapTo(HashSet()) { it.id }) }
    }

    // Closing a tab (Jarvis F0a, R6 = 6d): no question asked; it leaves the bar at once, the real close (durable
    // tombstone, kill) waits out the undo window in PendingCloses while the server's close facts decide whether it
    // may happen at all. Selection moves on to the tab used before it (nextAfterClose).
    // Reads the flows' current values, not the composed ones, because shortcuts and menus may hold an older lambda.
    fun beginTabClose(id: String) {
        val tab = tabManager.getTab(id) ?: return
        val wasActive = id == tabManager.activeTabId.value
        if (!pendingCloses.close(tab, wasActive)) return
        val hidden = pendingCloses.state.value.hiddenIds
        val rest = tabManager.tabs.value.filter { it.id !in hidden }
        if (wasActive) nextAfterClose(id, tabManager.tabs.value.map { it.id }, rest, recentTabs, sessionOrchestrator.parkedTabs.value.keys)
            ?.let { switchActiveSession(it) }
        if (rest.isEmpty()) currentScreen = Screen.LAUNCHER
    }

    // Measurement aid (DesktopRuntime.openTabOnStart): open that tab once it has been restored.
    LaunchedEffect(Unit) {
        val id = DesktopRuntime.openTabOnStart ?: return@LaunchedEffect
        repeat(100) {
            if (tabManager.getTab(id) != null) {
                switchActiveSession(id)
                currentScreen = Screen.TERMINAL
                return@LaunchedEffect
            }
            kotlinx.coroutines.delay(100)
        }
    }

    // "Vrátit": the tab is back where it was (it never left tabManager); if it was the one on screen, so is it again.
    fun afterUndo(undone: List<com.clauderemote.session.PendingClose>) {
        val reselect = undone.lastOrNull { it.wasActive } ?: return
        if (tabManager.getTab(reselect.sessionId) == null) return
        switchActiveSession(reselect.sessionId)
        currentScreen = Screen.TERMINAL
    }

    // The selection can land on a hidden tab behind beginTabClose's back: TabManager.removeTab (a close that went
    // through, a forget from elsewhere) picks the last tab in the list, hidden or not. Never leave a terminal on
    // screen that has no tab in the bar.
    LaunchedEffect(activeTabId, pendingCloseState.pending, currentScreen) {
        val id = activeTabId ?: return@LaunchedEffect
        if (id !in pendingCloseState.hiddenIds || currentScreen != Screen.TERMINAL) return@LaunchedEffect
        val next = nextAfterClose(id, tabs.map { it.id }, visibleTabs, recentTabs, sessionOrchestrator.parkedTabs.value.keys)
        if (next != null) switchActiveSession(next) else currentScreen = Screen.LAUNCHER
    }

    // FIX 2: Per-pane transcript collection keyed on BOTH sid AND claudeSessionId
    // so UUID rotation (/clear, /compact, /resume, first null→real reconcile)
    // restarts the flow against the new .jsonl — matching the single-pane logic.
    // Exactly 4 unconditional call sites; the helper makes each one invariant
    // (empty slot → empty list) without varying the Compose hook count.
    @Composable
    fun rememberPaneTranscript(sid: String?): List<com.clauderemote.session.transcript.TranscriptEntry> {
        val claudeUuid = sid?.let { id -> tabs.firstOrNull { it.id == id }?.claudeSessionId }
        val flow = remember(sid, claudeUuid) {
            if (sid != null) sessionOrchestrator.transcriptFlow(sid)
            else kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        }
        return flow.collectAsState().value
    }
    val pane0Tx = rememberPaneTranscript(paneSessions[0])
    val pane1Tx = rememberPaneTranscript(paneSessions[1])
    val pane2Tx = rememberPaneTranscript(paneSessions[2])
    val pane3Tx = rememberPaneTranscript(paneSessions[3])
    val paneTranscripts = listOf(pane0Tx, pane1Tx, pane2Tx, pane3Tx)

    // Same four unconditional call sites for "this pane's history is cut", keyed
    // the same way, so a rotation re-subscribes the flag with the transcript.
    @Composable
    fun rememberPaneHistory(sid: String?): com.clauderemote.session.transcript.HistoryPhase? {
        val claudeUuid = sid?.let { id -> tabs.firstOrNull { it.id == id }?.claudeSessionId }
        val flow = remember(sid, claudeUuid) {
            if (sid != null) sessionOrchestrator.transcriptHistoryFlow(sid)
            else kotlinx.coroutines.flow.MutableStateFlow(null)
        }
        return flow.collectAsState().value
    }
    val paneHistory = listOf(
        rememberPaneHistory(paneSessions[0]),
        rememberPaneHistory(paneSessions[1]),
        rememberPaneHistory(paneSessions[2]),
        rememberPaneHistory(paneSessions[3]),
    )

    // Remote tmux sessions discovered on servers
    var remoteSessions by remember { mutableStateOf<List<RemoteSession>>(emptyList()) }
    var remoteSessionsLoading by remember { mutableStateOf(false) }
    // The servers whose LAST scan answered (quick access tells "not running" from "no answer" by it).
    var remoteScanOk by remember { mutableStateOf<Set<String>>(emptySet()) }
    // … and those whose last scan did not: their rows are from before.
    var remoteScanFailed by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Stale-tab prune strike counter: tab.id → consecutive successful scans of
    // its server that did NOT contain its tmux session. A tab is forgotten only
    // at 2 strikes (see scanRemoteSessions) so one flaky scan can't delete it.
    val stalePruneStrikes = remember { mutableMapOf<String, Int>() }

    // The tmux names of this device's tabs on a server: a listing over crd that lacks one of them is confirmed.
    fun openNames(server: SshServer): Set<String> =
        tabManager.tabs.value.filter { it.server.id == server.id }.map { it.tmuxSessionName }.toSet()

    // V14/V16: quick connect starts a FRESH claude in the default folder under a name no session holds — see
    // pickQuickConnectName. The listing never pays a handshake of its own (`allowFresh = false`): the exec transport
    // or a counted channel of a transport the server already has; without one, or when it fails or hangs, the
    // launcher's last scan of the server stands in.
    suspend fun quickConnectName(server: SshServer): String = pickQuickConnectName(
        server,
        appSettings.defaultClaudeMode,
        // R6-1: the names launches are creating right now count as own: a second quick connect joins that launch.
        // N7-3: read once the listing answered, not before it — a launch begun meanwhile is joined, not named around.
        ownTabs = { sessionOrchestrator.ownTmuxNames(server.id) },
        lastScan = remoteSessions.filter { it.server.id == server.id }.map { it.tmuxSession.name },
    ) { TmuxManager.freshNameListing(server, openNames(server), totalMs = QUICK_CONNECT_LIST_MS, allowFresh = false) }

    // The Connect screen's listing of [server] (C2). V15: a NEW session's name must skip every name in use, not just
    // the listed ones: the launcher's last scan and this device's tabs always, the manifest when the listing ran. A
    // failed listing leaves those, never "nothing is taken" (M2). A retry ([allowFresh] false, H18) never pays a
    // handshake of its own: the exec transport or a transport the server already has, else it fails again at once.
    fun loadConnectListing(server: SshServer, allowFresh: Boolean): kotlinx.coroutines.Job {
        val fallbackTaken = remoteSessions.filter { it.server.id == server.id }.map { it.tmuxSession.name }.toSet() +
            tabManager.tabs.value.filter { it.server.id == server.id }.map { it.tmuxSessionName }
        val opening = connectListing.open(fallbackTaken)
        return scope.launch {
            connectListing.load(opening, fallbackTaken) {
                TmuxManager.freshNameListing(server, openNames(server), totalMs = CONNECT_LIST_MS, allowFresh = allowFresh)
            }
        }
    }

    // Past Claude conversations discovered from server transcripts (history browser)
    var history by remember { mutableStateOf(HistoryList()) }
    var historyLoading by remember { mutableStateOf(false) }

    fun scanHistory() {
        val servers = serverList
        if (servers.isEmpty()) {
            history = HistoryList()
            return
        }
        scope.launch {
            historyLoading = true
            try {
                val results = withContext(Dispatchers.IO) {
                    servers.map { server ->
                        async {
                            server to com.clauderemote.session.ClaudeHistoryScanner.scan(server)
                        }
                    }.awaitAll()
                }
                history = mergeHistory(history, results)
                if (history.totalCount > history.sessions.size) {
                    FileLogger.log("App", "History: showing ${history.sessions.size} of ${history.totalCount} transcripts (capped)")
                }
            } finally {
                historyLoading = false
            }
        }
    }

    // The scan itself, awaited by quick access (Jarvis is attached only where a fresh scan saw him).
    suspend fun scanRemoteSessionsNow() {
        val servers = serverList
        if (servers.isEmpty()) return
        run {
            remoteSessionsLoading = true
            try {
                // Per-server results; null = the scan FAILED for that server
                // (timeout / unreachable). The old code flattened failures into
                // an empty list, which made "scan failed" indistinguishable from
                // "no tmux sessions exist" — and on a flaky network the prune
                // below then forgetSession'd every DISCONNECTED tab (removeTab
                // + storage.remove + tmux kill-session). That is exactly the
                // "sessions vanish until app restart" bug.
                val perServer: Map<String, List<RemoteSession>?> = withContext(Dispatchers.IO) {
                    servers.map { server ->
                        async {
                            server.id to try {
                                TmuxManager.scanSessions(server, openNames(server))?.map { RemoteSession(server, it) }
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }.awaitAll().toMap()
                }
                // A server that did not answer keeps the rows it had: dropping
                // them read as "its sessions are gone" on every connectivity dip.
                remoteSessions = mergeRemoteScan(perServer, remoteSessions)
                remoteScanOk = perServer.filterValues { it != null }.keys
                remoteScanFailed = perServer.filterValues { it == null }.keys
                // Prune disconnected tabs whose tmux session no longer exists.
                // Flaky-network guards:
                //  • a tab is only "confirmed absent" when ITS OWN server's
                //    scan succeeded and the tmux name is missing from it — a
                //    failed scan proves nothing about that server's sessions;
                //  • two CONSECUTIVE confirmed absences (strikes) are required
                //    before forgetting, so a single half-broken scan (server
                //    answered but tmux hiccupped) can't delete a tab.
                //  • DEATH-SIGNATURE guard: on a WHOLE-server tmux death (the
                //    tmux server process itself died) SSH still connects, so the
                //    scan "succeeds" but returns ZERO sessions — momentarily ALL
                //    of that server's tabs look absent at once. Without this
                //    guard the prune would forget EVERY tab on that server (the
                //    recurring mass session-loss bug). So a tab is only prunable
                //    when its server's successful scan shows it is genuinely UP:
                //    ≥1 OTHER live session of ours still exists (its own prefix or
                //    the default, TmuxNameParser.livePrefixes). If a
                //    server's scan succeeded but its live set of ours is
                //    empty while local tabs remain, treat it as a whole-server
                //    outage and prune nothing on that server this cycle.
                val serversWithLiveClaudeSession: Set<String> =
                    perServer.mapNotNull { (serverId, scanned) ->
                        val ours = com.clauderemote.model.TmuxNameParser.livePrefixes(servers.firstOrNull { it.id == serverId }?.name)
                        if (scanned != null &&
                            scanned.any { com.clauderemote.model.TmuxNameParser.hasPrefix(it.tmuxSession.name, ours) }
                        ) serverId else null
                    }.toSet()
                val confirmedAbsent = tabManager.tabs.value.filter { tab ->
                    val scanned = perServer[tab.server.id]
                    tab.status != SessionStatus.ACTIVE &&
                        tab.tmuxSessionName.isNotBlank() &&
                        scanned != null &&
                        // Positive proof the server is up — skips the whole-server
                        // outage case where scanned succeeded but is empty.
                        serversWithLiveClaudeSession.contains(tab.server.id) &&
                        scanned.none { it.tmuxSession.name == tab.tmuxSessionName }
                }
                // Any tab NOT confirmed absent this round (present again, or
                // its server failed to scan) loses its accumulated strikes.
                stalePruneStrikes.keys.retainAll(confirmedAbsent.map { it.id }.toSet())
                sessionOrchestrator.retainPruneHolds(confirmedAbsent.map { it.id }.toSet())
                val due = confirmedAbsent.filter { tab ->
                    val strikes = (stalePruneStrikes[tab.id] ?: 0) + 1
                    stalePruneStrikes[tab.id] = strikes
                    (strikes >= 2).also { if (it) stalePruneStrikes.remove(tab.id) }
                }
                // pruneStaleTabs forgets them (SessionStorage, the server-side sessions.json, so the restore service
                // doesn't re-materialise them) after ONE manifest read per server, and keeps for a while those drift
                // is about to start again: during a relaunch after a whole tmux death the first sessions are back
                // while the rest still queue.
                due.groupBy { it.server.id }.forEach { (_, tabs) ->
                    FileLogger.log("App", "Stale tabs on ${tabs.first().server.name}: ${tabs.joinToString { it.tmuxSessionName }} — checking the server's manifest")
                    scope.launch { sessionOrchestrator.pruneStaleTabs(tabs.first().server, tabs) }
                }
            } catch (_: Exception) {
                // Keep the last-known remoteSessions — never blank on failure.
            }
            remoteSessionsLoading = false
        }
    }

    fun scanRemoteSessions() {
        if (serverList.isEmpty()) return
        scope.launch { scanRemoteSessionsNow() }
    }

    // When a tab is permanently closed, drop the matching entry from the
    // remote-tmux snapshot immediately — otherwise the killed pane (no longer
    // an attached tab) resurfaces as a "detached remote" row until the next
    // 30s scan, and tapping it would launch a brand-new empty session.
    LaunchedEffect(Unit) {
        sessionOrchestrator.onSessionForgotten = { serverId, tmuxName ->
            remoteSessions = remoteSessions.filterNot {
                it.server.id == serverId && it.tmuxSession.name == tmuxName
            }
        }
    }

    // Scan remote sessions on startup and whenever launcher is shown
    LaunchedEffect(Unit) { scanRemoteSessions() }
    LaunchedEffect(currentScreen) {
        if (currentScreen == Screen.LAUNCHER || currentScreen == Screen.VELIN) scanRemoteSessions()
    }
    // Scan transcript history whenever the history browser is opened.
    LaunchedEffect(currentScreen) {
        if (currentScreen == Screen.HISTORY) scanHistory()
    }
    // Periodically refresh remote sessions while on terminal screen
    // so the side panel stays up-to-date (and the Velín's list of sessions not open here).
    // Not while the Android app is in the background (the signal follows onPause; the
    // composition outlives the paused and stopped activity, and nobody sees the list then).
    // Back in front: one scan at once, then the 30 s cadence again.
    val appInBackground by com.clauderemote.session.AppBackground.background.collectAsState()
    val scanPausedInBackground = remember { booleanArrayOf(false) }
    LaunchedEffect(currentScreen, appInBackground) {
        if (appInBackground) {
            scanPausedInBackground[0] = true
            return@LaunchedEffect
        }
        val backFromBackground = scanPausedInBackground[0]
        scanPausedInBackground[0] = false
        if (currentScreen == Screen.TERMINAL || currentScreen == Screen.VELIN) {
            if (backFromBackground) scanRemoteSessions()
            while (true) {
                kotlinx.coroutines.delay(30_000) // every 30s
                scanRemoteSessions()
            }
        }
    }

    // Update state
    var updateState by remember { mutableStateOf(UpdateState()) }

    // Check for updates on launch
    LaunchedEffect(Unit) {
        try {
            val info = UpdateChecker.checkUpdate(appVersion)
            if (info != null) {
                updateState = UpdateState(info = info)
            }
        } catch (_: Exception) {}
    }

    // One line in the snackbar slot, gone by itself after QUICK_NOTICE_MS ("Jarvis neběží", how a check ended).
    var quickNotice by remember { mutableStateOf<String?>(null) }

    // Manual update check: the user asked, so it says how it ended.
    var checkingUpdate by remember { mutableStateOf(false) }
    fun checkForUpdate() {
        if (checkingUpdate) return
        checkingUpdate = true
        scope.launch {
            try {
                val found = UpdateChecker.check(appVersion)
                if (found is com.clauderemote.util.UpdateCheck.Available) updateState = UpdateState(info = found.info)
                quickNotice = updateCheckNotice(found, appVersion)
            } finally {
                checkingUpdate = false
            }
        }
    }

    // Where Back leads, for the system's Back and every screen's arrow alike (ScreenNav).
    // The wiki beside a session: the window's width decides, never the platform.
    var windowWidth by remember { mutableStateOf(0) }
    var wikiOpen by remember { mutableStateOf(appSettings.wikiPanelOpen) }
    var wikiWidth by remember { mutableStateOf(appSettings.wikiPanelWidth) }
    fun setWikiOpen(open: Boolean) { wikiOpen = open; appSettings.wikiPanelOpen = open }
    val wikiWide = windowWidth >= WIKI_SIDE_FROM
    // only this one answer of the whole overview redraws the app
    val overviewNow = voice?.overview?.collectAsState()
    val wikiKnown by remember(overviewNow) { derivedStateOf { overviewNow?.value?.wikiRead } }
    LaunchedEffect(wikiKnown) { wikiKnown?.let { appSettings.wikiRead = it } }
    val wikiRead = wikiKnown ?: (voice != null && appSettings.wikiRead)
    val keys = sideKeys ?: remember { SideKeys() }
    var keysBack by remember { mutableStateOf(0) }
    val wikiFocus = androidx.compose.ui.platform.LocalFocusManager.current
    val wikiShortcuts = remember { kotlinx.coroutines.flow.MutableSharedFlow<AppShortcut>(extraBufferCapacity = 8) }
    val shortcutsOfBoth = remember(externalShortcuts) { externalShortcuts?.let { kotlinx.coroutines.flow.merge(it, wikiShortcuts) } ?: wikiShortcuts }
    /** The keys go back to the session; [ask] only while it is on the screen. */
    fun giveKeys(ask: Boolean) {
        if (!keys.panel) return
        keys.panel = false
        wikiFocus.clearFocus(force = true)
        if (ask) keysBack++
    }
    // was the panel there a frame ago: what a window grown narrow takes with it
    var wikiBeside by remember { mutableStateOf(false) }
    val wikiPanelShown = voice != null && wikiRead && wikiOpen && wikiWide && currentScreen == Screen.TERMINAL
    fun closeWiki() {
        setWikiOpen(false)
        giveKeys(currentScreen == Screen.TERMINAL)
    }
    /** Beside the session only when the session is on the screen already; [takeKeys] = the user opened it himself. */
    fun showWiki(takeKeys: Boolean) {
        if (wikiWide && currentScreen == Screen.TERMINAL && visibleTabs.any { it.id == activeTabId }) {
            setWikiOpen(true)
            if (takeKeys) keys.panel = true
        } else currentScreen = Screen.WIKI
    }
    // another session: the keys are its
    LaunchedEffect(activeTabId) { giveKeys(currentScreen == Screen.TERMINAL) }
    LaunchedEffect(wikiWide) {
        if (windowWidth == 0) return@LaunchedEffect
        val session = visibleTabs.any { it.id == activeTabId }
        when (wikiMove(wikiWide, currentScreen == Screen.WIKI, wikiBeside && keys.panel && currentScreen == Screen.TERMINAL, session)) {
            WikiMove.TO_PANEL -> { setWikiOpen(true); currentScreen = Screen.TERMINAL }
            WikiMove.TO_SCREEN -> currentScreen = Screen.WIKI
            WikiMove.NONE -> {}
        }
        wikiBeside = wikiOpen && wikiWide && currentScreen == Screen.TERMINAL
    }
    SideEffect { if (wikiWide) wikiBeside = wikiPanelShown }

    // no panel beside the session on the screen: nothing but the session can have the keys
    LaunchedEffect(wikiPanelShown, currentScreen) { if (!wikiPanelShown && currentScreen == Screen.TERMINAL) giveKeys(true) }

    fun goBack() {
        // the wiki has a way back of its own: document by document
        if (currentScreen == Screen.WIKI && voice?.reader?.back() == true) return
        nav.back(terminalShown = visibleTabs.any { it.id == activeTabId })
    }

    // Back handler (Android only, no-op on desktop). A drawer or a palette open over the terminal has its own.
    // An open menu or sheet is a window of its own and takes Back first.
    // Back closes what is open in the panel before it leaves the session
    fun panelBack() { if (voice?.reader?.back() != true) closeWiki() }
    PlatformBackHandler(enabled = true) {
        when {
            wikiPanelShown -> panelBack()
            currentScreen != Screen.LAUNCHER -> goBack()
            launcherSearch.active -> launcherSearch.clear()
            else -> hideApp?.invoke()
        }
    }

    fun refreshServers() {
        serverList = serverStorage.loadServers()
    }

    fun openConnect(server: SshServer, folder: String? = null) {
        selectedServer = server
        connectInitialFolder = folder
        currentScreen = Screen.CONNECT
        loadConnectListing(server, allowFresh = true)
    }

    // "New session" everywhere: from the terminal on the server of the shown session, else where newSessionTarget says.
    val newSessionChoice = remember { NewSessionChoice() }
    fun newSession(currentServerId: String?) {
        refreshServers()
        newSessionChoice.start(
            newSessionTarget(serverList, currentServerId),
            addServer = { editingServer = null; showServerDialog = true }, connect = { openConnect(it) },
        )
    }

    // Everything that opens a session over the network goes through here: it says so while it runs, takes one at a
    // time, shows the terminal only to a user who waited for it, and never fails in silence.
    val opening = remember { OpeningState() }
    fun openWhenReady(label: String, what: String, block: suspend (activate: () -> Boolean) -> ClaudeSession?) {
        scope.launch {
            // the same one again is the impatient second tap; another one would vanish without a word
            if (opening.isBusyWithAnother(what)) quickNotice = "Počkej, až se otevře předchozí session"
            opening.open(
                label, what, nav, activeTab = { tabManager.activeTabId.value }, show = { switchActiveSession(it.id) }, left = { quickNotice = it },
                onError = { appError = AppError(CONNECTION_ERROR_TITLE, it) }, block = block,
            )
        }
    }

    // Open a tmux session the server runs but no tab shows (Launcher, Velín and the terminal's lists alike).
    fun attachRemote(remote: RemoteSession) = openWhenReady(remoteLabel(remote), openingKey(remote.server.id, remote.tmuxSession.name)) { activate ->
        sessionOrchestrator.attachRemoteSession(remote, activate = activate)
    }

    // Quick connect (the Launcher's long press, the server menu): a new session in the server's default folder with
    // what the Connect screen would have preselected.
    fun quickConnect(server: SshServer) = openWhenReady(server.name, "quick/${server.id}") { activate ->
        val with = quickLaunch(
            server, appSettings.defaultClaudeMode, appSettings.defaultClaudeModel,
            folderPolicyStorage.get(server.id, server.defaultFolder, com.clauderemote.model.policyHomeFor(server.username)),
        ) { sessionOrchestrator.listClaudeAccountsQuick(server.id) }
        sessionOrchestrator.launchSession(
            server = server,
            folder = server.defaultFolder,
            mode = with.mode,
            model = with.model,
            connectionType = with.connectionType,
            tmuxSessionName = quickConnectName(server),
            isNewTmuxSession = true,
            accountSlug = with.accountSlug,
            activate = activate,
        )
    }

    val connectAllRun = remember { ConnectAllRun() }
    // Connect everything in the list so all sessions' data (terminal, usage, activity, transcript) loads after an app
    // restart. Sequential to avoid a connection storm. A second tap stops it.
    fun connectAll() {
        if (connectAllRun.running) return connectAllRun.stop()
        fun connected(id: String) = tabManager.getTab(id)?.status == SessionStatus.ACTIVE
        val targets = connectAllTargets(visibleTabs, tabManager.tabs.value, remoteSessions, sessionOrchestrator::isHiddenHere)
        scope.launch {
            quickNotice = connectAllRun.run(
                targets,
                reconnect = { sessionOrchestrator.reconnectSession(it.id); connected(it.id) },
                attach = { connected(sessionOrchestrator.attachRemoteSession(it).id) },
            )
        }
    }

    // ── Rychlý přístup: Jarvis a Velín odkudkoli (tlačítko v liště, Ctrl+Shift+J/D, paleta, zkratky, dlaždice) ──
    // "Jarvis neběží" (or no server answered): a short notice in the snackbar slot, then the Velín.
    val draftsNotice = PromptDrafts.shared.notice
    LaunchedEffect(draftsNotice) {
        if (draftsNotice != null) { quickNotice = draftsNotice; PromptDrafts.shared.notice = null }
    }
    LaunchedEffect(quickNotice) {
        if (quickNotice != null) {
            kotlinx.coroutines.delay(QUICK_NOTICE_MS)
            quickNotice = null
        }
    }

    // A rename the server turned down opens the dialog again with what was typed and the reason; one it did not
    // answer is only told: it settles before the tab's next connect, a blind second try could rename twice.
    var renameRetry by remember { mutableStateOf<RenameRetry?>(null) }
    // [action]: what the menu that asked calls it, so that the dialog keeps its words when it comes back.
    fun renameTab(id: String, alias: String, action: String = RENAME) {
        val tab = tabManager.getTab(id) ?: return
        // kolo 6 X4: the alias changes with the rename's outcome, never before it. The one rename path (exec,
        // priority mark, the tab's name in memory, manifest) for the dialogs of the terminal and of the lists.
        val newTmux = TmuxNameParser.build(tab.server.name, tab.folder, tab.mode == ClaudeMode.YOLO, alias)
        scope.launch {
            val outcome = sessionOrchestrator.renameTmuxSession(id, tab.tmuxSessionName, newTmux, alias = alias)
            if (outcome == com.clauderemote.session.service.RenameOutcome.NOT_KNOWN) quickNotice = RENAME_NOT_CONFIRMED
            val problem = renameProblem(outcome) ?: return@launch
            if (renameMayRepeat(outcome) && renameSessionId == null) {
                renameRetry = RenameRetry(alias, problem, action)
                renameSessionId = id
            } else appError = AppError(RENAME_ERROR_TITLE, problem)
        }
    }
    // One Jarvis lookup at a time: a second tap while the scan runs would only attach twice (launchSession joins it,
    // but there is nothing to gain).
    var jarvisLookup by remember { mutableStateOf(false) }

    fun openVelin(tab: VelinTab = VelinTab.PREHLED) {
        velinTab = tab
        velinOpenSeq++
        currentScreen = Screen.VELIN
    }

    // Jarvis' tab, else attach to where a fresh scan sees him live (the remote-row path, never a new session), else
    // the notice and the Velín. Reads the flows' current values: a shortcut or a menu may hold an older lambda.
    fun openJarvis() {
        if (jarvisLookup) return
        jarvisLookup = true
        scope.launch {
            try {
                fun routeNow() = com.clauderemote.session.QuickAccess.route(
                    tabs = tabManager.tabs.value,
                    hiddenIds = pendingCloses.state.value.hiddenIds,
                    remote = remoteSessions,
                    scannedServerIds = remoteScanOk,
                )
                var route = routeNow()
                if (com.clauderemote.session.QuickAccess.needsFreshScan(route, tabManager.tabs.value)) {
                    scanRemoteSessionsNow()
                    route = com.clauderemote.session.QuickAccess.settle(routeNow())
                }
                FileLogger.log("App", "quick access: Jarvis -> $route")
                when (route) {
                    is com.clauderemote.session.JarvisRoute.SwitchTab -> {
                        // a tab whose close waits out its undo window: opening it is "Vrátit" (as in the Velín)
                        if (route.reclaim) sessionOrchestrator.reclaimPendingClose(route.tabId)
                        if (tabManager.getTab(route.tabId) != null) {
                            switchActiveSession(route.tabId)
                            currentScreen = Screen.TERMINAL
                        }
                    }
                    is com.clauderemote.session.JarvisRoute.Attach -> attachRemote(route.remote)
                    else -> {
                        quickNotice = com.clauderemote.session.QuickAccess.notRunningNotice(remoteScanOk.isNotEmpty())
                        openVelin()
                    }
                }
            } finally {
                jarvisLookup = false
            }
        }
    }

    // Declared here for openQuick, which the voice assistant's block below needs too. At the root: a dictation under way
    // survives every change of the screen.
    val voiceCapture = com.clauderemote.voice.assistant.rememberVoiceCapture()
    val voiceStarter = remember(voice, voiceCapture) {
        voice?.let { v ->
            VoiceStarter(
                v, voiceCapture, on = { appSettings.voiceAssistantEnabled },
                background = com.clauderemote.session.AppBackground.background, notice = { quickNotice = it },
            )
        }
    }

    fun openQuick(target: com.clauderemote.session.QuickTarget) = when (target) {
        com.clauderemote.session.QuickTarget.JARVIS -> openJarvis()
        com.clauderemote.session.QuickTarget.VELIN -> openVelin()
        com.clauderemote.session.QuickTarget.JARVIS_NEWS -> openVelin(VelinTab.JARVIS)
        com.clauderemote.session.QuickTarget.DICTATE, com.clauderemote.session.QuickTarget.WRITE, com.clauderemote.session.QuickTarget.ASK -> {
            scope.launch { voiceStarter?.open(target, isMobile) }
            Unit
        }
        // the widget's list; switched off, the app just stays where it is
        com.clauderemote.session.QuickTarget.TASKS -> if (voice != null && appSettings.voiceAssistantEnabled) currentScreen = Screen.VOICE_TASKS else Unit
        // the launcher shortcut "Mluvit s Jarvisem": his tab, and the mode from this foreground start (F5a)
        com.clauderemote.session.QuickTarget.JARVIS_TALK -> {
            openJarvis()
            com.clauderemote.voice.conversation.JarvisTalk.start()
            com.clauderemote.voice.conversation.JarvisTalk.problem.value?.let { quickNotice = it }
        }
    }
    // Why the conversation could not start, also when the reason comes only later (the service): on Jarvis' tab and in
    // the Velín the talk row says it, anywhere else nothing would.
    val onJarvisTab = currentScreen == Screen.TERMINAL && activeTabId != null &&
        activeTabId == sessionOrchestrator.jarvisTabIdForWatch()
    val talkProblem by com.clauderemote.voice.conversation.JarvisTalk.problem.collectAsState()
    LaunchedEffect(talkProblem) { if (!onJarvisTab && currentScreen != Screen.VELIN) talkProblem?.let { quickNotice = it } }

    // ── Voice assistant ────────────────────────────────────────────────────────────────────────────────────
    // the switch and "vrátit tlačítko na místo" are in the settings, so both are read again with the screen
    val voiceOn = voice != null && remember(currentScreen) { appSettings.voiceAssistantEnabled }
    val voiceServerId = remember(visibleTabs, remoteSessions) { sessionOrchestrator.jarvisServer(visibleTabs, remoteSessions)?.id }
    val voiceTargets = remember(visibleTabs, sessionActivities, voiceServerId) {
        voiceTargets(visibleTabs, sessionActivities, voiceServerId, sessionOrchestrator.jarvisTabIdForWatch())
    }
    var terminalOverVoice by remember { mutableStateOf(false) }
    val voiceDesk = remember(voice) {
        voice?.let { v ->
            // the flows' current values: the desk outlives the composition that made it
            fun shownTabs() = pendingCloses.state.value.visibleOf(tabManager.tabs.value)
            fun serverId() = sessionOrchestrator.jarvisServer(shownTabs(), remoteSessions)?.id
            VoiceDesk(
                v, PromptDrafts.shared,
                tabOf = { name ->
                    val jarvis = if (name == null) sessionOrchestrator.jarvisTabIdForWatch() else null
                    shownTabs().firstOrNull { if (name == null) it.id == jarvis else it.tmuxSessionName == name && it.server.id == serverId() }
                },
                showTab = { openPicked(it.id) },
                attach = { name ->
                    val remote = remoteSessions.firstOrNull { it.tmuxSession.name == name && it.server.id == serverId() }
                    if (remote != null) attachRemote(remote)
                    remote != null
                },
                showScreen = { screen ->
                    when (screen) {
                        "velin" -> openVelin()
                        "tasks" -> currentScreen = Screen.VOICE_TASKS
                        "settings" -> currentScreen = Screen.SETTINGS
                        "history" -> currentScreen = Screen.HISTORY
                        "launcher" -> currentScreen = Screen.LAUNCHER
                    }
                },
                notice = { quickNotice = it },
            )
        }
    }
    if (voice != null) {
        val said by voice.notice.collectAsState()
        LaunchedEffect(said) { said?.let { quickNotice = it; voice.noticeShown() } }
        // What is due and what waits, for the entry in the Launcher and the Velín; it also sends the dictations that wait.
        val away by com.clauderemote.session.AppBackground.background.collectAsState()
        val voiceServerUp = visibleTabs.any { it.server.id == voiceServerId && it.status == SessionStatus.ACTIVE }
        val entryShown = currentScreen == Screen.LAUNCHER || currentScreen == Screen.VELIN
        var readAtMs by remember { mutableStateOf(0L) }
        LaunchedEffect(away) { if (away) voice.flushDraft() }
        LaunchedEffect(voiceOn, voiceServerUp, entryShown, away) {
            val now = System.currentTimeMillis()
            if (!voiceOn || !voiceServerUp || !entryShown || away || now - readAtMs < VOICE_READ_MS) return@LaunchedEffect
            readAtMs = now
            voice.refresh()
        }
    }
    val voiceTasksRow: (@Composable () -> Unit)? = if (voice == null || !voiceOn) null else {
        {
            val overview by voice.overview.collectAsState()
            val waiting by voice.pending.collectAsState()
            VoiceTasksRow(overview, waiting.size, System.currentTimeMillis(), onOpen = { currentScreen = Screen.VOICE_TASKS })
        }
    }
    // where the user has put the button, by screen
    val voicePlaces = remember(currentScreen) {
        mutableStateMapOf<com.clauderemote.storage.VoiceButtonScreen, com.clauderemote.storage.VoiceButtonPlace>().apply {
            com.clauderemote.storage.VoiceButtonScreen.entries.forEach { s -> appSettings.voiceButtonPlace(s)?.let { put(s, it) } }
        }
    }
    val voiceButtonOn = voiceOn && voice?.serverOff?.collectAsState()?.value == false
    @Composable
    fun VoiceButtonOn(screen: com.clauderemote.storage.VoiceButtonScreen, dialog: Boolean, home: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier) {
        val v = voice ?: return
        val phase by v.phase.collectAsState()
        val off by v.serverOff.collectAsState()
        val keyboard = keyboardOpen()
        if (!voiceButtonShown(voiceOn, off, phase, keyboard && screen == com.clauderemote.storage.VoiceButtonScreen.LAUNCHER, dialog)) return
        val hideKeyboard = rememberHideKeyboard()
        VoiceButton(
            voicePlaces[screen], onPlace = { voicePlaces[screen] = it; appSettings.setVoiceButtonPlace(screen, it) },
            // the field wants the keyboard: it is not taken away first
            onDictate = { if (keyboard && !appSettings.voiceTextMode) hideKeyboard(); v.dictate(voiceCapture) },
            onJarvis = { openQuick(com.clauderemote.session.QuickTarget.JARVIS_TALK) },
            modifier = modifier, home = home,
        )
    }

    // the question whose answer led to the wiki screen: only its panel waits behind the document
    var answerBehindWiki by remember { mutableStateOf<String?>(null) }

    // Requests from outside (launcher shortcuts, the tile): taken once, then cleared.
    LaunchedEffect(quickAccessRequests) {
        val requests = quickAccessRequests ?: return@LaunchedEffect
        requests.collect { t ->
            if (t != null && requests.compareAndSet(t, null)) openQuick(t)
        }
    }

    // A tapped notification opens its session from any screen.
    LaunchedEffect(openSessionRequests) {
        openSessionRequests?.takeEach { id ->
            if (tabManager.getTab(id) == null) return@takeEach
            switchActiveSession(id)
            currentScreen = Screen.TERMINAL
            // also for the session on the screen already, which is no switch
            giveKeys(true)
            onSessionShown?.invoke(id)
        }
    }
    // Collected, not keyed on the composed values: a stopped activity does not recompose, so its return would be missed.
    LaunchedEffect(onSessionShown != null) {
        val shown = onSessionShown ?: return@LaunchedEffect
        com.clauderemote.session.sessionsShown(
            snapshotFlow { currentScreen == Screen.TERMINAL }, tabManager.activeTabId, com.clauderemote.session.AppBackground.background,
        ).collect { shown(it) }
    }

    // ── Nedávno zavřené, obnova a zaparkované taby (Jarvis F0b/F0c, §3.9, §15.4) ───────────────────────────
    // The raw reads per server; the rows are derived at composition, so a later remote scan or tab change filters
    // out what runs again.
    var closedReads by remember {
        mutableStateOf<List<Pair<Pair<String, String>, List<com.clauderemote.session.service.ClosedRecord>>>>(emptyList())
    }
    var closedFailed by remember { mutableStateOf<List<String>>(emptyList()) }
    var closedPartial by remember { mutableStateOf(false) }
    var closedLoading by remember { mutableStateOf(false) }
    var closedLoaded by remember { mutableStateOf(false) }
    var closedNowS by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    var closedExpanded by remember { mutableStateOf(false) }
    var closedListDialog by remember { mutableStateOf(false) }
    var restoringClosed by remember { mutableStateOf<Set<String>>(emptySet()) }
    var restoreOutcome by remember { mutableStateOf<RestoreOutcome?>(null) }
    // the palette rows are built before startRestore exists below; they call it through this
    val startRestoreRef = remember { java.util.concurrent.atomic.AtomicReference<(com.clauderemote.session.ClosedEntry) -> Unit>({}) }
    val parkedTabs by sessionOrchestrator.parkedTabs.collectAsState()

    fun currentClosedEntries(): List<com.clauderemote.session.ClosedEntry> {
        val live = tabManager.tabs.value.mapTo(HashSet()) { it.server.id to it.tmuxSessionName } +
            remoteSessions.map { it.server.id to it.tmuxSession.name }
        return com.clauderemote.session.RecentlyClosed.merge(closedReads, live, closedNowS)
    }
    val closedEntries = remember(closedReads, tabs, remoteSessions, closedNowS) { currentClosedEntries() }
    val closedUi = RecentlyClosedUi(closedEntries, closedFailed, closedLoading, closedLoaded, closedPartial)
    // remembered: the palette rebuilds its actions whenever this list is a new one
    val closedPaletteEntries = remember(closedEntries, closedNowS) {
        closedEntries.take(10).map { e ->
            val label = listOfNotNull(
                com.clauderemote.session.RecentlyClosed.label(e.record, e.serverName),
                com.clauderemote.session.RecentlyClosed.folderLeaf(e.record.restoreFolder),
                com.clauderemote.session.RecentlyClosed.whenLabel(e.record.atEpochSeconds, closedNowS),
            ).joinToString(" · ")
            label to { startRestoreRef.get()(e) }
        }
    }

    // A priority toggle the server did not take: the mark is back, say why once.
    LaunchedEffect(Unit) {
        sessionOrchestrator.favorites.errors.collect { appError = AppError("Prioritní session", it) }
    }

    // The hide list lives in this device's settings; adoption adopts nothing until it is wired.
    LaunchedEffect(Unit) {
        sessionOrchestrator.hiddenAdoptionsStore = object : com.clauderemote.session.HiddenAdoptionsStore {
            override fun load(): String = appSettings.hiddenAdoptions
            override fun save(value: String) { appSettings.hiddenAdoptions = value }
        }
    }

    // [full] = pay a handshake for a server without a transport (the user asked: expanded the section, History,
    // Ctrl+Shift+T); otherwise such a server is skipped and the section says no count.
    suspend fun readRecentlyClosed(full: Boolean) {
        val servers = serverList
        closedLoading = true
        try {
            val reads = withContext(Dispatchers.IO) {
                servers.map { s -> async { s to sessionOrchestrator.readClosedRecords(s, allowFresh = full) } }.awaitAll()
            }
            closedReads = reads.mapNotNull { (s, r) ->
                (r as? com.clauderemote.session.ClosedRead.Ok)?.let { (s.id to s.name) to it.records }
            }
            closedFailed = reads.filter { it.second == com.clauderemote.session.ClosedRead.Unknown }.map { it.first.name }
            closedPartial = reads.any { it.second == com.clauderemote.session.ClosedRead.Skipped }
            closedNowS = System.currentTimeMillis() / 1000
            closedLoaded = true
        } finally {
            closedLoading = false
        }
    }

    fun loadRecentlyClosed(full: Boolean = false) {
        if (!closedLoading) scope.launch { readRecentlyClosed(full) }
    }

    fun toggleRecentlyClosed() {
        closedExpanded = !closedExpanded
        if (closedExpanded && (closedPartial || closedFailed.isNotEmpty() || !closedLoaded)) loadRecentlyClosed(full = true)
    }

    LaunchedEffect(currentScreen) {
        when (currentScreen) {
            Screen.LAUNCHER -> loadRecentlyClosed(full = closedExpanded)
            Screen.HISTORY -> loadRecentlyClosed(full = true)
            else -> {}
        }
    }
    // Back from the background on the Launcher: what it shows may be hours old (the effect above scans for the terminal
    // and the Velín only). Here, not there, because loadRecentlyClosed is defined below it.
    val launcherSlept = remember { booleanArrayOf(false) }
    LaunchedEffect(appInBackground) {
        val slept = launcherSlept[0]
        launcherSlept[0] = appInBackground
        if (!appInBackground && launcherRefreshDue(slept, currentScreen)) {
            scanRemoteSessions()
            sessionOrchestrator.probeServers(serverList, false)
            loadRecentlyClosed(full = closedExpanded)
        }
    }
    // A close that went through writes its record a moment later (tombstone → record → kill in the background).
    var lastPendingCount by remember { mutableStateOf(0) }
    LaunchedEffect(pendingCloseState.pending.size) {
        val n = pendingCloseState.pending.size
        val fewer = n < lastPendingCount
        lastPendingCount = n
        if (fewer && closedLoaded) {
            kotlinx.coroutines.delay(4_000)
            loadRecentlyClosed()
        }
    }

    // The restore itself, awaited: the row's tap launches it, "Vrátit" of a Jarvis close runs it inside the undo's
    // in-flight hold, so a second tap anywhere finds it running (rev-f4-app MED-1).
    suspend fun runClosedRestore(
        server: SshServer,
        entry: com.clauderemote.session.ClosedEntry,
        tmuxName: String = entry.record.tmuxName,
        sessionId: String? = null,
        freshSessionId: String? = null,
    ) {
        restoringClosed = restoringClosed + entry.key
        try {
            val (result, tab) = sessionOrchestrator.restoreClosed(server, entry.record, tmuxName, sessionId, freshSessionId)
            val action = com.clauderemote.session.RecentlyClosed.actionFor(result, entry.record, server.name)
            if (action is com.clauderemote.session.RestoreAction.OpenTab && tab != null) {
                closedListDialog = false
                currentScreen = Screen.TERMINAL
                if (action.loginRequired) restoreOutcome = RestoreOutcome(entry, action)
            } else {
                restoreOutcome = RestoreOutcome(entry, action)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            restoreOutcome = RestoreOutcome(entry, com.clauderemote.session.RestoreAction.Message(
                "Obnova selhala", e.message ?: e.javaClass.simpleName))
        } finally {
            restoringClosed = restoringClosed - entry.key
            scanRemoteSessions()
            loadRecentlyClosed()
        }
    }

    // A restore of [entry] under [tmuxName] (a confirmed new name, a confirmed candidate, a new conversation). The
    // server never kills anything and lifts the tombstone first; the result decides what the user sees next.
    fun restoreClosedEntry(
        entry: com.clauderemote.session.ClosedEntry,
        tmuxName: String = entry.record.tmuxName,
        sessionId: String? = null,
        freshSessionId: String? = null,
    ) {
        if (entry.key in restoringClosed) return
        restoreOutcome = null
        val server = serverList.firstOrNull { it.id == entry.serverId }
        if (server == null) {
            restoreOutcome = RestoreOutcome(entry, com.clauderemote.session.RestoreAction.Message(
                "Server chybí", "Server ${entry.serverName} už v aplikaci není."))
            return
        }
        restoringClosed = restoringClosed + entry.key   // at once: a second tap before the launch runs sees it
        scope.launch { runClosedRestore(server, entry, tmuxName, sessionId, freshSessionId) }
    }

    // A row's tap: resume its conversation; a record without one starts a new conversation in the same folder and account.
    fun startRestore(entry: com.clauderemote.session.ClosedEntry) {
        when {
            com.clauderemote.session.RecentlyClosed.canResume(entry.record) -> restoreClosedEntry(entry)
            com.clauderemote.session.RecentlyClosed.canStartFresh(entry.record) ->
                restoreClosedEntry(entry, freshSessionId = java.util.UUID.randomUUID().toString())
        }
    }

    startRestoreRef.set { startRestore(it) }

    // "Vrátit" of a close Jarvis announced (the phone notification's action, the Velín's news line): closed.jsonl
    // decides whether it can still be undone (JarvisUndo.pick), then it is the row's own restore with its dialogs.
    fun undoJarvisClose(req: com.clauderemote.session.JarvisUndoRequest) {
        val server = serverList.firstOrNull { it.id == req.serverId }
        if (server == null) {
            restoreOutcome = RestoreOutcome(null, com.clauderemote.session.RestoreAction.Message(
                "Server chybí", "Server, na kterém „${com.clauderemote.session.JarvisUndo.alias(req.tmux)}“ běžela, už v aplikaci není."))
            return
        }
        scope.launch {
            // the same in-flight set as the watch's undo, held over the read AND the restore (MED-1)
            val ran = sessionOrchestrator.jarvisUndoInFlight.run(server.id, req.tmux) {
                when (val p = sessionOrchestrator.findJarvisUndo(server, req.tmux)) {
                    is com.clauderemote.session.JarvisUndo.Pick.Found -> {
                        val entry = com.clauderemote.session.ClosedEntry(server.id, server.name, p.record)
                        // a row tap on the same record already restoring it: that one decides
                        if (entry.key !in restoringClosed) {
                            restoreOutcome = null
                            runClosedRestore(
                                server, entry,
                                freshSessionId = if (p.fresh) java.util.UUID.randomUUID().toString() else null,
                            )
                        }
                    }
                    is com.clauderemote.session.JarvisUndo.Pick.No -> restoreOutcome =
                        RestoreOutcome(null, com.clauderemote.session.RestoreAction.Message("Nejde vrátit", p.why))
                }
            }
            if (ran == null) restoreOutcome = RestoreOutcome(null, com.clauderemote.session.RestoreAction.Message(
                "Už se vrací", com.clauderemote.session.JarvisUndo.busyText(req.tmux)))
        }
    }

    // Taken once, then cleared (like the quick-access requests).
    LaunchedEffect(Unit) {
        val requests = sessionOrchestrator.jarvisUndoRequests
        requests.collect { r ->
            if (r != null && requests.compareAndSet(r, null)) undoJarvisClose(r)
        }
    }

    // "Ta konverzace běží v X": its tab here, else attach to it the way a remote row is opened.
    fun goToRunning(entry: com.clauderemote.session.ClosedEntry, tmuxName: String) {
        restoreOutcome = null
        if (!com.clauderemote.session.RecentlyClosed.canGoTo(tmuxName)) return
        closedListDialog = false
        tabManager.tabs.value.firstOrNull { it.server.id == entry.serverId && it.tmuxSessionName == tmuxName }?.let {
            openPicked(it.id)
            return
        }
        val server = serverList.firstOrNull { it.id == entry.serverId } ?: return
        openWhenReady(com.clauderemote.session.RecentlyClosed.label(entry.record, entry.serverName), openingKey(server.id, tmuxName)) { activate ->
            sessionOrchestrator.launchSession(
                server = server,
                folder = entry.record.restoreFolder ?: server.defaultFolder,
                mode = entry.record.claudeMode,
                model = entry.record.claudeModel,
                connectionType = ConnectionType.SSH,
                tmuxSessionName = tmuxName,
                isNewTmuxSession = false,
                resumeClaudeSessionId = entry.record.sessionId ?: entry.record.launchSessionId,
                accountSlug = entry.record.account,
                activate = activate,
            )
        }
    }

    // Ctrl/Cmd+Shift+T: a close still in its undo window is undone (free: the pane never died); else the newest
    // session THIS device closed is restored, read fresh. Nothing of ours to restore → the list (with the others').
    fun reopenLastClosed() {
        val ownBy = sessionOrchestrator.ownCloseBy
        val undo = com.clauderemote.session.RecentlyClosed.reopenTarget(pendingCloses.state.value.pending.map { it.sessionId }, emptyList(), ownBy)
        if (undo is com.clauderemote.session.ReopenTarget.Undo) {
            afterUndo(listOfNotNull(pendingCloses.undo(undo.sessionId)))
            return
        }
        scope.launch {
            if (!closedLoading) readRecentlyClosed(full = true)
            when (val t = com.clauderemote.session.RecentlyClosed.reopenTarget(emptyList(), currentClosedEntries(), ownBy)) {
                is com.clauderemote.session.ReopenTarget.Restore -> startRestore(t.entry)
                else -> closedListDialog = true
            }
        }
    }

    // "Skrýt z tohoto zařízení": the tab goes from this device only; the session runs on (a remote row here).
    fun hideTab(id: String) {
        sessionOrchestrator.hideFromThisDevice(id)
        if (visibleTabs.none { it.id != id } && currentScreen == Screen.TERMINAL) currentScreen = Screen.LAUNCHER
    }

    // A parked tab (adopted from the server) gets its shell when the user opens it, not before.
    LaunchedEffect(activeTabId, currentScreen, parkedTabs) {
        val id = activeTabId ?: return@LaunchedEffect
        // its own scope: reconnectSession unparks at once, which restarts this effect
        if (currentScreen == Screen.TERMINAL && id in parkedTabs) scope.launch { sessionOrchestrator.reconnectSession(id) }
    }

    @Composable
    fun recentlyClosedSection(compact: Boolean, showEmpty: Boolean, collapsible: Boolean, onHistory: (() -> Unit)?) {
        RecentlyClosedSection(
            ui = closedUi,
            ownBy = sessionOrchestrator.ownCloseBy,
            nowEpochS = closedNowS,
            expanded = closedExpanded || !collapsible,
            onToggle = if (collapsible) ({ toggleRecentlyClosed() }) else null,
            restoring = restoringClosed,
            onRestore = { startRestore(it) },
            onRetry = { loadRecentlyClosed(full = true) },
            onHistory = onHistory,
            showEmpty = showEmpty,
            compact = compact,
        )
    }

    // The server list can also change from outside this composition — the
    // platform "Import servers" picker writes straight to storage — so re-read
    // it whenever the launcher comes back into view. Without this, imported
    // servers stayed invisible until some unrelated edit refreshed the list.
    LaunchedEffect(currentScreen) {
        if (currentScreen == Screen.LAUNCHER) refreshServers()
    }

    fun downloadUpdate(info: UpdateInfo) {
        scope.launch {
            try {
                val onAndroid = try { Class.forName("android.os.Build"); true } catch (_: Exception) { false }
                val usePatch = onAndroid && info.hasPatch && onGetCurrentApk != null

                if (!usePatch) {
                    // Full download path (desktop or no patches available).
                    // Pick the asset that matches the running platform — on Linux
                    // that's the distro's package (.pkg.tar.zst / .deb / tarball),
                    // NOT the .dmg (which used to be grabbed here and then fed to
                    // macOS-only hdiutil, crashing the Linux updater).
                    val downloadUrl = when {
                        onAndroid -> info.apkUrl
                        UpdateChecker.desktopPlatform() == UpdateChecker.DesktopPlatform.LINUX ->
                            when (UpdateChecker.linuxPkgKind(info)) {
                                UpdateChecker.LinuxPkg.PKG -> info.pkgUrl
                                UpdateChecker.LinuxPkg.DEB -> info.debUrl
                                UpdateChecker.LinuxPkg.TARGZ -> info.tarGzUrl
                                UpdateChecker.LinuxPkg.NONE -> ""
                            }
                        else -> info.dmgUrl.ifBlank { info.apkUrl }
                    }
                    if (downloadUrl.isBlank()) {
                        updateState = updateState.copy(error = "No update available for this platform")
                        return@launch
                    }

                    updateState = updateState.copy(downloading = true, handedOver = false, error = null, statusText = "Downloading...")

                    val bytes = UpdateChecker.downloadFile(downloadUrl) { progress, dl, total ->
                        updateState = updateState.copy(
                            progress = progress,
                            statusText = "Downloading ${UpdateChecker.formatBytes(dl)} / ${UpdateChecker.formatBytes(total)}"
                        )
                    }

                    if (info.apkSha256 != null && downloadUrl == info.apkUrl) {
                        val actualHash = UpdateChecker.sha256(bytes)
                        if (actualHash != info.apkSha256) {
                            updateState = updateState.copy(
                                downloading = false,
                                error = "Hash mismatch - download corrupted"
                            )
                            return@launch
                        }
                    }

                    updateState = updateState.copy(statusText = "Installing v${info.version}...", progress = 100)
                    onInstallUpdate?.invoke(bytes, info)
                    // On Linux the system package installer opens in its own
                    // window and we hand control to it (no in-place swap /
                    // relaunch like macOS), so clear the spinner instead of
                    // leaving the banner stuck on "Installing...". Android's
                    // installer is the same: the user may cancel it, and
                    // nothing tells the app.
                    if (onAndroid || UpdateChecker.desktopPlatform() == UpdateChecker.DesktopPlatform.LINUX) {
                        updateState = updateState.handedToInstaller(onAndroid)
                    }
                } else {
                    // Patch update path
                    updateState = updateState.copy(downloading = true, handedOver = false, error = null, statusText = "Reading current APK...")

                    val currentApk = withContext(Dispatchers.IO) { onGetCurrentApk!!() }
                    var apkBytes = currentApk
                    val totalSteps = info.patchChain.size
                    val totalPatchBytes = info.totalPatchSize
                    var downloadedSoFar = 0L

                    for ((idx, step) in info.patchChain.withIndex()) {
                        updateState = updateState.copy(
                            statusText = "Patch ${idx + 1}/$totalSteps: ${step.from} → ${step.to}",
                            progress = if (totalPatchBytes > 0) ((downloadedSoFar * 100) / totalPatchBytes).toInt() else 0
                        )

                        val patchBytes = UpdateChecker.downloadFile(step.url) { _, dl, _ ->
                            val totalDl = downloadedSoFar + dl
                            updateState = updateState.copy(
                                progress = if (totalPatchBytes > 0) ((totalDl * 100) / totalPatchBytes).toInt() else 0,
                                statusText = "Patch ${idx + 1}/$totalSteps: ${UpdateChecker.formatBytes(totalDl)} / ${UpdateChecker.formatBytes(totalPatchBytes)}"
                            )
                        }
                        downloadedSoFar += step.size

                        updateState = updateState.copy(statusText = "Applying patch ${idx + 1}/$totalSteps...")
                        apkBytes = withContext(Dispatchers.IO) {
                            UpdateChecker.applyPatch(apkBytes, patchBytes)
                        }
                    }

                    // Verify final APK hash
                    if (info.apkSha256 != null) {
                        val actualHash = UpdateChecker.sha256(apkBytes)
                        if (actualHash != info.apkSha256) {
                            updateState = updateState.copy(
                                downloading = false,
                                error = "Patch result hash mismatch - falling back to full download"
                            )
                            // Fallback: retry with full APK
                            val fallbackInfo = info.copy(patchChain = emptyList())
                            downloadUpdate(fallbackInfo)
                            return@launch
                        }
                    }

                    updateState = updateState.copy(statusText = "Installing v${info.version}...", progress = 100)
                    onInstallUpdate?.invoke(apkBytes, info)
                    updateState = updateState.handedToInstaller(onAndroid)
                }
            } catch (e: Exception) {
                FileLogger.error("App", "Update failed", e)
                updateState = updateState.copy(
                    downloading = false,
                    error = "Download failed: ${e.message}"
                )
            }
        }
    }

    var appearance by remember { mutableStateOf(appSettings.loadAppearance()) }
    val updateAppearance: (AppearanceState) -> Unit = { next ->
        appearance = next
        appSettings.saveAppearance(next)
    }

    CRTheme(appearance = appearance) {
    // No Material theme of its own in here: CRTheme sets the colours, a light one put black text on its dark surfaces.
    val toolImages = remember(sessionOrchestrator) {
        ToolImageLoader { id, uuid, toolUseId, index, onWait ->
            sessionOrchestrator.toolImage(id, uuid, toolUseId, index, INLINE_TIMEOUT_MS, onWait)
        }
    }
    val loadEarlier: (String) -> Unit = remember(sessionOrchestrator) { { sessionOrchestrator.loadEarlier(it) } }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalColorsInverted provides (invertColors && !isMobile),
        LocalToolImageLoader provides toolImages,
        LocalLoadEarlier provides loadEarlier,
    ) {
        val insets = if (currentScreen == Screen.TERMINAL) {
            WindowInsets.systemBars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                .union(WindowInsets.ime)
        } else {
            WindowInsets.systemBars.union(WindowInsets.ime)
        }
        val invertModifier = if (invertColors && !isMobile) Modifier.invertedColors() else Modifier
        // Ctrl+Shift+J / Ctrl+Shift+D on every screen; first, so the terminal's own handler never sees them.
        HostKeyBannerColumn(onEditServer = { id ->
            serverStorage.getServer(id)?.let { editingServer = it; showServerDialog = true }
        }) {
        Box(modifier = Modifier.fillMaxSize().then(invertModifier).onPreviewKeyEvent { e ->
            when (AppShortcuts.match(e)) {
                AppShortcut.JARVIS -> { openJarvis(); true }
                AppShortcut.VELIN -> { openVelin(); true }
                AppShortcut.JARVIS_TALK -> { openQuick(com.clauderemote.session.QuickTarget.JARVIS_TALK); true }
                AppShortcut.DICTATE -> { voiceStarter?.key(); true }
                AppShortcut.WRITE -> { voiceStarter?.write(); true }
                else -> false
            }
        }) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(insets)
        ) {
            // Update banner at top
            UpdateBanner(
                state = updateState,
                onDownload = { updateState.info?.let { downloadUpdate(it) } },
                onDismiss = { updateState = UpdateState() }
            )

            // Read-aloud transport (only visible while something is read).
            TtsPlayerBar()
            // Jarvis' conversation mode: on his tab, and on every screen while it runs (F5a).
            JarvisTalkBar(
                // the tab the mode talks to (jarvis/self of his server), not a fixed name (review LOW)
                jarvisShown = onJarvisTab,
            )

            // Main content
            val wikiSessions = if (voice == null || !wikiRead) null else WikiSessions(
                server = voiceServerId,
                beside = activeTabId.takeIf { wikiPanelShown },
                list = visibleTabs.filter { !it.tmuxSessionName.isEmpty() }.map { WikiSession(it.id, it.tabTitle, it.server.id) },
                put = { id, line ->
                    val drafts = PromptDrafts.shared
                    drafts.of(id).let { it.setInput(wikiDraft(it.text.text, line)) }
                },
                open = { id -> openPicked(id) },
            )
            // outside the drawing: the file goes into the message also when the wiki is no longer looked at
            val sessionsNow by rememberUpdatedState(wikiSessions)
            if (voice != null) LaunchedEffect(voice) {
                voice.reader.state.collect { ui -> sessionsNow?.let { s -> deliverWikiFile(voice.reader, ui.send, s) { PromptDrafts.shared.notice = it } } }
            }
            WikiBeside(
                keysPanel = keys.panel,
                onPress = { panel -> if (panel) keys.panel = true else giveKeys(true) },
                show = wikiPanelShown,
                wanted = wikiWidth,
                onWanted = { wikiWidth = it; appSettings.wikiPanelWidth = it },
                onWidth = { windowWidth = it },
                panel = {
                    val v = voice ?: return@WikiBeside
                    val wikiUrl = v.overview.collectAsState().value?.wikiUrl
                    val uri = androidx.compose.ui.platform.LocalUriHandler.current
                    WikiPanelKeys(
                        keys = keys.panel,
                        onShortcut = { wikiShortcuts.tryEmit(it) },
                        onEscape = { if (!v.reader.back()) closeWiki() },
                    ) { selectionEpoch ->
                        WikiScreen(
                            v.reader, wikiUrl, onBack = { panelBack() },
                            openOutside = { url -> runCatching { if (onOpenUrl != null) onOpenUrl(url) else uri.openUri(url) } },
                            sessions = wikiSessions, onClose = { closeWiki() }, selectionEpoch = selectionEpoch,
                        )
                    }
                },
            ) {
            Column(Modifier.fillMaxSize()) {
            when (currentScreen) {
                Screen.LAUNCHER -> {
                    LauncherScreen(
                        servers = serverList,
                        serverHealth = serverHealth,
                        onProbeServers = { force -> sessionOrchestrator.probeServers(serverList, force) },
                        activeSessions = visibleTabs,
                        sessionActivities = sessionActivities,
                        remoteSessions = remoteSessions,
                        remoteSessionsLoading = remoteSessionsLoading,
                        silentServers = serverList.filter { it.id in remoteScanFailed }.map { it.name },
                        listState = launcherListState,
                        search = launcherSearch,
                        onRefreshRemote = { scanRemoteSessions() },
                        onConnectAll = { connectAll() },
                        onSwitchModelAll = { model ->
                            sessionOrchestrator.switchModelForAllSessions(model)
                        },
                        onSwitchEffortAll = { effort ->
                            sessionOrchestrator.switchEffortForAllSessions(effort)
                        },
                        onRestartAllSessions = {
                            scope.launch { sessionOrchestrator.restartClaudeForAllSessions() }
                        },
                        onAttachRemote = { remote -> attachRemote(remote) },
                        onQuickConnect = { server -> quickConnect(server) },
                        onConnectFolder = { server, folder -> openConnect(server, folder) },
                        onConnectServer = { server -> openConnect(server) },
                        onNewSession = { newSession(currentServerId = null) },
                        onAddServer = {
                            editingServer = null
                            showServerDialog = true
                        },
                        onEditServer = { server ->
                            editingServer = server
                            showServerDialog = true
                        },
                        onServerLongPress = { server -> serverMenuServer = server },
                        onDuplicateServer = { server ->
                            val copy = server.copy(
                                id = kotlin.random.Random.nextBytes(16).joinToString("") { "%02x".format(it) },
                                name = "${server.name} (copy)",
                                favorite = false
                            )
                            serverStorage.addServer(copy)
                            serverStorage.hostKeys.copy(server.id, copy.id, "${server.host}:${server.port}")
                            refreshServers()
                            sessionOrchestrator.probeServers(serverList, force = true)
                        },
                        onDeleteServer = { server -> serverDeleteConfirm = server },
                        onToggleFavorite = { server ->
                            serverStorage.updateServer(server.copy(favorite = !server.favorite))
                            refreshServers()
                        },
                        onResumeSession = { session -> openPicked(session.id) },
                        onSessionLongPress = { session -> sessionMenuId = session.id },
                        priorities = priorities,
                        onTogglePriority = { serverId, name -> sessionOrchestrator.favorites.toggle(serverId, name) },
                        onSettings = { currentScreen = Screen.SETTINGS },
                        onViewLog = { currentScreen = Screen.LOG_VIEWER },
                        onHistory = { currentScreen = Screen.HISTORY },
                        onVelin = { openVelin() },
                        onJarvis = { openJarvis() },
                        // Per-account usage IS the usage screen now: with
                        // several seats provisioned, "which account still has
                        // room" is the question being asked, and the
                        // per-session dashboard can only answer it for the
                        // active login.
                        onUsageDashboard = { currentScreen = Screen.ACCOUNT_USAGE },
                        onCheckUpdate = { checkForUpdate() },
                        sessionBadges = parkedTabs.mapValues { com.clauderemote.session.OpenedAdoption.badge(it.value) },
                        recentlyClosed = {
                            recentlyClosedSection(compact = false, showEmpty = false, collapsible = true,
                                onHistory = { currentScreen = Screen.HISTORY })
                        },
                        voiceTasks = voiceTasksRow,
                        voiceButton = voiceButtonOn,
                    )
                }

                Screen.VOICE_TASKS -> {
                    if (voice == null) LaunchedEffect(Unit) { currentScreen = Screen.LAUNCHER }
                    else VoiceTasksScreen(
                        voice, voiceTargets, onBack = { goBack() }, onDictate = { voice.speak(voiceCapture) }, onLook = { voiceDesk?.look(it) },
                        onWiki = { voice.reader.start(); showWiki(takeKeys = true) },
                    )
                }

                Screen.WIKI -> {
                    if (voice == null) LaunchedEffect(Unit) { currentScreen = Screen.LAUNCHER }
                    else {
                        val wikiUrl = voice.overview.collectAsState().value?.wikiUrl
                        val uri = androidx.compose.ui.platform.LocalUriHandler.current
                        WikiScreen(voice.reader, wikiUrl, sessions = wikiSessions, onBack = { goBack() }, openOutside = { url ->
                            // no browser to open it: the app must not fall over that
                            runCatching { if (onOpenUrl != null) onOpenUrl(url) else uri.openUri(url) }
                        })
                    }
                }

                Screen.CONNECT -> {
                    selectedServer?.let { server ->
                        // C2: Retry needs no connection of its own while the exec transport is up; without it, it may open one
                        val execState by remember(server.id) { sessionOrchestrator.execManager.state(server.id) }.collectAsState()
                        val execUp = connectExecUp(execState is com.clauderemote.session.service.LinkState.Up) {
                            sessionOrchestrator.connectionRegistry.execActive(server.id)
                        }
                        ConnectScreen(
                            server = server,
                            tmuxSessions = connectListing.sessions,
                            tmuxListing = connectListing.loading,
                            takenNames = connectListing.taken,
                            listingFailed = (connectListing.state as? ListingState.Failed)?.reason,
                            onRetryListing = { loadConnectListing(server, allowFresh = connectRetryAllowsFresh(execUp)) },
                            // H16: the names this device's launches are creating right now (not its tabs) are joined, not named around
                            inFlightNames = { connectInFlightNames(sessionOrchestrator.ownTmuxNames(server.id), tabManager.tabs.value, server.id) },
                            appSettings = appSettings,
                            initialFolder = connectInitialFolder,
                            onBack = { goBack() },
                            // ONE exec brings back the whole subtree with the
                            // mtimes and project markers the picker ranks by.
                            // This used to be an `ls` per click, and because no
                            // pooled transport exists yet on the Connect screen
                            // each of those paid a full SSH handshake — seconds
                            // per click over the Cloudflare tunnel.
                            onScanFolders = { path ->
                                try {
                                    scanRemoteFolders(server, path)
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    // Never swallowed: it is how the caller's
                                    // scope tears this down, not a scan failure.
                                    throw e
                                } catch (_: Exception) {
                                    // null, NOT an empty tree: the Connect screen
                                    // has to tell "the listing failed" apart from
                                    // "this folder has no subfolders", or one dead
                                    // tunnel reads as an empty home directory.
                                    null
                                }
                            },
                            killing = killingTmux.filter { it.first == server.id }.map { it.second }.toSet(),
                            onKillTmux = { sessionName ->
                                killingTmux = killingTmux + (server.id to sessionName)
                                scope.launch {
                                    val killed = try {
                                        com.clauderemote.connection.SshSessionHelper.withSession(server) { sess ->
                                            TmuxManager.killSession(sess, sessionName)
                                        }
                                    } catch (_: Exception) { false }
                                    // a killed session takes its ★ with it, as a close does (a new session of the name
                                    // would otherwise inherit it); quiet, its own exec, only when it was marked
                                    if (killed) sessionOrchestrator.favorites.removeAfterClose(server.id, sessionName)
                                    // listed again like a retry (a failed listing is "unavailable", never "0 on server"), and only
                                    // while this server's screen is still shown: never another server's screen (kolo 2)
                                    if (reloadAfterKill(currentScreen == Screen.CONNECT, selectedServer?.id, server.id)) {
                                        // kolo 3: the exec state NOW, after the kill — not the one captured when the screen was drawn
                                        val execUpNow = connectExecUp(sessionOrchestrator.execManager.state(server.id).value is com.clauderemote.session.service.LinkState.Up) {
                                            sessionOrchestrator.connectionRegistry.execActive(server.id)
                                        }
                                        loadConnectListing(server, allowFresh = connectRetryAllowsFresh(execUpNow)).join()
                                    }
                                    // the new list tells whether it is really gone; another server's list tells nothing
                                    val stillListed = (connectListing.state as? ListingState.Loaded)
                                        ?.takeIf { reloadAfterKill(currentScreen == Screen.CONNECT, selectedServer?.id, server.id) }
                                        ?.sessions?.any { it.name == sessionName }
                                    killOutcomeError(sessionName, killed, stillListed)?.let { appError = AppError("Kill session", it) }
                                }.invokeOnCompletion { killingTmux = killingTmux - (server.id to sessionName) }
                            },
                            // quick (no login check, <1 s) first; it needs python3 on the server, the full one does not
                            onLoadAccounts = { sessionOrchestrator.listClaudeAccountsQuick(server.id).ifEmpty { sessionOrchestrator.listClaudeAccounts(server.id) } },
                            folderPolicyStorage = folderPolicyStorage,
                            onLaunch = { folder, mode, model, connType, tmuxName, isNewTmux, accountSlug ->
                                if (!isNewTmux) {
                                    // A running session: what the tab holds comes from the server's manifest, never
                                    // from this form (the next push would write the form's values over it).
                                    val tmux = connectListing.sessions.firstOrNull { it.name == tmuxName } ?: TmuxSession(tmuxName, 1, false, "0")
                                    val remote = com.clauderemote.model.RemoteSession(server, tmux)
                                    openWhenReady(remoteLabel(remote), openingKey(server.id, tmuxName)) { activate ->
                                        sessionOrchestrator.attachRemoteSession(remote, connType, activate)
                                    }
                                } else {
                                    openWhenReady(remoteLabel(com.clauderemote.model.RemoteSession(server, TmuxSession(tmuxName, 1, false, "0"))), openingKey(server.id, tmuxName)) { activate ->
                                        // The account is bound at LAUNCH, not after: it is
                                        // carried by CLAUDE_CONFIG_DIR in the process env, so
                                        // it only takes effect for a process that hasn't
                                        // started yet. Launching first and switching after
                                        // would run the session under the wrong account,
                                        // write transcript entries as that account, and only
                                        // then restart Claude.
                                        sessionOrchestrator.launchSession(
                                            server = server,
                                            folder = folder,
                                            mode = mode,
                                            model = model,
                                            connectionType = connType,
                                            tmuxSessionName = tmuxName,
                                            isNewTmuxSession = true,
                                            accountSlug = accountSlug,
                                            activate = activate,
                                        )
                                    }
                                }
                            }
                        )
                    }
                }

                Screen.TERMINAL -> {
                    // Notify platform when terminal screen becomes visible
                    LaunchedEffect(Unit) {
                        onTerminalScreenVisible?.invoke()
                    }
                    // Active session's live transcript (collected once; shared by
                    // the chat view and the #70 awaiting-choice detection below).
                    val activeTranscript: List<com.clauderemote.session.transcript.TranscriptEntry> = activeTabId?.let { id ->
                        // Key on the Claude session UUID too, not just the tab
                        // id. transcriptFlow() only (re)starts the tail and
                        // fires the UUID kick-probe WHEN IT IS CALLED, and the
                        // remember block is the only caller. Keying on id alone
                        // meant a UUID rotation (/clear, /compact, /resume, or
                        // the first null→real reconcile) never re-invoked it, so
                        // the stream stayed pinned to the old/dead .jsonl and the
                        // chat only refreshed after an app restart. Re-keying on
                        // the UUID re-subscribes against the live file.
                        val claudeUuid = tabs.firstOrNull { it.id == id }?.claudeSessionId
                        val flow = remember(id, claudeUuid) { sessionOrchestrator.transcriptFlow(id) }
                        flow.collectAsState().value
                    } ?: emptyList()
                    val activeHistory: com.clauderemote.session.transcript.HistoryPhase? = activeTabId?.let { id ->
                        val claudeUuid = tabs.firstOrNull { it.id == id }?.claudeSessionId
                        val flow = remember(id, claudeUuid) {
                            sessionOrchestrator.transcriptHistoryFlow(id)
                        }
                        flow.collectAsState().value
                    }
                    // #70: Claude awaiting a choice on the ACTIVE session.
                    //  • AskUserQuestion (transcript tool) is the reliable trigger for
                    //    assistant-initiated questions.
                    //  • APPROVAL_NEEDED is now also emitted by ScreenStateClassifier
                    //    (#71) when a permission/selector dialog is detected on screen —
                    //    permission prompts are covered.
                    // FIX D: only count an AskUserQuestion as pending if the conversation
                    // has NOT moved on (no UserPrompt or AssistantText after the ask), so
                    // dead/abandoned sessions don't keep awaitingChoice stuck true.
                    val awaitingChoice = remember(activeTranscript, sessionActivities, activeTabId) {
                        val resultIds = activeTranscript
                            .filterIsInstance<com.clauderemote.session.transcript.TranscriptEntry.ToolResult>()
                            .mapNotNull { it.toolUseId }
                            .toSet()
                        val pendingAsk = hasPendingAskUserQuestion(activeTranscript, resultIds)
                        pendingAsk ||
                            activeTabId?.let { sessionActivities[it] } == SessionActivity.APPROVAL_NEEDED
                    }
                    // FIX B: per-pane awaiting-choice flags for the #58 grid. Same
                    // "moved-on" guard as awaitingChoice (FIX D) so abandoned panes
                    // don't badge forever. Badge rendered on non-focused panes only;
                    // focused pane keeps the existing full auto-switch behavior.
                    val panePendingAsk = remember(paneTranscripts) {
                        paneTranscripts.map { entries ->
                            val rIds = entries
                                .filterIsInstance<com.clauderemote.session.transcript.TranscriptEntry.ToolResult>()
                                .mapNotNull { it.toolUseId }
                                .toSet()
                            hasPendingAskUserQuestion(entries, rIds)
                        }
                    }
                    // The dialogs the chat answers by itself: of the session on the display, in the grid of every cell.
                    val waiting = buildSet {
                        if (appearance.terminalView != com.clauderemote.ui.theme.CRTerminalView.Transcript) return@buildSet
                        if (awaitingChoice) activeTabId?.let { add(it) }
                        if (gridLayout != com.clauderemote.model.GridLayout.ONE) paneSessions.forEachIndexed { i, sid ->
                            if (sid != null && (panePendingAsk[i] || sessionActivities[sid] == SessionActivity.APPROVAL_NEEDED)) add(sid)
                        }
                    }
                    WatchDialogs(sessionOrchestrator.dialogCards, waiting)
                    val dialogs = sessionOrchestrator.dialogCards.states.collectAsState().value.let { read ->
                        // from the first frame on, so the terminal does not open before the chat knows whether it can answer
                        waiting.associateWith { read[it] ?: com.clauderemote.session.service.DialogCardState.Reading }
                    }
                    TerminalScreen(
                        tabs = visibleTabs,
                        activeTabId = activeTabId,
                        liveModelId = activeTabId?.let { activeModels[it] },
                        appSettings = appSettings,
                        onUsage = { currentScreen = Screen.ACCOUNT_USAGE },
                        invertColors = invertColors,
                        onToggleInvertColors = {
                            val next = !invertColors
                            invertColors = next
                            appSettings.invertColors = next
                            onInvertColorsChanged?.invoke(next)
                        },
                        // Every session-switch entry point OUTSIDE the pane grid
                        // (CrumbBar prev/next, SessionDrawer pick, Command Palette
                        // "Switch to") funnels through this one lambda — routed
                        // through switchActiveSession so it stays in step with the
                        // grid the same way tapping a pane does.
                        onTabSwitch = { id -> switchActiveSession(id) },
                        onRenameSession = { id, newAlias -> renameTab(id, newAlias) },
                        onReconnect = { id ->
                            scope.launch { sessionOrchestrator.reconnectSession(id) }
                        },
                        onRestartClaude = { id ->
                            scope.launch {
                                restartProblem(sessionOrchestrator.restartClaude(id))?.let { appError = AppError("Restart Claude Code", it) }
                            }
                        },
                        onTabClose = { id -> beginTabClose(id) },
                        onSessionLongPress = { id -> sessionMenuId = id },
                        priorities = priorities,
                        onTogglePriority = { serverId, name -> sessionOrchestrator.favorites.toggle(serverId, name) },
                        onNewTab = { newSession(visibleTabs.firstOrNull { it.id == activeTabId }?.server?.id) },
                        onMenuOpen = { currentScreen = Screen.LAUNCHER },
                        onSendCommand = { cmd ->
                            activeTabId?.let { sessionOrchestrator.sendClaudeCommand(it, cmd) }
                        },
                        // kolo 6 (adv M2): the tab is read once, at the send
                        onSendMessage = { text -> activeTabId?.let { sessionOrchestrator.sendMessage(it, text) } },
                        onSendChatCommand = { text -> activeTabId?.let { sessionOrchestrator.sendChatCommand(it, text) } },
                        outgoing = activeTabId?.let { outgoingMessages[it] }.orEmpty(),
                        onDropOutgoing = { id -> activeTabId?.let { sessionOrchestrator.chatOutbound.drop(it, id) } },
                        onAttachFile = if (onPickFile != null) {
                            suspend attachFile@{
                                val id = activeTabId ?: return@attachFile null
                                val deferred = CompletableDeferred<List<Pair<ByteArray, String>>>()
                                onPickFile { files -> deferred.complete(files) }
                                // Hard timeout: if the picker never fires
                                // its callback (native dialog wedged, JBR
                                // bug, etc.), unstick the spinner after
                                // five minutes instead of hanging the UI
                                // forever. Long enough for a real user to
                                // pick a file with thought; short enough
                                // that a stuck dialog doesn't lock the +
                                // button permanently.
                                val files = kotlinx.coroutines.withTimeoutOrNull(5 * 60 * 1000L) {
                                    deferred.await()
                                } ?: run {
                                    FileLogger.log("App", "onAttachFile timed out waiting for picker")
                                    emptyList()
                                }
                                if (files.isEmpty()) return@attachFile null
                                uploadPicked(files) { bytes, name ->
                                    withContext(Dispatchers.IO) { sessionOrchestrator.uploadFile(id, bytes, name) }
                                }
                            }
                        } else null,
                        onAttach = onAttach,
                        onLoadSessionFile = { id, path ->
                            val folder = tabManager.getTab(id)?.folder ?: "~"
                            // Capped on the SERVER side, before any transfer:
                            // inline images start fetching on render, with no
                            // tap, so an oversized file must never cross the link.
                            sessionOrchestrator.downloadFileCapped(
                                id, resolveSessionPath(path, folder), INLINE_MAX_BYTES, INLINE_TIMEOUT_MS,
                            )
                        },
                        onDownloadFile = { id, path ->
                            val folder = tabManager.getTab(id)?.folder ?: "~"
                            sessionOrchestrator.downloadFile(id, resolveSessionPath(path, folder))
                        },
                        onVerifyPaths = { id, paths ->
                            val folder = tabManager.getTab(id)?.folder ?: "~"
                            // Key on the RESOLVED path, scoped by session, so two
                            // sessions in different folders can't answer for each other.
                            val resolved = paths.associateWith { resolveSessionPath(it, folder) }
                            val key = { p: String -> id + " " + resolved[p] }
                            val ask = paths.filter { pathVerifyCache[key(it)] == null }
                            if (ask.isNotEmpty()) {
                                val found = sessionOrchestrator.statFiles(id, ask.map { resolved[it]!! })
                                ask.forEach { pathVerifyCache[key(it)] = resolved[it] in found }
                            }
                            paths.filterTo(mutableSetOf()) { pathVerifyCache[key(it)] == true }
                        },
                        onSaveFile = onSaveFile,
                        onSwitchModel = { model ->
                            activeTabId?.let { sessionOrchestrator.switchModel(it, model) }
                        },
                        onSwitchEffort = { effort ->
                            activeTabId?.let { sessionOrchestrator.switchEffort(it, effort) }
                        },
                        onFetchClaudeMd = { activeTabId?.let { sessionOrchestrator.readClaudeMd(it) } },
                        onSaveClaudeMd = { file, text -> sessionOrchestrator.saveClaudeMd(file, text) },
                        onSendEscape = {
                            activeTabId?.let { sessionOrchestrator.sendEscape(it) }
                        },
                        onSendChatKey = { key -> activeTabId?.let { sessionOrchestrator.sendChatKey(it, key) } },
                        onSendChatEscape = { activeTabId?.let { sessionOrchestrator.sendChatEscape(it) } },
                        onPageUp = {
                            activeTabId?.let { sessionOrchestrator.tmuxScroll(it, up = true) }
                        },
                        onPageDown = {
                            activeTabId?.let { sessionOrchestrator.tmuxScroll(it, up = false) }
                        },
                        onFetchCommands = {
                            val id = activeTabId
                            if (id != null) {
                                sessionOrchestrator.fetchCommands(id)
                            } else {
                                com.clauderemote.session.CommandFetcher.getCachedOrFallback()
                            }
                        },
                        terminalFontSize = terminalFontSize,
                        onFontSizeChange = applyTerminalFontSize,
                        transcriptFontScale = transcriptFontPercent / 100f,
                        onTranscriptFontScaleChange = { scale ->
                            // roundToInt, not toInt: 1.3f * 100 is 129.99999 and
                            // truncating would drift the percent down step by step.
                            applyTranscriptFontPercent(kotlin.math.round(scale * 100.0).toInt())
                        },
                        remoteSessions = remoteSessions,
                        onRefreshRemote = { scanRemoteSessions() },
                        remoteSessionsLoading = remoteSessionsLoading,
                        onAttachRemote = { remote -> attachRemote(remote) },
                        sessionUsagePercent = activeServerId?.let { sessionUsagePercents[it] },
                        weekUsagePercent = activeServerId?.let { weekUsagePercents[it] },
                        sessionResetMin = activeServerId?.let { sessionResetMin[it] },
                        weekResetMin = activeServerId?.let { weekResetMin[it] },
                        sessionActivities = sessionActivities,
                        hookActiveSessions = hookActiveSessions,
                        reconnectStatus = reconnectStatus,
                        loginFlow = loginFlow,
                        loginExpiry = activeTabId?.let { loginExpiryWarnings[it] },
                        hardwareKeyboard = hardwareKeyboard,
                        externalShortcuts = shortcutsOfBoth,
                        // the session focused without a click (a shortcut, a palette left): the keys are its
                        onFocusTerminal = onFocusTerminal?.let { f -> { giveKeys(ask = false); f() } },
                        onSessionFocus = { giveKeys(ask = false) },
                        besideWiki = wikiPanelShown,
                        keysBack = keysBack,
                        onWiki = if (voice != null && wikiRead) ({ if (wikiPanelShown) closeWiki() else showWiki(takeKeys = true) }) else null,
                        focusMoves = focusMoves,
                        onKeyboardModeChange = onKeyboardModeChange,
                        onOpenLoginUrl = { url -> onOpenUrl?.invoke(url) },
                        onSubmitLoginCode = { code ->
                            val clean = code.filterNot { it.isWhitespace() }
                            activeTabId?.let {
                                sessionOrchestrator.submitLoginCode(it, clean).also { why -> if (why == null) sessionOrchestrator.clearLoginFlow(it) }
                            }
                        },
                        onCancelLogin = {
                            activeTabId?.let {
                                sessionOrchestrator.sendChatKey(it, com.clauderemote.session.ClaudeConfig.escapeSequence())
                                sessionOrchestrator.clearLoginFlow(it)
                            }
                        },
                        onLogin = { activeTabId?.let { sessionOrchestrator.sendLoginCommand(it) } },
                        contextPercent = activeTabId?.let { contextPercents[it] },
                        gitStatus = activeTabId?.let { gitStatuses[it] },
                        latencyMs = activeTabId?.let { latencies[it] },
                        onNavigate = { target ->
                            // Every screen opened from here comes back here on
                            // Back (ScreenNav), so the session you were reading
                            // is not lost.
                            currentScreen = when (target) {
                                "settings" -> Screen.SETTINGS
                                "dashboard" -> Screen.USAGE_DASHBOARD
                                "account-usage" -> Screen.ACCOUNT_USAGE
                                "logs" -> Screen.LOG_VIEWER
                                "velin" -> Screen.VELIN
                                // Jarvis decides the screen itself (his tab, or the Velín when he is not running)
                                "jarvis" -> {
                                    openJarvis()
                                    currentScreen
                                }
                                "launcher" -> Screen.LAUNCHER
                                // the palette's "Obnovit zavřenou…": a list over the terminal, the screen stays
                                "recently-closed" -> {
                                    closedListDialog = true
                                    loadRecentlyClosed(full = true)
                                    currentScreen
                                }
                                else -> Screen.LAUNCHER
                            }
                        },
                        onReopenClosed = { reopenLastClosed() },
                        onOpenJarvis = { openJarvis() },
                        onOpenJarvisTalk = { openQuick(com.clauderemote.session.QuickTarget.JARVIS_TALK) },
                        onDictate = { voiceStarter?.key() },
                        onWrite = { voiceStarter?.write() },
                        onOpenVelin = { openVelin() },
                        closedPaletteEntries = closedPaletteEntries,
                        onPaletteOpened = { loadRecentlyClosed() },
                        sidePanelFooter = {
                            recentlyClosedSection(compact = true, showEmpty = false, collapsible = true, onHistory = null)
                        },
                        onTerminalViewChange = { tv -> giveKeys(ask = false); updateAppearance(appearance.copy(terminalView = tv)) },
                        terminalContent = terminalContent,
                        terminalScrolledUp = terminalScrolledUp,
                        terminalPendingOutput = terminalPendingOutput,
                        onJumpToLatest = onJumpToLatest,
                        transcriptEntries = activeTranscript,
                        transcriptHistory = activeHistory,
                        awaitingChoice = awaitingChoice,
                        // never over a question of Claude: the button would cover its answers
                        chatOverlay = {
                            VoiceButtonOn(com.clauderemote.storage.VoiceButtonScreen.CHAT, dialog = awaitingChoice, home = VOICE_BUTTON_CHAT)
                        },
                        // Claude's questions are answered in the terminal too
                        terminalOverlay = {
                            VoiceButtonOn(com.clauderemote.storage.VoiceButtonScreen.TERMINAL, dialog = awaitingChoice, home = VOICE_BUTTON_TERMINAL)
                        },
                        onDictateInBar = if (voiceButtonOn) ({ voiceStarter?.key() }) else null,
                        // not while the button only hides for a moment (a dictation, a dialog): the chat would jump
                        chatEndRoom = if (voiceButtonOn) voiceButtonRoom(voicePlaces[com.clauderemote.storage.VoiceButtonScreen.CHAT]) else 0.dp,
                        onTerminalCovers = { terminalOverVoice = it },
                        dialogs = dialogs,
                        onDialogAct = { sid, shown, act -> sessionOrchestrator.dialogCards.answer(sid, shown, act) },
                        autoOpenTerminalOnPrompt = appSettings.autoOpenTerminalOnPrompt,
                        remoteStatus = activeTabId?.let { id ->
                            val flow = remember(id) { sessionOrchestrator.remoteStatusFlow(id) }
                            flow.collectAsState().value
                        },
                        onTerminalContentVisible = onTerminalScreenVisible,
                        activeClaudeSessionId = activeTabId?.let { id ->
                            tabs.firstOrNull { it.id == id }?.claudeSessionId
                        },
                        transcriptStatus = activeTabId?.let { id ->
                            val flow = remember(id) { sessionOrchestrator.transcriptStatusFlow(id) }
                            flow.collectAsState().value
                        },
                        sidePanelWidthDp = appSettings.sidePanelWidthDp,
                        onSidePanelWidthChange = { appSettings.sidePanelWidthDp = it },
                        gridLayout = gridLayout,
                        paneSessions = paneSessions,
                        paneTranscripts = paneTranscripts,
                        paneHistory = paneHistory,
                        panePendingAsk = panePendingAsk,
                        focusedPaneIndex = focusedPaneIndex,
                        onSetLayout = { layout ->
                            gridLayout = layout
                            focusedPaneIndex = 0
                            if (layout == GridLayout.ONE) {
                                // Back to single pane: raw terminal shows activeTabId.
                                paneSessions = listOf(null, null, null, null)
                            } else {
                                // Auto-fill: pane 0 = active tab, remaining from
                                // the first other tabs, extra slots stay empty.
                                val active = activeTabId
                                val others = visibleTabs.map { it.id }.filter { it != active }
                                val filled = mutableListOf<String?>(active)
                                for (i in 1 until 4) filled.add(others.getOrNull(i - 1))
                                paneSessions = filled
                            }
                        },
                        // FIX 1: index-aware focus — switch raw terminal only when
                        // the chosen pane holds a different session.
                        onFocusPane = { index, sid ->
                            FileLogger.log("App", "onFocusPane index=$index sid=$sid status=${tabs.firstOrNull { it.id == sid }?.status}")
                            focusedPaneIndex = index
                            if (sid != null && sid != activeTabId) {
                                sessionOrchestrator.switchTab(sid)
                            }
                        },
                        // FIX 1 + dedup: if the chosen sid is already in another
                        // pane, clear that other pane to prevent two cells sharing
                        // the same session (and both rendering terminalContent).
                        onAssignPane = { index, sid ->
                            FileLogger.log("App", "onAssignPane index=$index sid=$sid status=${tabs.firstOrNull { it.id == sid }?.status}")
                            val current = paneSessions.toMutableList()
                            // Clear any existing pane that already holds this sid.
                            for (j in current.indices) {
                                if (j != index && current[j] == sid) current[j] = null
                            }
                            if (index in current.indices) current[index] = sid
                            paneSessions = current
                            // The raw terminal is bound to activeTabId, not paneSessions.
                            // When the focused pane is reassigned we must switch the active
                            // tab so terminalContent follows — mirroring what onFocusPane
                            // already does.
                            if (index == focusedPaneIndex && sid != activeTabId) {
                                sessionOrchestrator.switchTab(sid)
                            }
                        },
                        composeTerminalUnderTranscript = composeTerminalUnderTranscript,
                        connectionLabel = activeTabId?.let { connectionLabels[it] },
                        accounts = terminalAccounts,
                        activeAccountColor = activeTabId?.let { id ->
                            val slug = tabManager.getTab(id)?.accountSlug
                                ?: com.clauderemote.model.ClaudeAccount.DEFAULT_SLUG
                            // Resolve through the whole list so the chip matches the
                            // swatch shown on the accounts screen — assign() only
                            // guarantees distinctness when it sees every account.
                            val slugs = terminalAccounts.map { it.slug }.ifEmpty { listOf(slug) }
                            accountColorStorage.assign(slugs)[slug]?.color
                        },
                        activeFolderPolicy = activeTabId?.let { id ->
                            tabManager.getTab(id)?.let { t ->
                                folderPolicyStorage.get(
                                    t.server.id, t.folder,
                                    com.clauderemote.model.policyHomeFor(t.server.username),
                                )
                            }
                        },
                        accountTags = buildAccountTags(terminalAccounts, tabs) { slugs ->
                            accountColorStorage.assign(slugs).mapValues { it.value.color }
                        },
                        fableSessionIds = tabs.filter { runsFable(it, activeModels[it.id]) }.mapTo(HashSet()) { it.id },
                        onSwitchAccount = { id, slug -> sessionOrchestrator.switchSessionAccount(id, slug) },
                        switchUsage = activeServerId?.let { sid ->
                            AccountUsageSource(
                                serverId = sid,
                                of = { slug ->
                                    val key = sessionOrchestrator.usageKeyFor(sid, slug)
                                    knownUsage(usageBuckets[key], sessionUsagePercents[key], weekUsagePercents[key])
                                },
                                refresh = { slug -> sessionOrchestrator.refreshAccountUsage(sid, slug) },
                            )
                        },
                    )
                }

                Screen.SETTINGS -> {
                    SettingsScreen(
                        settings = appSettings,
                        appVersion = appVersion,
                        sshKeyManager = sshKeyManager,
                        appearance = appearance,
                        onAppearanceChange = updateAppearance,
                        onBack = { goBack() },
                        onCheckUpdate = { checkForUpdate() },
                        // Always a file, never the share sheet: it may hold passwords and keys.
                        onExportServers = onSaveFile?.let { { exportServersAsked = true } },
                        onImportServers = onImportServers,
                        onViewLog = { currentScreen = Screen.LOG_VIEWER },
                        onTestNotification = onTestNotification,
                        notificationsBlocked = notificationsBlocked,
                        onNotificationSettingsChange = onNotificationSettingsChange,
                        onFontSizeChange = applyTerminalFontSize,
                        onTranscriptFontChange = applyTranscriptFontPercent,
                        // the install / remove buttons of hooks v2 are per server
                        hookServers = serverList.map { it.id to it.name },
                        // F5d: which accounts Jarvis may run on (written to his server's jarvis/accounts)
                        jarvisAccounts = { JarvisAccountsCard(sessionOrchestrator, tabs) },
                        // crd per server: install / update / roll back with status, and the "Use crd" switch
                        crdServers = { CrdServersBlock(serverList.map { it.id to it.name }, crdInstall, appSettings, sessionOrchestrator.connectionRegistry.crp, { id, on -> directOffered(sessionOrchestrator.netPairing, id, on) }) { directServerId = it; currentScreen = Screen.DIRECT_CONNECTION } },
                    )
                }

                Screen.LOG_VIEWER -> {
                    LogViewerScreen(
                        onBack = { goBack() },
                        onShare = shareText?.let { emit ->
                            { text: String -> emit(text, "claude-remote-log.txt") }
                        }
                    )
                }

                Screen.ACCOUNTS -> {
                    AccountsScreen(
                        servers = serverList,
                        sessionOrchestrator = sessionOrchestrator,
                        folderPolicyStorage = folderPolicyStorage,
                        accountColorStorage = accountColorStorage,
                        appSettings = appSettings,
                        initialServerId = accountsServerId,
                        onBack = { goBack() },
                        onOpenUrl = onOpenUrl,
                    )
                }

                Screen.DIRECT_CONNECTION -> {
                    val srv = serverList.firstOrNull { it.id == directServerId }
                    if (srv == null) LaunchedEffect(Unit) { goBack() }
                    else androidx.compose.runtime.key(srv.id) {
                        NetDevicesScreen(
                            srv, sessionOrchestrator.netPairing, sessionOrchestrator.netCommands, onBack = { goBack() },
                            keyType = { serverStorage.hostKeys.saved(srv.id)?.type },
                        )
                    }
                }

                Screen.USAGE_DASHBOARD -> {
                    val usageTokensState by sessionOrchestrator.usageTokens.collectAsState()
                    var tokensLoading by remember { mutableStateOf(false) }
                    var tokensReload by remember { mutableStateOf(0) }
                    LaunchedEffect(activeServerId, tokensReload) {
                        tokensLoading = activeServerId != null
                        activeServerId?.let { sessionOrchestrator.refreshUsageTokens(it) }
                        tokensLoading = false // not reached by a cancelled read: the next one set it to true
                    }
                    val login = activeLogin(tabs, activeTabId, activeServerId, terminalAccounts, sessionOrchestrator::usageKeyFor)
                    UsageDashboardScreen(
                        sessions = visibleTabs,
                        sessionActivities = sessionActivities,
                        contextPercents = contextPercents,
                        sessionUsagePercent = login?.let { sessionUsagePercents[it.first] },
                        weekUsagePercent = login?.let { weekUsagePercents[it.first] },
                        accountLabel = login?.second,
                        tokenReading = activeServerId?.let { usageTokensState[it] },
                        tokensLoading = tokensLoading,
                        onRefreshTokens = { tokensReload++ },
                        // Second page now: the link that used to lead to the
                        // accounts page would point at its own caller.
                        onBack = { goBack() },
                        onPerAccountUsage = null,
                    )
                }

                Screen.VELIN -> {
                    VelinScreen(
                        tabs = tabs,
                        remoteSessions = remoteSessions,
                        remoteSessionsLoading = remoteSessionsLoading,
                        sessionOrchestrator = sessionOrchestrator,
                        accountTags = buildAccountTags(emptyList(), tabs) { slugs ->
                            accountColorStorage.assign(slugs).mapValues { it.value.color }
                        },
                        onBack = { goBack() },
                        onRefresh = {
                            sessionOrchestrator.probeServers(serverList, true)
                            scanRemoteSessions()
                        },
                        // The same way the Launcher opens a session: it becomes the active tab. Opening one whose close is
                        // still in its undo window is "Vrátit".
                        onOpenSession = { session ->
                            sessionOrchestrator.reclaimPendingClose(session.id)
                            openPicked(session.id)
                        },
                        onAttachRemote = { remote -> attachRemote(remote) },
                        onAccountUsage = { currentScreen = Screen.ACCOUNT_USAGE },
                        // Settings may have answered it meanwhile (choosing a start screen there counts).
                        onStartOffer = if (velinStartOfferPending && !appSettings.velinStartOffered) { yes ->
                            if (yes) appSettings.startScreen = AppSettings.START_VELIN
                            appSettings.velinStartOffered = true
                            velinStartOfferPending = false
                        } else null,
                        onJarvis = { openJarvis() },
                        alertRouting = alertRouting,
                        onAlertRouting = { r ->
                            appSettings.alertRouting = r
                            alertRouting = r
                            // the watch copies the routing (its completion alerts, the merged notification)
                            sessionOrchestrator.jarvisAlerts.noteRoutingChanged()
                        },
                        initialTab = velinTab,
                        openSeq = velinOpenSeq,
                        replies = velinReplies,
                        onNotice = { quickNotice = it },
                        voiceTasks = voiceTasksRow,
                    )
                }

                Screen.ACCOUNT_USAGE -> {
                    AccountUsageScreen(
                        servers = serverList,
                        sessionOrchestrator = sessionOrchestrator,
                        accountColorStorage = accountColorStorage,
                        onBack = { goBack() },
                        onManageAccounts = { accountsServerId = it; currentScreen = Screen.ACCOUNTS },
                        onSessionUsage = { currentScreen = Screen.USAGE_DASHBOARD },
                        // A limit reset goes through Claude Code's own `/limit-reset` (and its Yes/No dialog) in a
                        // connected session of that login: the tab on screen when it qualifies, else the first one.
                        resetTarget = { serverId, slug ->
                            sessionOrchestrator.limitResetTarget(serverId, slug, preferId = tabManager.activeTabId.value)
                        },
                        onUseReset = { tab, slug ->
                            val refused = sessionOrchestrator.typeLimitReset(tab, slug)
                            if (refused == null) {
                                switchActiveSession(tab.id)
                                currentScreen = Screen.TERMINAL
                            }
                            refused
                        },
                    )
                }

                Screen.HISTORY -> {
                    // Live detection: uuid-only (primary). Cwd-basename heuristic
                    // removed — it caused false-LIVE when unrelated projects share a
                    // folder name, and false-Resume when the same uuid appeared under
                    // two encoded-cwd dirs.
                    val liveUuids = tabs.mapNotNull { it.claudeSessionId }.toSet()
                    HistoryScreen(
                        sessions = history.sessions,
                        loading = historyLoading,
                        liveUuids = liveUuids,
                        totalCount = history.totalCount,
                        incomplete = history.incomplete,
                        failedServers = history.failed,
                        listState = historyListState,
                        onBack = { goBack() },
                        onRefresh = { scanHistory() },
                        onResume = { hist ->
                            openWhenReady(hist.displayFolder, "${hist.server.id}:${hist.uuid}") { activate ->
                                val tmuxSessionName = TmuxNameParser.build(hist.server.name, hist.cwd, isYolo = false)
                                // FIX 2: guard against killing an unrelated live session.
                                // TmuxNameParser.build uses only the folder basename, so
                                // two projects with the same basename produce the same
                                // tmux name. Probe first: if a session exists with a
                                // different cwd, abort rather than kill it.
                                if (sessionOrchestrator.tmuxPaneMatchesCwd(hist.server, tmuxSessionName, hist.cwd) == false) {
                                    appError = AppError(
                                        CONNECTION_ERROR_TITLE,
                                        "A different session is already running as '$tmuxSessionName'. Rename or close it first.",
                                    )
                                    null
                                } else {
                                    // Same cwd: the session is there, attach. None: create & resume.
                                    sessionOrchestrator.launchSession(
                                        server = hist.server,
                                        folder = hist.cwd,
                                        mode = hist.server.defaultClaudeMode,
                                        model = hist.server.defaultClaudeModel,
                                        connectionType = ConnectionType.SSH,
                                        tmuxSessionName = tmuxSessionName,
                                        isNewTmuxSession = false,
                                        resumeClaudeSessionId = hist.uuid,
                                        activate = activate,
                                    )
                                }
                            }
                        },
                        onAttachLive = { hist ->
                            // Switch to the already-open tab (uuid matched). Opening one whose close is still in its
                            // undo window is "Vrátit", as from Velín and a notification.
                            val tab = tabs.firstOrNull { it.claudeSessionId == hist.uuid }
                            if (tab != null) {
                                sessionOrchestrator.reclaimPendingClose(tab.id)
                                openPicked(tab.id)
                            }
                            // No remote-tmux fallback here: if uuid is in liveUuids
                            // there must be an open tab. If none, fall through silently
                            // (stale snapshot — next scan will correct it).
                        },
                        recentlyClosed = {
                            recentlyClosedSection(compact = false, showEmpty = true, collapsible = false, onHistory = null)
                        },
                    )
                }
            }
            }
            }
        }

        // above the "+", never over it nor over the top bar
        if (currentScreen == Screen.LAUNCHER) VoiceButtonOn(
            com.clauderemote.storage.VoiceButtonScreen.LAUNCHER, dialog = false, home = VOICE_BUTTON_LAUNCHER, modifier = Modifier.windowInsetsPadding(insets).padding(top = 64.dp),
        )
        // an answer waits behind the document it led to; anything else the assistant shows lies over the wiki too
        if (voice != null && voiceDesk != null) UnlessWaiting(voice, currentScreen == Screen.WIKI || wikiPanelShown, answerBehindWiki) {
        VoicePanel(
            voice, voiceCapture, voiceTargets, voiceDesk, onTasks = { currentScreen = Screen.VOICE_TASKS }, overTerminal = terminalOverVoice, onOpenUrl = onOpenUrl,
            enterSaves = !isMobile,
            onWiki = { voice.reader.start(); showWiki(takeKeys = true) },
            onWikiDoc = { url, heading ->
                answerBehindWiki = (voice.phase.value as? com.clauderemote.voice.assistant.VoicePhase.Wiki)?.id
                voice.reader.openFromOutside(url, heading)
                showWiki(takeKeys = false)
            },
        )
        }
        }

        // Server add/edit dialog
        if (showServerDialog) {
            ServerEditDialog(
                server = editingServer,
                onManageAccounts = editingServer?.let { srv ->
                    {
                        showServerDialog = false
                        accountsServerId = srv.id
                        currentScreen = Screen.ACCOUNTS
                    }
                },
                onDirectConnection = editingServer?.takeIf { srv ->
                    val flags by remember(srv.id) { com.clauderemote.session.service.CommFlags.effectiveFlow(srv.id) }.collectAsState()
                    directOffered(sessionOrchestrator.netPairing, srv.id, flags.crdNet)
                }?.let { srv ->
                    {
                        showServerDialog = false
                        directServerId = srv.id
                        currentScreen = Screen.DIRECT_CONNECTION
                    }
                },
                onDismiss = { showServerDialog = false },
                onHostKeyDecided = { sessionOrchestrator.reconnectAfterHostKey(it) },
                onSave = { server ->
                    if (editingServer != null) {
                        serverStorage.updateServer(server.withLiveFieldsOf(serverStorage.getServer(server.id)))
                        sessionOrchestrator.recheckPairing(server.id)
                    } else {
                        serverStorage.addServer(server)
                    }
                    refreshServers()
                    sessionOrchestrator.probeServers(serverList, force = true)
                    showServerDialog = false
                },
                onPickKeyFile = onPickKeyFile,
                managedKeys = remember { sshKeyManager?.loadKeys().orEmpty() },
                onDelete = { server ->
                    serverDeleteConfirm = server
                }
            )
        }

        RestoreOutcomeDialog(
            outcome = restoreOutcome,
            onDismiss = { restoreOutcome = null },
            onRestoreAs = { e, name -> restoreClosedEntry(e, tmuxName = name) },
            onRestoreCandidate = { e, id -> restoreClosedEntry(e, sessionId = id) },
            onStartFresh = { e -> restoreClosedEntry(e, freshSessionId = java.util.UUID.randomUUID().toString()) },
            onGoTo = { e, name -> goToRunning(e, name) },
        )

        // The palette's "Obnovit zavřenou…" and an empty Ctrl+Shift+T: the whole list, above the terminal.
        com.clauderemote.ui.components.FloatingDialog(
            visible = closedListDialog,
            onDismiss = { closedListDialog = false },
            theme = com.clauderemote.ui.theme.CRThemeSnapshot.current(),
            title = { Text("Obnovit zavřenou session") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    recentlyClosedSection(compact = true, showEmpty = true, collapsible = false, onHistory = null)
                }
            },
            confirmButton = {
                TextButton(onClick = { closedListDialog = false }) { Text("Zavřít") }
            },
        )

        // Session context menu: long-press on mobile, right-click on desktop (SessionContextSheet is a
        // FloatingSheet, so it shows above the desktop terminal). Styled to match the CR design system.
        sessionMenuId?.let { id ->
            val session = tabManager.getTab(id)
            SessionContextSheet(
                title = session?.displayLabel ?: "Session",
                subtitle = "${session?.server?.name ?: ""} · ${session?.folder ?: ""}",
                status = (sessionActivities[id] ?: SessionActivity.IDLE).toMenuCRStatus(),
                // Rename needs a live connection to rename the server-side tmux;
                // offline it'd only change a local alias that's lost on restart
                // and would desync from the tmux name. So offer it only when
                // connected — offline sessions get Reconnect.
                canRename = session?.status == com.clauderemote.model.SessionStatus.ACTIVE,
                onRename = { sessionMenuId = null; renameSessionId = id },
                onReconnect = {
                    sessionMenuId = null
                    scope.launch { sessionOrchestrator.reconnectSession(id) }
                },
                onClose = { sessionMenuId = null; beginTabClose(id) },
                onDismiss = { sessionMenuId = null },
                onHide = { sessionMenuId = null; hideTab(id) },
                priority = session != null && session.tmuxSessionName in priorities[session.server.id].orEmpty(),
                onTogglePriority = session?.let { s ->
                    { sessionMenuId = null; sessionOrchestrator.favorites.toggle(s.server.id, s.tmuxSessionName) }
                },
            )
        }

        NewSessionChoiceSheet(newSessionChoice, connect = { openConnect(it) })

        // Server long-press context menu (mobile): the discoverable path to Edit
        // (server settings, e.g. Tailscale host), Quick connect, and Delete.
        serverMenuServer?.let { srv ->
            ServerContextSheet(
                name = srv.name,
                address = srv.displayAddress,
                onEdit = {
                    serverMenuServer = null
                    editingServer = srv
                    showServerDialog = true
                },
                onQuickConnect = { serverMenuServer = null; quickConnect(srv) },
                onDelete = {
                    serverMenuServer = null
                    serverDeleteConfirm = srv
                },
                onDismiss = { serverMenuServer = null },
            )
        }

        // Delete-server confirmation — shared by the card's bin, the edit dialog's
        // "Delete server" button and the long-press context menu's "Delete".
        serverDeleteConfirm?.let { srv ->
            val paired by produceState(false, srv.id) { value = stillPaired(sessionOrchestrator.netPairing, srv.id) }
            AlertDialog(
                onDismissRequest = { serverDeleteConfirm = null },
                containerColor = CRTheme.colors.surface,
                title = { Text("Delete Server", color = CRTheme.colors.text) },
                text = { Text("Permanently delete \"${srv.name}\"? Saved connection details (host, key, Tailscale config) will be lost. This does not affect any tmux sessions already running on the server." + if (paired) "\n\n" + com.clauderemote.session.service.crp.pair.PairTexts.DELETE_NOTE else "", color = CRTheme.colors.textDim) },
                confirmButton = {
                    TextButton(onClick = {
                        serverDeleteConfirm = null
                        showServerDialog = false
                        serverStorage.deleteServer(srv.id)
                        refreshServers()
                        sessionOrchestrator.pruneServerHealth(srv.id)
                        sessionOrchestrator.favorites.forgetServer(srv.id)
                        sessionOrchestrator.forgetPairing(srv.id)
                    }) { Text("Delete", color = CRTheme.colors.disconnected) }
                },
                dismissButton = {
                    TextButton(onClick = { serverDeleteConfirm = null }) { Text("Cancel", color = CRTheme.colors.textDim) }
                }
            )
        }

        // Rename session dialog (mobile / shared). Renames the alias + the
        // server-side tmux session so it survives reconnect/reboot.
        renameSessionId?.let { id ->
            val session = tabManager.getTab(id)
            RenameSessionDialog(
                initialAlias = session?.alias ?: "",
                onConfirm = { trimmed ->
                    val action = renameRetry?.action ?: RENAME_CS
                    renameSessionId = null
                    renameRetry = null
                    renameTab(id, trimmed, action)
                },
                onDismiss = { renameSessionId = null; renameRetry = null },
                attempted = renameRetry?.typed,
                problem = renameRetry?.problem,
                action = renameRetry?.action ?: RENAME_CS,
            )
        }

        AppErrorDialog(appError, onDismiss = { appError = null })

        ExportServersDialog(
            visible = exportServersAsked,
            onDismiss = { exportServersAsked = false },
            onExport = { withSecrets ->
                exportServersAsked = false
                onSaveFile?.invoke(serversJson(serverStorage.loadServers(), withSecrets).encodeToByteArray(), "claude-remote-servers.json")
            },
        )

        // Undo snackbar for closed tabs (bottom left, on a phone at the top), on every screen. FloatingSnackbar for the
        // same reason the dialogs use FloatingDialog: on desktop an in-window overlay would draw under the Raw-view terminal.
        val snackbarTheme = com.clauderemote.ui.theme.CRThemeSnapshot.current()
        // What ✕ put away; only as long as it is still pending, so closing the same tab again shows it again.
        var hiddenCloses by remember { mutableStateOf(emptySet<String>()) }
        LaunchedEffect(pendingCloseState) { hiddenCloses = hiddenCloses intersect pendingCloseState.seenKeys() }
        val shownCloses = pendingCloseState.withoutHidden(hiddenCloses)
        // The quick-access notice ("Jarvis neběží") and what is running share the slot: two floating windows would stack
        // on desktop.
        val running = opening.notice ?: if (checkingUpdate) "Kontroluji aktualizace…" else null
        com.clauderemote.ui.components.FloatingSnackbar(
            visible = !shownCloses.isEmpty || quickNotice != null || running != null || connectAllRun.notice != null,
            theme = snackbarTheme,
        ) {
          Column {
            connectAllRun.notice?.let { QuickNoticeCard(it, action = "Zastavit", onAction = { connectAllRun.stop() }) }
            running?.let { QuickNoticeCard(it) }
            quickNotice?.let { QuickNoticeCard(it) }
            if (!shownCloses.isEmpty) PendingCloseSnackbar(
                state = shownCloses,
                remainingMs = pendingCloses::remainingMs,
                windowMs = pendingCloses.windowMillis,
                onUndo = { id -> afterUndo(listOfNotNull(pendingCloses.undo(id))) },
                onUndoAll = { afterUndo(pendingCloses.undoAll()) },
                onForceClose = { id ->
                    pendingCloses.forceClose(id)
                    val left = tabManager.tabs.value.filter { it.id != id && it.id !in pendingCloses.state.value.hiddenIds }
                    if (left.isEmpty() && currentScreen == Screen.TERMINAL) currentScreen = Screen.LAUNCHER
                },
                onDismissBlocked = pendingCloses::dismissBlocked,
                onHover = pendingCloses::setPaused,
                onHide = { hiddenCloses = pendingCloseState.seenKeys() },
            )
          }
        }
        } // end Box
    }
    }
}

/** "Invert colours" of the desktop: the light form of the whole window. */
internal fun Modifier.invertedColors(): Modifier = drawWithContent {
    val paint = Paint().apply {
        colorFilter = ColorFilter.colorMatrix(
            ColorMatrix(floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            ))
        )
    }
    drawIntoCanvas { canvas ->
        canvas.saveLayer(Rect(Offset.Zero, size), paint)
        drawContent()
        canvas.restore()
    }
}

/** The entry of the voice assistant reads its numbers at most this often. */
private const val VOICE_READ_MS = 60_000L

/** How long the quick-access notice ("Jarvis neběží") stays before it goes by itself. */
private const val QUICK_NOTICE_MS = 3_500L

/**
 * What the user is told about a rename that did not happen (kolo 5 W4, kolo 6 X3); null = it did, or it is not known
 * yet ([RENAME_NOT_CONFIRMED]).
 */
private fun renameProblem(outcome: com.clauderemote.session.service.RenameOutcome): String? = when (outcome) {
    com.clauderemote.session.service.RenameOutcome.REFUSED_UNSETTLED ->
        "Předchozí přejmenování této session server zatím nepotvrdil. Zkus to znovu, až bude spojení."
    com.clauderemote.session.service.RenameOutcome.LOCK_BUSY ->
        "Server právě upravoval seznam session. Zkus to za chvíli znovu."
    com.clauderemote.session.service.RenameOutcome.FAILED ->
        "Jméno je obsazené, nebo server neodpověděl. Session zůstala pod původním jménem."
    com.clauderemote.session.service.RenameOutcome.DONE, com.clauderemote.session.service.RenameOutcome.NOT_KNOWN -> null
}

private const val RENAME_NOT_CONFIRMED = "Přejmenování server nepotvrdil, ověří se samo."

/** Certainly nothing was renamed: the dialog may offer the same name again. */
internal fun renameMayRepeat(outcome: com.clauderemote.session.service.RenameOutcome): Boolean =
    outcome == com.clauderemote.session.service.RenameOutcome.LOCK_BUSY || outcome == com.clauderemote.session.service.RenameOutcome.FAILED

/** A rename that did not happen is no connection error. */
private const val RENAME_ERROR_TITLE = "Přejmenování neproběhlo"

/** The quick-access notice in the snackbar slot: one line, the look of the undo snackbar's card. */
@Composable
private fun QuickNoticeCard(text: String, action: String? = null, onAction: () -> Unit = {}) {
    val c = CRTheme.colors
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(bottom = 6.dp)
            .widthIn(min = 200.dp, max = 440.dp)
            .clip(shape)
            .background(c.surface2)
            .border(1.dp, c.border, shape),
    ) {
        Text(text, color = c.text, style = CRType.cardTitle, modifier = Modifier.weight(1f, fill = false).padding(horizontal = 14.dp, vertical = 10.dp))
        if (action != null) Text(
            action.uppercase(), color = c.accent, style = CRType.pill,
            modifier = Modifier.clickable(onClick = onAction).padding(horizontal = 14.dp, vertical = 14.dp),
        )
    }
}

/** Retries for the account probe — a restored session has no transport yet. */
private const val ACCOUNTS_LOAD_TRIES = 6
private const val ACCOUNTS_LOAD_RETRY_MS = 2000L

/** How long quick connect waits for its listing before the launcher's last scan stands in (K4-2). */
internal const val QUICK_CONNECT_LIST_MS = 3_000L

/** How long the Connect screen waits for its listing before Launch of a new session opens on the other taken names (K5-4). */
internal const val CONNECT_LIST_MS = 6_000L

/**
 * K5-4 / V15-7: the Connect screen's listing of a server, for the sessions it shows and the name of a NEW session.
 * [open] starts an opening of the screen (its taken names = the [open]'s fallback until the listing answers); [load]
 * runs that opening's listing for at most [timeoutMs] — a hung transport or tmux leaves the fallback and opens Launch
 * again instead of holding it on "Listing sessions…" until a keepalive drops the link. Only the LAST opening writes:
 * the late answer of an earlier one (another server, or the same one opened again) is dropped.
 */
internal class ConnectListing(private val timeoutMs: Long = CONNECT_LIST_MS) {
    /** C2: "N on server" only for [ListingState.Loaded]; a listing that failed or did not answer is [ListingState.Failed], never an empty server. */
    var state by mutableStateOf<ListingState>(ListingState.Loading)
        private set
    val sessions: List<TmuxSession> get() = (state as? ListingState.Loaded)?.sessions ?: emptyList()
    /** The listing of the current opening still runs: a NEW session waits for it (its name is picked from it). */
    val loading: Boolean get() = state is ListingState.Loading
    var taken by mutableStateOf<Set<String>>(emptySet())
        private set
    private val openings = java.util.concurrent.atomic.AtomicInteger()

    /** A new opening of the Connect screen (or a retry of its listing); returns the token its [load] carries. */
    fun open(fallbackTaken: Set<String>): Int {
        val opening = openings.incrementAndGet()
        state = ListingState.Loading
        taken = fallbackTaken
        return opening
    }

    suspend fun load(opening: Int, fallbackTaken: Set<String>, list: suspend () -> TmuxManager.FreshNameListing) {
        try {
            val listing = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { list() }
            if (openings.get() != opening) return
            if (listing == null) {
                FileLogger.log("App", "Connect screen: no listing within $timeoutMs ms — new session named from the other taken names")
                state = ListingState.Failed("no answer within ${timeoutMs / 1000} s")
                return
            }
            taken = fallbackTaken + listing.manifestNames
            state = ListingState.Loaded(listing.sessions)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.log("App", "Connect screen: listing failed (${e::class.simpleName}: ${e.message}) — no sessions shown, new session named from the other taken names")
            if (openings.get() == opening) state = ListingState.Failed("${e::class.simpleName}: ${e.message}")
        } finally {
            if (openings.get() == opening && state is ListingState.Loading) state = ListingState.Failed("listing cancelled")
        }
    }
}

/** C2 kolo 2: Retry opens a fresh connection only when the server has no exec transport up (else there is no way out). */
internal fun connectRetryAllowsFresh(execUp: Boolean): Boolean = !execUp

/** C2: the server's exec transport is up (its link is Up AND its channels are active); [execActive] is read only for an Up link. */
internal fun connectExecUp(linkUp: Boolean, execActive: () -> Boolean): Boolean = linkUp && execActive()

/** H16: [serverId]'s in-flight launch names: [own] without the names of this device's [tabs] on that server. */
internal fun connectInFlightNames(own: Set<String>, tabs: List<com.clauderemote.model.ClaudeSession>, serverId: String): Set<String> =
    inFlightTmuxNames(own, tabs.filter { it.server.id == serverId }.map { it.tmuxSessionName }.toSet())

/** H16: of this device's own names ([own]: its tabs and the launches creating a name now), the launches' — not the tabs. */
internal fun inFlightTmuxNames(own: Set<String>, tabNames: Set<String>): Set<String> = own - tabNames

/** C2 kolo 2: a kill re-lists only the screen of the server it killed on, and only while it is shown. */
internal fun reloadAfterKill(connectShown: Boolean, shownServerId: String?, killedServerId: String): Boolean =
    connectShown && shownServerId == killedServerId

/** C2: the Connect screen's listing of a server. */
internal sealed interface ListingState {
    data object Loading : ListingState
    data class Loaded(val sessions: List<TmuxSession>) : ListingState
    data class Failed(val reason: String) : ListingState
}

/**
 * V14/V15: the tmux name of a quick connect — a FRESH claude in [server]'s default folder. A name another session holds
 * gets `-2`, `-3`, … (never an attach to a session this tab did not start); a tab this device already has open under
 * the name, or a launch creating it right now ([ownTabs], `SessionOrchestrator.ownTmuxNames`), is switched to or joined
 * by `launchSession` (R6-1). Taken = the live listing [list] (tmux sessions and
 * the restore manifest's names) ∪ the launcher's [lastScan] of the server. A listing that fails or does not answer
 * within [listTimeoutMs] leaves the last scan, never "nothing is taken"; a name taken since is found taken when the
 * launch creates its session and the next free one is used (V16).
 * Cancellation is passed on, never taken for a failed listing (L5).
 */
internal suspend fun pickQuickConnectName(
    server: SshServer,
    /** The mode the session starts in: a YOLO one carries it in its name. */
    mode: ClaudeMode,
    /** Read AFTER the listing (N7-3): a launch that began while the listing ran counts as own, so this one joins it. */
    ownTabs: () -> Set<String>,
    lastScan: Collection<String>,
    listTimeoutMs: Long = QUICK_CONNECT_LIST_MS,
    list: suspend () -> TmuxManager.FreshNameListing,
): String {
    val listed = try {
        kotlinx.coroutines.withTimeoutOrNull(listTimeoutMs) { list() }?.names
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    if (listed == null) FileLogger.log("App", "quick connect: no listing of ${server.name} — naming from the last scan")
    return com.clauderemote.session.ClaudeConfig.freshTmuxSessionName(
        server.name, server.defaultFolder, mode == ClaudeMode.YOLO,
        taken = (listed.orEmpty() + lastScan) - ownTabs(),
    )
}

/** What the folder picker waits for one scan at most (`ConnectScreen`), and so what crd gets. */
private const val FOLDER_SCAN_MS = 15_000L

/**
 * The folders under [path] on [server] in one round trip; throws when it gave no answer.
 *
 * `find -printf` is GNU-only, so a BSD or macOS server returns NO dirs section at all and gets one level with `ls`, on the
 * same (already open) transport. Gated on `parsed`, not on emptiness: a GNU server reporting a genuinely empty directory is
 * a real answer, and treating it as a failure spent a second exec every time.
 *
 * Dispatchers.IO is not optional: the caller is Main, and withSession runs its block on the CALLER's context — the channel
 * connect and the read would block the UI thread for the whole handshake (on Android an ANR).
 */
internal suspend fun scanRemoteFolders(server: SshServer, path: String): com.clauderemote.model.RemoteDirTree = withContext(Dispatchers.IO) {
    val cmd = RemoteDirScan.command(path)
    val fallbackCmd = RemoteDirScan.fallbackCommand(path)
    var listed: String? = null
    val scanned = RemoteDirScan.parse(path, CrpFirst.read(server.id, tag = TaggedExec.DIR_LIST, cmd = cmd, totalMs = FOLDER_SCAN_MS) { leftMs ->
        CrpFirst.within(leftMs, FOLDER_SCAN_MS) {
            com.clauderemote.connection.SshSessionHelper.withSession(server, minOf(10_000, leftMs).toInt()) { sess ->
                readCapped(sess, cmd).also { if (!RemoteDirScan.parse(path, it).parsed) listed = readCapped(sess, fallbackCmd) }
            }
        }
    } ?: throw java.io.IOException("no answer to the folder scan"))
    if (scanned.parsed) return@withContext scanned
    val ls = listed ?: CrpFirst.read(server.id, tag = TaggedExec.DIR_LIST, cmd = fallbackCmd, totalMs = FOLDER_SCAN_MS) { leftMs ->
        CrpFirst.within(leftMs, FOLDER_SCAN_MS) {
            com.clauderemote.connection.SshSessionHelper.withSession(server, minOf(10_000, leftMs).toInt()) { sess -> readCapped(sess, fallbackCmd) }
        }
    }
    RemoteDirScan.parseFallback(path, ls ?: throw java.io.IOException("no answer to the folder listing"))
}

/**
 * runInterruptible, not a plain blocking call: cancellation is cooperative and this chain has no suspension point, so the
 * caller's withTimeoutOrNull would mark the job cancelled and then sit waiting for the read regardless. It maps cancellation
 * onto Thread.interrupt(), which the channel's stream honours (jsch 0.2.21: a java.io.PipedInputStream, whose read() waits in
 * wait(1000) loops and turns InterruptedException into an IOException).
 *
 * The read is bounded: MAX_DIRS is enforced only by `head` INSIDE the remote command, i.e. only by a cooperative server. A
 * wedged or hostile one that streams forever would OOM the client through readText().
 */
private suspend fun readCapped(sess: com.jcraft.jsch.Session, cmd: String): String =
    kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
        val ch = sess.openChannel("exec") as com.jcraft.jsch.ChannelExec
        try {
            ch.setCommand(cmd)
            // Two unrelated JSch calls hide behind one Kotlin property name: setInputStream is the remote STDIN (we send
            // nothing) and getInputStream is its STDOUT. The getter must precede connect().
            ch.setInputStream(null)
            val input = ch.getInputStream()
            com.clauderemote.connection.ChannelMeter.connect(ch, 8000, "ui-exec")
            val cap = RemoteDirScan.MAX_OUTPUT_CHARS
            val reader = input.bufferedReader()
            val sb = StringBuilder()
            val buf = CharArray(8192)
            while (sb.length < cap) {
                val n = reader.read(buf, 0, minOf(buf.size, cap - sb.length))
                if (n < 0) break
                sb.appendRange(buf, 0, n)
            }
            sb.toString()
        } finally {
            // The CHANNEL only, never the session: withSession may have handed us a pooled transport other features are
            // using, and it owns that lifetime.
            try { ch.disconnect() } catch (_: Exception) {}
        }
    }

/** [content] unless the assistant shows the question [behind] and the wiki screen is on. The phase is read here alone: it changes with every heard word. */
@Composable
private fun UnlessWaiting(
    voice: com.clauderemote.voice.assistant.VoiceAssistant, onWiki: Boolean, behind: String?, content: @Composable () -> Unit,
) {
    val phase by voice.phase.collectAsState()
    if (!(onWiki && behind != null && (phase as? com.clauderemote.voice.assistant.VoicePhase.Wiki)?.id == behind)) content()
}
