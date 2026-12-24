package com.clauderemote

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.clauderemote.session.RowSnapshot
import com.clauderemote.session.ScreenStateSnapshot
import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.NotificationPolicy
import com.clauderemote.storage.AppSettings
import com.clauderemote.storage.PlatformPreferences
import com.clauderemote.storage.ServerStorage
import com.clauderemote.ui.App
import com.clauderemote.util.FileLogger
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import java.awt.BorderLayout
import java.awt.Dimension
import java.io.File
import java.nio.charset.StandardCharsets
import javax.swing.JPanel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first

/**
 * TtyConnector that bridges JediTerm to our SessionOrchestrator.
 * Uses PipedStream at byte level with proper UTF-8 decoding via CharsetDecoder
 * which correctly handles incomplete multi-byte sequences at chunk boundaries.
 */
class SshTtyConnector(
    private val sessionOrchestrator: SessionOrchestrator,
    private val tabManager: TabManager
) : TtyConnector {
    // Thread-safe queue: SSH output chunks → JediTerm reader (no PipedStream thread-death issues)
    private val queue = com.clauderemote.session.service.term.EmulatorQueue()
    @Volatile private var connected = true
    // Last known terminal size — reapplied after SSH reconnect (fixes wrong size from previous device)
    @Volatile var lastTermSize: com.jediterm.core.util.TermSize? = null
        private set

    // Holds an OSC 52 sequence that was split across chunk boundaries.
    private val oscCarry = StringBuilder()

    /** Called by SessionOrchestrator.onTerminalOutput — receives already-decoded SSH string chunks */
    fun feedOutput(data: String) {
        if (data.isEmpty()) return
        val filtered = interceptOsc52(data)
        queue.offer(filtered)
    }

    /** [feedOutput] that says once whether JediTerm has worked [data] in; false when it was thrown away. */
    fun feedOutput(data: String, processed: (Boolean) -> Unit) = queue.offer(interceptOsc52(data), processed)

    /**
     * JediTerm 3.64 ignores OSC 52 (clipboard) escapes, so we parse them here
     * and write to the system clipboard ourselves. Called with the entire
     * chunk as received — the chunk is stripped of OSC 52 before being fed
     * to JediTerm. Partial sequences at a chunk boundary are buffered until
     * the next chunk arrives.
     *
     * Sequence: ESC ] 52 ; <selection-type> ; <base64-text> (BEL | ESC \)
     */
    private fun interceptOsc52(data: String): String {
        val input = if (oscCarry.isEmpty()) data else {
            val combined = oscCarry.toString() + data
            oscCarry.clear()
            combined
        }
        val out = StringBuilder(input.length)
        var i = 0
        while (true) {
            val start = input.indexOf("\u001B]52;", i)
            if (start < 0) {
                out.append(input, i, input.length)
                return out.toString()
            }
            out.append(input, i, start)
            // Locate terminator: BEL (\u0007) or ST (ESC \ = \u001B\u005C).
            var end = -1
            var termLen = 0
            var j = start + 5
            while (j < input.length) {
                val c = input[j]
                if (c == '\u0007') { end = j; termLen = 1; break }
                if (c == '\u001B' && j + 1 < input.length && input[j + 1] == '\\') {
                    end = j; termLen = 2; break
                }
                j++
            }
            if (end < 0) {
                // Terminator not yet in buffer — park the partial sequence for the next chunk.
                oscCarry.append(input, start, input.length)
                return out.toString()
            }
            val payload = input.substring(start + 5, end)
            val sep = payload.indexOf(';')
            if (sep >= 0) {
                val b64 = payload.substring(sep + 1)
                try {
                    val decoded = java.util.Base64.getDecoder().decode(b64)
                    val text = String(decoded, StandardCharsets.UTF_8)
                    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                        java.awt.datatransfer.StringSelection(text), null
                    )
                    FileLogger.log("Desktop", "OSC 52 clipboard write: ${text.length} chars")
                } catch (t: Throwable) {
                    FileLogger.error("Desktop", "OSC 52 decode failed", t)
                }
            }
            i = end + termLen
        }
    }

    override fun read(buf: CharArray, offset: Int, length: Int): Int {
        return queue.read(buf, offset, length)
    }

    override fun write(bytes: ByteArray) {
        tabManager.activeTabId.value?.let { id ->
            sessionOrchestrator.sendInput(id, String(bytes, StandardCharsets.UTF_8))
        }
    }

    override fun write(string: String) {
        tabManager.activeTabId.value?.let { id ->
            sessionOrchestrator.sendInput(id, string)
        }
    }

    /** Kolo 6: JediTerm's own answers to the program (`sendBytes(…, userInput = false)`): no user input. */
    fun writeReply(bytes: ByteArray) {
        tabManager.activeTabId.value?.let { id -> sessionOrchestrator.sendTerminalReply(id, bytes) }
    }

    override fun isConnected(): Boolean = connected

    override fun waitFor(): Int {
        while (connected) { Thread.sleep(500) }
        return 0
    }

    override fun ready(): Boolean = queue.ready()

    override fun getName(): String = "SSH"

    override fun close() {
        connected = false
        queue.close()
    }

    // Debounce for re-pinning tmux's `window-size manual` window after a live
    // desktop window resize (see resize()).
    @Volatile private var resizeKickTimer: javax.swing.Timer? = null

    override fun resize(termSize: com.jediterm.core.util.TermSize) {
        FileLogger.log("TermGeom", "resize cb ${termSize.columns}x${termSize.rows}")
        lastTermSize = termSize
        val id = tabManager.activeTabId.value ?: return
        sessionOrchestrator.resize(id, termSize.columns, termSize.rows)
        // tmux runs the pane in `window-size manual` (last-device-priority), so
        // the client/PTY resize above is IGNORED for the window — only
        // resize-window (kickRedraw → forceWindowSize) re-pins it. Widening the
        // desktop window therefore left the tmux window stuck at the attach-time
        // width (often the phone's ~96 cols, the reported "terminal stays at
        // mobile size" bug). Debounce a kick so the window grows to the new size
        // once the drag settles.
        val cols = termSize.columns
        val rows = termSize.rows
        if (cols > 1 && rows > 0) {
            javax.swing.SwingUtilities.invokeLater {
                resizeKickTimer?.stop()
                resizeKickTimer = javax.swing.Timer(200) {
                    sessionOrchestrator.kickRedraw(id, cols, rows)
                }.also { it.isRepeats = false; it.start() }
            }
        }
    }

    /** Re-sends the last known terminal size to the active session.
     *  Call this after connecting to an existing tmux session to fix size mismatch
     *  (e.g. session was previously used from Android with different terminal size).
     *  Caller may pass [fallback] (current widget display dims) for the case where
     *  JediTerm hasn't fired its first resize callback yet and [lastTermSize] is null. */
    fun reapplySize(fallback: com.jediterm.core.util.TermSize? = null) {
        val size = lastTermSize ?: fallback ?: return
        val id = tabManager.activeTabId.value ?: return
        FileLogger.log("TermGeom", "reapplySize -> ${size.columns}x${size.rows}")
        sessionOrchestrator.resize(id, size.columns, size.rows)
    }
}

/**
 * TerminalPanel that exposes JediTerm's protected font re-init. The settings
 * provider is read live for the font size, but the panel caches the derived
 * java.awt.Font and the char-cell metrics, so nothing changes on screen until
 * `reinitFontAndResize()` runs — and that is protected, hence the subclass.
 */
private class FontReinitTerminalPanel(
    settingsProvider: com.jediterm.terminal.ui.settings.SettingsProvider,
    textBuffer: com.jediterm.terminal.model.TerminalTextBuffer,
    styleState: com.jediterm.terminal.model.StyleState,
) : com.clauderemote.ui.terminal.PartialRepaintTerminalPanel(settingsProvider, textBuffer, styleState) {
    override fun onFramePainted(full: Boolean, rows: Int) = FrameStats.onTermFrame(full, rows)
    override fun onFrameSkipped() = FrameStats.onTermFrameSkipped()

    fun applyFontChange() {
        reinitFontAndResize()
    }

    /**
     * Sets the frame cap of jediterm's repaint timer (`myRepaintTimer`, period 1000/maxRefreshRate ms, read by jediterm
     * only once in the constructor): a change in Settings applies at once. Best effort, like [setRepaintPaused].
     */
    fun setMaxFps(fps: Int) {
        val timer = runCatching {
            com.jediterm.terminal.ui.TerminalPanel::class.java.getDeclaredField("myRepaintTimer")
                .apply { isAccessible = true }.get(this) as? javax.swing.Timer
        }.getOrNull() ?: return
        val delay = 1000 / fps.coerceAtLeast(1)
        if (timer.delay != delay) {
            val sooner = delay < timer.delay
            timer.delay = delay
            timer.initialDelay = delay
            // a tick already scheduled at the old, slower period would hold the first frame back (up to 333 ms at 3 fps)
            if (sooner && timer.isRunning) timer.restart()
        }
    }

    /** Set while [setRepaintPaused] stopped the timer; a paint (the panel is on screen after all) resumes it. */
    @Volatile private var repaintPaused = false

    override fun paintComponent(g: java.awt.Graphics) {
        FrameStats.onTermPaint()
        // A missed de-iconify event must not leave a visible terminal without its repaint timer.
        if (repaintPaused) javax.swing.SwingUtilities.invokeLater { setRepaintPaused(false) }
        super.paintComponent(g)
    }

    /**
     * Shows the caret now: switched to a steady caret during the hidden half of a blink, jediterm 3.64 would keep it
     * hidden until the cursor moves (`computeBlinkingState`). Best effort, through the private `myCursor`.
     */
    fun showCaretNow() {
        runCatching {
            val cursor = com.jediterm.terminal.ui.TerminalPanel::class.java.getDeclaredField("myCursor")
                .apply { isAccessible = true }.get(this)
            // TerminalCursor is a private inner class: its public method still needs setAccessible to be invoked.
            cursor.javaClass.getMethod("cursorChanged").apply { isAccessible = true }.invoke(cursor)
        }.onFailure { FileLogger.log("FrameStats", "terminal caret refresh unavailable: ${it.javaClass.simpleName}") }
    }

    /**
     * Stops JediTerm's own repaint timer (50 wake-ups a second on the EDT, jediterm 3.64 `myRepaintTimer`, private)
     * while the window is minimized; the emulator keeps taking output, and the first paint after a restore shows
     * all of it. Best effort: a jediterm without that field just keeps its timer.
     */
    fun setRepaintPaused(paused: Boolean) {
        val timer = runCatching {
            com.jediterm.terminal.ui.TerminalPanel::class.java.getDeclaredField("myRepaintTimer")
                .apply { isAccessible = true }.get(this) as? javax.swing.Timer
        }.getOrNull()
        if (timer == null) {
            if (!repaintTimerMissingLogged) {
                repaintTimerMissingLogged = true
                FileLogger.log("FrameStats", "jediterm repaint timer not found — not paused while minimized")
            }
            return
        }
        repaintPaused = paused
        if (paused) timer.stop() else if (!timer.isRunning) { timer.start(); repaint() }
    }
}

/**
 * Caret period of the terminal in power saving: never blinks. Not 0 — jediterm 3.64 then toggles the caret on every
 * repaint-timer tick (`cursorShouldChangeBlinkState` is `now - last > period`), 50 repaints a second.
 */
private const val STEADY_CARET_MS = 1_000_000_000

/**
 * The terminal's frame cap: `-Dclauderemote.termFps=N` (a measurement) over the setting. jediterm coalesces every change
 * between two timer ticks into one paint, so this is the most frames a second the terminal draws while output streams.
 */
private fun terminalMaxFps(): Int = termFpsOverride() ?: com.clauderemote.ui.PowerSaving.terminalMaxFps

/** `-Dclauderemote.termFps=N`: a measurement's fixed cap, never lowered by the window's state. */
private fun termFpsOverride(): Int? = System.getProperty("clauderemote.termFps")?.toIntOrNull()?.coerceIn(1, 240)

@Volatile private var repaintTimerMissingLogged = false

/**
 * Widget subclass that installs [FontReinitTerminalPanel]. Needed because the
 * app keeps ONE widget alive for its whole lifetime (see [termWidget]) — without
 * a live re-init a font-size change would only show up after a restart, not even
 * for newly opened sessions.
 */
private class FontReinitTermWidget(
    settingsProvider: com.jediterm.terminal.ui.settings.SettingsProvider,
) : JediTermWidget(settingsProvider) {
    override fun createTerminalPanel(
        settingsProvider: com.jediterm.terminal.ui.settings.SettingsProvider,
        styleState: com.jediterm.terminal.model.StyleState,
        textBuffer: com.jediterm.terminal.model.TerminalTextBuffer,
    ): com.jediterm.terminal.ui.TerminalPanel =
        FontReinitTerminalPanel(settingsProvider, textBuffer, styleState)

    override fun createTerminal(
        display: com.jediterm.terminal.TerminalDisplay,
        textBuffer: com.jediterm.terminal.model.TerminalTextBuffer,
        styleState: com.jediterm.terminal.model.StyleState,
    ): com.jediterm.terminal.model.JediTerminal =
        com.clauderemote.ui.terminal.ShiftEnterTerminal(display, textBuffer, styleState)

    /**
     * Kolo 6: JediTerm hands the emulator's own answers (DA, CPR …) to `sendBytes(…, userInput = false)` and the keys to
     * `userInput = true`; both used to reach the connector's `write` alike. The answers now go to
     * [SshTtyConnector.writeReply]. Built like JediTermWidget's own `createTerminalStarter` (jediterm 3.64).
     */
    override fun createTerminalStarter(
        terminal: com.jediterm.terminal.model.JediTerminal,
        connector: TtyConnector,
    ): com.jediterm.terminal.TerminalStarter {
        val typeAhead = typeAheadManager
        return object : com.jediterm.terminal.TerminalStarter(
            terminal, connector,
            com.jediterm.terminal.TtyBasedArrayDataStream(connector) { typeAhead.onTerminalStateChanged() },
            typeAhead, executorServiceManager,
        ) {
            override fun sendBytes(bytes: ByteArray, userInput: Boolean) {
                if (!userInput && connector is SshTtyConnector) connector.writeReply(bytes) else super.sendBytes(bytes, userInput)
            }

            override fun sendString(string: String, userInput: Boolean) {
                if (!userInput && connector is SshTtyConnector) connector.writeReply(string.toByteArray(StandardCharsets.UTF_8))
                else super.sendString(string, userInput)
            }
        }
    }

    /** Re-reads the font size from the settings provider and re-lays out the grid.
     *  The resulting component resize propagates to the server through
     *  [SshTtyConnector.resize] (which also re-pins the tmux window size). */
    fun applyFontSize() {
        (terminalPanel as? FontReinitTerminalPanel)?.applyFontChange()
        revalidate()
        repaint()
    }
}

// Global terminal state
private var termWidget: FontReinitTermWidget? = null
private var sshConnector: SshTtyConnector? = null
// macOS-only: last-applied "invert colors" state, used ONLY to detect a change in
// DesktopTerminalView's `update` lambda and trigger an immediate repaint. The actual
// color decision is read LIVE from appSettings in the settings provider, so this is
// not the source of truth (a stale value here can't strand the terminal inverted).
@Volatile private var terminalInvertColors: Boolean = false

/**
 * "Jump to latest" state for the JediTerm viewport, mirroring Android's
 * SshTerminalHandle: [scrolledUp] is true when the viewport isn't at the live
 * bottom, [pendingOutput] when new output landed while it was scrolled up. The
 * pill in TerminalScreen shows only when both hold, so a plain scroll-back in a
 * quiet session doesn't nag.
 */
private object TerminalScroll {
    val scrolledUp = mutableStateOf(false)
    val pendingOutput = mutableStateOf(false)

    /** Latched while off-bottom output arrives; cleared on return to the bottom. */
    private var sawOutputWhileScrolled = false

    /**
     * JediTerm parks the live screen at `value + extent == maximum` and counts
     * history in NEGATIVE values (its own scroll-to-bottom sets value 0), so
     * this is the OS-independent "am I at the bottom" test.
     */
    private fun atBottom(): Boolean {
        val model = termWidget?.terminalPanel?.verticalScrollModel ?: return true
        return model.value + model.extent >= model.maximum
    }

    /** EDT only — reads a Swing model and writes Compose state. */
    private fun refresh() {
        val bottom = atBottom()
        if (bottom) sawOutputWhileScrolled = false
        scrolledUp.value = !bottom
        pendingOutput.value = !bottom && sawOutputWhileScrolled
    }

    /** Called for every SSH chunk, so it must stay cheap while at the bottom. */
    fun onOutput() {
        if (!scrolledUp.value) return
        javax.swing.SwingUtilities.invokeLater {
            if (!atBottom()) {
                sawOutputWhileScrolled = true
                refresh()
            }
        }
    }

    fun jumpToLatest() {
        javax.swing.SwingUtilities.invokeLater {
            val panel = termWidget?.terminalPanel ?: return@invokeLater
            val model = panel.verticalScrollModel
            model.value = model.maximum - model.extent
            panel.repaint()
            refresh()
        }
    }

    /** Follow the viewport. JediTerm mutates this model on the EDT. */
    fun observe(panel: com.jediterm.terminal.ui.TerminalPanel) {
        panel.verticalScrollModel.addChangeListener { refresh() }
    }
}

fun main() {
    // Before anything touches AWT: the window system (native Wayland or not) is fixed when AWT starts.
    NativeWayland.decide()
    MacMetal.decide()
    com.clauderemote.ui.components.DesktopWindowing.inWindowSurfaces = NativeWayland.active
    com.clauderemote.ui.DesktopRuntime.windowSystem = NativeWayland.settingsNote()
    runApp()
}

// LocalWindowExceptionHandlerFactory and friends (used below to log Compose's
// own render exceptions) are still experimental in Compose 1.7.
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun runApp() = application {
    // Init logging
    val logDir = File(System.getProperty("user.home"), ".claude-remote")
    logDir.mkdirs()
    FileLogger.init(logDir, System.getProperty("jpackage.app-version") ?: "dev")
    installCrashLogging()

    val prefs = PlatformPreferences()
    com.clauderemote.ui.DesktopRuntime.openTabOnStart = System.getProperty("clauderemote.openTab")?.takeIf { it.isNotBlank() }
    val serverStorage = ServerStorage(prefs)
    val appSettings = AppSettings(prefs)
    appSettings.publishCommFlags()
    val folderPolicyStorage = com.clauderemote.storage.FolderPolicyStorage(prefs)
    val accountColorStorage = com.clauderemote.storage.AccountColorStorage(prefs)
    val tabManager = TabManager()
    val sessionStorage = com.clauderemote.storage.SessionStorage(prefs)
    val sessionOrchestrator = SessionOrchestrator(
        serverStorage, tabManager, sessionStorage, com.clauderemote.storage.FavoriteSessionsStorage(prefs),
    )
    // Mirror FileLogger to the server (per-install file) — same remote
    // diagnostics as the Android app.
    sessionOrchestrator.startLogShipping(appSettings.installId)
    // B2a E4: the CRP layer gets the install, its own atomically written att store and the monotonic clock
    sessionOrchestrator.attachCrpFile(
        java.io.File(System.getProperty("user.home"), ".claude-remote/crp-state.properties"),
        appSettings.installId,
        { System.nanoTime() / 1_000_000 },
        System.getProperty("jpackage.app-version") ?: "dev",
    )
    // F5d: carry out a Jarvis account switch jarvis-d asks for (only while this device holds his tab)
    sessionOrchestrator.startJarvisSwitchWatch()
    sessionOrchestrator.startSessionSwitchWatch()
    // Jarvis' conversation mode (F5a): desktop Soniox dictation + read-aloud over this orchestrator
    com.clauderemote.voice.DesktopJarvisTalk.install(kotlinx.coroutines.flow.MutableStateFlow(sessionOrchestrator))
    val sshKeyManager = com.clauderemote.connection.SshKeyManager(prefs)

    // Create connector and wire SSH output → JediTerm
    val connector = SshTtyConnector(sessionOrchestrator, tabManager)
    sshConnector = connector

    sessionOrchestrator.onTerminalOutput = { _, data ->
        connector.feedOutput(data)
        // Latch "new output while scrolled up" for the Jump-to-latest pill.
        TerminalScroll.onOutput()
    }
    sessionOrchestrator.onTerminalPiece = { _, data, processed ->
        connector.feedOutput(data, processed)
        TerminalScroll.onOutput()
    }
    sessionOrchestrator.onTabSwitched = tabSwitched@{ sessionId, bufferedOutput ->
        val widget = termWidget ?: return@tabSwitched
        javax.swing.SwingUtilities.invokeLater {
            // clearBuffer() only empties the scrollback history on
            // JediTerm — it does NOT clear the visible screen cells.
            // Without an ANSI clear-screen prefix, the previous
            // session's last frame stays on the visible viewport and
            // tmux's diff-based SIGWINCH redraw only overwrites cells
            // that *changed* between its model and ours. The leftover
            // unchanged cells from session A then sit beneath the
            // partial redraw of session B, producing the duplicated
            // status lines visible in the user's screenshot. Prepend
            // ESC[H (cursor home) + ESC[2J (clear visible screen) +
            // ESC[3J (clear scrollback) so the JediTerm canvas is
            // genuinely empty before the tail replay.
            widget.terminalPanel.clearBuffer()
            val clearSeq = "[H[2J[3J"
            connector.feedOutput(clearSeq + bufferedOutput)
            // Explicit repaint: JediTerm schedules its own repaint when
            // data arrives but the AWT component is not always invalidated
            // on macOS Compose SwingPanel while it lacks focus. Calling
            // repaint() here ensures the clear+buffer replay is always
            // rendered without waiting for the next user-input event.
            widget.terminalPanel.repaint()
            widget.terminalPanel.requestFocusInWindow()
            val buffer = widget.terminalTextBuffer
            val cols = buffer?.width?.takeIf { it > 0 }
                ?: connector.lastTermSize?.columns
                ?: return@invokeLater
            val rows = buffer?.height?.takeIf { it > 0 }
                ?: connector.lastTermSize?.rows
                ?: return@invokeLater
            if (cols <= 1 || rows <= 0) return@invokeLater
            // Force a full tmux redraw — the replayed tail is a partial
            // frame. kickRedraw issues `tmux refresh-client` (deterministic
            // full repaint regardless of geometry; falls back to a SIGWINCH
            // col-shrink toggle), see SessionOrchestrator.kickRedraw.
            sessionOrchestrator.kickRedraw(sessionId, cols, rows)
        }
    }

    // Screen-state reader for the color-aware prompt detector. JediTerm's
    // TerminalTextBuffer is internally locked, so we can call it from any
    // coroutine dispatcher without Swing-EDT marshaling. Only the active tab's
    // widget state is inspected — background sessions return null (regression
    // vs. the old regex detector: no background-tab notifications in this
    // iteration). Shadow emulators per session would lift this — left for later.
    sessionOrchestrator.screenReader = { sessionId ->
        if (tabManager.activeTabId.value != sessionId || sessionOrchestrator.terminalIsStale(sessionId)) null
        else readJediTermSnapshot(termWidget, rowCount = 16)
    }
    sessionOrchestrator.fullScreenReader = { sessionId ->
        if (tabManager.activeTabId.value != sessionId || sessionOrchestrator.terminalIsStale(sessionId)) null
        else readJediTermFullText(termWidget)
    }

    // Named (rather than inline in the Window(...) call below) so the
    // notification-suppression rule can read windowState.isMinimized.
    val windowState = rememberWindowState(width = 1000.dp, height = 700.dp)
    // Whether the app window is focused, mirroring Android's isAppInForeground.
    // Wired up from inside the Window content below (a WindowFocusListener on
    // the real AWT window — WindowState itself carries no focus flag). Read
    // here via the `by remember` delegate, which is just a State getter and
    // works fine from this plain (non-composable) callback lambda.
    var windowFocused by remember { mutableStateOf(true) }

    // Desktop notifications. On Linux the AWT SystemTray balloon renders as an
    // ugly, text-less mini window (the toolkit has no real freedesktop backend),
    // so we use `notify-send` — the universal D-Bus (org.freedesktop.Notifications)
    // path that KDE Plasma, GNOME, XFCE et al. implement natively. macOS/Windows
    // keep the AWT tray balloon, which works acceptably there.
    // Installed ONCE rather than reallocated on every recomposition of the
    // application body. The lambda captures `windowFocused` and `windowState`
    // as Compose State (the `by remember` delegate is a getter, and
    // WindowState.isMinimized is state-backed), so it still reads the CURRENT
    // values when it fires, not the values at wiring time.
    LaunchedEffect(Unit) {
        DesktopPresence.install()
        // Completions muted because Jarvis carried them, said after all if his lease lapses first (MED1).
        val jarvisMuted = com.clauderemote.session.service.JarvisMutedCompletions<() -> Unit>()
        sessionOrchestrator.onClaudeNeedsInput = { sessionId, kind, hint, isActiveTab, body, _ ->
            // Same suppression rule Android's MainActivity applies: don't notify
            // about a session the user is already looking at. A minimized window
            // counts as not-foreground even if it never lost AWT focus — and so
            // does a locked, screensaved or long-idle desktop, which on Linux
            // never delivers a focus-lost event at all (see DesktopPresence).
            val appForeground =
                windowFocused && !windowState.isMinimized && DesktopPresence.userPresent
            // Jarvis carries a session's completions only with the lease of the session's own server.
            val serverId = tabManager.getTab(sessionId)?.server?.id
            val viaJarvis = serverId != null &&
                NotificationPolicy.jarvisCarries(appSettings.alertRouting, sessionOrchestrator.jarvisAlerts.alive(serverId))
            // Say WHICH session finished and WHAT it said — the phone has
            // done both since MainActivity:264; the desktop used to show a
            // fixed "Claude Remote" title and the generic hint, which on a
            // multi-session desktop identifies nothing.
            val title = tabManager.getTab(sessionId)?.tabTitle?.takeIf { it.isNotBlank() }
                ?: "Claude Remote"
            if (serverId != null && NotificationPolicy.mutedByJarvis(
                    kind, appForeground, isActiveTab,
                    appSettings.notificationsEnabled, appSettings.notifyOnTaskComplete, viaJarvis,
                )
            ) {
                jarvisMuted.note(serverId, sessionId) { sendDesktopNotification(title, notificationBody(body, hint)) }
            }
            if (NotificationPolicy.shouldNotify(
                    kind, appForeground, isActiveTab,
                    appSettings.notificationsEnabled, appSettings.notifyOnTaskComplete,
                    viaJarvis = viaJarvis,
                )
            ) {
                sendDesktopNotification(title, notificationBody(body, hint))
            }
        }
        // Jarvis F3: a desktop notification only for what may interrupt (block, done, incident; spaced 60 s); the rest
        // waits in the Velín's Jarvis tab. A lapsed lease while routed through him is said once.
        val jarvisBatcher = com.clauderemote.session.service.JarvisAlertBatcher()
        sessionOrchestrator.jarvisAlerts.sink = object : com.clauderemote.session.service.JarvisAlertSink {
            override fun onAlert(
                alert: com.clauderemote.session.service.JarvisAlert,
                feed: com.clauderemote.session.service.JarvisFeed,
            ) {
                val post = jarvisBatcher.decide(
                    alert, appSettings.alertRouting, sessionOrchestrator.jarvisAlerts.alive(alert.serverId), appSettings.notificationsEnabled,
                )
                if (alert.kind.own) {
                    // F5c: his own sentence, titled "Jarvis" (every one: the server already keeps them to one per 5 min);
                    // aloud only in a running conversation, queued behind Lukáš's words there
                    if (post != null) sendDesktopNotification(com.clauderemote.session.service.JarvisSays.TITLE, alert.text)
                    val route = com.clauderemote.voice.conversation.JarvisAloud.route(
                        alert, appSettings.notificationsEnabled,
                        conversation = { com.clauderemote.voice.conversation.JarvisTalk.report(alert.text) },
                        headsetSetting = false,
                        headsetConnected = { false },
                    )
                    com.clauderemote.util.FileLogger.log("JarvisSays", "${alert.id} (${alert.kind.wire}) posted=${post != null} aloud=$route")
                } else if (post?.buzz == true) {
                    sendDesktopNotification(
                        com.clauderemote.session.service.JarvisMerged.title(feed),
                        com.clauderemote.session.service.JarvisMerged.text(feed),
                    )
                }
            }

            override fun onCleared() {}

            override fun onLeaseChanged(edge: com.clauderemote.session.service.JarvisLeaseEdge) {
                if (edge.alive) return
                val muted = jarvisMuted.takeAfter(edge.serverId, edge.heartbeatAtMs)
                if (appSettings.notificationsEnabled) muted.forEach { runCatching { it() } }
                if (edge.watcherConnected && appSettings.notificationsEnabled &&
                    NotificationPolicy.jarvisFailedOpen(appSettings.alertRouting, false)
                ) {
                    sendDesktopNotification("Jarvis", com.clauderemote.session.service.JarvisMerged.FAIL_OPEN_TEXT)
                }
            }
        }
        // F5c H1: a question answered here stays answered across a restart (the desktop has no Ano today; the store
        // keeps the rule the same on every platform)
        sessionOrchestrator.jarvisAlerts.useAnsweredStore(com.clauderemote.session.service.JarvisAnsweredPrefs(prefs))
        // The Velín's Jarvis tab marks alerts seen only while someone is at this desktop (rev-f3-app LOW).
        sessionOrchestrator.jarvisAlerts.presence = { windowFocused && !windowState.isMinimized && DesktopPresence.userPresent }
    }

    val appIcon = remember {
        try {
            val stream = object {}.javaClass.getResourceAsStream("/icon.png")
            if (stream != null) {
                val image = javax.imageio.ImageIO.read(stream)
                stream.close()
                androidx.compose.ui.res.loadImageBitmap(object {}.javaClass.getResourceAsStream("/icon.png")!!)
            } else null
        } catch (_: Exception) { null }
    }

    // Set Dock icon on macOS
    LaunchedEffect(Unit) {
        try {
            val stream = object {}.javaClass.getResourceAsStream("/icon.png")
            if (stream != null) {
                val image = javax.imageio.ImageIO.read(stream)
                stream.close()
                if (java.awt.Taskbar.isTaskbarSupported()) {
                    java.awt.Taskbar.getTaskbar().iconImage = image
                }
            }
        } catch (_: Exception) {}
    }

    // Resurrect persisted tabs from previous app run before showing the window
    // so the user sees their sessions immediately (status DISCONNECTED while
    // reconnect spins up in the background, scoped to the orchestrator).
    // Which build a mirrored log came from — without it there was no way to
    // tell whether a reported run already had a given fix or probe.
    FileLogger.log(
        "Desktop",
        "Started v${System.getProperty("jpackage.app-version") ?: "dev"} " +
            "os=${System.getProperty("os.name")} ${System.getProperty("os.version")} " +
            "java=${System.getProperty("java.runtime.version")}"
    )
    NativeWayland.log()
    MacMetal.log()
    MacMetal.pipeline()?.let { com.clauderemote.ui.DesktopRuntime.windowSystem = "Java2D $it" }
    sessionOrchestrator.restoreAndReconnect()
    FrameStats.startReporting {
        val rt = Runtime.getRuntime()
        "focused=$windowFocused minimized=${windowState.isMinimized} present=${DesktopPresence.userPresent} " +
            "heap=${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20}MB"
    }

    // Leaving the app runs the pending tab closes now (Jarvis R7 = 7b) instead of losing them with the JVM; the
    // join covers a facts check still under way and the server side (tombstone, record, kill: one exec). The window
    // goes away first, so waiting for that (EXIT_WAIT_MS at most, and only when a close is pending) never looks like
    // a frozen window.
    var exiting by remember { mutableStateOf(false) }
    val exitAfterPendingCloses: () -> Unit = {
        if (!exiting) {
            exiting = true
            val flush = sessionOrchestrator.pendingCloses.flush()
            Thread({
                kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(com.clauderemote.session.PendingCloses.EXIT_WAIT_MS) { flush.join() } }
                javax.swing.SwingUtilities.invokeLater {
                    sshConnector?.close()
                    exitApplication()
                }
            }, "exit-pending-closes").start()
        }
    }

    // The window's content, the same in both window systems; `window` is the frame it lives in.
    val mainWindowContent: @androidx.compose.runtime.Composable (javax.swing.JFrame) -> Unit = { window ->
        // Track window focus for the notification-suppression rule above.
        // WindowFocusListener is the direct AWT signal Compose Desktop
        // exposes for this — one listener wired/torn down here rather than
        // scattered per-callback.
        DisposableEffect(window) {
            val listener = object : java.awt.event.WindowFocusListener {
                override fun windowGainedFocus(e: java.awt.event.WindowEvent) {
                    windowFocused = true
                    // the desktop's "I'm back": every server that has a tab gets its exec transport (idempotent)
                    sessionOrchestrator.ensureExecTransports()
                }
                override fun windowLostFocus(e: java.awt.event.WindowEvent) { windowFocused = false }
            }
            window.addWindowFocusListener(listener)
            windowFocused = window.isFocused
            onDispose { window.removeWindowFocusListener(listener) }
        }
        // Idle frame counter (FrameStats): skiko's render delegate exists once the window is composed; retry briefly.
        LaunchedEffect(window) {
            FrameStats.onFirstFrame = { NativeWayland.confirmStarted() }
            repeat(20) {
                if (FrameStats.install(window)) return@LaunchedEffect
                kotlinx.coroutines.delay(500)
            }
            // Native Wayland stays unconfirmed then: the next start of this version goes the safe way, X11 (XWayland).
            FileLogger.log("FrameStats", "skiko layer not found — compose frames not counted")
        }
        // A minimized window shows nothing: the terminal's 50 Hz repaint timer rests until it comes back.
        LaunchedEffect(windowState.isMinimized) {
            (termWidget?.terminalPanel as? FontReinitTerminalPanel)?.setRepaintPaused(windowState.isMinimized)
        }
        // The terminal's frame cap follows Settings at once (jediterm reads it only when the panel is built) and the
        // window's state (PowerSaving.terminalFpsFor): the full cap only while the user works in the window. A minimized
        // window or a locked screen is the background mode (keepalive, pollers), which the desktop never set before.
        // A look a second, and at once when the focus or the minimized state changes; a new panel (Raw ↔ Chat) gets
        // the current cap too.
        LaunchedEffect(Unit) {
            var lastFps = -1
            var lastPanel: Any? = null
            var lastBackground: Boolean? = null
            try {
                while (true) {
                    val focused = windowFocused
                    val present = DesktopPresence.userPresent
                    val fps = termFpsOverride() ?: com.clauderemote.ui.PowerSaving.terminalFpsFor(terminalMaxFps(), focused, present)
                    val panel = termWidget?.terminalPanel as? FontReinitTerminalPanel
                    if (panel != null && (fps != lastFps || panel !== lastPanel)) {
                        panel.setMaxFps(fps)
                        lastFps = fps
                        lastPanel = panel
                    }
                    val background = com.clauderemote.ui.PowerSaving.desktopBackground(windowState.isMinimized, DesktopPresence.screenLocked)
                    if (background != lastBackground) {
                        sessionOrchestrator.setBackgroundMode(background)
                        if (lastBackground != null) FileLogger.log("Desktop", "background mode ${if (background) "on" else "off"}")
                        lastBackground = background
                    }
                    kotlinx.coroutines.withTimeoutOrNull(1_000) {
                        androidx.compose.runtime.snapshotFlow { windowFocused to windowState.isMinimized }
                            .drop(1).first()
                    }
                }
            } finally {
                // a window content built again starts in the foreground: never leave the app stuck in the background
                if (lastBackground == true) sessionOrchestrator.setBackgroundMode(false)
            }
        }
        // Power saving switched on during the hidden half of a blink: show the now steady caret at once.
        LaunchedEffect(com.clauderemote.ui.PowerSaving.enabled) {
            (termWidget?.terminalPanel as? FontReinitTerminalPanel)?.showCaretNow()
        }
        // Quick access: Ctrl+Shift+J (Jarvis) and Ctrl+Shift+D (Velín) from anywhere in the app, the Raw view's Swing
        // terminal included — Compose's key handlers never see a key the SwingPanel has focus for, so this catches them
        // at the AWT level first (the same keys as AppShortcuts; plain Ctrl+J/D stay the terminal's).
        val quickAccessRequests = androidx.compose.runtime.remember {
            kotlinx.coroutines.flow.MutableStateFlow<com.clauderemote.session.QuickTarget?>(null)
        }
        DisposableEffect(window) {
            val chord = QuickAccessChord()
            val dispatcher = java.awt.KeyEventDispatcher { e ->
                if (e.component?.let { javax.swing.SwingUtilities.getWindowAncestor(it) } !== window &&
                    e.component !== window) return@KeyEventDispatcher false
                chord.consume(e)?.let { quickAccessRequests.value = it }
                chord.swallowed
            }
            val kfm = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
            kfm.addKeyEventDispatcher(dispatcher)
            onDispose { kfm.removeKeyEventDispatcher(dispatcher) }
        }
        // A Compose exception during composition, layout or draw goes to
        // WindowExceptionHandler, whose default shows a modal Swing "Error"
        // dialog and logs NOTHING — the dialog then blocks the EDT, so the app
        // looks frozen with a half-painted frame and the shipped log has no
        // trace of why. Log it first, then hand it to the default so the
        // visible behaviour is unchanged.
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.ui.window.LocalWindowExceptionHandlerFactory provides
                androidx.compose.ui.window.WindowExceptionHandlerFactory { w ->
                    val default = androidx.compose.ui.window.DefaultWindowExceptionHandlerFactory
                        .exceptionHandler(w)
                    androidx.compose.ui.window.WindowExceptionHandler { t ->
                        FileLogger.error("Desktop", "Compose window exception: ${t.message}", t)
                        default.onException(t)
                    }
                }
        ) {
        if (IS_MAC) {
            DisposableEffect(window) {
                FullscreenClickProbe.install(window)
                onDispose { FullscreenClickProbe.uninstall() }
            }
        }
        // Force dark titlebar on macOS so it matches the app chrome.
        if (System.getProperty("os.name").lowercase().contains("mac")) {
            androidx.compose.runtime.SideEffect {
                window.rootPane.putClientProperty("apple.awt.windowAppearance", "NSAppearanceNameDarkAqua")
            }
        }
        // Compose-observable mirror of the invert-colors pref, driven by App's
        // onInvertColorsChanged. AppSettings is a plain prefs wrapper, so reading
        // appSettings.invertColors inside terminalContent recomposed NOTHING when
        // the toggle flipped — the SwingPanel only picked the new value up on the
        // next unrelated recomposition, which is why the terminal lagged the
        // chrome by seconds. Now the toggle drives this state directly.
        val invertColorsState = androidx.compose.runtime.remember {
            androidx.compose.runtime.mutableStateOf(appSettings.invertColors)
        }
        // Diagnostic for the macOS full-screen click offset (rows hit one
        // above the cursor). Logs where Compose thinks a press landed, to set
        // against the AWT-level numbers FullscreenClickProbe logs alongside.
        androidx.compose.foundation.layout.Box(
            Modifier.then(
                if (IS_MAC) Modifier.pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                            if (ev.type == androidx.compose.ui.input.pointer.PointerEventType.Press) {
                                ev.changes.firstOrNull()?.let { FullscreenClickProbe.onComposePress(it.position.x, it.position.y, density) }
                            }
                        }
                    }
                } else Modifier
            )
        ) {
            App(
                quickAccessRequests = quickAccessRequests,
                serverStorage = serverStorage,
                appSettings = appSettings,
                folderPolicyStorage = folderPolicyStorage,
                accountColorStorage = accountColorStorage,
                tabManager = tabManager,
                sessionOrchestrator = sessionOrchestrator,
                sshKeyManager = sshKeyManager,
                appVersion = System.getProperty("jpackage.app-version") ?: "dev",
                onInstallUpdate = { bytes, info ->
                    try {
                        val tmpDir = File(System.getProperty("java.io.tmpdir"), "claude-remote-update")
                        tmpDir.mkdirs()
                        if (IS_LINUX) {
                            // Hand the downloaded distro package to the system's GUI
                            // installer (polkit prompt) — we never had a Linux branch
                            // before, so it fell through to the macOS `hdiutil` path
                            // and crashed with "Cannot run program hdiutil".
                            installLinuxUpdate(bytes, info, tmpDir)
                        } else if (IS_MAC && info.dmgUrl.isNotBlank()) {
                            val dmgFile = File(tmpDir, "ClaudeRemote-${info.version}.dmg")
                            dmgFile.writeBytes(bytes)

                            // Mount DMG silently
                            val attachProc = ProcessBuilder("hdiutil", "attach", "-nobrowse", dmgFile.absolutePath)
                                .redirectErrorStream(true)
                                .start()
                            val attachOutput = attachProc.inputStream.bufferedReader().readText()
                            attachProc.waitFor()

                            val mountPoint = attachOutput.lines()
                                .lastOrNull { it.contains("/Volumes/") }
                                ?.let { line -> line.substring(line.indexOf("/Volumes/")).trim() }
                                ?: throw Exception("Could not determine DMG mount point.\nhdiutil output:\n$attachOutput")

                            try {
                                val appBundle = File(mountPoint).listFiles()
                                    ?.firstOrNull { it.name.endsWith(".app") }
                                    ?: throw Exception("No .app found in DMG at $mountPoint")
                                val appDest = File("/Applications/${appBundle.name}")

                                // Copy to /Applications (overwrites existing)
                                ProcessBuilder("ditto", appBundle.absolutePath, appDest.absolutePath)
                                    .start().waitFor()

                                // Remove quarantine
                                ProcessBuilder("xattr", "-cr", appDest.absolutePath)
                                    .start().waitFor()

                                // Launch relaunch script that waits for this process to exit, then opens the new app
                                val pid = ProcessHandle.current().pid()
                                val script = File(tmpDir, "relaunch.sh")
                                script.writeText("#!/bin/bash\nwhile kill -0 $pid 2>/dev/null; do sleep 0.5; done\nopen '${appDest.absolutePath}'\n")
                                script.setExecutable(true)
                                ProcessBuilder("/bin/bash", script.absolutePath).start()

                                FileLogger.log("Desktop", "macOS update installed: ${appDest.absolutePath}")
                            } finally {
                                ProcessBuilder("hdiutil", "detach", mountPoint, "-quiet").start()
                            }

                            kotlin.system.exitProcess(0)
                        } else {
                            val apkFile = File(tmpDir, "ClaudeRemote-${info.version}.apk")
                            apkFile.writeBytes(bytes)
                            java.awt.Desktop.getDesktop().open(apkFile)
                            FileLogger.log("Desktop", "Update saved and opened: ${apkFile.absolutePath}")
                        }
                    } catch (e: Exception) {
                        FileLogger.error("Desktop", "Failed to install update: ${e.message}", e)
                        throw e
                    }
                },
                onTerminalScreenVisible = {
                    val activeId = tabManager.activeTabId.value ?: return@App
                    val buffer = sessionOrchestrator.getBuffer(activeId)
                    val widget = termWidget
                    javax.swing.SwingUtilities.invokeLater {
                        // Reapply terminal size — fixes green rectangle when reconnecting
                        // from a different device (Android) that had a smaller terminal.
                        // Pass widget dims as a fallback in case JediTerm hasn't yet fired
                        // its first resize into the connector.
                        val fallback = widget?.terminalTextBuffer?.let { b ->
                            val c = b.width; val r = b.height
                            if (c > 0 && r > 0) com.jediterm.core.util.TermSize(c, r) else null
                        }
                        connector.reapplySize(fallback)
                        val overCrd = sessionOrchestrator.terminalOverCrd(activeId)
                        if (widget != null && (buffer.isNotEmpty() || overCrd)) {
                            widget.terminalPanel.clearBuffer()
                            val clearSeq = "[H[2J[3J"
                            connector.feedOutput(if (overCrd) clearSeq else clearSeq + buffer)
                            // Same rationale as onTabSwitched: explicit repaint
                            // ensures the replayed content is rendered promptly
                            // even when the panel regains focus asynchronously.
                            widget.terminalPanel.repaint()
                        }
                        // The replayed buffer is a partial frame and reapplySize
                        // is a no-op when the size didn't change — without an
                        // explicit kick tmux never resends the full screen here
                        // (same partial-paint bug as on tab switch).
                        val kc = widget?.terminalTextBuffer?.width?.takeIf { it > 1 }
                            ?: connector.lastTermSize?.columns
                        val kr = widget?.terminalTextBuffer?.height?.takeIf { it > 0 }
                            ?: connector.lastTermSize?.rows
                        if (kc != null && kr != null) {
                            sessionOrchestrator.kickRedraw(activeId, kc, kr)
                        }
                    }
                },
                onPickFile = { callback ->
                    // Native picker per platform: zenity/kdialog portal on Linux
                    // (AWT FileDialog is unreliable inside a Compose window there),
                    // NSOpenPanel via java.awt.FileDialog on macOS. See
                    // pickFilesForAttach for the full rationale and safety nets.
                    pickFilesForAttach(callback = callback)
                },
                onSaveFile = { bytes, suggestedName ->
                    // Show the native save dialog on the EDT, then write bytes on a
                    // background thread so the EDT is never blocked by I/O.
                    javax.swing.SwingUtilities.invokeLater {
                        try {
                            val parent = appDialogParent()
                            val dialog = java.awt.FileDialog(parent, "Save File", java.awt.FileDialog.SAVE)
                            dialog.file = suggestedName
                            dialog.isVisible = true
                            val dir = dialog.directory
                            val name = dialog.file
                            if (dir != null && name != null) {
                                val target = java.io.File(dir, name)
                                Thread {
                                    try {
                                        target.writeBytes(bytes)
                                        com.clauderemote.util.FileLogger.log("Main", "Saved file: ${target.absolutePath}")
                                    } catch (e: Exception) {
                                        com.clauderemote.util.FileLogger.error(
                                            "Main", "Failed to write saved file: ${e.message}", e
                                        )
                                    }
                                }.start()
                            }
                        } catch (e: Throwable) {
                            com.clauderemote.util.FileLogger.error(
                                "Main", "Save FileDialog failed: ${e.message}", e
                            )
                        }
                    }
                },
                onTestNotification = {
                    // Same call the real "Claude is waiting" alert makes, so the
                    // test proves the whole chain (notify-send on Linux, tray
                    // balloon on macOS/Windows) rather than a parallel code path.
                    sendDesktopNotification("Claude Remote", "Toto je testovací notifikace.")
                },
                onImportServers = {
                    pickTextFile("Import Servers") { name, json ->
                        try {
                            val count = serverStorage.importServers(json)
                            FileLogger.log("Main", "Imported $count servers from $name")
                            showDesktopMessage("Imported $count servers.")
                        } catch (e: Exception) {
                            FileLogger.error("Main", "Import failed: ${e.message}", e)
                            showDesktopMessage("Import failed: ${e.message}")
                        }
                    }
                },
                onPickKeyFile = { callback ->
                    pickTextFile("Import Private Key") { _, text -> callback(text) }
                },
                onOpenUrl = { url ->
                    // Do NOT log `url` — it carries the login/OAuth seam.
                    try {
                        if (IS_LINUX) Runtime.getRuntime().exec(arrayOf("xdg-open", url))
                        else java.awt.Desktop.getDesktop().browse(java.net.URI(url))
                    } catch (e: Exception) {
                        com.clauderemote.util.FileLogger.error("Login", "openUrl failed: ${e.message}", e)
                    }
                },
                exitApp = exitAfterPendingCloses,
                // The pref is already written by the caller; the settings provider
                // reads it live, so this only has to make the panel pick it up.
                onApplyFontSize = { size ->
                    FileLogger.log("TermGeom", "applyFontSize $size")
                    javax.swing.SwingUtilities.invokeLater { termWidget?.applyFontSize() }
                },
                // Flip the heavyweight terminal at the same instant as the Compose
                // chrome. Waiting for a recomposition to reach the SwingPanel took
                // seconds on an idle terminal, so repaint straight on the EDT and
                // update the live flag the settings provider reads on every paint.
                // "Jump to latest" pill: reading the states here ties recomposition
                // to the JediTerm scroll model, the same way Android reads them off
                // its terminal handle.
                terminalScrolledUp = TerminalScroll.scrolledUp.value,
                terminalPendingOutput = TerminalScroll.pendingOutput.value,
                onJumpToLatest = { TerminalScroll.jumpToLatest() },
                onInvertColorsChanged = { invert ->
                    invertColorsState.value = invert
                    javax.swing.SwingUtilities.invokeLater {
                        terminalInvertColors = INVERT_TERMINAL_AT_SOURCE && invert
                        termWidget?.let { it.terminalPanel.repaint(); it.repaint() }
                    }
                },
                terminalContent = { modifier ->
                    com.clauderemote.ui.TerminalOnDisplay(visible = !windowState.isMinimized) { sessionOrchestrator.setTerminalShown(it) }
                    DesktopTerminalView(
                        orchestrator = sessionOrchestrator,
                        activeTab = tabManager.activeTabId.collectAsState().value,
                        modifier = modifier,
                        connector = connector,
                        appSettings = appSettings,
                        // Compose state, so the SwingPanel really does recompose when
                        // the toggle flips (a bare appSettings read never did).
                        invertColors = invertColorsState.value
                    )
                }
            )
        }
        }
    }
    if (NativeWayland.active) {
        // Native Wayland (WLToolkit): a JFrame with a ComposePanel, see NativeWayland.
        NativeWaylandWindow(
            onCloseRequest = exitAfterPendingCloses,
            visible = !exiting,
            title = "Claude Remote",
            icon = appIcon?.toAwtImage(),
            state = windowState,
            content = mainWindowContent,
        )
    } else {
        Window(
            onCloseRequest = exitAfterPendingCloses,
            visible = !exiting,
            title = "Claude Remote",
            icon = appIcon?.let { androidx.compose.ui.graphics.painter.BitmapPainter(it) },
            state = windowState
        ) {
            mainWindowContent(window)
        }
    }
}

/**
 * Send crashes on ordinary threads to the shipped log. Android has done this
 * since its App.kt; desktop had nothing, so a background-thread crash left the
 * same silence a Compose one did. Chains to whatever handler was already set
 * rather than replacing it.
 */
private fun installCrashLogging() {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
        try {
            FileLogger.error("Crash", "Uncaught on ${thread.name}: ${throwable.message}", throwable)
        } catch (_: Throwable) {
            // Never let logging a crash cause another one.
        }
        previous?.uncaughtException(thread, throwable)
    }
}

/**
 * macOS only. The JediTerm terminal is a heavyweight Swing/AWT component embedded
 * via SwingPanel; on macOS it renders over the Compose layer, so the Compose
 * color-matrix "invert colors" filter in App.kt never touches it. We therefore
 * invert at the source here. Strictly macOS-gated: on Linux/Windows the Compose
 * filter already inverts the terminal, and source-inverting there too would
 * double-invert (cancel out).
 */
private val IS_MAC: Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("mac")

private val IS_LINUX: Boolean =
    System.getProperty("os.name").orEmpty().lowercase().let {
        it.contains("nux") || it.contains("nix") || it.contains("aix")
    }

/**
 * Invert the terminal at the JediTerm source on ALL desktop platforms.
 *
 * The terminal is a heavyweight Swing/AWT component (SwingPanel), whose native
 * pixels are painted over the Compose Skia layer on every OS — so the Compose
 * color-matrix "invert" filter in App.kt only ever flips the Compose chrome,
 * never the terminal, regardless of platform. Originally this was macOS-gated
 * on the assumption that the Compose filter inverted the terminal on
 * Linux/Windows; it does not, which is why invert appeared dead on Linux. There
 * is no double-invert risk precisely because the Compose filter can't reach the
 * heavyweight surface.
 */
private val INVERT_TERMINAL_AT_SOURCE: Boolean = IS_MAC || IS_LINUX

/**
 * Install a downloaded Linux update by handing the package to the distro's GUI
 * installer. The app lives in /opt (root-owned), so we can't do a silent
 * in-place swap the way the macOS path replaces the bundle in /Applications —
 * instead the user confirms the install via a polkit prompt, then restarts.
 *
 * [UpdateChecker.linuxPkgKind] is the same call the download step used to pick
 * the asset, so the file extension here always matches what was fetched.
 */
private fun installLinuxUpdate(
    bytes: ByteArray,
    info: com.clauderemote.util.UpdateInfo,
    tmpDir: File
) {
    val kind = com.clauderemote.util.UpdateChecker.linuxPkgKind(info)
    val file = when (kind) {
        com.clauderemote.util.UpdateChecker.LinuxPkg.PKG ->
            File(tmpDir, "claude-remote-${info.version}.pkg.tar.zst")
        com.clauderemote.util.UpdateChecker.LinuxPkg.DEB ->
            File(tmpDir, "claude-remote-${info.version}.deb")
        com.clauderemote.util.UpdateChecker.LinuxPkg.TARGZ ->
            File(tmpDir, "claude-remote-${info.version}.tar.gz")
        com.clauderemote.util.UpdateChecker.LinuxPkg.NONE -> {
            FileLogger.log("Desktop", "No Linux package in release — opening releases page")
            openReleasesPage()
            return
        }
    }
    file.writeBytes(bytes)
    FileLogger.log("Desktop", "Linux update downloaded: ${file.absolutePath} (kind=$kind)")

    // Prefer a graphical package installer (shows a polkit auth prompt, no root
    // handled by us). Fall back through progressively more generic handlers,
    // and finally the release page so the user is never left stuck.
    val launched = when (kind) {
        com.clauderemote.util.UpdateChecker.LinuxPkg.PKG ->
            tryLaunch("pamac-installer", file.absolutePath) ||
                tryLaunch("gnome-software", "--local-filename=${file.absolutePath}") ||
                tryLaunch("xdg-open", file.absolutePath)
        com.clauderemote.util.UpdateChecker.LinuxPkg.DEB ->
            tryLaunch("xdg-open", file.absolutePath) ||
                tryLaunch("gdebi-gtk", file.absolutePath)
        // Portable tarball: no installer — reveal it in the file manager so the
        // user can extract over their install dir.
        else -> tryLaunch("xdg-open", file.parentFile.absolutePath)
    }
    if (!launched) {
        FileLogger.log("Desktop", "No installer launched — opening releases page")
        openReleasesPage()
    }
}

/** Start a process, returning true only if the command actually exists/launched. */
private fun tryLaunch(vararg cmd: String): Boolean = try {
    ProcessBuilder(*cmd).start()
    FileLogger.log("Desktop", "Launched: ${cmd.joinToString(" ")}")
    true
} catch (e: Exception) {
    FileLogger.log("Desktop", "Not available: ${cmd.firstOrNull()} (${e.message})")
    false
}

private fun openReleasesPage() {
    try {
        java.awt.Desktop.getDesktop()
            .browse(java.net.URI(com.clauderemote.util.UpdateChecker.RELEASES_PAGE))
    } catch (e: Exception) {
        FileLogger.error("Desktop", "Failed to open releases page: ${e.message}", e)
    }
}

/** Longest notification body we send; freedesktop daemons elide past ~200 anyway. */
private const val NOTIFY_BODY_MAX = 300

/**
 * Turn the assistant's raw markdown [raw] into a notification body, falling back
 * to the generic [hint] when the orchestrator could not confirm a fresh message.
 *
 * Shares [speakableFromMarkdown] with Android and the read-aloud path so both
 * platforms strip exactly the same things (code fences, headings, emphasis, link
 * syntax), then collapses the remaining whitespace — a notification body is one
 * or two lines, not a document — and caps the length.
 */
private fun notificationBody(raw: String?, hint: String): String {
    val cleaned = raw
        ?.let { com.clauderemote.voice.speakableFromMarkdown(it) }
        ?.replace(Regex("\\s+"), " ")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: return hint
    return if (cleaned.length <= NOTIFY_BODY_MAX) cleaned
    else cleaned.take(NOTIFY_BODY_MAX - 1).trimEnd() + "\u2026"
}

/**
 * Is the human actually at the machine? AWT focus alone is not enough on Linux:
 * locking the screen or starting a screensaver does not deliver a focus-lost
 * event, so a maximized window on the active tab would count as "foreground"
 * forever and every completion would be suppressed (review finding M10).
 *
 * Two independent signals, both fail-OPEN (unknown ⇒ present, i.e. keep the
 * existing suppression behaviour rather than spamming):
 *  - the freedesktop `org.freedesktop.ScreenSaver.GetActive` property, polled
 *    over D-Bus on a daemon thread (KDE, GNOME and XFCE all implement it;
 *    absent or erroring ⇒ treated as unlocked, and the poll backs off);
 *  - time since the last AWT key/mouse event anywhere in the app — past
 *    [IDLE_MS] the user has walked away whatever the window manager thinks.
 *    If the listener could not be installed at all the idle rule is dropped
 *    rather than left stuck at "last input was at startup", which would make
 *    every session look idle five minutes in.
 */
private object DesktopPresence {
    private const val IDLE_MS = 5 * 60 * 1000L
    private const val POLL_MS = 30_000L
    /** Poll interval once the screensaver service has proved unreachable. */
    private const val POLL_BACKOFF_MS = 10 * 60 * 1000L
    private const val MAX_FAILURES = 3

    @Volatile private var lastInputAt = System.currentTimeMillis()
    @Volatile var screenLocked = false
        private set
    /** False when [install] could not attach the AWT listener — see class doc. */
    @Volatile private var idleTrackingOk = true
    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** True when the user is plausibly at the desk looking at this app. */
    val userPresent: Boolean
        get() = !screenLocked &&
            (!idleTrackingOk || (System.currentTimeMillis() - lastInputAt) < IDLE_MS)

    /** Idempotent — safe to call from a recomposed effect. */
    fun install() {
        if (!installed.compareAndSet(false, true)) return
        try {
            java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(
                { lastInputAt = System.currentTimeMillis() },
                java.awt.AWTEvent.KEY_EVENT_MASK or
                    java.awt.AWTEvent.MOUSE_EVENT_MASK or
                    java.awt.AWTEvent.MOUSE_MOTION_EVENT_MASK
            )
        } catch (e: Exception) {
            // Without events lastInputAt freezes at startup, so the idle rule
            // would flip to "away" forever. Drop the signal instead.
            idleTrackingOk = false
            FileLogger.log("Desktop", "AWT idle tracking unavailable: ${e.message}")
        }
        if (!IS_LINUX) return
        Thread {
            // Warm the notification-daemon capability cache off the alert path
            // so the first notification doesn't pay for the busctl round-trip.
            notifyBodyMarkupSupported
            var failures = 0
            while (true) {
                val active = queryScreenSaverActive()
                screenLocked = active == true
                if (active == null) {
                    failures++
                    if (failures == MAX_FAILURES) {
                        FileLogger.log(
                            "Desktop",
                            "org.freedesktop.ScreenSaver unreachable — backing off lock polling"
                        )
                    }
                } else {
                    failures = 0
                }
                try {
                    Thread.sleep(if (failures >= MAX_FAILURES) POLL_BACKOFF_MS else POLL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }.apply { isDaemon = true; name = "screensaver-poll" }.start()
    }

    /**
     * `busctl --user call … GetActive` prints `b true` / `b false`. Returns null
     * when we could not find out — no busctl, no screensaver service, a hung bus
     * — which the caller treats as unlocked and counts towards the backoff, so a
     * box that will never answer is not forked at every [POLL_MS].
     */
    private fun queryScreenSaverActive(): Boolean? {
        val out = busctlCall(
            "org.freedesktop.ScreenSaver", "/org/freedesktop/ScreenSaver",
            "org.freedesktop.ScreenSaver", "GetActive"
        ) ?: return null
        val value = out.substringAfter("b ", "").trim()
        return when {
            value.startsWith("true") -> true
            value.startsWith("false") -> false
            else -> null
        }
    }
}

/**
 * Run one `busctl --user call` and return its stdout, or null if busctl is
 * missing, the call failed, or it did not answer within three seconds.
 */
private fun busctlCall(service: String, path: String, iface: String, member: String): String? = try {
    val proc = ProcessBuilder("busctl", "--user", "call", service, path, iface, member)
        .redirectErrorStream(true)
        .start()
    if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
        proc.destroyForcibly()
        null
    } else {
        val out = proc.inputStream.bufferedReader().readText().trim()
        if (proc.exitValue() == 0) out else null
    }
} catch (_: Exception) {
    null
}

/**
 * Does the running notification daemon render markup in the body? It is an
 * advertised capability, not a given: escaping unconditionally shows a literal
 * `&amp;` to users of a daemon that does not parse markup. Asked once over
 * D-Bus (`GetCapabilities` returns e.g. `as 5 "actions" "body" "body-markup" …`)
 * and cached; when we cannot ask, assume markup — that is the behaviour every
 * mainstream daemon (KDE, GNOME, dunst, mako) has.
 */
private val notifyBodyMarkupSupported: Boolean by lazy {
    val caps = busctlCall(
        "org.freedesktop.Notifications", "/org/freedesktop/Notifications",
        "org.freedesktop.Notifications", "GetCapabilities"
    )
    val supported = caps == null || caps.contains("\"body-markup\"")
    FileLogger.log("Desktop", "Notification body-markup supported: $supported")
    supported
}

/**
 * Send a desktop notification through whichever backend the running OS renders
 * acceptably. Both the real "Claude is waiting" alerts and the Settings test
 * button go through here, so the test exercises the same chain as the real thing.
 */
private fun sendDesktopNotification(title: String, body: String) {
    if (IS_LINUX) sendLinuxNotification(title, body) else sendTrayNotification(title, body)
}

/**
 * Fire a native Linux notification via `notify-send` (freedesktop D-Bus). The
 * `-i claude-remote` icon and desktop-entry hint make KDE/GNOME attribute it to
 * the app. If notify-send is missing we skip rather than fall back to the AWT
 * balloon — the user would rather have no notification than the ugly one.
 */
private fun sendLinuxNotification(title: String, body: String) {
    try {
        ProcessBuilder(
            "notify-send",
            "-a", "Claude Remote",
            "-i", "claude-remote",
            "-h", "string:desktop-entry:claude-remote",
            // `--` so a summary or body that happens to start with `-` is read
            // as a positional argument and not as an option.
            "--",
            title, if (notifyBodyMarkupSupported) escapeNotifyMarkup(body) else body
        ).start()
    } catch (e: Exception) {
        FileLogger.log("Desktop", "notify-send unavailable, notification skipped: ${e.message}")
    }
}

/**
 * A daemon advertising `body-markup` parses a small HTML subset in the body, so
 * a literal `&`, `<` or `>` coming out of an assistant message either renders
 * wrong or swallows the rest of the line. Escape the three characters that
 * matter; `&` first, or we would double-escape the ones we just introduced.
 * Only called when [notifyBodyMarkupSupported].
 */
private fun escapeNotifyMarkup(text: String): String = text
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")

/** AWT SystemTray balloon — used on macOS/Windows where it renders acceptably. */
private fun sendTrayNotification(title: String, body: String) {
    try {
        if (java.awt.SystemTray.isSupported()) {
            val tray = java.awt.SystemTray.getSystemTray()
            if (tray.trayIcons.isEmpty()) {
                val icon = java.awt.Toolkit.getDefaultToolkit().createImage(
                    object {}.javaClass.getResource("/icon.png")
                )
                val trayIcon = java.awt.TrayIcon(icon, "Claude Remote")
                trayIcon.isImageAutoSize = true
                tray.add(trayIcon)
            }
            tray.trayIcons.firstOrNull()?.displayMessage(
                title, body, java.awt.TrayIcon.MessageType.INFO
            )
        }
    } catch (e: Exception) {
        FileLogger.log("Desktop", "System tray notification failed: ${e.message}")
    }
}

/**
 * Pick files for attachment. On Linux the AWT [java.awt.FileDialog] embedded in
 * a Compose/Skiko window is unreliable (it falls back to the ancient Motif peer
 * under many WMs and multi-select comes back empty), so we drive the native
 * desktop-portal picker via `zenity`/`kdialog` and fall back to Swing's
 * JFileChooser when neither is present (the AWT dialog opened empty on KDE).
 * Elsewhere (macOS) FileDialog is the native NSOpenPanel and
 * works well, so it stays the primary path.
 *
 * [callback] is always invoked exactly once with the selected (bytes, name)
 * pairs, or an empty list on cancel/failure.
 */
private fun pickFilesForAttach(
    title: String = "Attach File",
    callback: (List<Pair<ByteArray, String>>) -> Unit,
) {
    if (IS_LINUX) {
        // zenity/kdialog block until the user is done, so run off the EDT.
        Thread {
            val portalFiles = pickFilesViaPortal(title)
            if (portalFiles != null) {
                callback(portalFiles.mapNotNull { f ->
                    try { f.readBytes() to f.name } catch (_: Exception) { null }
                })
            } else {
                // No portal tool installed. Not the AWT FileDialog: on KDE Plasma
                // (Manjaro, 2026-12-01) it opened as an empty dark window with no
                // way to pick anything. Swing's JFileChooser paints itself in Java.
                FileLogger.log("Main", "No zenity/kdialog found; using Swing JFileChooser")
                pickFilesViaSwing(title, callback)
            }
        }.apply { isDaemon = true }.start()
        return
    }
    pickFilesViaAwt(title, callback)
}

/**
 * Returns the selected files via a native portal dialog, an empty list if the
 * user cancelled, or null if neither `zenity` nor `kdialog` is available (so the
 * caller can fall back to AWT).
 */
private fun pickFilesViaPortal(title: String): List<File>? {
    // zenity: newline-separated absolute paths on stdout (robust with spaces).
    runPortal(
        listOf("zenity", "--file-selection", "--multiple", "--separator=\n", "--title=$title")
    )?.let { out ->
        return out.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.map { File(it) }
    }
    // kdialog (KDE): --separate-output prints one path per line (robust with spaces).
    runPortal(
        listOf(
            "kdialog", "--title", title,
            "--getopenfilename", System.getProperty("user.home") ?: ".",
            "--multiple", "--separate-output",
        )
    )
        ?.let { out ->
            return out.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.map { File(it) }
        }
    return null
}

/**
 * Linux fallback when neither zenity nor kdialog is installed: a Swing
 * [javax.swing.JFileChooser], which works under any window manager. It is shown
 * on the EDT; the chosen files are read on a worker thread so a large file does
 * not freeze the window. [callback] fires exactly once.
 */
private fun pickFilesViaSwing(title: String, callback: (List<Pair<ByteArray, String>>) -> Unit) {
    javax.swing.SwingUtilities.invokeLater {
        val chosen: List<File> = try {
            val chooser = javax.swing.JFileChooser(System.getProperty("user.home"))
            chooser.dialogTitle = title
            chooser.isMultiSelectionEnabled = true
            chooser.fileSelectionMode = javax.swing.JFileChooser.FILES_ONLY
            if (chooser.showOpenDialog(appDialogParent()) == javax.swing.JFileChooser.APPROVE_OPTION) {
                chooser.selectedFiles.toList().ifEmpty { listOfNotNull(chooser.selectedFile) }
            } else {
                emptyList()
            }
        } catch (e: Throwable) {
            FileLogger.error("Main", "JFileChooser failed: ${e.message}", e)
            emptyList()
        } finally {
            termWidget?.let { w -> w.revalidate(); w.repaint() }
        }
        Thread {
            callback(chosen.mapNotNull { f ->
                try { f.readBytes() to f.name } catch (_: Exception) { null }
            })
        }.apply { isDaemon = true }.start()
    }
}

/**
 * Run a portal picker command. Returns its stdout on a clean pick, "" on cancel,
 * or null when the program isn't installed (so the next option can be tried).
 */
private fun runPortal(cmd: List<String>): String? = try {
    val proc = ProcessBuilder(cmd).redirectErrorStream(false).start()
    val out = proc.inputStream.bufferedReader().readText()
    val code = proc.waitFor()
    // Exit 0 = picked, 1 = user cancelled (both mean the tool exists → not null).
    if (code == 0) out else ""
} catch (e: Exception) {
    // IOException here means the binary wasn't found — signal "try the next one".
    FileLogger.log("Main", "Portal picker unavailable: ${cmd.firstOrNull()} (${e.message})")
    null
}

/**
 * Pick one file and hand its contents back as UTF-8 text on the EDT (Compose
 * Desktop's UI thread), since the portal picker answers on a worker thread and
 * the callbacks below write Compose state. Does nothing if the user cancels.
 */
private fun pickTextFile(title: String, onText: (name: String, text: String) -> Unit) {
    pickFilesForAttach(title) { files ->
        val picked = files.firstOrNull() ?: return@pickFilesForAttach
        javax.swing.SwingUtilities.invokeLater { onText(picked.second, picked.first.decodeToString()) }
    }
}

/**
 * Modal message box — the desktop stand-in for Android's Toast, for the few
 * one-shot outcomes the shared UI has nowhere to render (server import result).
 */
private fun showDesktopMessage(message: String) {
    javax.swing.SwingUtilities.invokeLater {
        try {
            javax.swing.JOptionPane.showMessageDialog(
                appDialogParent(), message, "Claude Remote",
                javax.swing.JOptionPane.INFORMATION_MESSAGE,
            )
        } catch (e: Throwable) {
            FileLogger.error("Main", "Message dialog failed: ${e.message}", e)
        }
    }
}

/**
 * The app's showing top-level window, to parent native FileDialogs on.
 *
 * We used to derive the parent from the JediTerm SwingPanel's window ancestor,
 * but in Chat (transcript) mode that panel is swapped OUT of the Compose tree,
 * so its ancestor is null / not showing — which made java.awt.FileDialog throw
 * "layouts are not part of the same hierarchy" and the file picker never opened.
 * The Compose window (a Frame) is always present regardless of Chat/Raw, so use
 * the first showing top-level Frame instead.
 */
private fun appDialogParent(): java.awt.Frame? =
    java.awt.Frame.getFrames().firstOrNull { it.isShowing }

/** The original AWT FileDialog picker (native NSOpenPanel on macOS). */
private fun pickFilesViaAwt(title: String, callback: (List<Pair<ByteArray, String>>) -> Unit) {
    javax.swing.SwingUtilities.invokeLater {
        var fired = false
        fun fire(pairs: List<Pair<ByteArray, String>>) {
            if (fired) return
            fired = true
            callback(pairs)
        }
        try {
            val parent = appDialogParent()
            val dialog = java.awt.FileDialog(parent, title, java.awt.FileDialog.LOAD)
            dialog.isMultipleMode = true
            dialog.isVisible = true
            val files = dialog.files
            if (files != null && files.isNotEmpty()) {
                fire(files.mapNotNull { f ->
                    try { f.readBytes() to f.name } catch (_: Exception) { null }
                })
            } else {
                fire(emptyList())
            }
        } catch (e: Throwable) {
            FileLogger.error("Main", "FileDialog failed: ${e.message}", e)
            fire(emptyList())
        } finally {
            if (!fired) fire(emptyList())
            termWidget?.let { w -> w.revalidate(); w.repaint() }
        }
    }
}

/** 255-complement of a JediTerm core color (alpha preserved). */
private fun invertCoreColor(c: com.jediterm.core.Color): com.jediterm.core.Color =
    com.jediterm.core.Color(255 - c.red, 255 - c.green, 255 - c.blue, c.alpha)

@Composable
private fun DesktopTerminalView(
    orchestrator: SessionOrchestrator,
    activeTab: String?,
    modifier: Modifier,
    connector: SshTtyConnector,
    appSettings: AppSettings,
    invertColors: Boolean
) {
    // Force an immediate repaint when the invert toggle flips. The settings
    // provider reads the flag live on the next paint, but when the terminal is
    // idle the next natural paint (cursor blink / output) can be seconds away —
    // this makes the toggle apply at once. Keyed on invertColors so it re-fires
    // on every change.
    androidx.compose.runtime.LaunchedEffect(invertColors) {
        termWidget?.let { it.terminalPanel.repaint(); it.repaint() }
    }
    val bar = orchestrator.terminalBars.collectAsState().value[activeTab]
    SwingPanel(
        modifier = modifier,
        factory = {
            com.clauderemote.ui.terminal.TerminalPane(orchestrator::terminalUnsureKeys, orchestrator::terminalProceed, orchestrator::terminalTakeOver).also { panel ->
                panel.background = java.awt.Color(0x1E, 0x1E, 0x1E)
                // Live invert flag read by the settings provider on every paint.
                // Updated from the SwingPanel `update` lambda on recomposition.
                terminalInvertColors = INVERT_TERMINAL_AT_SOURCE && invertColors

                // Reuse existing widget if already created
                val existing = termWidget
                if (existing != null) {
                    existing.parent?.remove(existing)
                    panel.add(existing, BorderLayout.CENTER)
                    // Re-apply invert state to the reused widget.
                    existing.terminalPanel.repaint()
                    // Delayed resize — panel size not available yet
                    panel.addComponentListener(object : java.awt.event.ComponentAdapter() {
                        override fun componentResized(e: java.awt.event.ComponentEvent?) {
                            existing.size = panel.size
                            existing.revalidate()
                            val b = existing.terminalTextBuffer
                            FileLogger.log("TermGeom", "reused resize panel=${panel.size.width}x${panel.size.height}px -> grid=${b?.width}x${b?.height}")
                        }
                    })
                    for (delay in listOf(100, 300, 800)) {
                        javax.swing.Timer(delay) {
                            if (panel.width > 0) { existing.size = panel.size; existing.revalidate() }
                        }.also { it.isRepeats = false }.start()
                    }
                    FileLogger.log("Desktop", "JediTerm widget reused")
                    return@also
                }

                try {
                    val darkFgColor = com.jediterm.core.Color(0xCC, 0xCC, 0xCC)
                    val darkBgColor = com.jediterm.core.Color(0x1E, 0x1E, 0x1E)
                    val darkFg = com.jediterm.terminal.TerminalColor(darkFgColor)
                    val darkBg = com.jediterm.terminal.TerminalColor(darkBgColor)
                    // Inverted defaults (precomputed, since fg/bg are constant).
                    val invFg = com.jediterm.terminal.TerminalColor(invertCoreColor(darkFgColor))
                    val invBg = com.jediterm.terminal.TerminalColor(invertCoreColor(darkBgColor))
                    val settings = object : DefaultSettingsProvider() {
                        // Palette that 255-inverts every color the default XTerm palette
                        // produces (16 ANSI colors + 256-index lookups), so reverse-video
                        // and colored text invert correctly. macOS-only via terminalInvertColors.
                        private val basePalette = super.getTerminalColorPalette()
                        private val invertedPalette =
                            object : com.jediterm.terminal.emulator.ColorPalette() {
                                override fun getForegroundByColorIndex(colorIndex: Int): com.jediterm.core.Color =
                                    invertCoreColor(
                                        basePalette.getForeground(
                                            com.jediterm.terminal.emulator.ColorPalette.getIndexedTerminalColor(colorIndex)!!
                                        )
                                    )

                                override fun getBackgroundByColorIndex(colorIndex: Int): com.jediterm.core.Color =
                                    invertCoreColor(
                                        basePalette.getBackground(
                                            com.jediterm.terminal.emulator.ColorPalette.getIndexedTerminalColor(colorIndex)!!
                                        )
                                    )
                            }

                        override fun getTerminalFontSize(): Float =
                            appSettings.terminalFontSize.toFloat()

                        override fun getBufferMaxLinesCount(): Int =
                            appSettings.terminalScrollback

                        override fun useAntialiasing(): Boolean = true

                        // Read the setting LIVE on every paint (props.getProperty is an
                        // in-memory lookup) instead of trusting a cached flag — so the
                        // terminal can never get stuck inverted: even if the
                        // recomposition-driven repaint in `update` is missed when the
                        // toggle flips, the next natural paint self-corrects. All
                        // desktop platforms (see INVERT_TERMINAL_AT_SOURCE).
                        private val invertActive: Boolean
                            get() = INVERT_TERMINAL_AT_SOURCE && appSettings.invertColors

                        override fun getDefaultForeground(): com.jediterm.terminal.TerminalColor =
                            if (invertActive) invFg else darkFg
                        override fun getDefaultBackground(): com.jediterm.terminal.TerminalColor =
                            if (invertActive) invBg else darkBg

                        override fun getTerminalColorPalette(): com.jediterm.terminal.emulator.ColorPalette =
                            if (invertActive) invertedPalette else basePalette

                        // Compose SwingPanel on macOS doesn't forward Cmd+C reliably to
                        // the embedded Swing component, so auto-copy during drag gives the
                        // user the clipboard contents without needing the keystroke.
                        override fun copyOnSelect(): Boolean = true
                        // kolo 7 (adv N3): JediTerm sends the wheel in the alternate screen (tmux mouse off) as arrow keys
                        // with userInput = false — the path of the emulator's own answers, which passes the ACTIVE gate;
                        // an arrow up in a bare login shell recalls a command. No wheel-as-arrows (the app sets mouse on).
                        override fun simulateMouseScrollWithArrowKeysInAlternativeScreen(): Boolean = false
                        // jediterm's repaint timer period (its default is 50 frames a second); see terminalMaxFps.
                        override fun maxRefreshRate(): Int = terminalMaxFps()
                        // Read live by the panel, so the Settings switch applies at once. A blink is a whole-window
                        // repaint twice a second through XWayland.
                        override fun caretBlinkingMs(): Int =
                            if (com.clauderemote.ui.PowerSaving.enabled) STEADY_CARET_MS else super.caretBlinkingMs()
                    }

                    val widget = FontReinitTermWidget(settings)
                    widget.setTtyConnector(connector)
                    widget.start()
                    termWidget = widget

                    TerminalScroll.observe(widget.terminalPanel)
                    installNativeSelectionCopy(widget.terminalPanel)
                    if (System.getProperty("os.name").orEmpty().contains("mac", ignoreCase = true)) {
                        installSelectionGuard(widget.terminalPanel)
                    }
                    installDragScroller(widget.terminalPanel)

                    panel.add(widget, BorderLayout.CENTER)

                    // Force layout after panel is shown (macOS needs explicit sizing)
                    fun forceSize() {
                        if (panel.size.width > 0 && panel.size.height > 0) {
                            widget.size = panel.size
                            widget.revalidate()
                            widget.repaint()
                            // Pass widget display dims as fallback — JediTerm fires its
                            // own resize() callback asynchronously after revalidate(),
                            // so lastTermSize may not be populated yet on first paint.
                            val b = widget.terminalTextBuffer
                            val fallback = if (b != null && b.width > 0 && b.height > 0)
                                com.jediterm.core.util.TermSize(b.width, b.height)
                            else null
                            FileLogger.log("TermGeom", "forceSize panel=${panel.size.width}x${panel.size.height}px -> grid=${b?.width}x${b?.height}")
                            connector.reapplySize(fallback)
                        }
                    }
                    panel.addComponentListener(object : java.awt.event.ComponentAdapter() {
                        override fun componentResized(e: java.awt.event.ComponentEvent?) = forceSize()
                        override fun componentShown(e: java.awt.event.ComponentEvent?) = forceSize()
                    })
                    // Immediate attempt (panel may still be 0-sized here)
                    javax.swing.SwingUtilities.invokeLater { forceSize() }
                    // Multiple delayed attempts — macOS layout settles late
                    for (delay in listOf(200, 500, 1000, 2000)) {
                        javax.swing.Timer(delay) { forceSize() }.also { it.isRepeats = false }.start()
                    }

                    FileLogger.log("Desktop", "JediTerm widget created")
                } catch (e: Exception) {
                    FileLogger.error("Desktop", "JediTerm init failed: ${e.message}", e)
                    val label = javax.swing.JLabel(
                        "<html><center>Terminal failed: ${e.message}</center></html>"
                    )
                    label.foreground = java.awt.Color.WHITE
                    label.horizontalAlignment = javax.swing.SwingConstants.CENTER
                    panel.add(label, BorderLayout.CENTER)
                }
            }
        },
        update = { panel ->
            panel.show(activeTab, bar)
            // Called on recomposition — panel now has correct size from Compose layout
            val widget = termWidget ?: return@SwingPanel
            // Live "invert colors" toggle (all desktop platforms). The settings
            // provider reads terminalInvertColors on every paint, so flipping it +
            // repainting re-renders inverted/normal without recreating the widget.
            val nextInvert = INVERT_TERMINAL_AT_SOURCE && invertColors
            if (nextInvert != terminalInvertColors) {
                terminalInvertColors = nextInvert
                widget.terminalPanel.repaint()
            }
            if (panel.width > 0 && panel.height > 0) {
                widget.size = panel.size
                widget.revalidate()
            }
        }
    )
}

/**
 * Installed on macOS only. Terminal text selection on macOS Compose SwingPanel is broken because
 * mySelection is nulled between the last MOUSE_DRAGGED and MOUSE_RELEASED
 * (cause unclear — phantom press, scrollArea from incoming output, a Compose
 * synthetic, etc.). So we can't rely on reading the selection at release time.
 *
 * Workaround: snapshot the selected text on every drag step (while mySelection
 * is still live). On release we flush the last snapshot to the system clipboard,
 * independent of whatever state mySelection is in at that moment. Also keep a
 * visual restore via reflection so the yellow highlight stays visible.
 */
private fun installSelectionGuard(termPanel: com.jediterm.terminal.ui.TerminalPanel) {
    // Declared on jediterm's TerminalPanel, not on our subclass (FontReinitTerminalPanel): looking it up on
    // termPanel.javaClass failed from 2026-08-17 (d77a6b4) on, and the guard was silently off.
    val selectionField = try {
        com.jediterm.terminal.ui.TerminalPanel::class.java.getDeclaredField("mySelection").apply { isAccessible = true }
    } catch (e: Throwable) {
        FileLogger.error("Desktop", "Selection guard: cannot access mySelection", e)
        return
    }

    var dragInProgress = false
    var lastSelectionText: String? = null
    var lastSelection: com.jediterm.terminal.model.TerminalSelection? = null

    fun snapshotSelection() {
        val sel = termPanel.selection ?: return
        lastSelection = sel
        try {
            val buffer = termPanel.terminalTextBuffer
            buffer.lock()
            try {
                lastSelectionText = dewrapFullWidth(
                    com.jediterm.terminal.model.SelectionUtil.getSelectionText(sel, buffer),
                    buffer.width,
                )
            } finally {
                buffer.unlock()
            }
        } catch (t: Throwable) {
            FileLogger.error("Desktop", "snapshotSelection failed", t)
        }
    }

    termPanel.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
        override fun mouseDragged(e: java.awt.event.MouseEvent) {
            dragInProgress = true
            snapshotSelection()
        }
    })

    termPanel.addMouseListener(object : java.awt.event.MouseAdapter() {
        override fun mousePressed(e: java.awt.event.MouseEvent) {
            lastSelection = null
            lastSelectionText = null
        }

        override fun mouseReleased(e: java.awt.event.MouseEvent) {
            if (!dragInProgress) return
            dragInProgress = false

            val text = lastSelectionText
            FileLogger.log("Desktop", "selection release: textLen=${text?.length ?: -1}")
            if (!text.isNullOrEmpty()) {
                try {
                    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                        java.awt.datatransfer.StringSelection(text), null
                    )
                } catch (t: Throwable) {
                    FileLogger.error("Desktop", "Clipboard write failed", t)
                }
            }

            val saved = lastSelection ?: return
            for (delay in listOf(10, 40, 120, 300)) {
                javax.swing.Timer(delay) {
                    if (selectionField.get(termPanel) == null && lastSelection != null) {
                        selectionField.set(termPanel, saved)
                        termPanel.repaint()
                    }
                }.also { it.isRepeats = false }.start()
            }
        }
    })
}

/**
 * Primary clipboard path for terminal text selection on macOS. JediTerm fires
 * selectionChanged() from its OWN internal selection updates (the same ones that
 * draw the highlight), so it works even when raw AWT mouse events don't reach our
 * listeners through the Compose SwingPanel interop — which is exactly what breaks
 * copyOnSelect and the mouse-based [installSelectionGuard]. Copy the current
 * selection to the system clipboard whenever it changes to a non-empty value.
 */
private fun installNativeSelectionCopy(termPanel: com.jediterm.terminal.ui.TerminalPanel) {
    termPanel.addSelectionListener(object : com.jediterm.terminal.model.TerminalSelectionChangesListener {
        override fun selectionChanged(selection: com.jediterm.terminal.model.TerminalSelection?) {
            if (selection == null) return
            try {
                val buffer = termPanel.terminalTextBuffer
                val text: String
                buffer.lock()
                try {
                    text = dewrapFullWidth(
                        com.jediterm.terminal.model.SelectionUtil.getSelectionText(selection, buffer),
                        buffer.width,
                    )
                } finally {
                    buffer.unlock()
                }
                if (text.isNotEmpty()) {
                    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                        java.awt.datatransfer.StringSelection(text), null
                    )
                }
            } catch (t: Throwable) {
                FileLogger.error("Desktop", "native selection copy failed", t)
            }
        }
    })
}

/**
 * Drag-time scrolling for terminal selection:
 *  B) While a drag is active, poll the global mouse position every 30 ms. If
 *     the cursor leaves the panel vertically, synthesize MouseWheelEvent and
 *     MOUSE_DRAGGED events at the edge. JediTerm's own wheel listener routes
 *     the wheel to tmux (remote reporting) or the local scrollbar depending
 *     on Shift, which matches the drag's shift state captured at press time.
 *  C) Forward wheel-during-drag: after a real wheel event fires while
 *     dragging, dispatch an extra MOUSE_DRAGGED at the current cursor so
 *     the selection edge tracks to the newly-scrolled content.
 */
private fun installDragScroller(termPanel: com.jediterm.terminal.ui.TerminalPanel) {
    var dragging = false
    var dragShift = false
    var pollTimer: javax.swing.Timer? = null

    fun dispatchWheel(x: Int, y: Int, rotation: Int, shift: Boolean) {
        val mods = if (shift) java.awt.event.InputEvent.SHIFT_DOWN_MASK else 0
        termPanel.dispatchEvent(
            java.awt.event.MouseWheelEvent(
                termPanel, java.awt.event.MouseEvent.MOUSE_WHEEL,
                System.currentTimeMillis(), mods,
                x, y, 0, false,
                java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL,
                kotlin.math.abs(rotation).coerceAtLeast(1), rotation
            )
        )
    }

    fun dispatchDrag(x: Int, y: Int, shift: Boolean) {
        val mods = (if (shift) java.awt.event.InputEvent.SHIFT_DOWN_MASK else 0) or
            java.awt.event.InputEvent.BUTTON1_DOWN_MASK
        termPanel.dispatchEvent(
            java.awt.event.MouseEvent(
                termPanel, java.awt.event.MouseEvent.MOUSE_DRAGGED,
                System.currentTimeMillis(), mods,
                x, y, 0, false,
                java.awt.event.MouseEvent.BUTTON1
            )
        )
    }

    termPanel.addMouseListener(object : java.awt.event.MouseAdapter() {
        override fun mousePressed(e: java.awt.event.MouseEvent) {
            if (e.button != java.awt.event.MouseEvent.BUTTON1) return
            dragging = true
            dragShift = e.isShiftDown
            pollTimer?.stop()
            pollTimer = javax.swing.Timer(30) {
                if (!dragging || !termPanel.isShowing) return@Timer
                val ptr = java.awt.MouseInfo.getPointerInfo() ?: return@Timer
                val panelLoc = try { termPanel.locationOnScreen } catch (_: Throwable) { return@Timer }
                val pw = termPanel.width
                val ph = termPanel.height
                if (pw <= 0 || ph <= 0) return@Timer
                val localY = ptr.location.y - panelLoc.y
                val localX = (ptr.location.x - panelLoc.x).coerceIn(0, pw - 1)
                val direction = when {
                    localY < 0 -> -1
                    localY >= ph -> 1
                    else -> 0
                }
                if (direction != 0) {
                    val dist = if (direction < 0) -localY else localY - ph + 1
                    val speed = (1 + dist / 25).coerceAtMost(5)
                    val edgeY = if (direction < 0) 0 else ph - 1
                    dispatchWheel(localX, edgeY, direction * speed, dragShift)
                    dispatchDrag(localX, edgeY, dragShift)
                }
            }.apply { isRepeats = true; start() }
        }

        override fun mouseReleased(e: java.awt.event.MouseEvent) {
            dragging = false
            pollTimer?.stop()
            pollTimer = null
        }
    })

    termPanel.addMouseWheelListener { e ->
        if (!dragging) return@addMouseWheelListener
        // Let JediTerm's existing wheel listener scroll first, then synthesize
        // a MOUSE_DRAGGED at the cursor so the selection extends to the new
        // content revealed by the scroll.
        javax.swing.SwingUtilities.invokeLater {
            if (!dragging || !termPanel.isShowing) return@invokeLater
            val ptr = java.awt.MouseInfo.getPointerInfo() ?: return@invokeLater
            val panelLoc = try { termPanel.locationOnScreen } catch (_: Throwable) { return@invokeLater }
            val pw = termPanel.width
            val ph = termPanel.height
            if (pw <= 0 || ph <= 0) return@invokeLater
            val x = (ptr.location.x - panelLoc.x).coerceIn(0, pw - 1)
            val y = (ptr.location.y - panelLoc.y).coerceIn(0, ph - 1)
            dispatchDrag(x, y, dragShift || e.isShiftDown)
        }
    }
}

/**
 * Snapshot the bottom [rowCount] rows of the JediTerm widget with per-cell
 * foreground color info for [com.clauderemote.session.ScreenStateClassifier].
 *
 * [com.jediterm.terminal.model.TerminalTextBuffer] has an internal lock, so
 * this can be called from any thread — we acquire the lock ourselves.
 */
private fun readJediTermSnapshot(widget: JediTermWidget?, rowCount: Int): ScreenStateSnapshot? {
    val w = widget ?: return null
    val buffer = try { w.terminalTextBuffer } catch (_: Throwable) { return null } ?: return null
    buffer.lock()
    try {
        val cols = buffer.width
        val rows = buffer.height
        if (cols <= 0 || rows <= 0) return null
        val startRow = (rows - rowCount).coerceAtLeast(0)
        val result = ArrayList<RowSnapshot>(rows - startRow)
        for (r in startRow until rows) {
            val line = buffer.getLine(r) ?: continue
            val text = CharArray(cols) { ' ' }
            val reds = BooleanArray(cols)
            var col = 0
            line.forEachEntry { entry ->
                val isRed = isReddishFgJedi(entry.style?.foreground)
                val s = entry.text?.toString() ?: ""
                val len = entry.length
                var i = 0
                while (i < len && col < cols) {
                    if (i < s.length) text[col] = s[i]
                    reds[col] = isRed
                    i++
                    col++
                }
            }
            result.add(RowSnapshot(String(text), reds))
        }
        return ScreenStateSnapshot(result, cols)
    } finally {
        buffer.unlock()
    }
}

/** De-wrap tmux hard-wrapped lines: join a line to the next when it fills the
 *  full terminal width (tmux wraps without setting JediTerm's isWrapped flag). */
private fun dewrapFullWidth(text: String, columns: Int): String {
    if (columns <= 0) return text
    val lines = text.split("\n")
    return buildString {
        for ((i, line) in lines.withIndex()) {
            append(line)
            if (i < lines.size - 1 && line.length < columns) append('\n')
        }
    }
}

/**
 * Whole visible screen text, de-wrapped: consecutive JediTerm lines are joined
 * without a '\n' at wrap points (a line whose [TerminalLine.isWrapped] is true is
 * one logical line with the next), so a hard-wrapped login URL is recovered
 * intact. Used only for login-URL extraction.
 */
private fun readJediTermFullText(widget: JediTermWidget?): String? {
    val w = widget ?: return null
    val buffer = try { w.terminalTextBuffer } catch (_: Throwable) { return null } ?: return null
    buffer.lock()
    try {
        val rows = buffer.height
        if (rows <= 0) return null
        val cols = buffer.width
        val sb = StringBuilder()
        for (r in 0 until rows) {
            val line = buffer.getLine(r) ?: continue
            val text = line.text
            sb.append(text)
            // A wrapped line continues into the next physical row — no break.
            // tmux hard-wraps without setting isWrapped, so also treat a line that
            // fills the full width as a continuation.
            val wrapped = line.isWrapped || (cols > 0 && text.length >= cols)
            if (!wrapped) sb.append('\n')
        }
        return sb.toString()
    } finally {
        buffer.unlock()
    }
}

/**
 * Is the JediTerm foreground color "reddish"? Mirrors the Android variant in
 * [com.termux.terminal.SshTerminalSession.isReddishFg] — checks ANSI red
 * (indices 1 & 9), common 256-color reds, and 24-bit with dominant red.
 */
private fun isReddishFgJedi(fg: TerminalColor?): Boolean {
    if (fg == null) return false
    if (fg.isIndexed) {
        return when (fg.colorIndex) {
            1, 9, 88, 124, 160, 196, 197, 203, 204 -> true
            else -> false
        }
    }
    return try {
        val c = fg.toColor()
        val r = c.red
        val g = c.green
        val b = c.blue
        r >= 120 && r > g + 40 && r > b + 40
    } catch (_: Throwable) {
        false
    }
}

/**
 * Logs what a mouse press looks like at each layer, for the macOS full-screen
 * click offset (session rows hit one row ABOVE the cursor). Not reproducible
 * off a Mac, so it records instead of guessing: the OS pointer, the AWT event,
 * the window insets and the content pane origin (AWT side), next to the
 * position Compose received ([onComposePress]). Whichever pair disagrees names
 * the layer that adds the offset.
 *
 * Armed by any change of window bounds, NOT by a "window == screen" test: on a
 * notched MacBook a full-screen window sits below the camera housing and never
 * matches the screen rect, which is exactly how the first version of this
 * probe stayed silent. Capped per bounds change so it can't flood the log.
 */
private object FullscreenClickProbe {
    private const val MAX_PER_ENTRY = 8
    @Volatile private var window: java.awt.Window? = null
    @Volatile private var remaining = 0
    @Volatile private var lastBounds: java.awt.Rectangle? = null
    private var listener: java.awt.event.AWTEventListener? = null

    private fun describe(w: java.awt.Window): String {
        val content = (w as? javax.swing.JFrame)?.contentPane
        val contentOrigin = try { content?.locationOnScreen } catch (_: Exception) { null }
        val screenInsets = try { java.awt.Toolkit.getDefaultToolkit().getScreenInsets(w.graphicsConfiguration) } catch (_: Exception) { null }
        return "window=${w.bounds} screen=${w.graphicsConfiguration?.bounds} screenInsets=$screenInsets " +
            "insets=${w.insets} contentOnScreen=$contentOrigin contentSize=${content?.size} " +
            "extState=${(w as? java.awt.Frame)?.extendedState} " +
            "scale=${w.graphicsConfiguration?.defaultTransform?.scaleY}"
    }

    fun install(w: java.awt.Window) {
        window = w
        val l = java.awt.event.AWTEventListener { ev ->
            val me = ev as? java.awt.event.MouseEvent ?: return@AWTEventListener
            if (me.id != java.awt.event.MouseEvent.MOUSE_PRESSED) return@AWTEventListener
            val win = window ?: return@AWTEventListener
            val bounds = win.bounds
            if (bounds != lastBounds) {
                lastBounds = bounds
                remaining = MAX_PER_ENTRY
                FileLogger.log("FsProbe", "window geometry: ${describe(win)}")
            }
            if (remaining <= 0) return@AWTEventListener
            remaining--
            val pointer = try { java.awt.MouseInfo.getPointerInfo()?.location } catch (_: Exception) { null }
            val inWindow = javax.swing.SwingUtilities.convertPoint(me.component, me.point, win)
            val content = (win as? javax.swing.JFrame)?.contentPane
            val inContent = content?.let { javax.swing.SwingUtilities.convertPoint(me.component, me.point, it) }
            FileLogger.log(
                "FsProbe",
                "awt press src=${me.component?.javaClass?.simpleName} event=${me.point} " +
                    "onScreen=(${me.xOnScreen},${me.yOnScreen}) pointer=$pointer " +
                    "inWindow=$inWindow inContent=$inContent"
            )
            pendingCompose = true
        }
        listener = l
        try {
            java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(l, java.awt.AWTEvent.MOUSE_EVENT_MASK)
        } catch (e: Exception) {
            FileLogger.log("FsProbe", "unavailable: ${e.message}")
        }
    }

    fun uninstall() {
        listener?.let { java.awt.Toolkit.getDefaultToolkit().removeAWTEventListener(it) }
        listener = null
        window = null
    }

    /** Set by the AWT press just logged, so its Compose twin is logged too. */
    @Volatile private var pendingCompose = false

    /** Compose-side press, in px of the root; also logged in dp for comparison. */
    fun onComposePress(x: Float, y: Float, density: Float) {
        if (!pendingCompose) return
        pendingCompose = false
        FileLogger.log("FsProbe", "compose press px=(${x.toInt()},${y.toInt()}) dp=(${(x / density).toInt()},${(y / density).toInt()})")
    }
}

/**
 * Ctrl+Shift+J / Ctrl+Shift+D at the AWT level. [consume] returns the target on the press; [swallowed] says whether
 * the event just seen belongs to the chord — its press, auto-repeats, the KEY_TYPED that follows (Ctrl+J types a
 * line feed, Ctrl+D an EOT, which the terminal would otherwise receive) and its release.
 */
internal class QuickAccessChord {
    private var held: Int? = null
    var swallowed = false
        private set

    fun consume(e: java.awt.event.KeyEvent): com.clauderemote.session.QuickTarget? {
        swallowed = false
        val held = held
        when (e.id) {
            java.awt.event.KeyEvent.KEY_PRESSED -> {
                val target = quickAccessTarget(e.keyCode, e.isControlDown, e.isShiftDown, e.isAltDown, e.isMetaDown)
                if (target == null) {
                    // any other key ends the chord (Ctrl/Shift themselves repeat while held, so they do not)
                    if (e.keyCode != java.awt.event.KeyEvent.VK_CONTROL && e.keyCode != java.awt.event.KeyEvent.VK_SHIFT) {
                        this.held = null
                    }
                    return null
                }
                // an auto-repeat asks again; harmless (App runs one Jarvis lookup at a time, the Velín is idempotent),
                // and a release lost to a focus change can never leave the chord deaf
                swallowed = true
                this.held = e.keyCode
                return target
            }
            // only while Ctrl+Shift are still down: a release lost to a focus change never eats ordinary typing
            java.awt.event.KeyEvent.KEY_TYPED -> swallowed = held != null && e.isControlDown && e.isShiftDown
            java.awt.event.KeyEvent.KEY_RELEASED -> if (held != null && e.keyCode == held) {
                swallowed = true
                this.held = null
            }
        }
        return null
    }
}

/** Ctrl+Shift+J / Ctrl+Shift+D / Ctrl+Shift+P (no Alt/Meta) as a quick-access target; null for every other key. */
internal fun quickAccessTarget(keyCode: Int, ctrl: Boolean, shift: Boolean, alt: Boolean, meta: Boolean): com.clauderemote.session.QuickTarget? {
    if (!ctrl || !shift || alt || meta) return null
    return when (keyCode) {
        java.awt.event.KeyEvent.VK_J -> com.clauderemote.session.QuickTarget.JARVIS
        java.awt.event.KeyEvent.VK_D -> com.clauderemote.session.QuickTarget.VELIN
        // "Promluvit": Jarvis' tab and the conversation mode (F5a); not U, the IBus/GTK Unicode entry on Linux
        java.awt.event.KeyEvent.VK_P -> com.clauderemote.session.QuickTarget.JARVIS_TALK
        else -> null
    }
}
