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
class WikiParts internal constructor(internal val blocks: List<String>, internal val headings: List<WikiHeading>)

/** A longer list (or, in a text too costly to parse, run of paragraphs) is cut into pieces of about this size. */
private const val PIECE = 2_000

private val IMAGE = Regex("""!\[([^\]\n]*)]\(""")

/** An image is a link here: nothing of a document is ever loaded by itself. */
private fun imagesAsLinks(block: String): String =
    IMAGE.replace(block) { "[" + it.groupValues[1].ifBlank { "obrázek" } + "](" }

internal fun plainHeading(raw: String): String = raw.lineSequence().firstOrNull().orEmpty()
    .trim().trimStart('#').trim().trimEnd('#')
    .replace(Regex("""!?\[([^\]]*)]\([^)]*\)"""), "$1")
    .replace(Regex("""\\(\p{Punct})|[*`~]|(?<![\p{L}\p{N}])_|_(?![\p{L}\p{N}])"""), "$1")
    .trim()

internal fun splitWikiDocument(markdown: String): WikiParts {
    val text = markdown.replace("\r\n", "\n")
    if (tooCostlyForMarkdown(text)) return splitByLines(text)
    val tree = try {
        MarkdownParser(ChatMarkdownFlavour).buildMarkdownTreeFromString(text)
    } catch (_: Exception) {
        return splitByLines(text)
    }
    val blocks = ArrayList<String>()
    val headings = ArrayList<WikiHeading>()
    val definitions = ArrayList<Pair<String, String>>()
    fun source(from: Int, to: Int): String {
        // an indented block is what it is only with its indent
        var start = from
        while (start > 0 && (text[start - 1] == ' ' || text[start - 1] == '\t')) start--
        return text.substring(start, to).trimEnd()
    }
    fun add(node: ASTNode) {
        val name = node.type.name
        when {
            node.type == MarkdownElementTypes.LINK_DEFINITION -> {
                val raw = source(node.startOffset, node.endOffset)
                definitions += raw.trim().substringBefore("]:").lowercase() + "]" to raw
                return
            }
            name.startsWith("ATX_") || name.startsWith("SETEXT_") ->
                headings += WikiHeading(name.last().digitToIntOrNull() ?: 1, plainHeading(source(node.startOffset, node.endOffset)), blocks.size)
            (node.type == MarkdownElementTypes.UNORDERED_LIST || node.type == MarkdownElementTypes.ORDERED_LIST) &&
                node.endOffset - node.startOffset > PIECE -> {
                var from = -1
                var to = -1
                node.children.filter { it.type == MarkdownElementTypes.LIST_ITEM }.forEach { item ->
                    if (from < 0) from = item.startOffset
                    to = item.endOffset
                    if (to - from >= PIECE) { blocks += source(from, to); from = -1 }
                }
                if (from >= 0) blocks += source(from, to)
                return
            }
        }
        val piece = source(node.startOffset, node.endOffset)
        // line ends and blank space between the blocks are nodes too
        if (piece.isNotBlank()) blocks += piece
    }
    tree.children.forEach(::add)
    return WikiParts(
        blocks.map { block ->
            val code = block.trimStart().startsWith("```") || block.trimStart().startsWith("~~~") || block.startsWith("    ")
            if (code) return@map block
            val lower = block.lowercase()
            val used = definitions.filter { it.first in lower }.joinToString("") { "\n\n" + it.second }
            imagesAsLinks(block + used)
        },
        headings,
    )
}

/** For a text the parser would not get through: paragraphs, and headings by their `#`. */
private fun splitByLines(text: String): WikiParts {
    val blocks = ArrayList<String>()
    val headings = ArrayList<WikiHeading>()
    val piece = StringBuilder()
    var fenced = false
    fun flush() {
        if (piece.isNotBlank()) blocks += piece.toString().trimEnd()
        piece.clear()
    }
    text.lineSequence().forEach { line ->
        if (line.trimStart().startsWith("```")) fenced = !fenced
        val level = line.takeWhile { it == '#' }.length
        if (!fenced && level in 1..6 && line.getOrNull(level) == ' ') {
            flush()
            headings += WikiHeading(level, plainHeading(line), blocks.size)
            blocks += line
        } else {
            piece.appendLine(line)
            if (piece.length >= PIECE && (line.isBlank() || piece.length >= 4 * PIECE)) flush()
        }
    }
    flush()
    return WikiParts(blocks, headings)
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
    all.firstOrNull { it.text.equals(plain, ignoreCase = true) }?.let { return it.block }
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

private fun decoded(s: String) = try { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: IllegalArgumentException) { s }

/** [raw] as written in a document of the wiki at [wiki] (null = not known). */
internal fun wikiTarget(raw: String, wiki: String?): WikiLinkTarget {
    val s = raw.trim()
    if (s.startsWith("#")) return WikiLinkTarget.Anchor(decoded(s.drop(1)))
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
