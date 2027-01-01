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

/** A document cut into pieces of markdown that are drawn one by one, and its headings. */
class WikiParts internal constructor(
    internal val blocks: List<String>,
    internal val headings: List<WikiHeading>,
    /** A piece of a cut table: the rows its column widths are measured from, the same for all its pieces. */
    internal val tables: Map<Int, List<List<String>>> = emptyMap(),
    /** A piece of a cut nested list: how deep it stood. */
    internal val depths: Map<Int, Int> = emptyMap(),
    /** Something too long to be drawn is not all here. */
    internal val shortened: Boolean = false,
)

/** A longer list, quote, code block or run of paragraphs is cut into pieces of about this size. */
private const val PIECE = 2_000
private const val TABLE_ROWS = 50
/** What cannot be cut (one line, one paragraph) ends here; the rest is for the browser. */
private const val MAX_BLOCK = 12_000
/** A longer link definition is no link, and all references together add no more than [MAX_EXPANDED]. */
private const val MAX_DEFINITION = 2_000
private const val MAX_EXPANDED = 100_000

private val NOTICE = Regex("""^ {0,3}:::+\s*([\p{L}-]*)\s*$""")
private val ITEM = Regex("""^\s*([-*+]|\d{1,9}[.)])\s""")

private fun opensFence(line: String) = line.trimStart(' ', '\t', '>').let { it.startsWith("```") || it.startsWith("~~~") }

/** `:::info` … `:::` of the wiki becomes a quote, its markers left out. */
private fun noticesAsQuotes(text: String): String {
    if (":::" !in text) return text
    var fenced = false
    var inside = false
    return text.lineSequence().mapNotNull { line ->
        val marker = if (fenced) null else NOTICE.matchEntire(line)
        when {
            marker != null && !inside && marker.groupValues[1].isNotEmpty() -> { inside = true; "" }
            marker != null && inside && marker.groupValues[1].isEmpty() -> { inside = false; "" }
            else -> {
                if (opensFence(line)) fenced = !fenced
                if (inside) "> $line" else line
            }
        }
    }.joinToString("\n")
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
private fun edits(tree: ASTNode, text: String, definitions: Map<String, String>): List<Edit> {
    val out = ArrayList<Edit>()
    var expanded = 0
    /** The link [node] as (its text with brackets, its address); null = not a link that leads anywhere. */
    fun link(node: ASTNode): Pair<String, String>? {
        val inline = node.type == MarkdownElementTypes.INLINE_LINK
        val words = node.child(MarkdownElementTypes.LINK_TEXT)?.raw(text)
        if (inline) return (words ?: return null) to node.child(MarkdownElementTypes.LINK_DESTINATION)?.raw(text).orEmpty()
        val named = node.child(MarkdownElementTypes.LINK_LABEL)?.raw(text) ?: return null
        val to = definitions[label(named)] ?: return null
        if (expanded + to.length > MAX_EXPANDED) return null
        expanded += to.length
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
    return out
}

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

private class Cutter(val text: String, val edits: List<Edit>) {
    val blocks = ArrayList<String>()
    val headings = ArrayList<WikiHeading>()
    val tables = HashMap<Int, List<List<String>>>()
    val depths = HashMap<Int, Int>()
    var shortened = false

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
        blocks += if (piece.length <= MAX_BLOCK) piece else { shortened = true; piece.take(MAX_BLOCK) + "…" }
    }

    /** Lines gathered into pieces; a new one starts only where [mayStart] says. */
    fun byLines(lines: List<String>, mayStart: (Int) -> Boolean, emit: (List<String>) -> Unit) {
        var from = 0
        var size = 0
        lines.forEachIndexed { i, line ->
            if (i > from && size >= PIECE && (mayStart(i) || size >= 3 * PIECE)) {
                emit(lines.subList(from, i)); from = i; size = 0
            }
            size += line.length + 1
        }
        if (from < lines.size) emit(lines.subList(from, lines.size))
    }

    fun code(piece: String) {
        val lines = piece.lines()
        val mark = lines.first().trimStart().takeWhile { it == '`' || it == '~' }
        if (mark.length < 3) return add(piece)
        val body = lines.drop(1).let { if (it.lastOrNull()?.trim()?.startsWith(mark) == true) it.dropLast(1) else it }
        byLines(body, { true }) { add((listOf(lines.first()) + it + mark).joinToString("\n")) }
    }

    fun quote(piece: String) {
        val lines = piece.lines()
        byLines(lines, { lines[it].trim() == ">" || lines[it - 1].trim() == ">" }) { add(it.joinToString("\n")) }
    }

    fun table(piece: String) {
        val lines = piece.lines()
        if (lines.size <= TABLE_ROWS + 2) return add(piece)
        val rows = lines.drop(2)
        val cells = rows.map { MarkdownTables.splitRawCells(it.trim()) }
        // the longest cells of each column, measured by every piece alike
        val columns = (0 until (cells.maxOfOrNull { it.size } ?: 0)).map { c ->
            cells.mapNotNull { it.getOrNull(c) }.distinct().sortedByDescending { it.length }.take(8)
        }
        val sample = (0 until (columns.maxOfOrNull { it.size } ?: 0)).map { r -> columns.map { it.getOrElse(r) { "" } } }
        var from = 0
        var size = 0
        fun cut(to: Int) {
            tables[blocks.size] = sample
            add((lines.take(2) + rows.subList(from, to)).joinToString("\n"))
            from = to
            size = 0
        }
        rows.forEachIndexed { i, row ->
            if (i > from && (i - from >= TABLE_ROWS || size >= MAX_BLOCK / 2)) cut(i)
            size += row.length
        }
        cut(rows.size)
    }

    /** A long list by its items, and an item with a long list of its own by that one's. */
    fun list(node: ASTNode, depth: Int) {
        var from = -1
        var to = -1
        fun flush() {
            if (from >= 0) add(dedented(source(from, to)), depth)
            from = -1
        }
        node.children.filter { it.type == MarkdownElementTypes.LIST_ITEM }.forEach { item ->
            val inner = item.children.firstOrNull { it.type == MarkdownElementTypes.UNORDERED_LIST || it.type == MarkdownElementTypes.ORDERED_LIST }
            if (inner != null && item.endOffset - item.startOffset > PIECE) {
                flush()
                add(dedented(source(item.startOffset, inner.startOffset)), depth)
                list(inner, depth + 1)
                if (inner.endOffset < item.endOffset) add(source(inner.endOffset, item.endOffset).trim(), depth + 1)
            } else {
                if (from < 0) from = item.startOffset
                to = item.endOffset
                if (to - from >= PIECE) flush()
            }
        }
        flush()
    }

    private fun dedented(piece: String): String {
        val indent = piece.takeWhile { it == ' ' || it == '\t' }.length
        if (indent == 0 || !ITEM.containsMatchIn(piece)) return piece
        return piece.lines().joinToString("\n") { line -> line.drop(minOf(indent, line.takeWhile { it == ' ' || it == '\t' }.length)) }
    }

    fun block(node: ASTNode) {
        val type = node.type
        val name = type.name
        val long = node.endOffset - node.startOffset > PIECE
        when {
            type == MarkdownElementTypes.LINK_DEFINITION -> return
            name.startsWith("ATX_") || name.startsWith("SETEXT_") -> {
                val words = headingText(node, text)
                if (words.isNotEmpty()) headings += WikiHeading(name.last().digitToIntOrNull() ?: 1, words, blocks.size)
            }
            name == "TABLE" -> return table(source(node.startOffset, node.endOffset))
            long && (type == MarkdownElementTypes.UNORDERED_LIST || type == MarkdownElementTypes.ORDERED_LIST) -> return list(node, 0)
            long && type == MarkdownElementTypes.BLOCK_QUOTE -> return quote(source(node.startOffset, node.endOffset))
            long && type == MarkdownElementTypes.CODE_FENCE -> return code(source(node.startOffset, node.endOffset))
        }
        // line ends and blank space between the blocks are nodes too
        add(source(node.startOffset, node.endOffset))
    }

    fun parts() = WikiParts(blocks, headings, tables, depths, shortened)
}

internal fun splitWikiDocument(markdown: String): WikiParts {
    val text = noticesAsQuotes(markdown.replace("\r\n", "\n"))
    if (tooCostlyForMarkdown(text)) return splitByLines(text)
    val tree = parse(text) ?: return splitByLines(text)
    val definitions = HashMap<String, String>()
    tree.children.filter { it.type == MarkdownElementTypes.LINK_DEFINITION && it.endOffset - it.startOffset <= MAX_DEFINITION }.forEach { d ->
        val named = d.child(MarkdownElementTypes.LINK_LABEL)?.raw(text) ?: return@forEach
        val to = d.child(MarkdownElementTypes.LINK_DESTINATION)?.raw(text) ?: return@forEach
        definitions.getOrPut(label(named)) { to }
    }
    val cutter = Cutter(text, edits(tree, text, definitions))
    tree.children.forEach(cutter::block)
    return cutter.parts()
}

/** For a text the parser would not get through: paragraphs, and headings by their `#`. Nothing is rewritten. */
private fun splitByLines(text: String): WikiParts {
    val cutter = Cutter(text, emptyList())
    val piece = StringBuilder()
    var fenced = false
    fun flush() {
        cutter.add(piece.toString().trimEnd())
        piece.clear()
    }
    text.lineSequence().forEach { line ->
        if (line.trimStart().startsWith("```")) fenced = !fenced
        val level = line.takeWhile { it == '#' }.length
        if (!fenced && level in 1..6 && line.getOrNull(level) == ' ') {
            flush()
            cutter.headings += WikiHeading(level, plainHeading(line), cutter.blocks.size)
            cutter.add(line)
        } else {
            piece.appendLine(line)
            if (piece.length >= PIECE && (line.isBlank() || piece.length >= 4 * PIECE)) flush()
        }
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
