package com.clauderemote.ui.terminal

import com.clauderemote.session.SessionOrchestrator
import com.clauderemote.session.TabManager
import com.clauderemote.session.service.term.EmulatorQueue
import com.clauderemote.util.FileLogger
import com.jediterm.core.typeahead.TerminalTypeAheadManager
import com.jediterm.terminal.TerminalExecutorServiceManager
import com.jediterm.terminal.TerminalStarter
import com.jediterm.terminal.TtyBasedArrayDataStream
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.model.JediTerminal
import java.nio.charset.StandardCharsets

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
    private val queue = EmulatorQueue()
    @Volatile private var connected = true
    // Last known terminal size — reapplied after SSH reconnect (fixes wrong size from previous device)
    @Volatile var lastTermSize: com.jediterm.core.util.TermSize? = null
        private set

    // Holds an OSC 52 sequence that was split across chunk boundaries.
    private val oscCarry = StringBuilder()

    /** Called by SessionOrchestrator.onTerminalOutput — receives already-decoded SSH string chunks of the tab [from] */
    fun feedOutput(from: String, data: String) {
        if (data.isEmpty()) return
        val filtered = interceptOsc52(data)
        queue.offer(filtered, from)
    }

    /** Clears the emulator and shows the [stored] output of a tab again; the queries in it get no answer ([writeReply]). */
    fun replay(stored: String) = queue.offer(interceptOsc52(CLEAR + stored), stored = true)

    /** [feedOutput] that says once whether JediTerm has worked [data] in; false when it was thrown away. */
    fun feedOutput(from: String, data: String, processed: (Boolean) -> Unit) = queue.offer(interceptOsc52(data), from, processed = processed)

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

    /** Kolo 6: JediTerm's own answers to the program (`sendBytes(…, userInput = false)`): no user input. On its reader thread, so they belong to the tab it reads. */
    fun writeReply(bytes: ByteArray) {
        if (queue.replaying) return // tmux took its answer long ago, or gave up: the program in the pane would get it as keys
        queue.from?.let { sessionOrchestrator.emulatorReplied(it, bytes) }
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

    private companion object {
        /** Home, erase the screen, erase the scrollback: `clearBuffer()` of the panel leaves the visible cells. */
        const val CLEAR = "\u001b[H\u001b[2J\u001b[3J"
    }
}

/**
 * Kolo 6: JediTerm hands the emulator's own answers (DA, CPR …) to `sendBytes(…, userInput = false)` and the keys to
 * `userInput = true`; both used to reach the connector's `write` alike. The answers now go to
 * [SshTtyConnector.writeReply]. Built like JediTermWidget's own `createTerminalStarter` (jediterm 3.64).
 */
class SshTerminalStarter(
    terminal: JediTerminal,
    private val connector: TtyConnector,
    typeAhead: TerminalTypeAheadManager,
    executors: TerminalExecutorServiceManager,
    private val stream: LastRead = LastRead(connector) { typeAhead.onTerminalStateChanged() },
) : TerminalStarter(terminal, connector, stream, typeAhead, executors) {
    /** What JediTerm has read last, up to and with the question it is just answering. */
    class LastRead(connector: TtyConnector, onRead: Runnable) : TtyBasedArrayDataStream(connector, onRead) {
        private val last = StringBuilder()
        override fun getChar(): Char = super.getChar().also { if (it == '\u001b') last.setLength(0); if (last.length < 8) last.append(it) }
        fun asksSecondary() = SECONDARY.matches(last)
    }

    override fun sendBytes(bytes: ByteArray, userInput: Boolean) {
        // JediTerm answers `ESC[>c` like `ESC[c`; tmux takes the second primary answer for keys and gives it to the pane
        if (!userInput && connector is SshTtyConnector) connector.writeReply(if (stream.asksSecondary() && bytes.decodeToString() == PRIMARY) XTERM.toByteArray() else bytes)
        else super.sendBytes(bytes, userInput)
    }

    override fun sendString(string: String, userInput: Boolean) {
        if (!userInput && connector is SshTtyConnector) connector.writeReply(string.toByteArray(StandardCharsets.UTF_8))
        else super.sendString(string, userInput)
    }

    private companion object {
        val SECONDARY = Regex("\u001b\\[>0?c")
        const val PRIMARY = "\u001b[?6c"
        const val XTERM = "\u001b[>0;276;0c"
    }
}
