package com.clauderemote.ui

import com.clauderemote.util.FileLogger
import com.clauderemote.voice.assistant.wikiLink
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.MarkdownParser
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.text.Normalizer

internal data class WikiHeading(val level: Int, val text: String, val block: Int)

/** A piece of a cut table: what all its pieces measure their columns from, and the whole of it for the zoomed view. */
internal class WikiTable(
    val measure: List<List<String>>, val header: List<String>, val rows: List<List<String>>,
    /** The first row of this piece, from 0. */
    val from: Int,
)

/** A document cut into pieces of markdown that are drawn one by one, and its headings. */
class WikiParts internal constructor(
    internal val blocks: List<String>,
    internal val headings: List<WikiHeading>,
    internal val tables: Map<Int, WikiTable> = emptyMap(),
    /** A piece of a cut nested list: how deep it stood. */
    internal val depths: Map<Int, Int> = emptyMap(),
    /** The pieces that are not whole: a notice stands under each of them. */
    internal val cut: Set<Int> = emptySet(),
)

/** A longer list, quote, code block or run of paragraphs is cut into pieces of about this size. */
private const val PIECE = 2_000
/** The plain text of a document no splitter got through is wrapped at this. */
private const val PLAIN_LINE = 100
private const val TABLE_ROWS = 50
/** A longer table header is not repeated over every piece. */
private const val MAX_COPIED_HEADER = 1_000
/** What cannot be cut (one line) ends here, and says so; the rest is for the browser. */
private const val MAX_BLOCK = 12_000
/** A longer link definition is no link, and all references together add no more than [MAX_EXPANDED]. */
private const val MAX_DEFINITION = 2_000
private const val MAX_EXPANDED = 100_000

private val NOTICE = Regex("""^ {0,3}:::+\s*([\p{L}-]*)\s*$""")
private val ITEM = Regex("""^\s*([-*+]|\d{1,9}[.)])\s""")
private val QUOTE_MARKS = Regex("""^(?: {0,3}> ?)+""")
private val OPENING = Regex("""^(?:(`{3,})[^`]*|(~{3,}).*)$""")

/** A line of a code block: where the block starts, its fence (null = indented code) and that code's own indent. */
private class CodeLine(val first: Int, val mark: String?, val base: Int = 0)

private fun quoteMarks(line: String) = QUOTE_MARKS.find(line)?.value.orEmpty()

/** Which lines of [text] are code, as the parser reads it. */
private fun codeLines(text: String, lines: List<String>, tree: ASTNode? = parse(text)): Array<CodeLine?> {
    val starts = IntArray(lines.size)
    for (i in 1 until lines.size) starts[i] = starts[i - 1] + lines[i - 1].length + 1
    fun lineOf(at: Int) = starts.binarySearch(at).let { if (it >= 0) it else -it - 2 }
    val out = arrayOfNulls<CodeLine>(lines.size)
    fun walk(node: ASTNode) {
        val fenced = node.type == MarkdownElementTypes.CODE_FENCE
        if (!fenced && node.type != MarkdownElementTypes.CODE_BLOCK) return node.children.forEach(::walk)
        val first = lineOf(node.startOffset)
        val last = lineOf((node.endOffset - 1).coerceAtLeast(node.startOffset))
        val code = if (fenced) {
            val mark = node.children.firstOrNull { it.type.name == "CODE_FENCE_START" }?.raw(text)?.trim()?.takeWhile { it == '`' || it == '~' }
            CodeLine(first, mark?.ifEmpty { null } ?: "```")
        } else CodeLine(
            first, null,
            (first..last).map { lines[it].substring(quoteMarks(lines[it]).length) }.filter { it.isNotBlank() }.minOfOrNull(::indent) ?: 4,
        )
        for (i in first..last) out[i] = code
    }
    tree?.let(::walk)
    return out
}

/** The same for a text too costly to parse: by its fences. */
private fun fencedLines(lines: List<String>): Array<CodeLine?> {
    var open: CodeLine? = null
    return Array(lines.size) { i ->
        val rest = lines[i].trimStart(' ', '\t', '>')
        val now = open
        if (now == null) {
            OPENING.matchEntire(rest)?.let { m -> open = CodeLine(i, m.groupValues[1].ifEmpty { m.groupValues[2] }) }
            open
        } else {
            if (rest.startsWith(now.mark.orEmpty()) && rest.trimEnd().all { it == now.mark.orEmpty().first() }) open = null
            now
        }
    }
}

/** The opening line of a fence without what else stands before the fence on it: a list's bullet becomes blanks. */
private fun fenceMargin(opening: String, mark: String) = opening.substring(0, opening.indexOf(mark).coerceAtLeast(0)).replace(Regex("[^>\\s]"), " ")

/** `:::info` … `:::` of the wiki becomes a quote, its markers left out. One never closed ends with its paragraph. */
internal fun noticesAsQuotes(text: String): String {
    if (":::" !in text) return text
    val lines = text.split('\n')
    val code = if (tooCostlyForMarkdown(text)) fencedLines(lines) else codeLines(text, lines)
    // the markers outside code: line to the word after the colons
    val markers = HashMap<Int, String>()
    lines.forEachIndexed { i, line -> if (code[i] == null) NOTICE.matchEntire(line)?.let { markers[i] = it.groupValues[1] } }
    if (markers.isEmpty()) return text
    val out = lines.toMutableList()
    val at = markers.keys.sorted()
    var done = -1
    at.forEachIndexed { k, i ->
        if (i <= done || markers.getValue(i).isEmpty()) return@forEachIndexed
        val close = at.getOrNull(k + 1)?.takeIf { markers.getValue(it).isEmpty() }
        val end = close ?: ((i + 1 until lines.size).firstOrNull { lines[it].isBlank() || lines[it].startsWith("#") } ?: lines.size)
        out[i] = ""
        for (j in i + 1 until end) out[j] = "> " + lines[j]
        if (close != null) out[close] = ""
        done = close ?: (end - 1)
    }
    return out.joinToString("\n")
}

/** A line that would be read as a link's definition, and so not drawn at all, is kept as text. */
private fun definitionsAsText(piece: String): String {
    if ("]:" !in piece || tooCostlyForMarkdown(piece)) return piece
    val at = ArrayList<Int>()
    fun walk(node: ASTNode) {
        if (node.type == MarkdownElementTypes.LINK_DEFINITION) at += piece.indexOf('[', node.startOffset) else node.children.forEach(::walk)
    }
    parse(piece)?.let(::walk)
    if (at.isEmpty()) return piece
    val out = StringBuilder(piece)
    at.filter { it >= 0 }.sortedDescending().forEach { out.insert(it, '\\') }
    return out.toString()
}

private class Edit(val from: Int, val to: Int, val text: String)

private fun ASTNode.raw(text: String) = text.substring(startOffset, endOffset)
private fun ASTNode.child(type: org.intellij.markdown.IElementType) = children.firstOrNull { it.type == type }

private val REFERENCES = setOf(MarkdownElementTypes.FULL_REFERENCE_LINK, MarkdownElementTypes.SHORT_REFERENCE_LINK)
private val LINKS = REFERENCES + MarkdownElementTypes.INLINE_LINK

private fun label(raw: String) = raw.removeSurrounding("[", "]").trim().lowercase()

/**
 * What the document is rewritten in before it is drawn, found in the parser's tree so that nothing in code is touched:
 * an image becomes a link (nothing of a document is ever loaded), a reference becomes an inline link once and for all.
 */
private fun edits(tree: ASTNode, text: String, definitions: Map<String, Definition>): List<Edit> {
    val out = ArrayList<Edit>()
    var expanded = 0
    // a definition goes only when every reference to it carries its address
    val used = HashSet<String>()
    val refused = HashSet<String>()
    /** The link [node] as (its text with brackets, its address); null = not a link that leads anywhere. */
    fun link(node: ASTNode): Pair<String, String>? {
        val inline = node.type == MarkdownElementTypes.INLINE_LINK
        val words = node.child(MarkdownElementTypes.LINK_TEXT)?.raw(text)
        if (inline) return (words ?: return null) to node.child(MarkdownElementTypes.LINK_DESTINATION)?.raw(text).orEmpty()
        val named = node.child(MarkdownElementTypes.LINK_LABEL)?.raw(text) ?: return null
        val key = label(named)
        val to = definitions[key]?.to ?: return null
        if (expanded + to.length > MAX_EXPANDED) { refused += key; return null }
        expanded += to.length
        used += key
        // `[label]` and `[label][]` show the label itself
        return (words?.takeIf { label(it).isNotEmpty() } ?: named) to to
    }
    fun alt(image: ASTNode): String {
        val of = image.children.firstOrNull { it.type in LINKS } ?: return ""
        val words = of.child(MarkdownElementTypes.LINK_TEXT) ?: of.child(MarkdownElementTypes.LINK_LABEL) ?: return ""
        return words.raw(text).removeSurrounding("[", "]")
    }
    fun images(node: ASTNode, into: ArrayList<ASTNode>) {
        if (node.type == MarkdownElementTypes.IMAGE) into += node else node.children.forEach { images(it, into) }
    }
    fun walk(node: ASTNode) {
        when (node.type) {
            MarkdownElementTypes.LINK_DEFINITION -> return
            MarkdownElementTypes.IMAGE -> {
                val of = node.children.firstOrNull { it.type in LINKS } ?: return
                val (_, to) = link(of) ?: return
                out += Edit(node.startOffset, node.endOffset, "[" + alt(node).ifBlank { "obrázek" } + "](" + to + ")")
            }
            in LINKS -> {
                val found = link(node)
                val inner = ArrayList<ASTNode>().also { list -> node.child(MarkdownElementTypes.LINK_TEXT)?.let { images(it, list) } }
                if (found == null) node.children.forEach(::walk)
                else if (inner.isEmpty() && node.type == MarkdownElementTypes.INLINE_LINK) return
                else {
                    // a linked picture is a link to where it led, named by the picture
                    var words = found.first.removeSurrounding("[", "]")
                    inner.forEach { words = words.replace(it.raw(text), alt(it).ifBlank { "obrázek" }) }
                    out += Edit(node.startOffset, node.endOffset, "[" + words + "](" + found.second + ")")
                }
            }
            else -> node.children.forEach(::walk)
        }
    }
    walk(tree)
    removed(text, (used - refused).map(definitions::getValue)).forEach { out += Edit(it.first, it.last + 1, "") }
    return out.sortedBy { it.from }
}

/**
 * What goes with the used [definitions]: their whole lines and one blank line beside them. A line that only went on from a
 * definition loses its indent too, else it would be code from now on.
 */
private fun removed(text: String, definitions: List<Definition>): List<IntRange> {
    fun lineStart(at: Int) = text.lastIndexOf('\n', at - 1).let { if (at == 0) 0 else it + 1 }
    fun after(at: Int) = text.indexOf('\n', at).let { if (it < 0) text.length else it + 1 }
    fun blank(from: Int) = text.substring(from, after(from)).isBlank()
    val whole = ArrayList<IntRange>()
    definitions.sortedBy { it.from }.forEach { d ->
        val start = lineStart(d.from)
        // one behind a quote mark or a bullet goes alone
        val range = if (text.substring(start, d.from).isBlank()) start until after(d.end) else d.from until d.end
        val last = whole.lastOrNull()
        if (last != null && range.first <= last.last + 1) whole[whole.lastIndex] = last.first..maxOf(last.last, range.last) else whole += range
    }
    var done = 0
    return whole.map { range ->
        var from = range.first
        var to = range.last + 1
        if (from == lineStart(from) && (to >= text.length || text[to - 1] == '\n')) {
            val before = if (from == 0) -1 else lineStart(from - 1)
            val blankBefore = before >= done && blank(before)
            if (to < text.length && blank(to)) to = after(to)
            else {
                if ((from == 0 || blankBefore) && (text.startsWith("    ", to) || text.startsWith("\t", to))) while (to < text.length && (text[to] == ' ' || text[to] == '\t')) to++
                if (blankBefore) from = before
            }
        }
        done = to
        from until to
    }
}

private class Definition(val to: String, val from: Int, val end: Int)

private fun parse(text: String): ASTNode? = try {
    MarkdownParser(ChatMarkdownFlavour).buildMarkdownTreeFromString(text)
} catch (_: Exception) {
    null
}

private val ENTITY = Regex("""&(#\d{1,7}|#[xX][0-9a-fA-F]{1,6}|amp|lt|gt|quot|apos|nbsp);""")

private fun unescaped(s: String) = ENTITY.replace(s) { m ->
    val name = m.groupValues[1]
    val code = when {
        name.startsWith("#x") || name.startsWith("#X") -> name.drop(2).toIntOrNull(16)
        name.startsWith("#") -> name.drop(1).toIntOrNull()
        else -> mapOf("amp" to 38, "lt" to 60, "gt" to 62, "quot" to 34, "apos" to 39, "nbsp" to 32)[name]
    }
    if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else m.value
}

/** The words a node of the tree shows: no markers, no addresses. */
private fun shown(node: ASTNode, text: String, out: StringBuilder) {
    when {
        node.type == MarkdownElementTypes.LINK_DESTINATION || node.type == MarkdownElementTypes.LINK_TITLE -> {}
        // "[1]" with no address is what it says
        node.type == MarkdownElementTypes.SHORT_REFERENCE_LINK -> out.append(node.raw(text))
        node.type in LINKS || node.type == MarkdownElementTypes.IMAGE -> {
            val of = if (node.type == MarkdownElementTypes.IMAGE) node.children.firstOrNull { it.type in LINKS } else node
            val words = of?.child(MarkdownElementTypes.LINK_TEXT) ?: of?.child(MarkdownElementTypes.LINK_LABEL) ?: return
            words.children.drop(1).dropLast(1).forEach { shown(it, text, out) }
        }
        node.type == MarkdownElementTypes.CODE_SPAN -> out.append(node.raw(text).trim('`').trim())
        node.type == MarkdownElementTypes.EMPH || node.type == MarkdownElementTypes.STRONG || node.type.name == "STRIKETHROUGH" ->
            node.children.filter { it.type.name != "EMPH" && it.type.name != "~" }.forEach { shown(it, text, out) }
        node.children.isEmpty() -> out.append(node.raw(text))
        else -> node.children.forEach { shown(it, text, out) }
    }
}

private fun headingText(node: ASTNode, text: String): String {
    val content = node.children.firstOrNull { it.type.name == "ATX_CONTENT" || it.type.name == "SETEXT_CONTENT" } ?: return ""
    val out = StringBuilder()
    shown(content, text, out)
    return unescaped(out.toString().replace(Regex("""\\(\p{Punct})"""), "$1")).trim()
}

private val MARKS = Regex("""^\s*#{1,6}(\s+|$)""")

/** A heading as its words, from markdown as the server or a link names it. */
internal fun plainHeading(raw: String): String {
    val line = "# " + raw.lineSequence().firstOrNull().orEmpty().replace(MARKS, "").trim()
    val heading = if (tooCostlyForMarkdown(line)) null else parse(line)?.children?.firstOrNull { it.type.name.startsWith("ATX_") }
    return heading?.let { headingText(it, line) } ?: line.drop(2)
}

private fun indent(line: String) = line.length - line.trimStart(' ', '\t').length

private class Cutter(val text: String) {
    val blocks = ArrayList<String>()
    val headings = ArrayList<WikiHeading>()
    val tables = HashMap<Int, WikiTable>()
    val depths = HashMap<Int, Int>()
    val cut = HashSet<Int>()

    /** [from]..[to] of the document, from the start of the line if only blanks stand before. */
    fun source(from: Int, to: Int): String {
        var start = from
        while (start > 0 && (text[start - 1] == ' ' || text[start - 1] == '\t')) start--
        return text.substring(start, to).trimEnd()
    }

    fun add(piece: String, depth: Int = 0) {
        if (piece.isBlank()) return
        if (depth > 0) depths[blocks.size] = depth
        var drawn = piece
        if (drawn.length > MAX_BLOCK) {
            drawn = drawn.take(MAX_BLOCK)
            val lines = drawn.split('\n')
            val open = (if (tooCostlyForMarkdown(drawn)) fencedLines(lines) else codeLines(drawn, lines)).last()
            drawn += if (open?.mark == null) "…" else "…\n" + fenceMargin(lines[open.first], open.mark) + open.mark
            cut += blocks.size
        }
        blocks += definitionsAsText(drawn)
    }

    /**
     * [lines] in pieces, cut only between lines: where something new starts, and anywhere once a piece is far too long.
     * Code cut in two is closed and opened again; [inCode] says which lines are code. Text keeps being text: a piece loses
     * the indent it starts with ([quote]: behind the quote marks), else it would be read as code. [list]: a piece starts
     * anew where the indent falls. [isCode]: the block is code itself. Returns (block, its first line) for every piece.
     */
    fun cut(lines: List<String>, inCode: Array<CodeLine?>, list: Boolean = false, quote: Boolean = false, isCode: Boolean = false): List<Pair<Int, Int>> {
        val made = ArrayList<Pair<Int, Int>>()
        val piece = ArrayList<String>()
        var size = 0
        var first = 0
        var margin = 0
        var reopened: String? = null
        fun marks(line: String) = if (quote) quoteMarks(line) else ""
        fun rest(line: String) = line.substring(marks(line).length)
        fun emit(closing: String?) {
            val all = listOfNotNull(reopened) + piece + listOfNotNull(closing)
            val drawn = if (margin == 0) all else all.map { marks(it) + rest(it).let { r -> r.drop(minOf(margin, indent(r))) } }
            if (drawn.any { it.isNotBlank() }) {
                made += blocks.size to first
                add(drawn.joinToString("\n").trim('\n'), if (list) (margin / 2).coerceAtMost(4) else 0)
            }
            piece.clear()
            size = 0
        }
        var started = false
        lines.forEachIndexed { i, line ->
            val code = inCode[i]
            val inside = code != null && code.first < i
            if (piece.isNotEmpty()) {
                val starts = if (inside) isCode
                else rest(line).isBlank() || rest(lines[i - 1]).isBlank() || ITEM.containsMatchIn(rest(line))
                val falls = (list || quote) && !inside && rest(line).isNotBlank() && indent(rest(line)) < margin
                if (falls || size >= PIECE && (starts || !inside && size >= 3 * PIECE) || size + line.length > MAX_BLOCK - 200) {
                    val mark = code?.mark?.takeIf { inside }
                    emit(mark?.let { fenceMargin(lines[code.first], it) + it })
                    reopened = mark?.let { fenceMargin(lines[code.first], it) + lines[code.first].substring(lines[code.first].indexOf(it).coerceAtLeast(0)) }
                    first = i
                    started = false
                }
            }
            if (!started && !isCode && rest(line).isNotBlank()) {
                started = true
                // indented code keeps the four blanks that make it code
                margin = if (code != null && code.mark == null) maxOf(0, code.base - 4) else indent(rest(reopened ?: line))
            }
            piece += line
            size += line.length + 1
        }
        emit(null)
        return made
    }

    fun table(piece: String) {
        val lines = piece.lines()
        if (lines.size <= TABLE_ROWS + 2 && piece.length <= MAX_BLOCK / 2) return add(piece)
        fun cellsOf(row: String) = MarkdownTables.splitRawCells(row.trim())
        val rows = lines.drop(2)
        val cells = rows.map(::cellsOf)
        val header = cellsOf(lines.first())
        val head = lines.take(2)
        // a header too long to be copied stands over the first piece only
        val later = if (head.sumOf { it.length } <= MAX_COPIED_HEADER) head
        else listOf("|" + "  |".repeat(header.size), "|" + "---|".repeat(header.size))
        // the longest cells of each column, measured by every piece alike
        val columns = (0 until (cells.maxOfOrNull { it.size } ?: 0)).map { c ->
            cells.mapNotNull { it.getOrNull(c) }.distinct().sortedByDescending { it.length }.take(8).map { it.take(200) }
        }
        val sample = (0 until (columns.maxOfOrNull { it.size } ?: 0)).map { r -> columns.map { it.getOrElse(r) { "" } } }
        var from = 0
        var size = 0
        fun piece(to: Int) {
            tables[blocks.size] = WikiTable(sample, header, cells, from)
            add(((if (from == 0) head else later) + rows.subList(from, to)).joinToString("\n"))
            from = to
            size = 0
        }
        rows.forEachIndexed { i, row ->
            if (i > from && (i - from >= TABLE_ROWS || size + row.length > MAX_BLOCK / 2)) piece(i)
            size += row.length
        }
        piece(rows.size)
    }

    private fun headingsIn(node: ASTNode, into: ArrayList<ASTNode>) {
        node.children.forEach { child ->
            if (child.type.name.startsWith("ATX_") || child.type.name.startsWith("SETEXT_")) into += child else headingsIn(child, into)
        }
    }

    private fun heading(node: ASTNode, block: Int) {
        val words = headingText(node, text)
        if (words.isNotEmpty()) headings += WikiHeading(node.type.name.last().digitToIntOrNull() ?: 1, words, block)
    }

    fun block(node: ASTNode) {
        val type = node.type
        val name = type.name
        if (name.startsWith("ATX_") || name.startsWith("SETEXT_")) heading(node, blocks.size)
        if (name == "TABLE") return table(source(node.startOffset, node.endOffset))
        // line ends and blank space between the blocks are nodes too
        val list = type == MarkdownElementTypes.UNORDERED_LIST || type == MarkdownElementTypes.ORDERED_LIST
        val quote = type == MarkdownElementTypes.BLOCK_QUOTE
        val source = source(node.startOffset, node.endOffset)
        val lines = source.split('\n')
        val made = if (source.length <= PIECE) {
            val at = blocks.size
            add(source)
            listOf(at to 0)
        } else cut(lines, codeLines(source, lines), list = list, quote = quote, isCode = type == MarkdownElementTypes.CODE_FENCE || type == MarkdownElementTypes.CODE_BLOCK)
        // headings of a notice, a quote or a list item are in the contents too
        val inner = ArrayList<ASTNode>().also { headingsIn(node, it) }
        // one walk over the block, however many headings: both the lines and the pieces only go forward
        var at = node.startOffset
        while (at > 0 && text[at - 1] != '\n') at--
        var line = 0
        var piece = 0
        inner.forEach { h ->
            while (at < h.startOffset) if (text[at++] == '\n') line++
            while (piece + 1 < made.size && made[piece + 1].second <= line) piece++
            made.getOrNull(piece)?.let { heading(h, it.first) }
        }
    }

    fun parts() = WikiParts(blocks, headings, tables, depths, cut)
}

/** No document may keep the reader from its text: a splitter that fails gives way to a simpler one. */
internal fun splitWikiSafely(
    markdown: String,
    split: (String) -> WikiParts = ::splitWikiDocument,
    byLines: (String) -> WikiParts = { splitByLines(it.replace("\r\n", "\n")) },
): WikiParts = runCatching { split(markdown) }.recoverCatching {
    // the class only: a message may hold the document's text
    FileLogger.log("Wiki", "the splitter fell back: ${it::class.simpleName}")
    byLines(markdown)
}.getOrElse { plainPieces(markdown) }

/** The text as it is, in pieces of indented code: nothing in it is read as markdown. */
private fun plainPieces(markdown: String): WikiParts {
    val blocks = markdown.replace("\r", "").split('\n').flatMap { it.chunked(PLAIN_LINE).ifEmpty { listOf("") } }
        .chunked(PIECE / PLAIN_LINE)
        .filter { piece -> piece.any { it.isNotBlank() } }
        .map { piece -> piece.joinToString("\n") { "    $it" } }
    return WikiParts(blocks, emptyList(), emptyMap(), emptyMap(), emptySet())
}

private fun rewritten(text: String, edits: List<Edit>): String {
    val out = StringBuilder()
    var at = 0
    edits.forEach {
        // one that reaches into the one before it is left out
        if (it.from < at) return@forEach
        out.append(text, at, it.from).append(it.text)
        at = it.to
    }
    return out.append(text, at, text.length).toString()
}

internal fun splitWikiDocument(markdown: String): WikiParts {
    val text = noticesAsQuotes(markdown.replace("\r\n", "\n"))
    if (tooCostlyForMarkdown(text)) return splitByLines(text)
    val tree = parse(text) ?: return splitByLines(text)
    val definitions = HashMap<String, Definition>()
    // also those inside a list or a quote
    fun collect(node: ASTNode) {
        if (node.type != MarkdownElementTypes.LINK_DEFINITION) return node.children.forEach(::collect)
        if (node.endOffset - node.startOffset > MAX_DEFINITION) return
        val named = node.child(MarkdownElementTypes.LINK_LABEL)?.raw(text) ?: return
        val to = node.child(MarkdownElementTypes.LINK_DESTINATION)?.raw(text) ?: return
        definitions.getOrPut(label(named)) { Definition(to, node.startOffset, node.endOffset) }
    }
    collect(tree)
    // rewritten as a whole and read again: what goes away may reach from one block of the tree into the next
    val edits = edits(tree, text, definitions)
    val drawn = if (edits.isEmpty()) text else rewritten(text, edits)
    val read = if (edits.isEmpty()) tree else parse(drawn) ?: return splitByLines(drawn)
    val cutter = Cutter(drawn)
    read.children.forEach(cutter::block)
    return cutter.parts()
}

/** For a text the parser would not get through: paragraphs, and headings by their `#`. Nothing is rewritten. */
private fun splitByLines(text: String): WikiParts {
    val cutter = Cutter(text)
    val lines = text.split('\n')
    val code = fencedLines(lines)
    var from = 0
    fun flush(to: Int) {
        if (to <= from) return
        val segment = lines.subList(from, to)
        cutter.cut(segment, fencedLines(segment))
    }
    lines.forEachIndexed { i, line ->
        val level = line.takeWhile { it == '#' }.length
        if (code[i] == null && level in 1..6 && line.getOrNull(level) == ' ') {
            flush(i)
            cutter.headings += WikiHeading(level, plainHeading(line), cutter.blocks.size)
            cutter.add(line)
            from = i + 1
        }
    }
    flush(lines.size)
    return cutter.parts()
}

private fun slug(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD)
    .replace(Regex("\\p{M}+"), "").lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-')

/**
 * The block of the heading [wanted]: its text (as the server names the passage of an answer) or the anchor of a link,
 * where `name-1` is the second heading of that name. null = no such heading.
 */
internal fun headingBlock(parts: WikiParts, wanted: String): Int? {
    val plain = plainHeading(wanted)
    val named = slug(plain).ifEmpty { return null }
    val all = parts.headings
    // the server names a heading without its markdown: letters and digits decide
    fun bare(s: String) = s.filter(Char::isLetterOrDigit).lowercase()
    all.firstOrNull { it.text.equals(plain, ignoreCase = true) }?.let { return it.block }
    bare(wanted).takeIf { it.isNotEmpty() }?.let { w -> all.firstOrNull { bare(it.text) == w }?.let { return it.block } }
    all.firstOrNull { slug(it.text) == named }?.let { return it.block }
    val anchor = named.removePrefix("h-")
    all.firstOrNull { slug(it.text) == anchor }?.let { return it.block }
    val nth = anchor.substringAfterLast('-').toIntOrNull() ?: return null
    return all.filter { slug(it.text) == anchor.substringBeforeLast('-') }.getOrNull(nth)?.block
}

/** What a tap on a link of a document does. */
sealed interface WikiLinkTarget {
    /** Another document of the configured wiki: opened in the app. */
    data class Doc(val url: String, val anchor: String?) : WikiLinkTarget
    /** A heading of this document. */
    data class Anchor(val name: String) : WikiLinkTarget
    /** For the browser. */
    data class Outside(val url: String) : WikiLinkTarget
    /** Not opened at all: another scheme than the web's and mail's, a name before the host, nothing readable. */
    data object Refused : WikiLinkTarget
}

private val STRAY_PERCENT = Regex("%(?![0-9a-fA-F]{2})")

private fun decoded(s: String) = try { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: IllegalArgumentException) { s }

/** [raw] as written in a document of the wiki at [wiki] (null = not known). */
internal fun wikiTarget(raw: String, wiki: String?): WikiLinkTarget {
    var s = raw.trim()
    if (s.startsWith("#")) return WikiLinkTarget.Anchor(decoded(s.drop(1)))
    if (s.startsWith("www.", ignoreCase = true)) s = "https://$s"
    // what the web takes and `URI` does not
    s = STRAY_PERCENT.replace(s, "%25").replace("|", "%7C").replace("{", "%7B").replace("}", "%7D")
    val full = if (s.startsWith("/") && !s.startsWith("//")) {
        val base = try { wiki?.let(::URI) } catch (_: URISyntaxException) { null }
        if (base?.rawAuthority == null) return WikiLinkTarget.Refused
        "${base.scheme}://${base.rawAuthority}$s"
    } else s
    val u = try { URI(full) } catch (_: URISyntaxException) { return WikiLinkTarget.Refused }
    return when (u.scheme?.lowercase()) {
        "mailto" -> WikiLinkTarget.Outside(full)
        "http", "https" -> when {
            u.rawAuthority == null || '@' in u.rawAuthority -> WikiLinkTarget.Refused
            wikiLink(full, wiki) != null && u.rawPath.orEmpty().startsWith("/doc/") ->
                WikiLinkTarget.Doc(full.substringBefore('#'), u.fragment)
            else -> WikiLinkTarget.Outside(full)
        }
        else -> WikiLinkTarget.Refused
    }
}
