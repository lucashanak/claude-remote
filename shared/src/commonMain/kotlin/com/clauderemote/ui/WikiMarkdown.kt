package com.clauderemote.ui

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
private val NUMBERED = Regex("""^((?:[ \t]*>)*[ \t]*)(\d{1,9})([.)])(?=\s|$)""")
private val OPENING = Regex("""^(?:(`{3,})[^`]*|(~{3,}).*)$""")
private val QUOTE_OR_ITEM = Regex("""^(?:[ \t]*>)*[ \t]*(?:(?:[-*+]|\d{1,9}[.)])[ \t]+)?""")

/** Whether a line is inside a fenced code block, line by line. */
private class Fence {
    var mark: String? = null
        private set
    private var line = ""
    private var quoted = false

    fun step(next: String) {
        val prefix = QUOTE_OR_ITEM.find(next)?.value.orEmpty()
        val rest = next.substring(prefix.length)
        // a block inside a quote ends with the quote
        if (mark != null && quoted && '>' !in prefix) mark = null
        val open = mark
        if (open == null) {
            val found = OPENING.matchEntire(rest) ?: return
            mark = found.groupValues[1].ifEmpty { found.groupValues[2] }
            line = next
            quoted = '>' in prefix
        } else if (('>' in prefix) == quoted && rest.startsWith(open) && rest.trimEnd().all { it == open[0] }) mark = null
    }

    private fun margin() = line.substring(0, line.indexOf(mark!!)).replace(Regex("[^>\\s]"), " ")
    fun closing(): String = margin() + mark
    fun reopening(): String = margin() + line.substring(line.indexOf(mark!!))
}

/** `:::info` … `:::` of the wiki becomes a quote, its markers left out. One never closed ends with its paragraph. */
private fun noticesAsQuotes(text: String): String {
    if (":::" !in text) return text
    val lines = text.split('\n')
    val fence = Fence()
    // the markers outside code: line to the word after the colons
    val markers = HashMap<Int, String>()
    lines.forEachIndexed { i, line ->
        if (fence.mark == null) NOTICE.matchEntire(line)?.let { markers[i] = it.groupValues[1] }
        fence.step(line)
    }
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

/** A list written `1.` `1.` `1.` counts all the same, also where it is cut. */
private fun counted(lines: List<String>): List<String> {
    val fence = Fence()
    val next = HashMap<String, Long>()
    var blank = false
    return lines.map { line ->
        val inside = fence.mark != null
        fence.step(line)
        val m = if (inside) null else NUMBERED.find(line)
        if (m == null) {
            // a paragraph of its own ends the lists
            if (!inside && blank && line.isNotBlank() && !line.first().isWhitespace() && !ITEM.containsMatchIn(line)) next.clear()
            blank = line.isBlank()
            return@map line
        }
        blank = false
        val (margin, number, dot) = m.destructured
        val key = margin + dot
        next.keys.removeAll { it.length > key.length }
        val n = next[key] ?: number.toLong()
        next[key] = n + 1
        margin + n + dot + line.substring(m.range.last + 1)
    }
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
    (used - refused).forEach { key -> definitions.getValue(key).let { out += Edit(it.from, it.end, "") } }
    return out.sortedBy { it.from }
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

private class Cutter(val text: String, val edits: List<Edit>) {
    val blocks = ArrayList<String>()
    val headings = ArrayList<WikiHeading>()
    val tables = HashMap<Int, WikiTable>()
    val depths = HashMap<Int, Int>()
    val cut = HashSet<Int>()

    /** [from]..[to] of the document with its edits, from the start of the line if only blanks stand before. */
    fun source(from: Int, to: Int): String {
        var start = from
        while (start > 0 && (text[start - 1] == ' ' || text[start - 1] == '\t')) start--
        var i = edits.binarySearch { it.from.compareTo(start) }.let { if (it < 0) -it - 1 else it }
        if (i >= edits.size || edits[i].from >= to) return text.substring(start, to).trimEnd()
        val out = StringBuilder()
        var at = start
        while (i < edits.size && edits[i].from < to) {
            val e = edits[i++]
            out.append(text, at, e.from).append(e.text)
            at = e.to
        }
        if (at < to) out.append(text, at, to)
        return out.toString().trimEnd()
    }

    fun add(piece: String, depth: Int = 0) {
        if (piece.isBlank()) return
        if (depth > 0) depths[blocks.size] = depth
        var drawn = piece
        if (drawn.length > MAX_BLOCK) {
            drawn = drawn.take(MAX_BLOCK)
            val fence = Fence()
            drawn.lineSequence().forEach(fence::step)
            drawn += if (fence.mark == null) "…" else "…\n" + fence.closing()
            cut += blocks.size
        }
        blocks += definitionsAsText(drawn)
    }

    /**
     * [lines] in pieces, cut only between lines: where something new starts, and anywhere once a piece is far too long.
     * Code cut in two is closed and opened again. [list]: a piece starts anew where the indent falls and loses the indent
     * it starts with. [code]: the block is code itself. Returns (block, its first line) for every piece.
     */
    fun cut(lines: List<String>, list: Boolean = false, code: Boolean = false): List<Pair<Int, Int>> {
        val made = ArrayList<Pair<Int, Int>>()
        val fence = Fence()
        val piece = ArrayList<String>()
        var size = 0
        var first = 0
        var margin = 0
        var reopened: String? = null
        fun emit(closing: String?) {
            val all = listOfNotNull(reopened) + piece + listOfNotNull(closing)
            val drawn = if (margin == 0) all else all.map { it.drop(minOf(margin, indent(it))) }
            if (drawn.any { it.isNotBlank() }) {
                made += blocks.size to first
                add(drawn.joinToString("\n").trim('\n'), (margin / 2).coerceAtMost(4))
            }
            piece.clear()
            size = 0
        }
        lines.forEachIndexed { i, line ->
            val inside = fence.mark != null
            if (piece.isNotEmpty()) {
                val starts = if (inside) code
                else line.isBlank() || lines[i - 1].isBlank() || ITEM.containsMatchIn(line) || line.trim() == ">"
                val falls = list && !inside && line.isNotBlank() && indent(line) < margin
                if (falls || size >= PIECE && (starts || !inside && size >= 3 * PIECE) || size + line.length > MAX_BLOCK - 200) {
                    emit(if (inside) fence.closing() else null)
                    reopened = if (inside) fence.reopening() else null
                    first = i
                }
            }
            if (list && piece.none { it.isNotBlank() }) margin = indent(line)
            piece += line
            size += line.length + 1
            fence.step(line)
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
        var lines = source(node.startOffset, node.endOffset).split('\n')
        if (list || quote) lines = counted(lines)
        val made = if (lines.sumOf { it.length + 1 } <= PIECE) {
            val at = blocks.size
            add(lines.joinToString("\n"))
            listOf(at to 0)
        } else cut(lines, list = list, code = type == MarkdownElementTypes.CODE_FENCE)
        // headings of a notice, a quote or a list item are in the contents too
        val inner = ArrayList<ASTNode>().also { headingsIn(node, it) }
        inner.forEach { h ->
            var start = node.startOffset
            while (start > 0 && text[start - 1] != '\n') start--
            val line = text.substring(start, h.startOffset).count { it == '\n' }
            made.lastOrNull { it.second <= line }?.let { heading(h, it.first) }
        }
    }

    fun parts() = WikiParts(blocks, headings, tables, depths, cut)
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
    val cutter = Cutter(text, edits(tree, text, definitions))
    tree.children.forEach(cutter::block)
    return cutter.parts()
}

/** For a text the parser would not get through: paragraphs, and headings by their `#`. Nothing is rewritten. */
private fun splitByLines(text: String): WikiParts {
    val cutter = Cutter(text, emptyList())
    val segment = ArrayList<String>()
    val fence = Fence()
    fun flush() {
        if (segment.isNotEmpty()) cutter.cut(segment.toList())
        segment.clear()
    }
    text.lineSequence().forEach { line ->
        val level = line.takeWhile { it == '#' }.length
        if (fence.mark == null && level in 1..6 && line.getOrNull(level) == ' ') {
            flush()
            cutter.headings += WikiHeading(level, plainHeading(line), cutter.blocks.size)
            cutter.add(line)
        } else segment += line
        fence.step(line)
    }
    flush()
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
