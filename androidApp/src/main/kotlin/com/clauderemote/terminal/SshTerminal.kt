package com.clauderemote.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.clauderemote.session.ScreenStateSnapshot
import com.clauderemote.util.FileLogger
import com.termux.terminal.SshTerminalSession
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient

/**
 * Handle exposed once the native [TerminalView] + [SshTerminalSession] are
 * instantiated, so the host Activity can feed SSH bytes and replay buffers.
 */
class SshTerminalHandle internal constructor(
    val view: TerminalView,
    val session: SshTerminalSession,
) {
    /** Whether the underlying [TerminalEmulator] has been initialized (first layout has happened). */
    val isReady: Boolean get() = session.emulator != null

    /**
     * Compose-observable scroll state. [scrolledUp] is true when the viewport is
     * not at the live bottom; [pendingOutput] is true when new output arrived
     * while scrolled up. The "Jump to latest" pill shows when both are true.
     */
    val scrolledUp: MutableState<Boolean> = mutableStateOf(false)
    val pendingOutput: MutableState<Boolean> = mutableStateOf(false)

    fun isAtBottom(): Boolean = view.isAtBottom()

    fun scrollToBottom() = view.scrollToBottom()

    /**
     * Recompute scroll state after a scroll/output event. Called from
     * [TerminalView.mOnScrollStateChanged]. When scrolled up and new content
     * arrived, latch [pendingOutput]; clear it once back at the bottom.
     */
    internal fun onScrollStateChanged() {
        val atBottom = view.isAtBottom()
        scrolledUp.value = !atBottom
        // pendingOutput is only true when genuinely new output arrived while
        // scrolled up — not on a plain manual scroll in a quiet session.
        pendingOutput.value = !atBottom && view.hasNewOutputWhileScrolled()
    }

    /** Live output of the tab [from]. */
    fun feedSshBytes(from: String, bytes: ByteArray) = session.receiveSshBytes(from, bytes)

    /** Like [feedSshBytes]; [processed] is called once, false when the bytes were thrown away. */
    fun feed(from: String, bytes: ByteArray, processed: (Boolean) -> Unit) = session.receive(from, bytes, processed)

    /** Current emulator dimensions, or null if not yet initialized. */
    fun currentSize(): Pair<Int, Int>? = session.emulator?.let { it.mColumns to it.mRows }

    /**
     * Clear the emulator and replay a buffer (used on tab switch).
     *
     * `TerminalEmulator.reset()` only resets parser state (cursor, flags,
     * margins, colors) — the screen buffer content is untouched. Without
     * an explicit erase, the 2 KB tail we replay only overwrites the rows
     * it mentions and the rest of the screen still shows the previous
     * session's content. Prepend CSI 2J (erase screen), CSI 3J (erase
     * scrollback), CSI H (home cursor) so the tail paints on a blank slate.
     */
    fun replay(bufferedOutput: ByteArray) {
        if (!isReady) return
        session.emulator?.reset()
        val combined = if (bufferedOutput.isEmpty()) CLEAR_PRELUDE
            else ByteArray(CLEAR_PRELUDE.size + bufferedOutput.size).also {
                System.arraycopy(CLEAR_PRELUDE, 0, it, 0, CLEAR_PRELUDE.size)
                System.arraycopy(bufferedOutput, 0, it, CLEAR_PRELUDE.size, bufferedOutput.size)
            }
        session.replay(combined)
        // Reset to live bottom deterministically on tab switch, clearing any
        // held scroll position and pending-output latch from the previous view.
        view.scrollToBottom()
    }

    fun applyFontSize(dp: Int) {
        val px = (dp.coerceIn(6, 48) * view.resources.displayMetrics.density).toInt()
        view.setTextSize(px)
    }

    fun applyColorScheme(scheme: String) {
        applyColorSchemeTo(session, scheme)
        view.invalidate()
    }

    /**
     * Snapshot the bottom rows of the rendered screen for Claude-state
     * classification. MUST be called on the Android main thread — the
     * emulator is not thread-safe. Callers in coroutines should use
     * `withContext(Dispatchers.Main) { handle.readScreenStateSnapshot() }`.
     */
    fun readScreenStateSnapshot(rowCount: Int = 16): ScreenStateSnapshot? =
        session.readBottomRowsSnapshot(rowCount)

    /** Full de-wrapped visible screen text. Main-thread only (see above). */
    fun readFullScreenText(): String? = session.readFullScreenText()

    private companion object {
        // ESC [ 2 J — erase visible screen; ESC [ 3 J — erase scrollback;
        // ESC [ H — cursor home. Used as a prelude to buffer replay.
        private val CLEAR_PRELUDE: ByteArray = "\u001B[2J\u001B[3J\u001B[H".toByteArray(Charsets.US_ASCII)
    }
}

@Composable
fun SshTerminal(
    fontSizeDp: Int,
    colorScheme: String,
    scrollbackRows: Int,
    onUserInput: (ByteArray) -> Unit,
    onResize: (cols: Int, rows: Int) -> Unit,
    onSingleTap: () -> Unit,
    /** Kolo 6: the emulator's own answers (DA, CPR …) and the tab whose output asked, apart from the user's keys; see SshTerminalSession. */
    onEmulatorReply: (from: String, ByteArray) -> Unit,
    /** See ClauDeTerminalViewClient.onAppShortcutKey. */
    onAppShortcutKey: ((KeyEvent) -> Boolean)? = null,
    onReady: (SshTerminalHandle) -> Unit,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val sessionClient = ClauDeTerminalSessionClient(ctx.applicationContext)
            val session = SshTerminalSession(
                transcriptRowsCount = scrollbackRows.coerceIn(100, 50_000),
                client = sessionClient,
                onUserInput = onUserInput,
                onResize = onResize,
                onEmulatorReply = onEmulatorReply,
            )
            val view = TerminalView(ctx, null).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(0xFF1E1E1E.toInt())
                isFocusable = true
                isFocusableInTouchMode = true
            }
            sessionClient.terminalView = view
            val viewClient = ClauDeTerminalViewClient(onSingleTap, onAppShortcutKey)
            view.setTerminalViewClient(viewClient)
            val density = ctx.resources.displayMetrics.density
            view.setTextSize((fontSizeDp.coerceIn(6, 48) * density).toInt())

            // attachSession reads getWidth/getHeight and is a no-op if the view
            // isn't yet laid out. Handle both the immediate-post case and later
            // layout changes (keyboard open/close, orientation). onReady is
            // deferred until the emulator actually exists so callers can't feed
            // bytes into a null emulator.
            val handle = SshTerminalHandle(view, session)
            view.mOnScrollStateChanged = Runnable { handle.onScrollStateChanged() }
            var readyFired = false
            var lastW = 0
            var lastH = 0
            fun tryAttach() {
                val w = view.width; val h = view.height
                if (w > 0 && h > 0) {
                    val sizeChanged = w != lastW || h != lastH
                    if (!handle.isReady) {
                        view.attachSession(session)
                        applyColorSchemeTo(session, colorScheme)
                        FileLogger.log("SshTerminal", "attached: ${w}x${h}px")
                        lastW = w; lastH = h
                        view.onScreenUpdated()
                        FileLogger.log("TermGeom", "attach view=${w}x${h}px -> grid=${session.emulator?.mColumns}x${session.emulator?.mRows}")
                    } else if (sizeChanged) {
                        val prevW = lastW; val prevH = lastH
                        lastW = w; lastH = h
                        view.updateSize()
                        view.onScreenUpdated()
                        FileLogger.log("TermGeom", "refit view=${w}x${h}px (was ${prevW}x${prevH}) -> grid=${session.emulator?.mColumns}x${session.emulator?.mRows}")
                    }
                    if (!readyFired && handle.isReady) {
                        readyFired = true
                        onReady(handle)
                        // Belt-and-suspenders re-fit: Compose sometimes settles the
                        // final layout after our first attach (insets, keyboard
                        // animation, split-screen). Without a re-poke the emulator
                        // stays on cols/rows measured from the initial pass and
                        // tmux renders at the wrong size until the next real
                        // resize. Re-run tryAttach after a beat to catch that.
                        FileLogger.log("TermGeom", "scheduled refit poke (300ms/800ms)")
                        view.postDelayed({ tryAttach() }, 300)
                        view.postDelayed({ tryAttach() }, 800)
                    }
                }
            }
            view.post { tryAttach() }
            view.viewTreeObserver.addOnGlobalLayoutListener { tryAttach() }

            view
        },
        update = { view ->
            val density = view.resources.displayMetrics.density
            view.setTextSize((fontSizeDp.coerceIn(6, 48) * density).toInt())
            (view.mTermSession as? SshTerminalSession)?.let { applyColorSchemeTo(it, colorScheme) }
            view.onScreenUpdated()
        }
    )
}

private fun applyColorSchemeTo(session: SshTerminalSession, scheme: String) {
    val emu: TerminalEmulator = session.emulator ?: return
    val colors = emu.mColors.mCurrentColors
    val (bg, fg, cursor) = schemeColors(scheme)
    colors[TextStyle.COLOR_INDEX_BACKGROUND] = bg
    colors[TextStyle.COLOR_INDEX_FOREGROUND] = fg
    colors[TextStyle.COLOR_INDEX_CURSOR] = cursor
}

/** Background, foreground, cursor. */
internal fun schemeColors(scheme: String): Triple<Int, Int, Int> = when (scheme) {
    "solarized-dark" -> Triple(0xFF002B36.toInt(), 0xFF839496.toInt(), 0xFF93A1A1.toInt())
    "dracula"        -> Triple(0xFF282A36.toInt(), 0xFFF8F8F2.toInt(), 0xFFBD93F9.toInt())
    "monokai"        -> Triple(0xFF272822.toInt(), 0xFFF8F8F2.toInt(), 0xFFA6E22E.toInt())
    "linux"          -> Triple(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF00FF00.toInt())
    else             -> Triple(0xFF1E1E1E.toInt(), 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
}

/**
 * Minimal [TerminalViewClient] — delegates gestures to TerminalView's built-in
 * behavior, forwards single-tap up to the host (used to show IME).
 *
 * Pinch-zoom (onScale) is a no-op for the MVP; font size is controlled by the
 * setting. Re-add later via host-side state if needed.
 */
private class ClauDeTerminalViewClient(
    private val onSingleTap: () -> Unit,
    /**
     * Offered every hardware key BEFORE the terminal handles it; returning true
     * consumes it. This is where app shortcuts are caught on Android: with the
     * terminal view focused, Compose's preview handlers are not guaranteed to
     * see the key at all. Anything not claimed (incl. plain Ctrl+W/K/N, which
     * the terminal needs) falls through untouched.
     */
    private val onAppShortcutKey: ((KeyEvent) -> Boolean)? = null,
) : TerminalViewClient {

    override fun onScale(scale: Float): Float = 1.0f

    override fun onSingleTapUp(e: MotionEvent) {
        onSingleTap()
    }

    override fun shouldBackButtonBeMappedToEscape(): Boolean = false
    override fun shouldEnforceCharBasedInput(): Boolean = true
    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
    override fun isTerminalViewSelected(): Boolean = true
    override fun copyModeChanged(copyMode: Boolean) {}

    override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean =
        onAppShortcutKey?.invoke(e) ?: false
    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
    override fun onLongPress(event: MotionEvent): Boolean = false

    override fun readControlKey(): Boolean = false
    override fun readAltKey(): Boolean = false
    override fun readShiftKey(): Boolean = false
    override fun readFnKey(): Boolean = false

    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean = false
    override fun onEmulatorSet() {}

    override fun logError(tag: String, message: String) = FileLogger.error(tag, message)
    override fun logWarn(tag: String, message: String) = FileLogger.log(tag, message)
    override fun logInfo(tag: String, message: String) = FileLogger.log(tag, message)
    override fun logDebug(tag: String, message: String) {}
    override fun logVerbose(tag: String, message: String) {}
    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) =
        FileLogger.error(tag, message, e)
    override fun logStackTrace(tag: String, e: Exception) = FileLogger.error(tag, e.message ?: "", e)
}

private class ClauDeTerminalSessionClient(private val ctx: Context) : TerminalSessionClient {
    var terminalView: TerminalView? = null

    override fun onTextChanged(changedSession: TerminalSession) {
        terminalView?.onScreenUpdated()
    }

    override fun onTitleChanged(changedSession: TerminalSession) {}
    override fun onSessionFinished(finishedSession: TerminalSession) {}

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val paste = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: return
        session.emulator?.paste(paste)
    }

    override fun onBell(session: TerminalSession) {}
    override fun onColorsChanged(session: TerminalSession) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}

    override fun getTerminalCursorStyle(): Int? = null

    override fun logError(tag: String, message: String) = FileLogger.error(tag, message)
    override fun logWarn(tag: String, message: String) = FileLogger.log(tag, message)
    override fun logInfo(tag: String, message: String) = FileLogger.log(tag, message)
    override fun logDebug(tag: String, message: String) {}
    override fun logVerbose(tag: String, message: String) {}
    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) =
        FileLogger.error(tag, message, e)
    override fun logStackTrace(tag: String, e: Exception) = FileLogger.error(tag, e.message ?: "", e)
}
