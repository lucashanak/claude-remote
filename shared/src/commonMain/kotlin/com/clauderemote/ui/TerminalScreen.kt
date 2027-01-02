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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.focus.onFocusChanged
import com.clauderemote.model.ClaudeModel
import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeSession
import com.clauderemote.model.SessionActivity
import com.clauderemote.model.SessionStatus
import com.clauderemote.session.CommandFetcher
import com.clauderemote.session.SlashCommand
import com.clauderemote.session.status.RemoteSessionStatus
import com.clauderemote.session.transcript.HistoryPhase
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.components.CRCard
import com.clauderemote.ui.components.CRStatus
import com.clauderemote.ui.components.Pill
import com.clauderemote.ui.components.ServerGlyph
import com.clauderemote.ui.components.overlaysHideBehindTerminal
import com.clauderemote.ui.components.StatusIndicator
import com.clauderemote.ui.components.color
import com.clauderemote.ui.theme.CRTerminalView
import com.clauderemote.ui.theme.CRTheme
import com.clauderemote.ui.theme.CRType
import com.clauderemote.ui.theme.LocalCRTerminalView
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// Special key enum (spec §6.3)
// ---------------------------------------------------------------------------

enum class SpecialKey(val bytes: ByteArray) {
    Esc(   byteArrayOf(0x1B)),
    Tab(   byteArrayOf(0x09)),
    Up(    byteArrayOf(0x1B, '['.code.toByte(), 'A'.code.toByte())),
    Down(  byteArrayOf(0x1B, '['.code.toByte(), 'B'.code.toByte())),
    Right( byteArrayOf(0x1B, '['.code.toByte(), 'C'.code.toByte())),
    Left(  byteArrayOf(0x1B, '['.code.toByte(), 'D'.code.toByte())),
    CtrlC( byteArrayOf(0x03)),
    CtrlD( byteArrayOf(0x04)),
}

// ---------------------------------------------------------------------------
// Private session list item (unchanged from original)
// ---------------------------------------------------------------------------

internal data class SessionItem(
    val id: String, val label: String, val folder: String,
    val isConnected: Boolean,
    val status: SessionStatus?, val tab: ClaudeSession?,
    val remote: com.clauderemote.model.RemoteSession?
)

// ---------------------------------------------------------------------------
// TerminalScreen — primary entry point
// ---------------------------------------------------------------------------

private val SIDEBAR_BESIDE_WIKI = 700.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(
    tabs: List<ClaudeSession>,
    activeTabId: String?,
    // Persists the session list's collapsed folders — see
    // AppSettings.collapsedSessionGroups.
    appSettings: com.clauderemote.storage.AppSettings? = null,
    onTabSwitch: (String) -> Unit,
    onTabClose: (String) -> Unit,
    onSessionLongPress: ((String) -> Unit)? = null,
    /** Opens per-account usage — the same screen the launcher's Usage icon does. */
    onUsage: (() -> Unit)? = null,
    onNewTab: () -> Unit,
    onMenuOpen: () -> Unit,
    onSendCommand: (String) -> Unit,
    /**
     * Kolo 6 (adv M2): one message of the input bar, sent to the tab the caller fixes at the moment of the send (the
     * key-by-key typing below used to re-read the active tab for every part, so a tab switch moved the rest).
     */
    onSendMessage: (String) -> Unit = {},
    /** A slash-command chip or a snippet: one whole command with its Enter (batch B6). */
    onSendChatCommand: (String) -> Unit = { onSendCommand(it + "\r") },
    /** The active tab's messages on their way or not certainly delivered, and forgetting one of them. */
    outgoing: List<com.clauderemote.session.service.OutgoingMessage> = emptyList(),
    onDropOutgoing: (Long) -> Unit = {},
    onSwitchModel: (ClaudeModel) -> Unit,
    onSwitchEffort: ((com.clauderemote.model.ClaudeEffort) -> Unit)? = null,
    onSendEscape: () -> Unit,
    /** The control bar's Esc while the chat is shown; every other Escape is [onSendEscape]. */
    onSendChatEscape: () -> Unit = onSendEscape,
    /** A key or a command from the palette, or from the bars while the chat is shown: what does not go is told in the chat. */
    onSendChatKey: (String) -> Unit = onSendCommand,
    onPageUp: () -> Unit = {},
    onPageDown: () -> Unit = {},
    onReconnect: ((String) -> Unit)? = null,
    onRestartClaude: ((String) -> Unit)? = null,
    onRenameSession: ((sessionId: String, newAlias: String) -> Unit)? = null,
    onAttachFile: (suspend () -> List<String>?)? = null,
    /** The phone's camera, gallery and files, for the session whose field it was tapped in; replaces [onAttachFile]. */
    onAttach: ((sessionId: String, com.clauderemote.session.AttachKind) -> Unit)? = null,
    /**
     * These three take the session whose answer names the path: in the pane grid
     * it is not always the active one, and its folder and server decide.
     */
    onDownloadFile: (suspend (sessionId: String, path: String) -> ByteArray?)? = null,
    onLoadSessionFile: (suspend (sessionId: String, path: String) -> ByteArray?)? = null,
    /** Narrows chat file-path candidates to the ones that are really files on the server. */
    onVerifyPaths: (suspend (sessionId: String, List<String>) -> Set<String>)? = null,
    onSaveFile: ((bytes: ByteArray, suggestedName: String) -> Unit)? = null,
    /** The active tab's CLAUDE.md; null = it could not be read. */
    onFetchClaudeMd: (suspend () -> com.clauderemote.session.ClaudeMdFile?)? = null,
    onSaveClaudeMd: suspend (com.clauderemote.session.ClaudeMdFile, String) -> com.clauderemote.session.ClaudeMdSave =
        { _, _ -> com.clauderemote.session.ClaudeMdSave.Failed },
    onFetchCommands: (suspend () -> List<SlashCommand>)? = null,
    /** Current persisted terminal font size — seeds the A−/A+ control. */
    terminalFontSize: Int = 14,
    onFontSizeChange: ((Int) -> Unit)? = null,
    /** Persisted chat text scale (1f = 100%), forwarded to the transcript views. */
    transcriptFontScale: Float = 1f,
    onTranscriptFontScaleChange: ((Float) -> Unit)? = null,
    onAttachRemote: ((com.clauderemote.model.RemoteSession) -> Unit)? = null,
    remoteSessions: List<com.clauderemote.model.RemoteSession> = emptyList(),
    onRefreshRemote: (() -> Unit)? = null,
    remoteSessionsLoading: Boolean = false,
    contextPercent: Int? = null,
    gitStatus: com.clauderemote.model.GitStatus? = null,
    sessionUsagePercent: Int? = null,
    weekUsagePercent: Int? = null,
    sessionResetMin: Int? = null,
    weekResetMin: Int? = null,
    sessionActivities: Map<String, com.clauderemote.model.SessionActivity> = emptyMap(),
    hookActiveSessions: Set<String> = emptySet(),
    reconnectStatus: Map<String, com.clauderemote.session.ReconnectInfo> = emptyMap(),
    loginFlow: com.clauderemote.model.LoginFlowState? = null,
    /** Claude's renewal banner for the ACTIVE session, when it is on screen. */
    loginExpiry: com.clauderemote.model.LoginExpiryWarning? = null,
    onOpenLoginUrl: (String) -> Unit = {},
    /** Null = sent, else why not (the card says it and keeps the code). */
    onSubmitLoginCode: suspend (String) -> String? = { null },
    onCancelLogin: () -> Unit = {},
    onLogin: (() -> Unit)? = null,
    latencyMs: Long? = null,
    onNavigate: ((String) -> Unit)? = null,
    /** Ctrl/Cmd+Shift+T: undo the newest pending close, else restore the newest recently closed session. */
    onReopenClosed: (() -> Unit)? = null,
    /** Palette rows "Obnovit: …" (label → restore), newest first. */
    closedPaletteEntries: List<Pair<String, () -> Unit>> = emptyList(),
    /** The palette opened: a moment to refresh what [closedPaletteEntries] offers. */
    onPaletteOpened: (() -> Unit)? = null,
    /** "Nedávno zavřené" at the bottom of the side panel (desktop, §3.9). */
    sidePanelFooter: (@Composable () -> Unit)? = null,
    invertColors: Boolean = false,
    onToggleInvertColors: (() -> Unit)? = null,
    onTerminalViewChange: ((CRTerminalView) -> Unit)? = null,
    terminalContent: @Composable (Modifier) -> Unit,
    terminalScrolledUp: Boolean = false,
    terminalPendingOutput: Boolean = false,
    onJumpToLatest: (() -> Unit)? = null,
    transcriptEntries: List<TranscriptEntry> = emptyList(),
    /** Active session's chat is missing older history (see TranscriptStream). */
    transcriptHistory: HistoryPhase? = null,
    remoteStatus: RemoteSessionStatus? = null,
    onTerminalContentVisible: (() -> Unit)? = null,
    activeClaudeSessionId: String? = null,
    transcriptStatus: String? = null,
    sidePanelWidthDp: Int = 220,
    onSidePanelWidthChange: ((Int) -> Unit)? = null,
    // Pane grid (Phase 1, low-risk). Defaulted so existing callers compile
    // unchanged and stay on the single-pane ONE path.
    gridLayout: com.clauderemote.model.GridLayout = com.clauderemote.model.GridLayout.ONE,
    paneSessions: List<String?> = listOf(null, null, null, null),
    paneTranscripts: List<List<TranscriptEntry>> = listOf(emptyList(), emptyList(), emptyList(), emptyList()),
    /** Per-pane counterpart of [transcriptHistory]; mirrors paneTranscripts. */
    paneHistory: List<HistoryPhase?> = listOf(null, null, null, null),
    focusedPaneIndex: Int = 0,
    onSetLayout: ((com.clauderemote.model.GridLayout) -> Unit)? = null,
    // FIX 1: (paneIndex, sessionId?) — index-based focus guarantees exactly
    // one cell ever hosts the single shared raw terminal.
    onFocusPane: ((paneIndex: Int, sessionId: String?) -> Unit)? = null,
    onAssignPane: ((paneIndex: Int, sessionId: String) -> Unit)? = null,
    // #70: Claude is awaiting a choice (AskUserQuestion or permission prompt) on
    // the active session. When the user is in Chat and the feature is enabled, we
    // transiently render the raw terminal so they can answer the real TUI widget.
    awaitingChoice: Boolean = false,
    autoOpenTerminalOnPrompt: Boolean = true,
    // FIX B: per-pane pending-ask flags (size 4, mirrors paneTranscripts).
    // A non-focused pane with pendingAsk=true shows a small "Claude asks" badge;
    // the focused pane uses the existing awaitingChoice auto-switch instead.
    panePendingAsk: List<Boolean> = listOf(false, false, false, false),
    // #75: when true the terminal emulator is kept composed under the Chat overlay
    // so screenReader stays fed in Chat view (Android single-pane only). Desktop
    // keeps the old swap behaviour (false) because AWT SwingPanel bleeds through
    // a Compose overlay and cannot be reliably occluded by a lightweight layer.
    composeTerminalUnderTranscript: Boolean = false,
    connectionLabel: String? = null,
    // Multi-account: accounts available on the active session's server, and
    // the callback to change which one the session runs Claude under.
    accounts: List<com.clauderemote.model.ClaudeAccount> = emptyList(),
    /** Active session folder's account policy — warns on a non-preferred switch. */
    activeFolderPolicy: com.clauderemote.model.FolderPolicy? = null,
    /** Chip fill for the active session's account. */
    activeAccountColor: androidx.compose.ui.graphics.Color? = null,
    /**
     * Account chip per slug for the session lists (drawer and side panel) —
     * see [buildAccountTags]. Empty with a single account, so rows stay clean.
     */
    accountTags: Map<String, AccountTag> = emptyMap(),
    /** Sessions whose active model is Fable — they get a small badge in the lists. */
    fableSessionIds: Set<String> = emptySet(),
    /** Priority sessions (★) per server: serverId → tmux names (shared through the server, FavoriteSessionsStore). */
    priorities: Map<String, Set<String>> = emptyMap(),
    /** Mark or unmark (serverId, tmux name) as a priority session; null hides the controls. */
    onTogglePriority: ((serverId: String, tmuxName: String) -> Unit)? = null,
    onSwitchAccount: ((sessionId: String, accountSlug: String?) -> Unit)? = null,
    /** The limits shown in the "Switch account" dialog, for the active session's server. */
    switchUsage: AccountUsageSource? = null,
    /**
     * A physical keyboard is attached. Together with a landscape window this
     * switches on keyboard mode — see [keyboardMode] below. Only Android sets
     * it; the desktop layout is already built for a keyboard.
     */
    hardwareKeyboard: Boolean = false,
    /**
     * Shortcuts caught by the PLATFORM before they reach Compose — on Android,
     * the terminal view's own key hook, because a focused terminal view may
     * not route keys through Compose's preview handlers at all. Dispatched
     * exactly like the ones [handleShortcut] catches.
     */
    externalShortcuts: kotlinx.coroutines.flow.Flow<AppShortcut>? = null,
    /**
     * Told when keyboard mode starts and stops, and false again when this screen
     * leaves — Android uses it to hide the system bars only while it is on.
     */
    onKeyboardModeChange: ((Boolean) -> Unit)? = null,
    /**
     * Give the terminal keyboard focus (keyboard mode hides the input field).
     * Returns false while the terminal view does not exist yet, so the caller
     * can retry rather than leave keys with nowhere to land.
     */
    onFocusTerminal: (() -> Boolean)? = null,
    /** Opens or closes the wiki beside the session (full screen on a narrow window); null = no wiki here. */
    onWiki: (() -> Unit)? = null,
    /** The wiki stands right of this screen. */
    besideWiki: Boolean = false,
    /** Grows when the keys come back from the wiki panel. */
    keysBack: Int = 0,
    /** The message field is about to be focused by the screen itself. */
    onSessionFocus: () -> Unit = {},
    /** Desktop: after a switch the focus goes to the view on the screen; null = the message field asks for it. */
    focusMoves: FocusMoves? = null,
    /** Quick access (top-bar Jarvis button, Ctrl+Shift+J / Ctrl+Shift+D caught by the platform first); null hides the button. */
    onOpenJarvis: (() -> Unit)? = null,
    onOpenJarvisTalk: (() -> Unit)? = null,
    onDictate: (() -> Unit)? = null,
    /** Ctrl+Shift+I: the voice assistant's field. */
    onWrite: (() -> Unit)? = null,
    onOpenVelin: (() -> Unit)? = null,
    /** Model id of the active session's newest answer, see [liveModel]. */
    liveModelId: String? = null,
    /** Over the chat of a single pane, above the message field: the voice assistant's button. */
    chatOverlay: (@Composable () -> Unit)? = null,
    /** The same over the raw terminal of a single pane, where the terminal lets anything be drawn over it (not the desktop's). */
    terminalOverlay: (@Composable () -> Unit)? = null,
    /** The microphone in the top bar, where neither overlay can stand: over the desktop's raw terminal and beside split panes. */
    onDictateInBar: (() -> Unit)? = null,
    /** What [chatOverlay] needs empty at the end of the chat. */
    chatEndRoom: androidx.compose.ui.unit.Dp = 0.dp,
    /** Told when a raw terminal starts and stops hiding what is drawn in the window (desktop). */
    onTerminalCovers: (Boolean) -> Unit = {},
    /** What is written for each session and not sent yet. */
    drafts: PromptDrafts = PromptDrafts.shared,
    /** Claude's dialogs by session, as the chat answers them; a session without one is answered in the terminal. */
    dialogs: Map<String, com.clauderemote.session.service.DialogCardState> = emptyMap(),
    onDialogAct: (sessionId: String, shown: com.clauderemote.session.service.DialogCardState.Open, com.clauderemote.session.service.DialogAct) -> Unit = { _, _, _ -> },
) {
    val c = CRTheme.colors
    val m = CRTheme.metrics
    val terminalView = LocalCRTerminalView.current
    // Captured once for every FloatingDialog in this screen — a new
    // top-level window (the desktop actual) opens its own composition root
    // and needs these values re-provided explicitly; see CRThemeSnapshot.
    val crThemeSnapshot = com.clauderemote.ui.theme.CRThemeSnapshot.current()

    // #70: transient auto-switch to raw when Claude is awaiting a choice. The
    // user can dismiss (stay in Chat) per-prompt; a NEW prompt re-triggers the
    // switch because the dismiss flag is reset whenever awaitingChoice clears.
    // FIX C: key dismiss state on activeTabId so switching to a different tab
    // that is also awaiting re-arms the auto-switch (no stale dismiss leak).
    var userDismissedPrompt by remember(activeTabId) { mutableStateOf(false) }
    // The user asked for the terminal from the banner.
    var userOpenedPrompt by remember(activeTabId) { mutableStateOf(false) }
    val dialog = activeTabId?.let { dialogs[it] }
    // the tab may still say so when the dialog was answered in the terminal
    val awaitingChoice = awaitingChoice && dialog !is com.clauderemote.session.service.DialogCardState.Gone
    LaunchedEffect(awaitingChoice) { if (!awaitingChoice) { userDismissedPrompt = false; userOpenedPrompt = false } }
    // A message is being written: its text changed just now, or the cursor stands in it (an old draft alone is not that).
    val typing = remember(activeTabId) { PromptTyping() }
    LaunchedEffect(activeTabId) {
        if (activeTabId != null) snapshotFlow { drafts.of(activeTabId).text.text }.drop(1).collect { typing.typed() }
    }
    // Decided when the dialog opens (or turns out to be one the chat cannot answer), not while it stands there: with a message being
    // written the view stays, for the keys on their way would answer the dialog (keyboard mode focuses the terminal).
    // (one the card can only refuse without having read it is not)
    val chatAnswers = (dialog as? com.clauderemote.session.service.DialogCardState.Open)?.view.let { it != null && it !is com.clauderemote.session.DialogView.Unknown }
    val openByItself = awaitingChoice && !chatAnswers && dialog != com.clauderemote.session.service.DialogCardState.Reading
    val writing = remember(activeTabId, openByItself) {
        openByItself && activeTabId != null && !drafts.of(activeTabId).isEmpty && typing.now
    }
    // once the terminal has opened it stays until the prompt is over, also when the chat could answer the next one
    var openedByItself by remember(activeTabId, awaitingChoice) { mutableStateOf(false) }
    if (openByItself && autoOpenTerminalOnPrompt && !writing) openedByItself = true
    val promptAutoSwitch = awaitingChoice && terminalView == CRTerminalView.Transcript &&
        (userOpenedPrompt || openedByItself && !userDismissedPrompt)
    // Render-only view: the persisted `terminalView` is never mutated here.
    val effectiveTerminalView = if (promptAutoSwitch) CRTerminalView.Raw else terminalView
    // The raw terminal on the screen covers every overlay drawn in the window: use a window for it.
    val terminalCovers = effectiveTerminalView == CRTerminalView.Raw && overlaysHideBehindTerminal
    val tellCovers by rememberUpdatedState(onTerminalCovers)
    DisposableEffect(terminalCovers) { tellCovers(terminalCovers); onDispose { tellCovers(false) } }
    // the terminal off the display may take no keys (crd), and the chat has to say so
    val sendKey = if (effectiveTerminalView == CRTerminalView.Transcript) onSendChatKey else onSendCommand

    // State — preserved from original
    var showControlBar by remember { mutableStateOf(true) }
    var compactMode by remember { mutableStateOf(false) }
    // Seeded from (and re-keyed on) the persisted size, so the A−/A+ readout
    // starts at the user's saved value instead of a hardcoded 14 — and follows
    // along when the Settings slider changes it.
    var currentFontSize by remember(terminalFontSize) { mutableStateOf(terminalFontSize) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var moreMenu by remember { mutableStateOf(false) }
    var showRestartConfirm by remember { mutableStateOf(false) }
    // of one session: when another becomes active under the open dialog, "Switch" must not restart that one
    var showSwitchAccountDialog by remember(activeTabId) { mutableStateOf(false) }
    // File download / image preview state
    var showDownloadDialog by remember { mutableStateOf(false) }
    // Session and the path tapped in its answer, awaiting confirmation.
    var pendingFileLink by remember { mutableStateOf<Pair<String, String>?>(null) }
    var downloadBusy by remember { mutableStateOf(false) }
    var downloadError by remember { mutableStateOf<String?>(null) }
    var previewFileName by remember { mutableStateOf<String?>(null) }
    var previewBitmap by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
    // Inline images reuse the same full-screen preview (and its Save) that a
    // tapped file link opens; they already hold the decoded bitmap.
    val openImagePreview: OpenImagePreview = remember {
        { name, bytes, bitmap ->
            previewFileName = name
            previewBytes = bytes
            previewBitmap = bitmap
        }
    }
    var downloadJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val inputFocusRequester = remember { FocusRequester() }
    var showPalette by remember { mutableStateOf(false) }
    /** The tab and the view the palette was opened over. */
    var paletteOver by remember { mutableStateOf<Any?>(null) }
    // What the user picks gets the focus, also the tab or pane that is already shown.
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    remember(focusMoves) { focusMoves?.opened() }
    var focusPicks by remember { mutableStateOf(0) }
    fun picked(tab: String?, raw: Boolean? = null) { focusMoves?.picked(tab, raw); focusPicks++ }
    val switchTab = onTabSwitch
    val onTabSwitch: (String) -> Unit = if (focusMoves == null) switchTab else { id -> picked(id); switchTab(id) }
    val switchPane = onFocusPane
    val onFocusPane = if (focusMoves == null || switchPane == null) switchPane
        else { pane: Int, id: String? -> picked(id); switchPane(pane, id) }
    val assignPane = onAssignPane
    val onAssignPane = if (focusMoves == null || assignPane == null) assignPane
        else { pane: Int, id: String -> if (pane == focusedPaneIndex) picked(id); assignPane(pane, id) }
    val changeView = onTerminalViewChange
    val onTerminalViewChange = if (focusMoves == null || changeView == null) changeView
        else { view: CRTerminalView -> picked(null, raw = view == CRTerminalView.Raw); changeView(view) }
    val rawShown = effectiveTerminalView == CRTerminalView.Raw
    val shownNow by rememberUpdatedState(activeTabId to rawShown)
    val focusMove = remember(focusMoves, activeTabId, rawShown, focusPicks) { focusMoves?.changed(activeTabId, rawShown) }
    LaunchedEffect(activeTabId, focusMove) {
        if (activeTabId == null) return@LaunchedEffect
        typing.focusAsked()
        fun askField() { onSessionFocus(); try { inputFocusRequester.requestFocus() } catch (_: Exception) {} }
        if (focusMoves == null || focusMove == null) askField()
        else {
            focusShownView(focusMove.ask, covered = { showPalette }) {
                if (rawShown && !focusMove.toField) onFocusTerminal?.invoke() == true
                else ((typing.hasFocus || focusMove.stays) && focusMoves.focus.inTextField()).also {
                    if (!it) {
                        // focused in Compose without the window's keys: asked again as it is, it would do nothing
                        if (typing.hasFocus) focusManager.clearFocus(force = true)
                        typing.focusAsked()
                        askField()
                    }
                }
            }
        }
    }
    LaunchedEffect(keysBack) {
        if (keysBack == 0) return@LaunchedEffect
        if (rawShown) { if (!isMobile) onFocusTerminal?.invoke() }
        else if (!isMobile) runCatching { inputFocusRequester.requestFocus() }
    }
    var claudeMd by remember { mutableStateOf<ClaudeMdEditor?>(null) }
    var commands by remember { mutableStateOf(CommandFetcher.getCachedOrFallback()) }
    val activeSession = tabs.find { it.id == activeTabId }
    // Which login the active session runs under, for the status bar. Resolved from
    // the probed account list so the chip shows a human org name rather than the
    // slug; falls back to the slug when the probe came back blank.
    val activeAccountLabel: String? = activeSession?.let { s ->
        accounts.firstOrNull {
            it.slug == (s.accountSlug ?: com.clauderemote.model.ClaudeAccount.DEFAULT_SLUG)
        }?.initials ?: s.accountSlug?.take(2)?.uppercase()
    }
    val scope = rememberCoroutineScope()
    // Pre-typed palette query, set by the shortcuts that open it narrowed.
    var paletteFilter by remember { mutableStateOf("") }
    var showShortcutHelp by remember { mutableStateOf(false) }
    // The side panel's visibility. Shown by default — collapsing it is a
    // deliberate Ctrl+Shift+B, never something the layout decides on its own.
    var sidebarHidden by remember { mutableStateOf(false) }
    // The user's explicit choice, overriding "keyboard + landscape": false turns
    // keyboard mode off (also the escape hatch for a misdetected keyboard — a
    // barcode scanner or YubiKey reports QWERTY too), true turns it on in
    // portrait as well. Null = automatic.
    var keyboardModeOverride by remember { mutableStateOf<Boolean?>(null) }
    // Mirror of the effective mode, so the toggle can flip what is on screen
    // from outside BoxWithConstraints, where the orientation is known.
    var keyboardModeShown by remember { mutableStateOf(false) }
    // Unplugging the keyboard drops the override: a "forced on" left behind
    // would hide the on-screen keys with no keyboard to bring them back.
    LaunchedEffect(hardwareKeyboard) { if (!hardwareKeyboard) keyboardModeOverride = null }
    var showSessionDrawer by remember { mutableStateOf(false) }
    // ONE owner for the collapsed folders. The drawer and the side panel are
    // composed at the same time on desktop; when each kept its own `remember`
    // copy they disagreed on screen and the later write erased the earlier
    // one's folders.
    var collapsedGroups by remember { mutableStateOf(appSettings?.collapsedSessionGroups ?: emptySet()) }
    val toggleGroup: (String) -> Unit = { key ->
        val next = if (key in collapsedGroups) collapsedGroups - key else collapsedGroups + key
        collapsedGroups = next
        // Written on every toggle rather than on exit: Android kills the
        // process in the background without another chance to save.
        appSettings?.collapsedSessionGroups = next
    }
    // Owned here for the same reason as collapsedGroups: the drawer's own
    // composition is thrown away every time it slides shut, so a state held
    // inside it could never survive a close. Held here it does, and the anchor
    // below extends that across an app restart.
    val drawerListState = androidx.compose.foundation.lazy.rememberLazyListState()
    // Kept in state and updated on every close, not read once: a stale anchor
    // from app start would otherwise fight the live scroll position — scroll to
    // the top, close, reopen, and it would yank you back down to where you were
    // an hour ago.
    var drawerAnchor by remember { mutableStateOf(appSettings?.sessionDrawerAnchor.orEmpty()) }
    // tmux's last-activity stamp per session, from the remote listing —
    // the only "when did I last use this" the app has (see TmuxSession).
    val tmuxActivity = remember(remoteSessions) { activityByTmux(remoteSessions) }
    // Own messages sent per session: the chat goes to its end with each of them.
    var ownSends by remember { mutableStateOf(emptyMap<String, Int>()) }
    fun countOwnSend() { activeTabId?.let { ownSends = ownSends + (it to (ownSends[it] ?: 0) + 1) } }

    fun activityInChat(id: String): com.clauderemote.model.SessionActivity? = sessionActivities[id].let {
        val gone = dialogs[id] == com.clauderemote.session.service.DialogCardState.Gone
        if (gone && it == com.clauderemote.model.SessionActivity.APPROVAL_NEEDED) com.clauderemote.model.SessionActivity.WAITING_FOR_INPUT else it
    }
    fun dialogCardOf(id: String?, pane: Int = focusedPaneIndex): DialogCardSlot? = id?.let {
        dialogCardSlot(
            dialogs[id], online = tabs.any { it.id == id && it.status == com.clauderemote.model.SessionStatus.ACTIVE },
            onAct = { shown, act -> onDialogAct(id, shown, act) },
            // the terminal opens only in the focused cell: from another one the first tap makes it that
            onOpenTerminal = { if (id == activeTabId) { picked(null, raw = true); userOpenedPrompt = true; userDismissedPrompt = false } else onFocusPane?.invoke(pane, id) },
        )
    }

    // Tapping a path in a Claude answer opens the confirm dialog. Null when the
    // screen has no download capability, which also hides the links themselves.
    // Remembered so RichBody's UriHandler isn't rebuilt on every recomposition.
    @Composable
    fun fileLinkOf(sessionId: String?): ((String) -> Unit)? = remember(onDownloadFile, sessionId) {
        if (onDownloadFile == null || sessionId == null) null else { path: String ->
            downloadError = null
            downloadBusy = false
            pendingFileLink = sessionId to path
        }
    }

    @Composable
    fun verifyPathsOf(sessionId: String?): (suspend (List<String>) -> Set<String>)? = remember(onVerifyPaths, sessionId) {
        val bound: suspend (List<String>) -> Set<String> = { paths -> onVerifyPaths!!(sessionId!!, paths) }
        bound.takeIf { onVerifyPaths != null && sessionId != null }
    }

    // Shared by the manual "Download file…" dialog and by file links tapped in a
    // Claude answer. [stillOpen] reports whether the dialog that started the
    // download is still on screen — if the user dismissed it mid-flight we drop
    // the result rather than popping a save picker they no longer expect.
    val runDownload: (String, String, () -> Boolean, () -> Unit) -> Unit = { sessionId, path, stillOpen, close ->
        downloadBusy = true
        downloadError = null
        downloadJob = scope.launch {
            val bytes = onDownloadFile?.invoke(sessionId, path)
            if (!stillOpen()) return@launch
            downloadBusy = false
            when {
                bytes === com.clauderemote.session.SessionOrchestrator.DOWNLOAD_TOO_LARGE ->
                    downloadError = "File too large (>50 MB)."
                bytes == null ->
                    downloadError = "Download failed. Check the path and try again."
                else -> {
                    val name = fileNameFromPath(path)
                    if (isImagePath(path)) {
                        previewFileName = name
                        previewBytes = bytes
                        previewBitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                            com.clauderemote.util.decodeImageBitmap(bytes)
                        }
                    } else {
                        onSaveFile?.invoke(bytes, name)
                    }
                    close()
                }
            }
        }
    }

    // Replay terminal buffer when switching back from transcript. Keyed on the
    // EFFECTIVE view so the #70 auto-switch to Raw also triggers a replay.
    // #75: when composeTerminalUnderTranscript is true (Android single-pane) the
    // emulator was never torn down in Chat, so a Chat→Raw transition does NOT need
    // a buffer replay — the live screen is already correct. Replaying would wipe
    // the very prompt the user switched to answer (#70 auto-switch). We still
    // fire the replay on genuine tab-switches (activeTabId changes) because the
    // single shared emulator needs to be seeded with the new session's buffer.
    val prevActiveTabId = remember { mutableStateOf(activeTabId) }
    LaunchedEffect(effectiveTerminalView, activeTabId) {
        val tabSwitched = activeTabId != prevActiveTabId.value
        prevActiveTabId.value = activeTabId
        if (effectiveTerminalView == CRTerminalView.Raw) {
            // Skip view-only Chat→Raw replay when the terminal stayed composed
            // and no tab switch happened (the emulator already shows live state).
            val skipReplay = composeTerminalUnderTranscript && !tabSwitched
            if (!skipReplay) onTerminalContentVisible?.invoke()
        }
    }

    // Unified session list
    val allSessions = remember(tabs, remoteSessions) {
        val connectedTmux = tabs.map { it.tmuxSessionName }.toSet()
        fun parseFolder(raw: String): String {
            var f = raw.trimEnd('/').substringAfterLast('/').ifBlank { raw }
            f = f.replace(Regex("-yolo\\d*$"), "")
            return f.ifBlank { "~" }
        }
        val activeSessions = tabs.map { tab ->
            val parsed = com.clauderemote.model.TmuxNameParser.parse(tab.tmuxSessionName, tab.server.name)
            val alias = tab.alias.ifBlank { parsed.alias }
            val folder = parseFolder(tab.folder)
            val label = alias.ifBlank {
                val rawName = tab.folder.trimEnd('/').substringAfterLast('/').ifBlank { tab.folder }
                if (parsed.isYolo || tab.mode == ClaudeMode.YOLO) "$rawName ⚡" else rawName
            }
            SessionItem(tab.id, label, folder, true, tab.status, tab, null)
        }
        val remoteItems = remoteSessions.filter { remote ->
            remote.tmuxSession.name !in connectedTmux
        }.map { remote ->
            val parsed = com.clauderemote.model.TmuxNameParser.parse(remote.tmuxSession.name, remote.server.name)
            val folder = parseFolder(parsed.folder)
            val label = parsed.alias.ifBlank {
                if (parsed.isYolo) "${parsed.folder} ⚡" else parsed.folder
            }
            SessionItem(remote.tmuxSession.name, label, folder, false, null, null, remote)
        }
        (activeSessions + remoteItems).groupBy { it.folder }.toSortedMap()
    }

    // Keyboard shortcuts — the table, the key rules and the reasons for them
    // live in AppShortcuts; this only says what each one does here.
    fun openPalette(filter: String) {
        paletteFilter = filter
        paletteOver = shownNow
        showPalette = true
        onPaletteOpened?.invoke()
        if (onFetchCommands != null) {
            scope.launch { commands = onFetchCommands.invoke() }
        }
    }

    fun stepSession(delta: Int) {
        if (tabs.size < 2) return
        val current = tabs.indexOfFirst { it.id == activeTabId }.coerceAtLeast(0)
        onTabSwitch(tabs[(current + delta + tabs.size) % tabs.size].id)
    }

    fun dispatchShortcut(shortcut: AppShortcut) {
        // Exhaustive on purpose: adding an AppShortcut does not compile until
        // it does something here, and the help dialog lists it automatically.
        when (shortcut) {
            AppShortcut.PALETTE -> openPalette("")
            AppShortcut.NEW_SESSION -> onNewTab()
            AppShortcut.CLOSE_SESSION -> activeTabId?.let { onTabClose(it) }
            AppShortcut.REOPEN_CLOSED -> onReopenClosed?.invoke()
            AppShortcut.NEXT_SESSION -> stepSession(+1)
            AppShortcut.PREV_SESSION -> stepSession(-1)
            AppShortcut.TOGGLE_SIDEBAR -> sidebarHidden = !sidebarHidden
            AppShortcut.TOGGLE_KEYBOARD_MODE ->
                if (hardwareKeyboard) keyboardModeOverride = !keyboardModeShown
            AppShortcut.TOGGLE_VIEW -> onTerminalViewChange?.invoke(
                if (terminalView == CRTerminalView.Raw) CRTerminalView.Transcript else CRTerminalView.Raw
            )
            AppShortcut.MODEL -> openPalette("model")
            AppShortcut.EFFORT -> openPalette("effort")
            // App catches these first on every screen; here only the ones the platform caught (Android's terminal view)
            AppShortcut.JARVIS -> onOpenJarvis?.invoke()
            AppShortcut.VELIN -> onOpenVelin?.invoke()
            AppShortcut.JARVIS_TALK -> onOpenJarvisTalk?.invoke()
            AppShortcut.DICTATE -> onDictate?.invoke()
            AppShortcut.WRITE -> onWrite?.invoke()
            AppShortcut.HELP -> showShortcutHelp = !showShortcutHelp
        }
    }

    fun handleShortcut(event: KeyEvent): Boolean {
        val shortcut = AppShortcuts.match(event) ?: return false
        dispatchShortcut(shortcut)
        return true
    }

    // Shortcuts the platform caught first (Android's terminal view hook).
    // Whichever path sees a key first consumes it, so each press fires once.
    //
    // rememberUpdatedState, not a direct call: the effect is launched once, and
    // a lambda captured then would act on the tabs/active session of THAT
    // composition — Ctrl+Shift+W in the terminal would close the session that
    // was active when the screen opened, not the one on screen.
    val latestDispatch by rememberUpdatedState<(AppShortcut) -> Unit>({ dispatchShortcut(it) })
    LaunchedEffect(externalShortcuts) {
        externalShortcuts?.collect { latestDispatch(it) }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize().onPreviewKeyEvent { handleShortcut(it) }) {
        val hasMultiple = tabs.size > 1 || remoteSessions.any { r -> tabs.none { it.tmuxSessionName == r.tmuxSession.name } }
        // Split view is a desktop-class feature: on desktop (incl. macOS, where the
        // reported window width can come back below the old hard 700.dp gate — which
        // is why the Layout 1/2/4 picker never appeared there) always offer it when
        // there is more than one session. Phones stay single-pane unless genuinely wide.
        // beside the wiki the sidebar would leave the session a strip: it goes into the drawer
        val wideMode = (!isMobile || maxWidth > 700.dp) && hasMultiple && (!besideWiki || maxWidth >= SIDEBAR_BESIDE_WIKI)
        // Captured once: the more-menu picker runs inside a FloatingDialog lambda
        // that no longer has the BoxWithConstraintsScope receiver in scope.
        val allowQuadLayout = !isMobile || maxWidth > 1000.dp
        // Keyboard mode: a physical keyboard on a landscape screen. Everything
        // the on-screen rows offer is then a key the user already has, so they
        // go and the terminal gets the height (~20 → ~39 rows on a phone).
        val keyboardMode = hardwareKeyboard && (keyboardModeOverride ?: (maxWidth > maxHeight))
        SideEffect { keyboardModeShown = keyboardMode }
        fun openSessions() = when (sessionsSurface(terminalCovers, wideMode, sidebarHidden)) {
            SessionsSurface.SIDE_PANEL -> sidebarHidden = false
            SessionsSurface.DRAWER, SessionsSurface.SHEET -> showSessionDrawer = true
        }
        val sidebarShown = wideMode && !sidebarHidden
        // onDispose matters: leaving the terminal for Settings must bring the
        // status bar back even though the keyboard is still attached.
        DisposableEffect(keyboardMode) {
            onKeyboardModeChange?.invoke(keyboardMode)
            onDispose { onKeyboardModeChange?.invoke(false) }
        }
        // With the input field gone, keys have to land in the terminal without
        // a tap first — on entering keyboard mode, on switching to Raw, and on
        // switching sessions (the terminal view is shared and re-seeded).
        //
        // Chat view gets the INPUT field instead: the emulator stays composed
        // under Chat on Android, so leaving focus in it would send everything
        // typed straight into Claude's prompt behind the visible chat. Re-run
        // when the palette or help closes, since they took focus and nothing
        // else here changes when they go.
        LaunchedEffect(keyboardMode, effectiveTerminalView, activeTabId, showPalette, showShortcutHelp) {
            if (!keyboardMode || showPalette || showShortcutHelp) return@LaunchedEffect
            if (effectiveTerminalView == CRTerminalView.Raw) {
                // The terminal view may not exist yet on a cold open; retry briefly
                // instead of giving up and leaving keys with nowhere to go.
                repeat(15) {
                    if (onFocusTerminal?.invoke() == true) return@LaunchedEffect
                    kotlinx.coroutines.delay(200)
                }
            } else {
                typing.focusAsked()
                onSessionFocus()
                try { inputFocusRequester.requestFocus() } catch (_: Exception) {}
            }
        }

        var sidePanelWidth by remember { mutableStateOf(sidePanelWidthDp.dp) }
        val density = LocalDensity.current

        Row(modifier = Modifier.fillMaxSize()) {
            // Wide-screen side panel
            if (sidebarShown) {
                SessionSidePanel(
                    allSessions = allSessions,
                    activeTabId = activeTabId,
                    sessionActivities = sessionActivities,
                    onTabSwitch = onTabSwitch,
                    onTabClose = onTabClose,
                    onNewTab = onNewTab,
                    onMenuOpen = onMenuOpen,
                    onAttachRemote = onAttachRemote,
                    onRenameSession = onRenameSession,
                    onSessionLongPress = onSessionLongPress,
                    tmuxActivity = tmuxActivity,
                    defaultMode = appSettings?.defaultClaudeMode ?: com.clauderemote.model.ClaudeMode.YOLO,
                    accountTags = accountTags,
                    fableSessionIds = fableSessionIds,
                    priorities = priorities,
                    onTogglePriority = onTogglePriority,
                    collapsedGroups = collapsedGroups,
                    onToggleGroup = toggleGroup,
                    footer = sidePanelFooter,
                    modifier = Modifier.width(sidePanelWidth).fillMaxHeight()
                )
                if (!isMobile) {
                    Box(
                        Modifier
                            .width(4.dp)
                            .fillMaxHeight()
                            .background(c.border.copy(alpha = 0.6f))
                            .draggable(
                                orientation = Orientation.Horizontal,
                                state = rememberDraggableState { delta ->
                                    val newWidth = with(density) {
                                        (sidePanelWidth + delta.toDp()).coerceIn(160.dp, 480.dp)
                                    }
                                    sidePanelWidth = newWidth
                                    onSidePanelWidthChange?.invoke(newWidth.value.toInt())
                                },
                            )
                    )
                }
            }

            Column(modifier = Modifier.weight(1f).fillMaxHeight().background(c.bg)) {

                // ── Topbar (56 dp) ─────────────────────────────────────────
                CRTopBar(
                    activeSession = activeSession,
                    accountLabel = activeAccountLabel,
                    accountColor = activeAccountColor,
                    onAccountClick = if (onSwitchAccount != null && accounts.size > 1) {
                        { showSwitchAccountDialog = true }
                    } else null,
                    sessionActivities = sessionActivities,
                    hasMultiple = hasMultiple,
                    wideMode = wideMode,
                    tabs = tabs,
                    allSessions = allSessions,
                    activeTabId = activeTabId,
                    invertColors = invertColors,
                    terminalView = terminalView,
                    latencyMs = latencyMs,
                    contextPercent = contextPercent,
                    gitStatus = gitStatus,
                    sessionUsagePercent = sessionUsagePercent,
                    weekUsagePercent = weekUsagePercent,
                    compactMode = compactMode,
                    showControlBar = showControlBar,
                    onMenuOpen = onMenuOpen,
                    onTabSwitch = onTabSwitch,
                    onTabClose = onTabClose,
                    onNewTab = onNewTab,
                    onAttachRemote = onAttachRemote,
                    onToggleInvertColors = onToggleInvertColors,
                    onTerminalViewChange = onTerminalViewChange,
                    onToggleCompact = { compactMode = !compactMode },
                    onToggleControlBar = { showControlBar = !showControlBar },
                    // "..." always opens the same in-app menu, in every terminal
                    // view and on every platform: FloatingDialog (see its own doc
                    // comment) is what makes this safe on desktop's Raw view,
                    // where a plain in-window dialog would render behind the
                    // SwingPanel-embedded terminal.
                    onMoreMenu = { moreMenu = true },
                    onOpenDrawer = { openSessions() },
                    onShowSidebar = if (wideMode && sidebarHidden) ({ sidebarHidden = false }) else null,
                    liveModelId = liveModelId,
                    priority = activeSession != null &&
                        activeSession.tmuxSessionName in priorities[activeSession.server.id].orEmpty(),
                    slim = keyboardMode,
                    onDictate = onDictateInBar.takeIf { terminalCovers || (gridLayout != com.clauderemote.model.GridLayout.ONE && wideMode) },
                    onJarvis = onOpenJarvis,
                    onVelin = onOpenVelin,
                )

                // ── Crumb bar (36 dp) ──────────────────────────────────────
                // Not in keyboard mode: it repeats the top bar's title, and the
                // one thing it adds (‹ 3/45 ›) is what Ctrl+Tab does.
                if (activeSession != null && !keyboardMode) {
                    CrumbBar(
                        session = activeSession,
                        activity = sessionActivities[activeSession.id],
                        // Open tabs only, in Ctrl+Tab's order: an arrow never opens a session that has no tab here. A tab
                        // that waits for its first use gets its shell when stepped on, as by Ctrl+Tab or a tap.
                        index = tabs.indexOfFirst { it.id == activeTabId }.coerceAtLeast(0),
                        total = tabs.size.coerceAtLeast(1),
                        onOpenDrawer = { openSessions() },
                        onPrev = { stepSession(-1) },
                        onNext = { stepSession(+1) },
                    )
                }

                // ── More / rename / command dialogs ────────────────────────
                com.clauderemote.ui.components.FloatingDialog(
                    visible = moreMenu,
                    onDismiss = { moreMenu = false },
                    theme = crThemeSnapshot,
                    confirmButton = {},
                    text = {
                            Column {
                                // The session's own actions first: they are what the menu is opened for.
                                if (activeSession != null) {
                                    TextButton(onClick = {
                                        moreMenu = false
                                        showRenameDialog = true
                                    }, modifier = Modifier.fillMaxWidth()) { Text("Rename session", color = c.text) }
                                    if (onSwitchAccount != null && accounts.size > 1) {
                                        TextButton(onClick = {
                                            moreMenu = false
                                            showSwitchAccountDialog = true
                                        }, modifier = Modifier.fillMaxWidth()) {
                                            val currentLabel = accounts.firstOrNull {
                                                (if (it.isDefault) null else it.slug) == activeSession.accountSlug
                                            }?.label
                                            Text(
                                                if (currentLabel != null) "Switch account ($currentLabel)" else "Switch account",
                                                color = c.text,
                                            )
                                        }
                                    }
                                    if (activeSession.status == SessionStatus.DISCONNECTED || activeSession.status == SessionStatus.ERROR) {
                                        TextButton(onClick = { moreMenu = false; onReconnect?.invoke(activeSession.id) },
                                            modifier = Modifier.fillMaxWidth()) { Text("Reconnect", color = c.text) }
                                    }
                                    if (onRestartClaude != null) {
                                        // Shown for every session, disabled rather
                                        // than hidden when it can't run. A menu
                                        // entry that silently isn't there reads as
                                        // "this build can't do it" — which is
                                        // exactly how it was reported from macOS,
                                        // where the same code hid it because the
                                        // session simply wasn't ACTIVE at the time.
                                        val canRestart = activeSession.status == SessionStatus.ACTIVE
                                        TextButton(
                                            onClick = { moreMenu = false; showRestartConfirm = true },
                                            enabled = canRestart,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                if (canRestart) "Restart Claude Code"
                                                else "Restart Claude Code (session not connected)",
                                                color = if (canRestart) c.text else c.textDim,
                                            )
                                        }
                                    }
                                    TextButton(onClick = { moreMenu = false; onTabClose(activeSession.id) },
                                        modifier = Modifier.fillMaxWidth()) {
                                        Text("Close session", color = c.disconnected)
                                    }
                                    HorizontalDivider(color = c.border, modifier = Modifier.padding(vertical = 4.dp))
                                }
                                TextButton(
                                    onClick = {
                                        moreMenu = false
                                        openPalette("")
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("Command Palette", color = c.text) }
                                if (activeSession != null && onTogglePriority != null) {
                                    val isPriority = activeSession.tmuxSessionName in priorities[activeSession.server.id].orEmpty()
                                    TextButton(
                                        onClick = {
                                            moreMenu = false
                                            onTogglePriority(activeSession.server.id, activeSession.tmuxSessionName)
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(if (isPriority) "★ Zrušit prioritu" else "☆ Označit jako prioritní", color = c.text) }
                                }
                                if (onWiki != null) TextButton(
                                    onClick = { moreMenu = false; onWiki() },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("Wiki", color = c.text) }
                                // Discoverable without knowing the shortcut that opens it.
                                TextButton(
                                    onClick = { moreMenu = false; showShortcutHelp = true },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("Klávesové zkratky (Ctrl+Shift+H)", color = c.text) }
                                if (hardwareKeyboard) {
                                    TextButton(
                                        onClick = { moreMenu = false; keyboardModeOverride = !keyboardMode },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            if (keyboardMode) "Vypnout klávesnicový režim (Ctrl+Shift+L)"
                                            else "Zapnout klávesnicový režim (Ctrl+Shift+L)",
                                            color = c.text,
                                        )
                                    }
                                }
                                if (onFetchClaudeMd != null) {
                                    TextButton(onClick = {
                                        moreMenu = false
                                        scope.launch { claudeMd = ClaudeMdEditor(onFetchClaudeMd.invoke(), onSaveClaudeMd) }
                                    }, modifier = Modifier.fillMaxWidth()) { Text("View CLAUDE.md", color = c.text) }
                                }
                                if (onUsage != null) {
                                    // Here as well as in the launcher: "which
                                    // account still has room" gets asked
                                    // mid-session, exactly when walking back out
                                    // to the launcher costs you the terminal you
                                    // were reading.
                                    TextButton(onClick = {
                                        moreMenu = false
                                        onUsage()
                                    }, modifier = Modifier.fillMaxWidth()) {
                                        Text("Usage podle účtů", color = c.text)
                                    }
                                }
                                // Draws it again from the buffer; sends nothing, so no text in the prompt is lost.
                                if (effectiveTerminalView == CRTerminalView.Raw && onTerminalContentVisible != null) {
                                    TextButton(onClick = { moreMenu = false; onTerminalContentVisible() },
                                        modifier = Modifier.fillMaxWidth()) { Text("Redraw terminal", color = c.text) }
                                }
                                if (onDownloadFile != null) {
                                    TextButton(onClick = {
                                        moreMenu = false
                                        downloadError = null
                                        downloadBusy = false
                                        showDownloadDialog = true
                                    }, modifier = Modifier.fillMaxWidth()) { Text("Download file…", color = c.text) }
                                }
                                // Pane grid layout picker — wide screens only.
                                // Phones stay single-pane (the picker is hidden).
                                if (wideMode && onSetLayout != null) {
                                    HorizontalDivider(color = c.border, modifier = Modifier.padding(vertical = 4.dp))
                                    Text(
                                        "Layout",
                                        style = CRType.sectionH,
                                        color = c.textDim,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                                    )
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        // "4" gated behind a wider threshold so
                                        // quarters aren't offered on tablet-width.
                                        val allowQuad = allowQuadLayout
                                        val opts = buildList {
                                            add(com.clauderemote.model.GridLayout.ONE to "1")
                                            add(com.clauderemote.model.GridLayout.TWO to "2")
                                            if (allowQuad) add(com.clauderemote.model.GridLayout.QUAD to "4")
                                        }
                                        opts.forEach { (layout, label) ->
                                            val selected = gridLayout == layout
                                            FilledTonalButton(
                                                onClick = {
                                                    moreMenu = false
                                                    onSetLayout.invoke(layout)
                                                },
                                                colors = ButtonDefaults.filledTonalButtonColors(
                                                    containerColor = if (selected) c.accent else c.surface2,
                                                    contentColor = if (selected) c.accentInk else c.text,
                                                ),
                                                modifier = Modifier.size(40.dp),
                                                contentPadding = PaddingValues(0.dp)
                                            ) { Text(label) }
                                        }
                                    }
                                }
                                HorizontalDivider(color = c.border, modifier = Modifier.padding(vertical = 4.dp))
                                // Font size — follows the view that's actually on
                                // screen. Unconditionally driving the terminal size
                                // here meant tapping A+ in Chat changed the hidden
                                // raw grid and looked like a dead button, while the
                                // control that did something sat in the transcript
                                // status bar's "▾" menu.
                                val chatFontActive = effectiveTerminalView == CRTerminalView.Transcript
                                FontStepRow(
                                    chat = chatFontActive,
                                    chatScale = transcriptFontScale,
                                    terminalSize = currentFontSize,
                                    onChatScale = { onTranscriptFontScaleChange?.invoke(it) },
                                    onTerminalSize = { currentFontSize = it; onFontSizeChange?.invoke(it) },
                                )
                                // Top-bar density toggles — moved here out of the
                                // always-visible bar to free horizontal space.
                                HorizontalDivider(color = c.border, modifier = Modifier.padding(vertical = 4.dp))
                                TextButton(onClick = { moreMenu = false; compactMode = !compactMode },
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text(if (compactMode) "Show full bar" else "Minimize bar", color = c.text)
                                }
                                if (!compactMode) {
                                    TextButton(onClick = { moreMenu = false; showControlBar = !showControlBar },
                                        modifier = Modifier.fillMaxWidth()) {
                                        Text(if (showControlBar) "Hide control bar" else "Show control bar", color = c.text)
                                    }
                                }
                            }
                        }
                    )

                if (activeSession != null) {
                    com.clauderemote.ui.components.FloatingDialog(
                        visible = showRestartConfirm,
                        onDismiss = { showRestartConfirm = false },
                        theme = crThemeSnapshot,
                        title = { Text("Restart Claude Code", color = c.text) },
                        text = {
                            Text(
                                "Restarts the claude process in this session (e.g. to pick up an update) and resumes the SAME conversation. Any in-progress task is interrupted.",
                                color = c.textDim,
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showRestartConfirm = false
                                onRestartClaude?.invoke(activeSession.id)
                            }) { Text("Restart", color = c.accent) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showRestartConfirm = false }) { Text("Cancel", color = c.textDim) }
                        }
                    )
                }

                if (activeSession != null && showSwitchAccountDialog) {
                    SwitchAccountDialog(
                        folderPolicy = activeFolderPolicy,
                        accounts = accounts,
                        currentSlug = activeSession.accountSlug,
                        onDismiss = { showSwitchAccountDialog = false },
                        onConfirm = { slug ->
                            showSwitchAccountDialog = false
                            onSwitchAccount?.invoke(activeSession.id, slug)
                        },
                        usage = switchUsage,
                    )
                }

                // File download dialog
                if (showDownloadDialog && onDownloadFile != null) {
                    DownloadPathDialog(
                        busy = downloadBusy,
                        errorMessage = downloadError,
                        onDismiss = {
                            downloadJob?.cancel()
                            downloadJob = null
                            downloadBusy = false
                            showDownloadDialog = false
                        },
                        onConfirm = { path ->
                            activeTabId?.let { id -> runDownload(id, path, { showDownloadDialog }, { showDownloadDialog = false }) }
                        },
                    )
                }

                // Confirmation for a file path tapped in a Claude answer.
                val link = pendingFileLink
                if (link != null && onDownloadFile != null) {
                    RemoteFileLinkDialog(
                        path = link.second,
                        busy = downloadBusy,
                        errorMessage = downloadError,
                        onDismiss = {
                            downloadJob?.cancel()
                            downloadJob = null
                            downloadBusy = false
                            pendingFileLink = null
                        },
                        onConfirm = {
                            runDownload(link.first, link.second, { pendingFileLink != null }, { pendingFileLink = null })
                        },
                    )
                }

                // Image preview dialog
                val pName = previewFileName
                val pBytes = previewBytes
                if (pName != null && pBytes != null) {
                    ImagePreviewDialog(
                        fileName = pName,
                        bitmap = previewBitmap,
                        onSave = {
                            onSaveFile?.invoke(pBytes, pName)
                            previewFileName = null
                            previewBytes = null
                            previewBitmap = null
                        },
                        onClose = {
                            previewFileName = null
                            previewBytes = null
                            previewBitmap = null
                        },
                    )
                }

                // Disconnected banner. When an auto-reconnect is actively in
                // progress we show its live status ("Reconnecting… (N/3)" /
                // "Retrying in Ns") so the user knows recovery is already
                // underway — the manual "Reconnect" button stays as an override.
                ConnectionBanner(tabs, activeSession, activeSession?.let { reconnectStatus[it.id] }, onReconnect)

                // Renewal warning. Claude prints "Your login expires in N days ·
                // run /login to renew" into the session banner, which is raw
                // terminal chrome — it never reaches the transcript, so in Chat
                // view the user had no way to learn their seat was about to
                // lapse. Suppressed while the login card is up, since at that
                // point the renewal is already under way.
                val expiryWarning = loginExpiry?.takeIf {
                    it.sessionId == activeSession?.id &&
                        !(loginFlow != null && loginFlow.sessionId == activeSession?.id)
                }
                if (expiryWarning != null) {
                    // Yellow, matching Claude's own warning colour for this
                    // banner — and deliberately not red: nothing is broken yet.
                    Surface(color = c.tintYellow) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                when (val d = expiryWarning.days) {
                                    null -> "Přihlášení brzy vyprší"
                                    0 -> "Přihlášení vyprší dnes"
                                    1 -> "Přihlášení vyprší za 1 den"
                                    in 2..4 -> "Přihlášení vyprší za $d dny"
                                    else -> "Přihlášení vyprší za $d dní"
                                } + (activeAccountLabel?.let { " · $it" } ?: ""),
                                style = CRType.bodyDim,
                                color = c.text,
                                modifier = Modifier.weight(1f),
                            )
                            if (onLogin != null) {
                                TextButton(onClick = onLogin) { Text("Obnovit", color = c.accent) }
                            }
                        }
                    }
                }

                // Login / switch-account card. Claude `/login` prints an OAuth URL
                // hard-wrapped across terminal rows plus a "Paste code here" prompt;
                // copying the wrapped URL from the raw terminal breaks it. This card
                // surfaces the de-wrapped URL (open in browser / copy) and pastes the
                // resulting code back into the session.
                if (loginFlow != null && loginFlow.sessionId == activeSession?.id) {
                    val clipboard = LocalClipboardManager.current
                    var loginCode by remember(loginFlow.sessionId) { mutableStateOf("") }
                    var loginSending by remember(loginFlow.sessionId) { mutableStateOf(false) }
                    var loginError by remember(loginFlow.sessionId) { mutableStateOf<String?>(null) }
                    Surface(color = c.surface) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text("Přihlásit / přepnout účet", style = CRType.cardTitle, color = c.text)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { onOpenLoginUrl(loginFlow.url) }) {
                                    Text("Otevřít přihlášení", color = c.accent)
                                }
                                TextButton(onClick = { clipboard.setText(AnnotatedString(loginFlow.url)) }) {
                                    Text("Kopírovat URL", color = c.accent)
                                }
                            }
                            OutlinedTextField(
                                value = loginCode,
                                onValueChange = { loginCode = it },
                                label = { Text("Kód") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    clipboard.getText()?.text?.let { loginCode = it }
                                }) { Text("Vložit ze schránky", color = c.accent) }
                                // the code stays here until it is sent; then the card itself goes
                                val canSubmit = loginCode.isNotBlank() && !loginSending
                                TextButton(enabled = canSubmit, onClick = {
                                    loginSending = true
                                    scope.launch {
                                        try { loginError = onSubmitLoginCode(loginCode) } finally { loginSending = false }
                                    }
                                }) { Text("Odeslat", color = if (canSubmit) c.accent else c.textDim) }
                                TextButton(onClick = { onCancelLogin() }) {
                                    Text("Zrušit", color = c.textDim)
                                }
                            }
                            loginError?.let { Text(it, style = CRType.bodyDim, color = c.text) }
                            Text(
                                "URL zkopíruj/otevři, přihlas se, kód vlož sem.",
                                style = CRType.bodyDim,
                                color = c.textDim,
                            )
                        }
                    }
                }

                // Rename dialog
                if (activeSession != null && showRenameDialog) {
                    RenameSessionDialog(
                        initialAlias = activeSession.alias.ifBlank { activeSession.displayLabel },
                        onConfirm = { alias -> showRenameDialog = false; onRenameSession?.invoke(activeSession.id, alias) },
                        onDismiss = { showRenameDialog = false },
                    )
                }

                // Command palette
                if (showPalette) {
                    val dialogOpen = activeTabId?.let { sessionActivities[it] } == SessionActivity.APPROVAL_NEEDED
                    val paletteActions = remember(tabs, activeTabId, commands, closedPaletteEntries, remoteSessions, dialogOpen) {
                        buildPaletteActions(
                            tabs = tabs,
                            activeTabId = activeTabId,
                            slashCommands = commands,
                            onSendCommand = onSendChatKey,
                            onTabSwitch = onTabSwitch,
                            onTabClose = onTabClose,
                            onNewTab = onNewTab,
                            onReconnect = onReconnect,
                            onSwitchModel = onSwitchModel,
                            onSendEscape = { onSendChatKey(com.clauderemote.session.ClaudeConfig.escapeSequence()) },
                            onNavigate = { target -> onNavigate?.invoke(target) },
                            onSwitchEffort = onSwitchEffort,
                            restoreClosed = closedPaletteEntries,
                            remoteSessions = remoteSessions,
                            onAttachRemote = onAttachRemote,
                            dialogOpen = dialogOpen,
                            onSendChatCommand = { countOwnSend(); onSendChatCommand(it) },
                        )
                    }
                    CommandPaletteDialog(
                        actions = paletteActions,
                        onDismiss = {
                            showPalette = false
                            // back to the terminal, unless a message was being written before or the app has shown another tab
                            // (read as a state: the palette's window keeps the first onDismiss it was given)
                            if (paletteOver == shownNow && focusMoves?.focus?.inTextField() == false) picked(null)
                        },
                        initialFilter = paletteFilter,
                        asWindow = terminalCovers,
                    )
                }

                ShortcutHelpDialog(
                    visible = showShortcutHelp,
                    theme = crThemeSnapshot,
                    onDismiss = { showShortcutHelp = false },
                )

                // CLAUDE.md editor dialog
                claudeMd?.let { ClaudeMdDialog(it, scope, crThemeSnapshot, onClose = { claudeMd = null }) }

                // #70: thin banner while Claude asks: on the terminal it leads back to the chat, in the chat to the terminal.
                // The card in the chat says all that itself.
                val cardShown = !promptAutoSwitch && (dialog is com.clauderemote.session.service.DialogCardState.Open ||
                    dialog == com.clauderemote.session.service.DialogCardState.Reading)
                if (awaitingChoice && terminalView == CRTerminalView.Transcript && !cardShown) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(c.approval.copy(alpha = 0.18f))
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            if (promptAutoSwitch) "Claude is asking — answer here" else "Claude is asking",
                            style = CRType.bodyDim,
                            color = c.approval,
                        )
                        TextButton(onClick = { picked(null, raw = !promptAutoSwitch); userDismissedPrompt = promptAutoSwitch; userOpenedPrompt = !promptAutoSwitch }) {
                            Text(if (promptAutoSwitch) "Back to chat" else "Open terminal", style = CRType.bodyDim, color = c.accent)
                        }
                    }
                }

                // ── Terminal body ─────────────────────────────────────────
                // #70: render off the EFFECTIVE view so the prompt auto-switch
                // can transiently show raw without touching the persisted setting.
                val isTranscript = effectiveTerminalView == CRTerminalView.Transcript
                val gridActive = gridLayout != com.clauderemote.model.GridLayout.ONE && wideMode
                if (gridActive) {
                    // Additive grid path. Only the cell at focusedPaneIndex uses the
                    // single shared raw terminal when the global toggle is Raw; every
                    // other cell shows its own live transcript (Chat). Focus is tracked
                    // by PANE INDEX — not session id — so exactly one cell ever hosts
                    // terminalContent regardless of how sessions are assigned.
                    Box(modifier = Modifier.fillMaxWidth().weight(1f).background(c.bg)) {
                        @Composable
                        fun PaneCell(i: Int, modifier: Modifier) {
                            val sid = paneSessions.getOrNull(i)
                            // FIX 1: focused by INDEX, not by sid==activeTabId.
                            val focused = (i == focusedPaneIndex)
                            val cellMod = modifier
                                .background(c.bg)
                                .border(
                                    width = if (focused) 2.dp else 1.dp,
                                    color = if (focused) c.accent else c.border,
                                )
                            if (sid == null) {
                                // Empty pane → session picker.
                                var pick by remember { mutableStateOf(false) }
                                Box(
                                    modifier = cellMod.clickable {
                                        onFocusPane?.invoke(i, null)
                                        pick = true
                                    },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("Tap to choose session", style = CRType.bodyDim, color = c.textDim)
                                    PaneSessionPicker(
                                        expanded = pick,
                                        asSheet = terminalCovers,
                                        tabs = tabs,
                                        onPick = { id -> pick = false; onAssignPane?.invoke(i, id) },
                                        onDismiss = { pick = false },
                                    )
                                }
                            } else {
                                val tab = tabs.firstOrNull { it.id == sid }
                                Column(modifier = cellMod.clickable { onFocusPane?.invoke(i, sid) }) {
                                    // Thin per-cell label: activity dot + title + reassign button.
                                    // FIX 5: "▾" opens the picker so a filled pane can be reassigned.
                                    var reassignPick by remember { mutableStateOf(false) }
                                    Row(
                                        modifier = Modifier.fillMaxWidth().background(c.surface)
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        val dot = activityDotColor(
                                            sessionActivities[sid],
                                            tab?.status ?: SessionStatus.ACTIVE
                                        )
                                        Box(modifier = Modifier.size(8.dp).background(dot, CircleShape))
                                        Text(
                                            tab?.tabTitle?.ifBlank { tab.displayLabel } ?: sid,
                                            style = CRType.monoTiny,
                                            color = if (focused) c.accent else c.textDim,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        // Reassign affordance — tap "▾" to swap the session in this pane.
                                        Box {
                                            Text(
                                                "▾",
                                                style = CRType.monoTiny,
                                                color = c.textDim,
                                                modifier = Modifier.clickable(
                                                    interactionSource = remember { MutableInteractionSource() },
                                                    indication = null,
                                                ) { reassignPick = true }
                                            )
                                            PaneSessionPicker(
                                                expanded = reassignPick,
                                                asSheet = terminalCovers,
                                                tabs = tabs,
                                                onPick = { id -> reassignPick = false; onAssignPane?.invoke(i, id) },
                                                onDismiss = { reassignPick = false },
                                            )
                                        }
                                        // FIX B: badge on non-focused pane that is awaiting a choice.
                                        // Focused pane uses the full auto-switch; badge is for background panes.
                                        if (!focused && panePendingAsk.getOrElse(i) { false }) {
                                            Pill(
                                                text = "asks",
                                                background = c.approval.copy(alpha = 0.25f),
                                                foreground = c.approval,
                                            )
                                        }
                                        // Reconnect indicator: a pane whose session is silently
                                        // reconnecting must not look inertly frozen.
                                        rememberReconnectLabel(reconnectStatus[sid], compact = true)?.let { rl ->
                                            Pill(
                                                text = rl,
                                                background = c.tintRed,
                                                foreground = c.disconnected,
                                            )
                                        }
                                    }
                                    Box(modifier = Modifier.fillMaxSize()) {
                                        // FIX 1: only the focused cell (by index) renders terminalContent.
                                        if (focused && effectiveTerminalView == CRTerminalView.Raw) {
                                            terminalContent(Modifier.fillMaxSize())
                                            JumpToLatestPill(
                                                visible = terminalScrolledUp && terminalPendingOutput,
                                                onClick = { onJumpToLatest?.invoke() },
                                                modifier = Modifier.align(Alignment.BottomCenter),
                                            )
                                        } else {
                                            TranscriptView(
                                                entries = paneTranscripts.getOrNull(i) ?: emptyList(),
                                                history = paneHistory.getOrNull(i),
                                                modifier = Modifier.fillMaxSize(),
                                                activity = activityInChat(sid),
                                                hookActive = sid in hookActiveSessions,
                                                claudeSessionId = tab?.claudeSessionId,
                                                onFileLink = fileLinkOf(sid),
                                                onVerifyPaths = verifyPathsOf(sid),
                                                loadImage = onLoadSessionFile?.let { load ->
                                                    val bound: ServerImageLoader = { path -> load(sid, path) }
                                                    bound
                                                },
                                                onOpenImage = openImagePreview,
                                                imageScope = sid,
                                                ownSendTick = ownSends[sid] ?: 0,
                                                accountLabel = accounts.firstOrNull { a ->
                                                    a.slug == (tab?.accountSlug ?: com.clauderemote.model.ClaudeAccount.DEFAULT_SLUG)
                                                }?.initials,
                                                fontScale = transcriptFontScale,
                                                onFontScaleChange = onTranscriptFontScaleChange,
                                                dialogCard = dialogCardOf(sid, i),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (gridLayout == com.clauderemote.model.GridLayout.TWO) {
                            Row(modifier = Modifier.fillMaxSize()) {
                                PaneCell(0, Modifier.weight(1f).fillMaxHeight())
                                VerticalDivider(modifier = Modifier.fillMaxHeight().width(1.dp), color = c.border)
                                PaneCell(1, Modifier.weight(1f).fillMaxHeight())
                            }
                        } else { // QUAD
                            Column(modifier = Modifier.fillMaxSize()) {
                                Row(modifier = Modifier.fillMaxWidth().weight(1f)) {
                                    PaneCell(0, Modifier.weight(1f).fillMaxHeight())
                                    VerticalDivider(modifier = Modifier.fillMaxHeight().width(1.dp), color = c.border)
                                    PaneCell(1, Modifier.weight(1f).fillMaxHeight())
                                }
                                HorizontalDivider(modifier = Modifier.fillMaxWidth().height(1.dp), color = c.border)
                                Row(modifier = Modifier.fillMaxWidth().weight(1f)) {
                                    PaneCell(2, Modifier.weight(1f).fillMaxHeight())
                                    VerticalDivider(modifier = Modifier.fillMaxHeight().width(1.dp), color = c.border)
                                    PaneCell(3, Modifier.weight(1f).fillMaxHeight())
                                }
                            }
                        }
                    }
                } else {
                    Box(modifier = Modifier.fillMaxWidth().weight(1f).background(c.bg)) {
                        // Compose the terminal when showing Raw, OR on Android single-pane
                        // in Chat (#75): the emulator must stay alive so screenReader can
                        // detect a pending prompt that is visible on-screen but not yet in
                        // the transcript JSONL. Desktop keeps the old swap (no SwingPanel in
                        // tree during Chat) because a Compose overlay cannot reliably occlude
                        // a heavyweight AWT component.
                        if (!isTranscript || composeTerminalUnderTranscript) {
                            CompositionLocalProvider(LocalTerminalOnDisplay provides !isTranscript) {
                                terminalContent(Modifier.fillMaxSize())
                            }
                        }
                        if (isTranscript) {
                            // Chat overlay — opaque so the hidden terminal doesn't bleed
                            // through. We only need to swallow TAPS so they don't reach
                            // the focusable TerminalView underneath (keyboard / keystroke
                            // leak). The previous version consumed EVERY pointer change in
                            // a raw awaitPointerEvent loop, which also ate vertical DRAGS —
                            // so the child LazyColumn often couldn't scroll. detectTapGestures
                            // claims taps/long-press only and leaves drag deltas for the
                            // transcript list, fixing scroll-by-drag while still blocking
                            // tap-through.
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(c.bg)
                                    .pointerInput(Unit) {
                                        detectTapGestures(onLongPress = {}, onTap = {})
                                    }
                            ) {
                                TranscriptView(
                                    entries = transcriptEntries,
                                    history = transcriptHistory,
                                    modifier = Modifier.fillMaxSize(),
                                    contextPercent = contextPercent,
                                    sessionUsagePercent = sessionUsagePercent,
                                    weekUsagePercent = weekUsagePercent,
                                    sessionResetMin = sessionResetMin,
                                    weekResetMin = weekResetMin,
                                    latencyMs = latencyMs,
                                    remoteStatus = remoteStatus,
                                    activity = activeTabId?.let { activityInChat(it) },
                                    hookActive = activeTabId?.let { it in hookActiveSessions } ?: false,
                                    claudeSessionId = activeClaudeSessionId,
                                    streamStatus = transcriptStatus,
                                    connectionLabel = connectionLabel,
                                    onFileLink = fileLinkOf(activeTabId),
                                    onVerifyPaths = verifyPathsOf(activeTabId),
                                    loadImage = activeTabId?.let { id ->
                                        onLoadSessionFile?.let { load ->
                                            val bound: ServerImageLoader = { path -> load(id, path) }
                                            bound
                                        }
                                    },
                                    onOpenImage = openImagePreview,
                                    imageScope = activeTabId ?: "",
                                    ownSendTick = ownSends[activeTabId] ?: 0,
                                    accountLabel = activeAccountLabel,
                                    fontScale = transcriptFontScale,
                                    onFontScaleChange = onTranscriptFontScaleChange,
                                    dialogCard = dialogCardOf(activeTabId),
                                    endRoom = chatEndRoom,
                                )
                                chatOverlay?.invoke()
                            }
                        } else {
                            JumpToLatestPill(
                                visible = terminalScrolledUp && terminalPendingOutput,
                                onClick = { onJumpToLatest?.invoke() },
                                modifier = Modifier.align(Alignment.BottomCenter),
                            )
                            if (!terminalCovers) terminalOverlay?.invoke()
                        }
                    }
                }

                if (!compactMode) {
                    // Snippet bar
                    val snippets = activeSession?.server?.snippets ?: emptyList()
                    if (snippets.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(c.surface)
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            snippets.forEach { snip ->
                                AssistChip(
                                    onClick = { countOwnSend(); onSendChatCommand(snip) },
                                    label = {
                                        Text(
                                            if (snip.length > 20) snip.take(18) + ".." else snip,
                                            style = CRType.pill
                                        )
                                    },
                                    modifier = Modifier.height(28.dp)
                                )
                            }
                        }
                    }


                    // ── Prompt input ────────────────────────────────────────
                    // Keyboard mode in Raw view types straight into the terminal,
                    // so the field would only duplicate it. Chat view keeps it —
                    // there it is the only way to write.
                    if (activeSession != null && !(keyboardMode && effectiveTerminalView == CRTerminalView.Raw)) {
                        var restored by remember { mutableStateOf<String?>(null) }
                        OutgoingStrip(outgoing, onRestore = { restored = it.text; onDropOutgoing(it.id) }, onDrop = { onDropOutgoing(it.id) })
                        UploadWaitNotice(activeSession.id)
                        Column(Modifier.onFocusChanged { typing.focus(it.hasFocus) }) {
                          PromptInputBar(
                            draft = drafts.of(activeSession.id),
                            restored = restored,
                            onRestored = { restored = null },
                            onSendChatCommand = { countOwnSend(); onSendChatCommand(it) },
                            commands = commands,
                            onSend = { text ->
                                // Two send strategies depending on whether
                                // the input is a slash command:
                                //
                                // 1) Slash commands ("/clear", "/resume",
                                //    etc.) need claude TUI's keystroke
                                //    handler to open the command palette
                                //    on the first '/', then filter on
                                //    subsequent characters, then ENTER to
                                //    select. If we send the whole string
                                //    as a burst, claude detects it as a
                                //    paste and lands "/clear" in the
                                //    prompt as plain text instead — the
                                //    user then sees "//clear" rendered by
                                //    claude (its own '/' indicator + the
                                //    pasted '/clear') and the command is
                                //    never executed. Send char-by-char
                                //    with a small gap so each character
                                //    arrives as its own keystroke.
                                //
                                // 2) Regular text: body + Enter as TWO
                                //    writes with a short gap. Single
                                //    text+\r is misdetected as paste,
                                //    forcing the user to press Send
                                //    twice. Bracketed-paste markers were
                                //    the wrong fix: claude in the tmux
                                //    PTY never negotiated \e[?2004h and
                                //    rendered '[200~' literally.
                                // kolo 6 (adv M2, F5): both strategies run in ClaudeControlService.sendMessage, for
                                // the tab fixed at this send; a part that is not sent stops the rest (no Enter alone)
                                countOwnSend()
                                onSendMessage(text)
                            },
                            onSendCommand = onSendCommand,
                            // an empty field sends nothing from the chat: its Enter could answer a dialog the user does not see
                            emptySendsEnter = effectiveTerminalView == CRTerminalView.Raw,
                            onAttachFile = onAttachFile,
                            onAttach = onAttach?.let { attach -> { kind -> attach(activeSession.id, kind) } },
                            // when the terminal gets the focus the field must not ask for itself as it changes with the tab
                            inputFocusRequester = inputFocusRequester.takeUnless { focusMove != null && rawShown && !focusMove.toField },
                            takesFocus = focusMove?.stays != true,
                          )
                        }
                    }

                    // ── Special keys row (spec §6.3 CRITICAL) ──────────────
                    if (isMobile && activeSession != null && !keyboardMode) {
                        SpecialKeysRow(
                            onKey = { key ->
                                sendKey(String(key.bytes.map { it.toInt().toChar() }.toCharArray()))
                            },
                            onMore = { openPalette("") },
                            bottomPadding = if (showControlBar) 0.dp else 6.dp,
                        )
                    }

                    // ── Control bar ─────────────────────────────────────────
                    // Not in keyboard mode: the model is already in the top bar,
                    // the mode in Claude's own statusline, and both are changed
                    // from the keyboard (Ctrl+Shift+M / E, Shift+Tab).
                    if (showControlBar && activeSession != null && !keyboardMode) {
                        CRControlBar(
                            session = activeSession,
                            activity = sessionActivities[activeSession.id],
                            onSendCommand = sendKey,
                            onSendEscape = if (effectiveTerminalView == CRTerminalView.Transcript) {
                                { onSendChatKey(com.clauderemote.session.ClaudeConfig.escapeSequence()) }
                            } else onSendEscape,
                            onEsc = if (effectiveTerminalView == CRTerminalView.Transcript) onSendChatEscape else onSendEscape,
                            onPageUp = onPageUp,
                            onPageDown = onPageDown,
                            onSwitchModel = onSwitchModel,
                            onSwitchEffort = onSwitchEffort,
                            liveModelId = liveModelId,
                            newestAnswerId = remember(transcriptEntries) { com.clauderemote.session.service.latestAnswer(transcriptEntries)?.id },
                            // "/cmd" used to open a narrower slash-command-only
                            // picker (CommandPicker) — a strict subset of the
                            // fuzzy CommandPaletteDialog the "/" special key
                            // already opens (slash commands PLUS tab/model/
                            // navigation actions). Route both to the one
                            // command surface instead of maintaining two.
                            onOpenCommands = { openPalette("") },
                        )
                    }
                }

            } // end Column
        } // end Row

        // ── SessionDrawer overlay ──────────────────────────────────────────
        SessionDrawer(
            open = showSessionDrawer && !terminalCovers,
            sessions = tabs,
            activities = sessionActivities,
            activeId = activeTabId ?: "",
            remoteSessions = remoteSessions,
            onPick = { id ->
                onTabSwitch(id)
                showSessionDrawer = false
            },
            onAttachRemote = onAttachRemote?.let { handler ->
                { remote ->
                    handler(remote)
                    showSessionDrawer = false
                }
            },
            onNew = {
                onNewTab()
                showSessionDrawer = false
            },
            onClose = { showSessionDrawer = false },
            // Keep the drawer open behind the menu — the context sheet floats
            // over the session list instead of dismissing it.
            onLongPressSession = onSessionLongPress,
            onLogin = onLogin,
            collapsedGroups = collapsedGroups,
            onToggleGroup = toggleGroup,
            onSetCollapsedGroups = { next ->
                collapsedGroups = next
                appSettings?.collapsedSessionGroups = next
            },
            listState = drawerListState,
            priorities = priorities,
            onTogglePriority = onTogglePriority,
            restoreAnchor = drawerAnchor,
            // Written on close rather than on every scroll tick: one prefs write
            // per drawer visit, and the value is only ever read on a cold start.
            onAnchorChange = { key ->
                drawerAnchor = key
                appSettings?.sessionDrawerAnchor = key
            },
            defaultMode = appSettings?.defaultClaudeMode ?: com.clauderemote.model.ClaudeMode.YOLO,
            accountTags = accountTags,
            fableSessionIds = fableSessionIds,
            onRefresh = onRefreshRemote,
            refreshing = remoteSessionsLoading,
        )

        if (showSessionDrawer && terminalCovers) {
            SessionPickSheet(
                tabs = tabs,
                activities = sessionActivities,
                activeId = activeTabId,
                onNew = { showSessionDrawer = false; onNewTab() },
                onPick = { id -> showSessionDrawer = false; onTabSwitch(id) },
                onDismiss = { showSessionDrawer = false },
            )
        }

        // Foreground-only wake word lives with the prompt input now (it starts
        // dictation into that field), so it's wired up inside PromptInputBar.
    } // end BoxWithConstraints
}

// ---------------------------------------------------------------------------
// JumpToLatestPill — overlay shown when scrolled up with new output pending.
// ---------------------------------------------------------------------------


/** False while the chat covers a terminal that stays composed under it. */
private val LocalTerminalOnDisplay = compositionLocalOf { true }

/** Tells [onChange] whether the terminal it is called from is on the display; for the platform's terminal content. */
@Composable
fun TerminalOnDisplay(visible: Boolean = true, onChange: (Boolean) -> Unit) {
    val shown = visible && LocalTerminalOnDisplay.current
    DisposableEffect(shown) {
        onChange(shown)
        onDispose { onChange(false) }
    }
}

/**
 * [terminal] with the notice of the active tab over its top rows: a line that took its rows would resize the tmux window
 * with every notice.
 */
@Composable
fun TerminalUnderNotice(
    orchestrator: com.clauderemote.session.SessionOrchestrator,
    tabs: com.clauderemote.session.TabManager,
    modifier: Modifier,
    terminal: @Composable (Modifier) -> Unit,
) {
    val id = tabs.activeTabId.collectAsState().value
    val bars = orchestrator.terminalBars.collectAsState().value
    Box(modifier) {
        terminal(Modifier.fillMaxSize())
        if (id != null) TerminalNotice(
            tab = id,
            bar = bars[id],
            unsure = { orchestrator.terminalUnsureKeys(id) },
            onProceed = { orchestrator.terminalProceed(id) },
            onTakeOver = { orchestrator.terminalTakeOver(id) },
        )
    }
}

/** The buttons of [bar] of [tab] (another tab may have an equal bar); [unsure] is shown for [com.clauderemote.session.service.term.TerminalBar.REVEAL_MS] and forgotten. */
@Composable
internal fun TerminalNotice(
    tab: String,
    bar: com.clauderemote.session.service.term.TerminalBar?,
    unsure: () -> String?,
    onProceed: () -> Unit,
    onTakeOver: () -> Unit,
) {
    if (bar == null) return
    var keys by remember(tab, bar) { mutableStateOf<String?>(null) }
    LaunchedEffect(keys) {
        if (keys != null) {
            kotlinx.coroutines.delay(com.clauderemote.session.service.term.TerminalBar.REVEAL_MS)
            keys = null
        }
    }
    val c = CRTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().background(c.surface).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(keys ?: bar.text, color = c.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
        for (action in bar.actions) TextButton(onClick = {
            when (action) {
                com.clauderemote.session.service.term.TerminalBar.Action.SHOW -> keys = unsure()
                com.clauderemote.session.service.term.TerminalBar.Action.PROCEED -> onProceed()
                com.clauderemote.session.service.term.TerminalBar.Action.TAKE_OVER -> onTakeOver()
            }
        }) { Text(action.label, color = c.accent) }
    }
}

/** Whether the user is writing a message right now: its text changed in the last half a minute, or they put the cursor into it. */
internal class PromptTyping(private val clock: () -> Long = System::currentTimeMillis) {
    private var typedMs = 0L
    private var askedMs = 0L
    var hasFocus = false
        private set
    private var focused = false

    fun typed() { typedMs = clock() }

    /** The screen asks for the focus now, not the user. */
    fun focusAsked() { askedMs = clock() }

    fun focus(on: Boolean) {
        if (on == hasFocus) return
        hasFocus = on
        focused = on && clock() - askedMs > 1_000
    }

    val now: Boolean get() = focused || clock() - typedMs < 30_000
}
