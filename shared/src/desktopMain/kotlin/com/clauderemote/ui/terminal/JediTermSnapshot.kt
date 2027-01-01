package com.clauderemote.ui.terminal

import com.clauderemote.session.RowSnapshot
import com.clauderemote.session.ScreenStateSnapshot
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.util.CharUtils

/**
 * Snapshot the whole screen of the JediTerm widget with per-cell
 * foreground color info for [com.clauderemote.session.ScreenStateClassifier].
 *
 * [com.jediterm.terminal.model.TerminalTextBuffer] has an internal lock, so
 * this can be called from any thread — we acquire the lock ourselves.
 */
fun readJediTermSnapshot(widget: JediTermWidget?): ScreenStateSnapshot? {
    val w = widget ?: return null
    val buffer = try { w.terminalTextBuffer } catch (_: Throwable) { return null } ?: return null
    buffer.lock()
    try {
        val cols = buffer.width
        val rows = buffer.height
        if (cols <= 0 || rows <= 0) return null
        val result = ArrayList<RowSnapshot>(rows)
        for (r in 0 until rows) {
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
                    if (i < s.length && s[i] != CharUtils.NUL_CHAR) text[col] = s[i] // an erased cell nothing was written into since
                    reds[col] = isRed
                    i++
                    col++
                }
            }
            result.add(RowSnapshot(String(text), reds))
        }
        return ScreenStateSnapshot(result, cols, w.terminal.cursorY - 1) // JediTerm counts from 1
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
