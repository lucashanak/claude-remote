package com.clauderemote.session

import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpTermPty
import java.security.MessageDigest

/**
 * Whether printable text typed now lands in Claude's input box and nowhere else, read from the rows of the screen by the rules
 * of `crd/internal/input/screen.go` (its recorded screens are the test). In the box it confirms and sends nothing without an Enter; in a
 * dialog a digit alone answers. The cursor must be in the box: one in some printed text is none, and what reads the keys there may take a
 * single one for a yes. A screen it does not know is a no.
 */
internal object ClaudeInputBox {
    /** A taller one is no box text may wait for. */
    private const val MAX_BOX_ROWS = 3

    /** Rows of notices Claude draws between that line and the box. */
    private const val NOTICE_ROWS = 3
    private const val ASIDE_ROWS = 11 + NOTICE_ROWS
    private const val ASIDE_TAIL = "·ctrl+stostash"
    private val ASIDE = listOf("Sendorclearyourmessagetoanswer", "Youcananswerinamoment", "Claudehasaquestionforyou.Itshowsonceyousendorclearwhatyou'retyping.") // the last: a plan

    private val CLIPPED = Regex("^─+ ↑ [0-9]+ more ─")
    private val OPTION = Regex("^\\s+(❯ *)?[0-9]+\\. |^❯ *[0-9]+\\. ")
    private val FOCUS = Regex("^ +❯ *[0-9]+\\. ") // `termDialog` in crd/internal/tmuxgate/term.go; in the first column it is a message in the history
    private val FIRST = Regex("^ +(❯ *)?1\\. ")
    private val WORDS = Regex("[A-Za-z0-9]+")
    private val MORE = Regex("^ [↑↓] [0-9]+ m")
    private val HINT = Regex("(?i)enterto(confirm|select|submit|save|continue)|escto(cancel|decline|close|exit|goback)|tonavigate")

    fun takesText(screen: ScreenStateSnapshot): Boolean {
        val rows = screen.rows.map { it.text }
        val first = rows.indexOfLast { it.startsWith("❯\u00a0") }
        if (first < 1 || CLIPPED.containsMatchIn(rows[first - 1])) return false
        val end = (first + 1 until rows.size).firstOrNull { rule(rows[it]) } ?: return false
        if (!rule(rows[first - 1]) && !covered(rows[first - 1], rows[end])) return false
        if (end - first > MAX_BOX_ROWS || screen.cursorRow !in first until end) return false
        val below = rows.drop(end + 1)
        if (HINT.containsMatchIn(squeeze(below.joinToString(""))) || below.any { panel(it) || it.startsWith("▔▔▔") }) return false
        val over = rows.take(first - 1)
        val top = over.indexOfLast(::rule)
        val above = over.drop(top + 1).filter { it.isNotBlank() }
        if (top >= 0 && above.any(::panel)) return false
        return !aside(above.takeLast(ASIDE_ROWS))
    }

    /**
     * The box with the cursor in it, whatever is around it: of any height, clipped, in `!` mode, below a dialog put aside. Wider than
     * [takesText]: the daemon looks again right before it writes, by the same sign (`termBox` in `crd/internal/tmuxgate/term.go`).
     */
    fun shown(screen: ScreenStateSnapshot): Boolean {
        val rows = screen.rows.map { it.text }
        val cursor = screen.cursorRow
        for (i in minOf(cursor, rows.size - 1) downTo 0) {
            if (rule(rows[i])) return i < cursor && CLIPPED.containsMatchIn(rows[i])
            if (!rows[i].startsWith("❯\u00a0") && !rows[i].startsWith("!\u00a0")) continue
            val over = rows.getOrNull(i - 1) ?: return false
            return rule(over) || rows.drop(cursor + 1).firstOrNull(::rule)?.let { covered(over, it) } == true
        }
        return false
    }

    /**
     * What the screen shows, for the daemon to look for right before it writes. A dialog is told by all of its rows between the top edge and
     * the first option ([sum]): the question and what it is about. Null = there is no screen to tell anything of.
     */
    fun seen(screen: ScreenStateSnapshot): CrpSee? {
        if (shown(screen)) return CrpSee.BOX
        val rows = screen.rows.map { it.text }
        val focus = rows.indexOfLast { FOCUS.containsMatchIn(it) }
        if (focus < 0) return CrpSee.NONE.takeUnless { rows.isEmpty() }
        val first = rows.subList(0, focus + 1).indexOfLast { FIRST.containsMatchIn(it) }
        val edge = rows.subList(0, maxOf(first, 0)).indexOfLast { rule(it) || it.startsWith("▔▔▔") }
        val about = if (edge < 0) emptyList() else rows.subList(edge + 1, first)
        return CrpSee.dialog(saw(rows, focus, first, about), sum(about))
    }

    /**
     * The second bar: rows the daemon also asks tmux for, the options without the chosen one (it may hold what is being typed) and the lowest
     * of [about], as their words. Never empty, the chosen option at least has its number.
     */
    private fun saw(rows: List<String>, focus: Int, first: Int, about: List<String>): String {
        fun words(row: String) = WORDS.findAll(row).joinToString(" ") { it.value }
        val options = rows.indices.filter { it >= first && it != focus && OPTION.containsMatchIn(rows[it]) }.map { words(rows[it]) }
        val all = (options.asReversed() + about.map(::words).asReversed()).filter { it.isNotEmpty() }.distinct()
        var size = -1
        val fit = all.take(CrpTermPty.MAX_SAW_ROWS).takeWhile { size += it.length + 1; size <= CrpTermPty.MAX_SAW }
        return fit.ifEmpty { listOf(words(rows[focus]).substringBefore(' ')) }.asReversed().joinToString("\n")
    }

    /** `DialogSum` in crd/internal/tmuxgate/dialog.go; the screens both must agree on are in vector 70. Null = nothing to tell a dialog by. */
    private fun sum(about: List<String>): String? {
        val rows = about.map(::signs).filter { it.isNotEmpty() }
        if (rows.isEmpty()) return null
        return MessageDigest.getInstance("SHA-256").digest(rows.joinToString("\n").toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /**
     * What a terminal cannot draw otherwise than tmux holds it: the signs of ASCII, the letters and digits of the basic plane. Of a wide sign
     * an emulator shows a second half or none, so white space counts only between two ASCII signs.
     */
    private fun signs(row: String): String {
        val out = StringBuilder()
        var space = false
        var before = false
        for (c in row) {
            if (c.category in MARKS) continue
            if (c <= ' ' || c == '\u007f' || c.isWhitespace()) { space = true; continue }
            val ascii = c < '\u007f'
            if (space && before && ascii) out.append(' ')
            space = false
            before = ascii
            if (ascii || c.isLetterOrDigit()) out.append(c)
        }
        return out.toString()
    }

    private val MARKS = setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK)

    /**
     * [over], right above the sign of the box, is its upper rule with the session's name over the whole of it: ` a long na… ─` (Claude
     * 2.1.357). The rule of `InputBoxAwk` without the colours, which a screen of the emulator does not tell; so it counts only with
     * the cursor in the box.
     */
    private fun covered(over: String, below: String): Boolean {
        val name = over.trimEnd()
        val rule = below.trimEnd()
        return name.startsWith(" ") && name.endsWith(" ─") && rule.all { it == '─' } && 2 * name.length >= rule.length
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
