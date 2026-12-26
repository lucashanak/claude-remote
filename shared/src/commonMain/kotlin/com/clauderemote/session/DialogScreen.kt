package com.clauderemote.session

/** What the server's script made of the dialog on the screen: its `KIND` line (see `DialogScript`). */
data class DialogKind(val name: String, val focus: Int = 0, val count: Int = 0, val tabs: Boolean = false, val finish: String? = null, val ownAnswer: Boolean = false, val noYes: String? = null)

/** A dialog of Claude Code as its card shows it. Made only from the screen the answer is checked against, never from the transcript. */
sealed interface DialogView {
    /**
     * [title] `Bash command`, [queue] `1 of 2` when more of them wait, [note] what stands under the title (Claude's own description),
     * [rows] what is to be approved, row by row as it is wrapped, [warning] what Claude says between it and the [question].
     * [noYes] = why the card can only refuse it: Claude hides a part of it, or the server could not check it right before the key.
     * [repeats] = the same row stands there twice; the server's last check sees only the first of them.
     */
    data class Permission(
        val title: String, val queue: String?, val note: String, val rows: List<String>, val warning: String, val question: String,
        val noYes: Why? = null, val repeats: Boolean = false,
    ) : DialogView

    /** [checked] null = a choice, not a check box. [n] is its number in the terminal. */
    data class Option(val n: Int, val label: String, val note: String, val checked: Boolean?)

    data class Tab(val name: String, val answered: Boolean, val current: Boolean)

    /** [tabs] are empty for a single question; [ownAnswer] = the number of the empty "Type something else" of a choice. */
    data class Question(
        val header: String, val tabs: List<Tab>, val question: String, val options: List<Option>, val multi: Boolean, val ownAnswer: Int?,
    ) : DialogView

    /** Every answer of several questions before they are sent. */
    data class Review(val answers: List<Pair<String, String>>) : DialogView
    data class Plan(val text: String) : DialogView

    /** A dialog the card does not answer; [refusable] = it can still say No. */
    data class Unknown(val text: String, val why: Why, val refusable: Boolean = false) : DialogView
    enum class Why {
        CUT, WITHHELD, NO_HOOKS, SHAPE,
        /** Longer than one check right before the key takes. */
        BIG,
        /** Its text holds a second pointer like the one at the options. */
        POINTER,
        /** A message half written in Claude's input box: Claude takes no answer before it is sent or cleared. */
        DRAFT,
    }

    /** No dialog: Claude's input box stands there. */
    data object Gone : DialogView
}

/**
 * Reads a dialog off a coloured capture of the pane. The server's script has already decided what kind of dialog it is and which
 * options it has; what this reads must agree with that to the last option, else it is [DialogView.Unknown]. Shapes: Claude Code 2.1.358.
 */
object DialogScreen {
    fun parse(ansi: String, kind: DialogKind): DialogView {
        if (kind.name == "box") return DialogView.Gone
        val all = screen(ansi)
        if (kind.name == "draft") return draft(all)
        val rule = all.indexOfLast { isRule(it) }
        val dialog = all.drop(rule + 1).dropLastWhile { it.text.isEmpty() }
        val known = when (kind.name) {
            "perm" -> Options.find(dialog, 1, kind)?.let { permission(dialog, it, kind) }
            "one", "many" -> Options.find(dialog, 2, kind)?.let { question(dialog, it, kind) }
            "review" -> Options.find(dialog, 2, kind)?.let { review(dialog, it) }
            "plan" -> Options.find(dialog, 3, kind)?.let { plan(dialog, it) }
            else -> null
        }
        return known ?: unknown(dialog.map { it.text }, kind)
    }

    /** The same screen as a dialog nobody can answer from the card. */
    fun unknown(ansi: String, why: DialogView.Why): DialogView {
        val all = screen(ansi)
        return DialogView.Unknown(text(all.drop(all.indexOfLast { isRule(it) } + 1).map { it.text }), why)
    }

    /** Without the rule with the session's name in the last row: it stands under a dialog too and bounds nothing. */
    private fun screen(ansi: String): List<Row> {
        val all = rows(ansi)
        val last = all.indexOfLast { it.text.isNotBlank() }
        return if (last >= 0 && NAMED_RULE.matches(all[last].text)) all.take(last) else all
    }

    private val NAMED_RULE = Regex("""[ ─].* ─\s*""")

    private fun isRule(r: Row) = r.text.startsWith("────") || r.text.startsWith("▔▔▔▔")

    /** The dialog stands above the input box: its field is the last one above the last rule, its upper rule may be all the session's name. */
    private fun draft(all: List<Row>): DialogView {
        val field = (all.indexOfLast { isRule(it) } - 1 downTo 1).firstOrNull { all[it].text.startsWith("❯\u00A0") }
        val box = field?.minus(1) ?: all.size
        val above = (0 until box).lastOrNull { isRule(all[it]) } ?: -1
        return DialogView.Unknown(text(all.subList(above + 1, box).map { it.text }), DialogView.Why.DRAFT)
    }

    private fun unknown(rows: List<String>, kind: DialogKind) = DialogView.Unknown(
        text(rows),
        when {
            kind.name == "no" && kind.noYes in WHYS -> WHYS.getValue(kind.noYes!!)
            rows.any { MORE_LINES.containsMatchIn(it) } -> DialogView.Why.CUT
            rows.any { "approval withheld" in it || "cannot be shown" in it } -> DialogView.Why.WITHHELD
            else -> DialogView.Why.SHAPE
        },
        refusable = kind.name != "none",
    )

    private val WHYS = mapOf("cut" to DialogView.Why.CUT, "big" to DialogView.Why.BIG, "pointer" to DialogView.Why.POINTER)

    private fun text(rows: List<String>): String =
        rows.map { it.removePrefix(" ") }.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }.takeLast(60).joinToString("\n")

    private fun permission(d: List<Row>, o: Options, kind: DialogKind): DialogView? {
        val head = d.indexOfFirst { it.text.isNotEmpty() }
        val top = d.indexOfFirst { it.text.startsWith("╌╌╌╌") }
        val bottom = d.indexOfLast { it.text.startsWith("╌╌╌╌") }
        val ask = d.indexOfLast { it.text.trimStart().startsWith("Do you want to ") }
        if (head < 0 || head >= top || top >= bottom || bottom >= ask || ask >= o.first) return null
        val content = d.subList(top + 1, bottom).map { it.text }
        val (title, queue) = queued(d[head].text)
        return DialogView.Permission(
            title, queue,
            note = joined(d.subList(head + 1, top)),
            // a command of one row has no bar in front of it
            rows = if (content.all { it.startsWith(" │") }) content.map { it.drop(2).removePrefix(" ") } else content.map { it.removePrefix(" ") },
            warning = joined(d.subList(bottom + 1, ask)),
            question = joined(d.subList(ask, o.first)),
            noYes = when (kind.noYes) { null, "twice" -> null; else -> WHYS[kind.noYes] ?: DialogView.Why.WITHHELD },
            repeats = kind.noYes == "twice",
        )
    }

    private fun question(d: List<Row>, o: Options, kind: DialogKind): DialogView? {
        val head = askHeader(d) ?: return null
        val header = d[head].text
        val body = headerEnd(d, head, o)
        val tabs = if (header.startsWith("  Ask · ")) emptyList() else d.subList(head, body).flatMap(::tabs).dropLastWhile { it.name == "Submit" }
        if (tabs.isEmpty() == kind.tabs || kind.tabs && tabs.none { it.current }) return null
        val multi = kind.name == "many"
        val options = o.rows.mapIndexed { i, r ->
            val box = CHECK_BOX.find(r.label)
            if (multi != (box != null)) return null
            DialogView.Option(i + 1, r.label.removePrefix(box?.value.orEmpty()), r.note, box?.let { it.value[1] != ' ' })
        }
        return DialogView.Question(
            header = if (kind.tabs) "" else header.removePrefix("  Ask · "),
            tabs = tabs,
            question = joined(d.subList(body, o.first)),
            options = if (kind.ownAnswer) options.dropLast(1) else options,
            multi = multi,
            ownAnswer = if (kind.ownAnswer && !multi) options.size else null,
        )
    }

    private fun review(d: List<Row>, o: Options): DialogView? {
        val head = askHeader(d) ?: return null
        val answers = ArrayList<Pair<String, String>>()
        for (r in d.subList(headerEnd(d, head, o), o.first)) {
            val m = ANSWER.find(r.text)
            if (m != null) answers += m.groupValues[1] to m.groupValues[2]
            else if (r.text.isNotEmpty()) answers.removeLastOrNull()?.let { (k, v) -> answers += k to "$v ${r.text.trim()}" } ?: return null
        }
        return DialogView.Review(answers)
    }

    private fun plan(d: List<Row>, o: Options): DialogView? {
        val top = d.indexOfFirst { it.text.startsWith("  ╌╌╌╌") }
        val bottom = d.subList(0, o.first).indexOfLast { it.text.startsWith("  ╌╌╌╌") }
        if (top < 0 || top >= bottom) return null
        return DialogView.Plan(d.subList(top + 1, bottom).joinToString("\n") { it.text.removePrefix("   ") }.trim('\n'))
    }

    /** In plan mode a question starts with the path of the plan. */
    private fun askHeader(d: List<Row>): Int? = d.indexOfFirst { ASK_HEADER.containsMatchIn(it.text) }.takeIf { it >= 0 }

    /** The tabs of several questions take more rows in a narrow pane; an empty one ends them. */
    private fun headerEnd(d: List<Row>, head: Int, o: Options): Int = (head until o.first).firstOrNull { d[it].text.isEmpty() } ?: (head + 1)

    /** `  Ask  Barva ✔  Platformy   Termin   Submit`: the current one is drawn inverse, `Submit` is the review. */
    private fun tabs(r: Row): List<DialogView.Tab> = TAB.findAll(r.text, if (ASK_HEADER.containsMatchIn(r.text)) "  Ask".length else 0).map { m ->
        val name = m.value.removeSuffix(" ✔")
        DialogView.Tab(name, answered = name != m.value, current = r.inverse[m.range.first])
    }.toList()

    private fun queued(title: String): Pair<String, String?> {
        val m = QUEUE.find(title) ?: return title.trim() to null
        return title.substring(0, m.range.first).trim() to m.groupValues[1]
    }

    /** Wrapped rows as one text again, paragraphs apart, without the bar in front of a longer text. */
    private fun joined(rows: List<Row>): String {
        val out = StringBuilder()
        var gap = false
        for (r in rows) {
            if (r.text.isEmpty()) { gap = out.isNotEmpty(); continue }
            if (out.isNotEmpty()) out.append(if (gap) "\n\n" else " ")
            out.append(r.text.trim().removePrefix("│").trim())
            gap = false
        }
        return out.toString()
    }

    private val MORE_LINES = Regex("^ *↑ [0-9]+ more line")
    private val ASK_HEADER = Regex("^ {2}Ask( · | {2})")
    private val CHECK_BOX = Regex("""^\[[ ✔]] """)
    private val TAB = Regex("""\S+(?: \S+)*""")
    private val QUEUE = Regex(" +([0-9]+ of [0-9]+)$")
    private val ANSWER = Regex("""^ {2}(\S.*?): +(\S.*)$""")

    /** The options of a dialog whose pointer stands in column [margin]: from the row [first]. */
    private class Options(val first: Int, val rows: List<Opt>) {
        class Opt(val label: String, val note: String)

        companion object {
            /** null unless it is exactly the options, the focus and the last button the server counted. */
            fun find(d: List<Row>, margin: Int, kind: DialogKind): Options? {
                val foot = d.indexOfLast { it.text.isEmpty() }
                if (foot < 0) return null
                val first = (0 until foot).lastOrNull { option(d[it].text, margin, 1) != null } ?: return null
                val found = ArrayList<Opt>()
                var focus = 0
                var finish: String? = null
                for (r in d.subList(first, foot)) {
                    val pointed = r.text.getOrNull(margin) == '❯'
                    val label = if (finish == null) option(r.text, margin, found.size + 1) else null
                    val button = r.text.drop(margin + 2).takeIf { finish == null && margin == 2 && (it == "   Submit" || it == "   Next") }
                    when {
                        label != null -> { found += Opt(label, ""); if (pointed) focus = found.size }
                        button != null -> { finish = button.trim(); if (pointed) focus = found.size + 1 }
                        r.text.isEmpty() -> if (margin != 2) return null
                        finish != null || found.isEmpty() || r.text.take(margin + 5).isNotBlank() -> return null
                        else -> {
                            // a description has the colour of the numbers, the rest of a wrapped label has not
                            val at = r.text.indexOfFirst { it != ' ' }
                            val last = found.removeLast()
                            found += if (r.colour[at] == d[first].colour[margin + 2]) Opt(last.label, "${last.note} ${r.text.trim()}".trim())
                            else Opt("${last.label} ${r.text.trim()}", last.note)
                        }
                    }
                }
                return Options(first, found).takeIf { found.size == kind.count && focus == kind.focus && finish == kind.finish }
            }

            private fun option(row: String, margin: Int, n: Int): String? {
                if (row.length <= margin + 2 || row.take(margin).isNotBlank() || row[margin] !in "❯ " || row[margin + 1] != ' ') return null
                val mark = "$n. "
                return if (row.startsWith(mark, margin + 2)) row.substring(margin + 2 + mark.length) else null
            }
        }
    }

    /** One row without its colours; [colour] and [inverse] hold them for every character. */
    private class Row(val text: String, val colour: List<String>, val inverse: List<Boolean>)

    /** Colours last over the ends of rows, as `capture-pane -e` writes them. */
    private fun rows(ansi: String): List<Row> {
        var colour = ""
        var inverse = false
        return ansi.split('\n').map { line ->
            val text = StringBuilder()
            val colours = ArrayList<String>()
            val inverses = ArrayList<Boolean>()
            var i = 0
            while (i < line.length) {
                val m = if (line[i] == '\u001B') ESCAPE.matchAt(line, i) else null
                if (m == null) {
                    if (line[i] >= ' ') { text.append(line[i]); colours += colour; inverses += inverse }
                    i++
                    continue
                }
                i = m.range.last + 1
                if (!m.value.endsWith("m")) continue
                val codes = m.value.substring(2, m.value.length - 1).split(';', ':')
                var k = 0
                while (k < codes.size) {
                    when (val c = codes[k].toIntOrNull() ?: 0) {
                        0 -> { colour = ""; inverse = false }
                        7 -> inverse = true
                        27 -> inverse = false
                        39 -> colour = ""
                        in 30..37, in 90..97 -> colour = codes[k]
                        38, 48, 58 -> {
                            val len = if (codes.getOrNull(k + 1) == "5") 2 else 4
                            if (c == 38) colour = codes.subList(k, minOf(k + 1 + len, codes.size)).joinToString(";")
                            k += len
                        }
                    }
                    k++
                }
            }
            Row(text.toString().trimEnd(' ', '\t'), colours, inverses)
        }
    }

    /** SGR, any other CSI, and the links (OSC 8) tmux keeps. */
    private val ESCAPE = Regex("\u001B\\[[0-9;:?]*[ -/]*[@-~]|\u001B][^\u0007\u001B]*(?:\u0007|\u001B\\\\)|\u001B[ -/]*[0-~]")
}
