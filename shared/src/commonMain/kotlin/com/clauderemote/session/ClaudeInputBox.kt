package com.clauderemote.session

import com.clauderemote.session.service.crp.codec.CrpSee
import com.clauderemote.session.service.crp.codec.CrpTermPty
import java.security.MessageDigest
import java.text.Normalizer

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
    private val FOCUS = Regex("^ +❯ *[0-9]{1,3}\\. ") // `termDialog` in crd/internal/tmuxgate/term.go; in the first column it is a message in the history
    private val NUMBER = Regex("^ +(?:❯ *)?([0-9]{1,3})\\. ")
    private val CHECK_BOX = Regex("^( +(?:❯ *)?[0-9]{1,3}\\. )\\[[^A-Za-z0-9\\]]*\\] ")
    private val AMENDED = Regex("^ [ ❯] 1\\. Yes,") // a permission; the options of a question and of a plan are further in
    private const val YES = "1. Yes"
    private val REFUSED = Regex("^ ❯ [0-9]{1,3}\\. No,") // the last option of a permission behind Tab
    private const val EMPTY_FIELD = "No,andtellClaudewhattododifferently" // what that field says while it is empty, and what the permission of a page always says there
    private const val EDITOR = "ctrl+gtoedit" // below a question while the pointer is on the free answer, below a plan always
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
     * What the screen shows, for the daemon to look for right before it writes. A dialog is told by its rows from the top edge, or from the top
     * of the screen when that is out of sight, down to its last option. What the user changes himself is not in it: the pointer, the check boxes,
     * the last option (in a question and a plan it holds his own words), and what Tab lets him add behind the first "Yes" of a permission.
     * The rules are those of `DialogSum` in crd/internal/tmuxgate/dialog.go; the screens both must agree on are in vector 70. Null = there is
     * no screen to tell anything of.
     */
    fun seen(screen: ScreenStateSnapshot): CrpSee? {
        if (shown(screen)) return CrpSee.BOX
        val rows = screen.rows.map { it.text }
        val focus = rows.indexOfLast { FOCUS.containsMatchIn(it) }
        if (focus < 0) return CrpSee.NONE.takeUnless { rows.isEmpty() }
        val column = numberOf(rows[focus])!!.range.first
        fun option(i: Int) = numberOf(rows[i])?.takeIf { it.range.first == column }?.value?.toInt() ?: 0
        val first = (focus downTo 0).firstOrNull { option(it) == 1 } ?: -1
        var last = focus
        for (i in focus + 1 until rows.size) if (option(i) == option(last) + 1) last = i
        val edge = rows.subList(0, maxOf(first, 0)).indexOfLast { rule(it) || it.startsWith("▔▔▔") }
        val second = (first + 1..last).firstOrNull { option(it) == 2 } ?: last
        val amended = first >= 0 && AMENDED.containsMatchIn(rows[first])
        val about = (edge + 1 until last).filterNot { amended && it > first && it < second }.map { i ->
            if (i < first) rows[i] else if (amended && i == first) YES else rows[i].replace(CHECK_BOX, "$1")
        }
        val saw = saw(about) ?: option(focus).toString()
        val sum = sum(about)
        val see = if (edge < 0 && sum != null) CrpSee.part(saw, sum) else CrpSee.dialog(saw, sum)
        val below = squeeze(rows.drop(focus + 1).joinToString(""))
        see.words = if (focus == last) (REFUSED.containsMatchIn(rows[focus]) && field(rows[focus], below)) || (column > 3 && EDITOR in below)
        else amended && focus == first
        return see
    }

    /** The option [row] of a permission is a text field, with words in it or by what stands [below]: no "enter to confirm". That out of sight = no. */
    private fun field(row: String, below: String): Boolean {
        val keys = below.lowercase()
        return !EMPTY_FIELD.startsWith(squeeze(row).substringAfter('.')) || ("esctocancel" in keys && "entertoconfirm" !in keys)
    }

    private fun numberOf(row: String): MatchGroup? = NUMBER.find(row)?.groups?.get(1)

    /** The second bar: rows the daemon also asks tmux for, the lowest of [about] as their words. Without "Yes", where words may be added any moment. */
    private fun saw(about: List<String>): String? {
        val all = about.asReversed().map { row -> WORDS.findAll(composed(row)).joinToString(" ") { it.value } }.filter { it.isNotEmpty() && it != "1 Yes" }.distinct()
        var size = -1
        val fit = all.take(CrpTermPty.MAX_SAW_ROWS).takeWhile { size += it.length + 1; size <= CrpTermPty.MAX_SAW }
        return fit.asReversed().joinToString("\n").ifEmpty { null }
    }

    /** Null = nothing to tell a dialog by. */
    private fun sum(about: List<String>): String? {
        val rows = about.map(::signs).filter { it.isNotEmpty() }
        if (rows.isEmpty()) return null
        return MessageDigest.getInstance("SHA-256").digest(rows.joinToString("\n").toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /**
     * What a terminal cannot draw otherwise than tmux holds it: the signs of ASCII, the letters and digits of the basic plane. Of a wide sign
     * an emulator shows a second half or none, so white space counts only between two ASCII signs. A mark that is no part of a letter does not
     * count, but one of U+0300 to U+036F right behind a letter outside ASCII does: it tells that letter from the bare one.
     */
    private fun signs(row: String): String {
        val out = StringBuilder()
        var space = false
        var before = false
        for (c in composed(row)) {
            if (c.category in MARKS) {
                if (c in '\u0300'..'\u036f' && !space && out.isNotEmpty() && out.last() > '\u007f' && !out.last().isDigit()) out.append(c)
                continue
            }
            if (c <= ' ' || c == '\u007f' || c.isWhitespace()) { space = true; continue }
            val ascii = c < '\u007f'
            if (space && before && ascii) out.append(' ')
            space = false
            before = ascii
            if (ascii || c.isLetterOrDigit()) out.append(c)
        }
        return out.toString()
    }

    /**
     * A letter and the marks behind it (NFD, as macOS writes names of files) as the one letter Unicode has for them, mark by mark: tmux holds them
     * apart, an emulator that got them in one piece draws the one. A mark that does not fit stays, and what comes behind it stays with it.
     */
    private fun composed(row: String): String {
        if (row.none { it.category in MARKS }) return row
        val out = StringBuilder()
        for (c in row) {
            val one = if (c.category in MARKS && out.isNotEmpty() && out.last().isLetter()) Normalizer.normalize("${out.last()}$c", Normalizer.Form.NFC) else ""
            if (one.length == 1) out.setCharAt(out.length - 1, one[0]) else out.append(c)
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
