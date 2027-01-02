package com.clauderemote.ui

import com.clauderemote.util.FileLogger
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.parser.MarkdownParser
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Cutting a document into pieces: no text of it may vanish without a notice at that place. */
class WikiSplitTest {
    private val word = Regex("""w\d+x""")

    /** What a piece is drawn from: a definition is a line the renderer draws nothing of. */
    private fun drawn(piece: String): String {
        val gone = ArrayList<IntRange>()
        fun walk(n: ASTNode) {
            if (n.type == MarkdownElementTypes.LINK_DEFINITION) gone += n.startOffset until n.endOffset else n.children.forEach(::walk)
        }
        walk(MarkdownParser(ChatMarkdownFlavour).buildMarkdownTreeFromString(piece))
        return piece.filterIndexed { i, _ -> gone.none { i in it } }
    }

    private class Doc(val random: Random) {
        var n = 0
        /** Words of table headers, which every piece repeats. */
        val repeated = HashSet<String>()
        val definitions = ArrayList<String>()
        fun w() = "w${n++}x"
        /** A number written in front of something, each only once in a document. */
        var number = 1000
        val numbers = ArrayList<String>()
        fun numbered() = "${number++}.".also { numbers += it }
        /** Code by its indent, with a fence in it that fences nothing. */
        fun indented() = listOf("", "    ```") + (0..random.nextInt(40)).map { "    " + words() }
        /** A list inside a quote: its items stand four and more blanks deep. */
        fun quoted(): List<String> {
            val ones = random.nextBoolean()
            return (0..random.nextInt(60)).flatMap { i ->
                listOf((if (ones) "1. " else numbered() + " ") + words()) +
                    if (random.nextInt(3) == 0) (0..random.nextInt(8)).map { "    - " + words() } else emptyList()
            }.map { "> $it" }
        }
        fun words(max: Int = 12) = (0..random.nextInt(max)).joinToString(" ") { w() }

        fun list(depth: Int): List<String> {
            val ordered = random.nextBoolean()
            val ones = random.nextInt(3) == 0
            val pad = if (!ordered) "  " else if (ones) "   " else "      "
            return (0..random.nextInt(if (depth == 0) 25 else 8)).flatMap { i ->
                val out = arrayListOf((if (ordered) (if (ones) "1. " else numbered() + " ") else "- ") + words())
                repeat(random.nextInt(3)) {
                    when (random.nextInt(8)) {
                        6 -> out += indented().map { pad + it }
                        7 -> out += pad + numbered() + " " + w()
                        0 -> if (depth < 3) out += list(depth + 1).map { pad + it }
                        1 -> out += listOf("", pad + words(40))
                        2 -> out += (listOf("", "```") + (0..random.nextInt(30)).map { words() } + "```").map { pad + it }
                        3 -> out += pad + words()
                        4 -> out += listOf("", pad + "> " + words())
                        else -> {}
                    }
                }
                out
            }
        }

        fun block(): List<String> = when (random.nextInt(14)) {
            13 -> {
                val image = if (random.nextBoolean()) "!" else ""
                val quote = if (random.nextBoolean()) "> " else ""
                listOf("1. " + w(), "1. $image[" + w(), "   " + w() + "](/o.png)").map { quote + it }
            }
            10 -> indented()
            11 -> quoted()
            12 -> listOf(":::info") + quoted().map { it.removePrefix("> ") } + listOf("", numbered() + " " + w(), numbered() + " " + w(), ":::")
            0 -> listOf("## " + words(5))
            1 -> (0..random.nextInt(20)).map { words(30) }
            2, 3 -> list(0)
            4 -> (0..random.nextInt(30)).flatMap { listOf("> " + words(20), if (random.nextBoolean()) ">" else "> " + words()) } +
                (if (random.nextBoolean()) listOf("> ```", "> " + words(), ">", "> " + words(), "> ```") else emptyList())
            5 -> {
                val head = (0..2).map { w() }.onEach { repeated += it }
                listOf("| " + head.joinToString(" | ") + " |", "|---|---|---|") +
                    (0..random.nextInt(130)).map { "| ${w()} | ${words(6)} | ${w()} |" }
            }
            6 -> listOf("```" + if (random.nextBoolean()) "sh" else "") + (0..random.nextInt(120)).flatMap { listOf(words(), ":::") } + "```"
            7 -> listOf(":::info") + (0..random.nextInt(20)).flatMap { listOf(words(20), "") } +
                (if (random.nextBoolean()) listOf("## " + words(3)) + list(0) else emptyList()) + (if (random.nextInt(4) > 0) listOf(":::") else emptyList())
            8 -> {
                // a definition somebody uses, one nobody uses, and lines that only look like one
                val label = "L${n++}"
                definitions += "[$label]: /doc/${w()}"
                listOf("${w()} [${w()}][$label]", "", "[wifi${n}]: ${w()}", "", "[INFO]: ${w()}")
            }
            else -> listOf("```${w()}``` " + words())
        }

        fun make(): String {
            val out = (0..random.nextInt(10)).joinToString("\n\n") { block().joinToString("\n") }
            return out + "\n\n" + definitions.joinToString("\n")
        }
    }

    /** The words of [markdown] that the parser reads as code. */
    private fun inCode(markdown: String): Set<String> {
        val out = HashSet<String>()
        fun walk(n: ASTNode) {
            if (n.type == MarkdownElementTypes.CODE_FENCE || n.type == MarkdownElementTypes.CODE_BLOCK || n.type == MarkdownElementTypes.CODE_SPAN) {
                word.findAll(markdown.substring(n.startOffset, n.endOffset)).forEach { out += it.value }
            } else n.children.forEach(::walk)
        }
        walk(MarkdownParser(ChatMarkdownFlavour).buildMarkdownTreeFromString(markdown))
        return out
    }

    @Test fun everyWordOfThreeThousandDocumentsIsInAPieceOnce() {
        var pieces = 0
        repeat(3_000) { seed ->
            val doc = Doc(Random(seed))
            val text = doc.make()
            val parts = splitWikiDocument(text)
            pieces += parts.blocks.size
            val found = parts.blocks.flatMap { b -> word.findAll(drawn(b)).map { it.value }.toList() }.groupingBy { it }.eachCount()
            val missing = word.findAll(text).map { it.value }.filter { it !in found }.toList()
            assertTrue(missing.isEmpty() || parts.cut.isNotEmpty(), "seed $seed lost ${missing.take(5)}\n${text.take(3000)}")
            assertEquals(emptyList(), found.filter { it.value > 1 && it.key !in doc.repeated }.keys.take(5), "seed $seed\n${text.take(3000)}")
            assertTrue(parts.blocks.all { it.length <= 12_100 }, "seed $seed")
            if (parts.cut.isEmpty()) {
                val all = parts.blocks.joinToString("\n")
                val unwritten = doc.numbers.filter { it !in all }
                assertEquals(emptyList(), unwritten.take(5), "seed $seed\n${text.take(3000)}")
                val was = inCode(noticesAsQuotes(text))
                val now = parts.blocks.flatMapTo(HashSet()) { inCode(it) }
                (now - was).firstOrNull()?.let { x -> val src = noticesAsQuotes(text); val b = parts.blocks.indexOfFirst { Regex("\\b$x\\b") in it }; val at = src.indexOf(x); error("seed $seed: $x became code\nPIECE $b:\n" + parts.blocks[b].let { p -> val i = p.indexOf(x); p.substring(maxOf(0, i - 900), minOf(p.length, i + 60)) } + "\nBEFORE:\n" + (parts.blocks.getOrNull(b - 1)?.takeLast(300)) + "\nSOURCE:\n" + src.substring(maxOf(0, at - 900), minOf(src.length, at + 100))) }
                assertEquals(emptyList(), (was - now).take(5), "seed $seed: code became text\n${text.take(3000)}")
            }
        }
        assertTrue(pieces > 30_000, "$pieces")
    }

    private val written = listOf(
        "12. ledna\n24. ledna" to listOf("12.", "24."),
        "5. 1. 2027\n12. 1. 2027" to listOf("5.", "12.", "1."),
        "- termíny:\n  12. prosince\n  24. prosince" to listOf("12. prosince", "24. prosince"),
    )

    @Test fun writtenNumbersAreNotRewritten() {
        for ((md, _) in written) assertEquals(md, splitWikiDocument(md).blocks.joinToString("\n"))
        val kroky = "- Krok A\n  1. a\n  2. b\n- Krok B\n  1. c\n  2. d"
        assertEquals(kroky, splitWikiDocument(kroky).blocks.single())
        val notice = splitWikiDocument(":::info\n1. a\n2. b\n\nmezi\n\n1. c\n:::").blocks.joinToString("\n")
        assertTrue("> 2. b" in notice && "> 1. c" in notice, notice)
        for (md in listOf("1. a\n1. b", "1. ledna\n1. února")) assertEquals(md, splitWikiDocument(md).blocks.single())
    }

    @Test fun aLongQuoteCutAtADeepItemStaysText() {
        val parts = splitWikiDocument(":::info\n" + (1..80).joinToString("\n") { "- bod $it\n    - hlouběji $it " + "slovo ".repeat(6) } + "\n:::")
        assertTrue(parts.blocks.size > 2)
        assertTrue(parts.blocks.all { "hlouběji" !in inCodeText(it) }, parts.blocks[1])
    }

    private fun inCodeText(markdown: String): String {
        val out = StringBuilder()
        fun walk(n: ASTNode) {
            if (n.type == MarkdownElementTypes.CODE_FENCE || n.type == MarkdownElementTypes.CODE_BLOCK) out.append(markdown.substring(n.startOffset, n.endOffset))
            else n.children.forEach(::walk)
        }
        walk(MarkdownParser(ChatMarkdownFlavour).buildMarkdownTreeFromString(markdown))
        return out.toString()
    }

    @Test fun aStrayFenceInIndentedCodeSwapsNothing() {
        val notice = splitWikiDocument("    ```\n\n:::info\npozor\n:::")
        assertEquals("> pozor", notice.blocks.last())
        val long = splitWikiDocument("- bod\n\n      ```\n\n" + (1..300).joinToString("\n") { "- položka $it " + "slovo ".repeat(5) })
        assertTrue(long.blocks.size > 3)
        assertTrue(long.blocks.drop(1).none { "```" in it }, long.blocks[1].take(300))
    }

    @Test fun manyHeadingsInsideOneListTakeNoTime() {
        val md = (1..40_000).joinToString("\n") { "- # n$it" }
        val from = System.nanoTime()
        val parts = splitWikiDocument(md)
        val ms = (System.nanoTime() - from) / 1_000_000
        println("TIMING headings $ms ms")
        assertEquals(40_000, parts.headings.size)
        assertTrue(ms < 2_500, "$ms ms")
    }

    @Test fun whatStandsInAnItemAfterItsInnerListIsCutToo() {
        val parts = splitWikiDocument("- nahoře\n  - vnitřní\n\n" + (1..600).joinToString("\n\n") { "  pokračování $it " + "slovo ".repeat(5) })
        assertTrue(parts.cut.isEmpty() && parts.blocks.size > 5)
        assertTrue("pokračování 600 " in parts.blocks.last())
        // continuation lines keep none of the item's indent: it would make code of them
        assertTrue(parts.blocks.drop(1).none { it.startsWith(" ") })
    }

    @Test fun linesThatOnlyLookLikeDefinitionsStay() {
        val parts = splitWikiDocument("Text [a][použitá].\n\n[wifi]: heslo123\n\n[INFO]: start\n\n- [x]: y\n\n[použitá]: /doc/a\n\n[dlouhá]: /" + "a".repeat(2_500))
        val all = parts.blocks.joinToString("\n") { drawn(it) }
        for (kept in listOf("wifi]: heslo123", "INFO]: start", "x]: y", "dlouhá]: /aaa")) assertTrue(kept in all, "$kept in $all")
        assertTrue("[a](/doc/a)" in all && "použitá]" !in all, all)
        // defined inside a quote, used outside
        assertTrue("[a](/doc/q)" in splitWikiDocument("[a][q]\n\n> [q]: /doc/q").blocks.first())
    }

    @Test fun noticesThatAreNotClosedAndCodeOnOneLine() {
        val open = splitWikiDocument(":::info\nuvnitř\n\nvenku\n\n## Dál")
        assertEquals(listOf("> uvnitř", "venku", "## Dál"), open.blocks)
        val one = splitWikiDocument("```kód```\n\n:::tip\n## Uvnitř\ntext\n:::")
        assertTrue(one.blocks.last().startsWith("> ## Uvnitř"), one.blocks.last())
        assertEquals(listOf("Uvnitř"), one.headings.map { it.text })
        assertEquals(one.blocks.lastIndex, headingBlock(one, "Uvnitř"))
    }

    @Test fun aQuoteIsNotCutInsideItsCode() {
        val code = listOf("```") + (1..200).flatMap { listOf("řádek $it kódu", "") } + "```"
        val parts = splitWikiDocument((List(60) { "slovo $it a ještě" } + code).joinToString("\n") { "> $it" })
        assertEquals(1, parts.blocks.count { "```" in it })
    }

    @Test fun aListWrittenOnesStaysWrittenOnesAcrossCuts() {
        val parts = splitWikiDocument((1..300).joinToString("\n") { "1. položka " + "slovo ".repeat(5) })
        assertTrue(parts.blocks.size > 3)
        assertTrue(parts.blocks.flatMap { it.lines() }.all { it.startsWith("1. položka") })
    }

    @Test fun linksAndImagesOverTwoLinesInAListOrAQuote() {
        val forms = listOf(
            "![obrázek\n   schématu](/x.png)",
            "[odkaz\n   dva](/x)",
            "[![obrázek\n   schématu](/x.png)](/y)",
            "[odkaz\n   dva][r]\n\n[r]: /x",
            "![obrázek\n   schématu][r]\n\n[r]: /x.png",
            "[odkaz][r]\n\n[r]: /x\n   \"název odkazu\"",
        )
        for (form in forms) for (quote in listOf("", "> ")) {
            val md = "1. x\n1. $form".lines().joinToString("\n") { quote + it }
            val drawn = splitWikiDocument(md).blocks.joinToString("\n")
            assertTrue(drawn.contains("obrázek") || drawn.contains("odkaz"), "$md\n$drawn")
        }
    }

    @Test fun aRemovedDefinitionLeavesTheTextAfterItText() {
        for (md in listOf(
            "viz [r]\n\n[r]: /x\n    pokračování", "[r]: /x\n    pokračování\n\nviz [r]", "viz [r], [s]\n\n[r]: /x\n[s]: /y\n    pokračování",
        )) {
            val parts = splitWikiDocument(md)
            val all = parts.blocks.joinToString("\n\n")
            assertTrue("pokračování" in all && "pokračování" !in inCodeText(all), "$md\n$all")
        }
        // a blank line goes with it, code of its own stays code
        assertEquals("a [r](/x)\n\nb", splitWikiDocument("a [r]\n\n[r]: /x\n\nb").blocks.joinToString("\n\n"))
        val code = splitWikiDocument("a [r]\n\n[r]: /x\n\n    kód").blocks.joinToString("\n\n")
        assertTrue("kód" in inCodeText(code), code)
    }

    @Test fun aFallbackIsLoggedByItsClassOnly() {
        val lines = ArrayList<String>()
        val before = FileLogger.platformLog
        FileLogger.platformLog = { _, _, message, _ -> lines += message }
        try {
            splitWikiSafely("tajný text", { throw IllegalStateException("tajný text") })
        } finally {
            FileLogger.platformLog = before
        }
        assertTrue(lines.any { "IllegalStateException" in it } && lines.none { "tajný" in it }, "$lines")
    }

    @Test fun aSplitterThatThrowsStillGivesTheText() {
        val md = "# Nadpis\n\n1. první\n" + "slovo ".repeat(2_000) + "\nkonec"
        val broken: (String) -> WikiParts = { throw IndexOutOfBoundsException("splitter") }
        val byLines = splitWikiSafely(md, broken).blocks.joinToString("\n")
        assertTrue("první" in byLines && "konec" in byLines)
        val plain = splitWikiSafely(md, broken, broken)
        val all = plain.blocks.joinToString("\n")
        assertTrue("# Nadpis" in all && "1. první" in all && "konec" in all)
        assertTrue(plain.blocks.all { b -> b.length <= 2_100 && b.lines().all { it.startsWith("    ") } })
        assertEquals(2_000, Regex("slovo").findAll(all.replace("\n    ", "")).count())
    }

    @Test fun aWideHeaderIsNotCopiedAndACutLineSaysSo() {
        val head = "h".repeat(3_000)
        val table = splitWikiDocument("| $head |\n|---|\n" + (1..120).joinToString("\n") { "| $it |" })
        assertEquals(1, table.blocks.count { head in it })
        assertEquals(120, table.tables.values.first().rows.size)
        val long = splitWikiDocument("před\n\n" + "slovo ".repeat(4_000) + "\n\npo")
        assertEquals(setOf(1), long.cut)
        assertEquals("po", long.blocks.last())
    }
}
