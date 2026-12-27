package com.clauderemote.session

/**
 * Whether printable text typed now lands in Claude's input box and nowhere else, read from the bottom rows of the screen by the rules
 * of `crd/internal/input/screen.go` (its recorded screens are the test). In the box it confirms and sends nothing without an Enter; in a
 * dialog a digit alone answers. The cursor must be in the box: one in some printed text is none, and what reads the keys there may take a
 * single one for a yes. A screen it does not know is a no.
 */
internal object ClaudeInputBox {
    /** With a taller one the line about a dialog put aside may not fit in the rows that are read. */
    private const val MAX_BOX_ROWS = 3

    /** Rows of notices Claude draws between that line and the box. */
    private const val NOTICE_ROWS = 3
    private const val ASIDE_ROWS = 7 + NOTICE_ROWS
    private const val ASIDE_TAIL = "·ctrl+stostash"
    private val ASIDE = listOf("Sendorclearyourmessagetoanswer", "Youcananswerinamoment")

    private val CLIPPED = Regex("^─+ ↑ [0-9]+ more ─")
    private val OPTION = Regex("^\\s+(❯ *)?[0-9]+\\. |^❯ *[0-9]+\\. ")
    private val MORE = Regex("^ [↑↓] [0-9]+ m")
    private val HINT = Regex("(?i)enterto(confirm|select|submit|save|continue)|escto(cancel|decline|close|exit|goback)|tonavigate")

    fun takesText(screen: ScreenStateSnapshot): Boolean {
        val rows = screen.rows.map { it.text }
        val first = rows.indexOfLast { it.startsWith("❯\u00a0") }
        if (first < 1 || !rule(rows[first - 1]) || CLIPPED.containsMatchIn(rows[first - 1])) return false
        val end = (first + 1 until rows.size).firstOrNull { rule(rows[it]) } ?: return false
        if (end - first > MAX_BOX_ROWS || screen.cursorRow !in first until end) return false
        val below = rows.drop(end + 1)
        if (HINT.containsMatchIn(squeeze(below.joinToString(""))) || below.any { panel(it) || it.startsWith("▔▔▔") }) return false
        val over = rows.take(first - 1)
        val top = over.indexOfLast(::rule)
        val above = over.drop(top + 1).filter { it.isNotBlank() }
        if (top >= 0 && above.any(::panel)) return false
        return !aside(above.takeLast(ASIDE_ROWS))
    }

    private fun rule(row: String) = row.startsWith("─")
    private fun panel(row: String) = OPTION.containsMatchIn(row) || MORE.containsMatchIn(row) || row.startsWith("╌╌╌")
    private fun squeeze(s: String) = s.filterNot { it.isWhitespace() }

    /** The [rows] right above the box hold the whole line of a dialog put aside; a narrow pane wraps it or cuts it with "…". */
    private fun aside(rows: List<String>): Boolean = rows.indices.any { from ->
        var line = ""
        (from until rows.size).any { i ->
            line += squeeze(rows[i])
            val start = line.removeSuffix("…")
            rows.size - 1 - i <= NOTICE_ROWS && ASIDE.any {
                line == it || line.startsWith("$it·") || (start != line && start.isNotEmpty() && (it + ASIDE_TAIL).startsWith(start))
            }
        }
    }
}
