package com.termux.terminal

import com.clauderemote.session.RowSnapshot
import com.clauderemote.session.ScreenStateSnapshot
import java.text.Normalizer

/**
 * A [TerminalSession] that is *not* backed by a local subprocess. Instead, SSH bytes
 * received from the network are fed in via [receiveSshBytes], and user keystrokes
 * produced by the view are forwarded back out via [onUserInput] so the containing
 * application can write them to the SSH channel.
 *
 * Placed in `com.termux.terminal` to access the package-private
 * [mProcessToTerminalIOQueue] and [mMainThreadHandler] used for the main-thread
 * repaint handoff — the same machinery the upstream implementation uses for its
 * PTY reader thread, just driven from our SSH reader instead.
 *
 * Must be constructed on the Android main thread (the superclass instantiates an
 * [android.os.Handler] with no explicit Looper).
 */
class SshTerminalSession(
    private val transcriptRowsCount: Int,
    client: TerminalSessionClient,
    private val onUserInput: (ByteArray) -> Unit,
    private val onResize: (cols: Int, rows: Int) -> Unit,
    /**
     * Kolo 6: the emulator's OWN answers to the program (DA, CPR, XTVERSION … — tmux asks at every attach), written while
     * it processes the bytes it receives. They are no user input (see `ClaudeControlService.sendTerminalReply`), and belong to the
     * tab the bytes came from, which may have left the display while they waited for the main thread.
     */
    private val onEmulatorReply: (from: String, ByteArray) -> Unit,
) : TerminalSession(
    /* shellPath    = */ "/system/bin/sh",
    /* cwd          = */ "/",
    /* args         = */ emptyArray(),
    /* env          = */ emptyArray(),
    /* transcriptRows = */ transcriptRowsCount,
    /* client       = */ client,
) {
    init {
        // isRunning() returns `mShellPid != -1`. Set a positive sentinel so the
        // session looks "alive" to TerminalView — we never actually fork a subprocess.
        mShellPid = Int.MAX_VALUE
    }

    /** Kolo 6: true while the emulator processes received bytes (main thread): what it writes then is its own answer. */
    private var appending = false

    /** The tab these bytes came from; null = stored output shown again: nobody waits for the answers to it ([replay]). */
    private var from: String? = null

    /**
     * Kolo 6: the emulator's output channel. A write while it processes received bytes is its answer to the program;
     * any other (a paste, a mouse report — the user's, through the emulator) is user input. Everything else forwards to
     * the session.
     */
    private val emulatorOutput = object : TerminalOutput() {
        override fun write(data: ByteArray?, offset: Int, count: Int) {
            if (data == null || count <= 0) return
            val snapshot = data.copyOfRange(offset, offset + count)
            if (!appending) onUserInput(snapshot) else from?.let { onEmulatorReply(it, snapshot) }
        }
        override fun titleChanged(oldTitle: String?, newTitle: String?) = this@SshTerminalSession.titleChanged(oldTitle, newTitle)
        override fun onCopyTextToClipboard(text: String?) = this@SshTerminalSession.onCopyTextToClipboard(text)
        override fun onPasteTextFromClipboard() = this@SshTerminalSession.onPasteTextFromClipboard()
        override fun onBell() = this@SshTerminalSession.onBell()
        override fun onColorsChanged() = this@SshTerminalSession.onColorsChanged()
    }

    private fun appendToEmulator(from: String?, data: ByteArray) {
        this.from = from
        appending = true
        try { mEmulator.append(data, data.size) } finally { appending = false }
    }

    /** Create the emulator without forking a subprocess (no JNI). */
    override fun initializeEmulator(columns: Int, rows: Int) {
        mEmulator = TerminalEmulator(emulatorOutput, columns, rows, transcriptRowsCount, mClient)
    }

    /**
     * Resize the emulator directly and notify the caller so it can forward
     * SIGWINCH over SSH. We never call the upstream [JNI.setPtyWindowSize].
     */
    override fun updateSize(columns: Int, rows: Int) {
        if (mEmulator == null) {
            initializeEmulator(columns, rows)
        } else {
            mEmulator.resize(columns, rows)
        }
        onResize(columns, rows)
    }

    /**
     * Called by [TerminalView] for every keystroke / IME commit / paste.
     * Also called transitively by `writeCodePoint` and the String-form `write`.
     */
    override fun write(data: ByteArray?, offset: Int, count: Int) {
        if (data == null || count <= 0) return
        val snapshot = ByteArray(count).also { System.arraycopy(data, offset, it, 0, count) }
        onUserInput(snapshot)
    }

    /**
     * Upstream kills the shell subprocess via `Os.kill(mShellPid, SIGKILL)`. We have
     * no subprocess (mShellPid is a bogus sentinel) so override as no-op to avoid a
     * spurious kill syscall.
     */
    override fun finishIfRunning() {
        // no-op — there is no subprocess.
    }

    /**
     * Shows [data], output stored before, in the emulator at once, bypassing the handler queue. The queries in it are not answered:
     * tmux took its answer long ago, or gave up, and the program in the pane would get another one as keys.
     * Must be called on the main thread.
     */
    fun replay(data: ByteArray) {
        if (data.isEmpty() || mEmulator == null) return
        appendToEmulator(null, data)
        notifyScreenUpdate()
    }

    /**
     * Feed SSH bytes of the tab [from] into the emulator. Safe to call from any thread.
     * Posts to the main thread via Handler — the IO thread never blocks.
     */
    fun receiveSshBytes(from: String, data: ByteArray) {
        if (data.isEmpty()) return
        if (mEmulator == null) return
        mMainThreadHandler.post {
            if (mEmulator != null) {
                appendToEmulator(from, data)
                notifyScreenUpdate()
            }
        }
    }

    /** [receiveSshBytes] that says once whether the emulator has worked [data] in (true) or it was thrown away (false). */
    fun receive(from: String, data: ByteArray, processed: (Boolean) -> Unit) {
        val posted = mMainThreadHandler.post {
            var done = false
            try {
                if (mEmulator != null) {
                    if (data.isNotEmpty()) {
                        appendToEmulator(from, data)
                        notifyScreenUpdate()
                    }
                    done = true
                }
            } finally {
                processed(done)
            }
        }
        if (!posted) processed(false)
    }

    /**
     * Read the whole rendered screen as a snapshot with
     * per-cell foreground colors. MUST be called on the Android main thread —
     * the emulator is not thread-safe and all writes are funneled through
     * [mMainThreadHandler].
     *
     * Used by [com.clauderemote.session.ScreenStateClassifier] to distinguish
     * Claude's dark-red "working indicator" from idle chat content.
     */
    fun readScreenSnapshot(): ScreenStateSnapshot? {
        val emu = mEmulator ?: return null
        val buffer = emu.screen ?: return null
        val cols = emu.mColumns
        val rows = emu.mRows
        val result = ArrayList<RowSnapshot>(rows)
        for (r in 0 until rows) {
            val internal = buffer.externalToInternalRow(r)
            val termRow = buffer.mLines[internal]
            val text = CharArray(cols) { ' ' }
            val reds = BooleanArray(cols)
            if (termRow != null) {
                for (c in 0 until cols) {
                    val idx = termRow.findStartOfColumn(c)
                    if (idx < termRow.mText.size) text[c] = termRow.mText[idx]
                    // a letter with its marks behind it (NFD) is one sign, as JediTerm keeps it: `ClaudeInputBox.seen` tells it from the bare letter
                    val end = termRow.findStartOfColumn(c + 1)
                    if (end > idx + 1 && text[c].isLetter()) text[c] = Normalizer.normalize(String(termRow.mText, idx, end - idx), Normalizer.Form.NFC)[0]
                    val fg = TextStyle.decodeForeColor(termRow.getStyle(c))
                    reds[c] = isReddishFg(fg)
                }
            }
            // null row (unallocated) → keep the all-space / all-false defaults, preserve alignment
            result.add(RowSnapshot(String(text), reds))
        }
        return ScreenStateSnapshot(result, cols, emu.cursorRow)
    }

    /**
     * Whole visible screen, de-wrapped (wrapped rows joined, no '\n' at wrap
     * points). Used only for login-URL extraction. MUST be called on the Android
     * main thread — the emulator is not thread-safe.
     */
    fun readFullScreenText(): String? {
        val emu = mEmulator ?: return null
        return try {
            emu.screen.getSelectedText(0, 0, emu.mColumns, emu.mRows, true, true)
        } catch (_: Exception) { null }
    }

    /**
     * Is [fg] a "reddish" foreground? Covers:
     *  - ANSI palette indices 1 (red) and 9 (bright red)
     *  - Common 256-color red indices Claude Code may use
     *  - 24-bit truecolor with dominant red channel
     *
     * For 24-bit, `fg` is encoded as `0xff000000 | RGB` per [TextStyle.decodeForeColor].
     */
    private fun isReddishFg(fg: Int): Boolean {
        // Truecolor (high byte 0xff) → decode RGB
        if ((fg.toLong() and 0xff000000L) == 0xff000000L) {
            val r = (fg ushr 16) and 0xff
            val g = (fg ushr 8) and 0xff
            val b = fg and 0xff
            return r >= 120 && r > g + 40 && r > b + 40
        }
        // Indexed palette
        return when (fg) {
            1, 9 -> true                           // ANSI red + bright red
            88, 124, 160, 196, 197, 203, 204 -> true // common 256-color reds
            else -> false
        }
    }
}
