package com.clauderemote.ui

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import com.mikepenz.markdown.utils.buildMarkdownAnnotatedString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.parser.MarkdownParser

/** What a message's inline text says once drawn: [ChatMarkdownFlavour] and [ChatMarkdownAnnotator] must not lose a character. */
class ChatMarkdownTest {
    /** The library puts a space on each side of inline code. */
    private fun drawn(markdown: String) = markdown.buildMarkdownAnnotatedString(
        TextStyle(), SpanStyle(), SpanStyle(), ChatMarkdownFlavour, ChatMarkdownAnnotator,
    ).text

    @Test fun aLoneTildeStays() {
        assertEquals("Trvá to ~5 minut, pak ~10 minut", drawn("Trvá to ~5 minut, pak ~10 minut"))
        assertEquals("smaž ~/tmp/x a  ~/kod  hned", drawn("smaž ~/tmp/x a `~/kod` hned"))
        assertEquals("x ~~ y", drawn("x ~~ y"))
        assertEquals("cca ~5 až 6~ kusů", drawn("cca ~5 až 6~ kusů"))
    }

    @Test fun strikethroughStillLosesItsMarkersOnly() {
        assertEquals("pryč zbytek", drawn("~~pryč~~ zbytek"))
        assertEquals("a ~ b", drawn("~~a ~ b~~"))
    }

    @Test fun dollarsStayWithEverythingBetweenThem() {
        assertEquals("stojí \$5 nebo \$10 měsíčně", drawn("stojí \$5 nebo **\$10** měsíčně"))
        assertEquals("\$5 a \$HOME a  \$PATH ", drawn("\$5 a \$HOME a `\$PATH`"))
        assertEquals("\$\$a\$\$", drawn("\$\$a\$\$"))
    }

    @Test fun tagsStayInTextAndInInlineCode() {
        assertEquals("Typ List<String> a  Map<K>  a <Foo/>", drawn("Typ List<String> a `Map<K>` a <Foo/>"))
        assertEquals("piš <a@b.cz>", drawn("piš <a@b.cz>"))
        assertEquals("https://a.cz/~u", drawn("<https://a.cz/~u>"))
    }

    @Test fun underscoresAndStarsStayWhatTheyWere() {
        assertEquals("viz  __init__  a  src/** ", drawn("viz `__init__` a `src/**`"))
        assertEquals("tučně kurzívou a _x", drawn("**tučně** *kurzívou* a _x"))
        assertEquals("a ** b", drawn("*a ** b*"))
        assertEquals("oboje", drawn("***oboje***"))
    }

    /** The file-link rewrite must not surface inside a tag, which is shown as its source. */
    @Test fun aLinkedPathInsideATagIsShownAsWritten() {
        val linked = linkifyRemoteFilePaths("x <a href=\"/tmp/a.pdf\">", setOf("/tmp/a.pdf"))
        assertTrue(REMOTE_FILE_SCHEME in linked, linked)
        assertEquals("x <a href=\"/tmp/a.pdf\">", drawn(linked))
        assertEquals("a /tmp/a (1).pdf b", withoutRemoteFileLinks("a [/tmp/a (1).pdf](<crfile:///tmp/a (1).pdf>) b"))
    }

    @Test fun copiedHtmlKeepsTheDollarsToo() {
        val html = MarkdownHtml.toHtml("stojí \$5 nebo **\$10**")
        assertTrue("\$5 nebo <strong>\$10</strong>" in html, html)
    }

    @Test fun onlyARunOfOpenBracketsIsTooCostly() {
        assertTrue(tooCostlyForMarkdown("[".repeat(100_000)))
        assertTrue(tooCostlyForMarkdown("text\n\n" + "![".repeat(5_000)))
        assertFalse(tooCostlyForMarkdown("[a](b) ".repeat(20_000)))
        assertFalse(tooCostlyForMarkdown("[[1, 2], [3, 4]],\n".repeat(5_000)))
        assertFalse(tooCostlyForMarkdown("[x\n\n".repeat(5_000)))
    }

    /** Counts the characters a pattern looks at; unlike time, the count is the same on a busy machine. */
    private class Counted(private val s: String) : CharSequence {
        var reads = 0L
        override val length get() = s.length
        override fun get(index: Int): Char { reads++; return s[index] }
        override fun subSequence(startIndex: Int, endIndex: Int) = s.subSequence(startIndex, endIndex)
        override fun toString() = s
    }

    @Test fun theWorkOfThePatternsGrowsWithTheTextOnly() {
        val patterns = mapOf(
            "MARKDOWN_LINK" to MARKDOWN_LINK, "AUTOLINK" to AUTOLINK, "IMAGE" to InlineImages.IMAGE, "table LINK" to MarkdownTables.LINK,
        )
        for ((name, pattern) in patterns) for (run in listOf("[", "![", "<", "[a](", "![a](", "[a](b ", "[a](b(", "[a](<b", "[a](()")) {
            fun reads(times: Int) = Counted(run.repeat(times)).also { pattern.findAll(it).count() }.reads
            val small = reads(2_000)
            val large = reads(8_000)
            // Four times the text; a quadratic search would read sixteen times as much.
            assertTrue(large <= small * 5, "$name over $run…: $small, then $large")
        }
    }

    @Test fun bracketsWithoutADefinitionAreText() {
        for (s in listOf("m[0][1] a pole[2] [3], viz [4][5]", "regex [a-z][0-9]", "a[0] [x]", "x ![a][b]")) assertEquals(s, drawn(s))
    }

    @Test fun aReferenceWithADefinitionIsStillALink() {
        val s = "viz [text][1] a m[0][1]\n\n[1]: https://e.test/x"
        val paragraph = MarkdownParser(ChatMarkdownFlavour).buildMarkdownTreeFromString(s).children.first()
        assertEquals("viz text a m[0][1]", s.buildMarkdownAnnotatedString(paragraph, TextStyle(), SpanStyle(), SpanStyle(), ChatMarkdownAnnotator).text)
    }

    @Test fun anImageThatIsNotShownSaysWhatAndWhere() {
        assertEquals("viz Schéma (/tmp/a.png)", drawn("viz ![Schéma](/tmp/a.png)"))
        assertEquals("/tmp/a b.png", drawn("![](</tmp/a b.png>)"))
    }

    @Test fun copiedHtmlKeepsLinesThatLookLikeDefinitions() {
        val html = MarkdownHtml.toHtml("Výpis:\n\n[INFO]: <start>\n\nviz [a][1]\n\n[1]: https://e.test/x")
        assertTrue("<p>[INFO]: &lt;start&gt;</p>" in html, html)
        assertTrue("href=\"https://e.test/x\"" in html && "[1]" !in html, html)
        val index = MarkdownHtml.toHtml("m[0][1] <x> [a][b]\n\n[1]: x")
        assertTrue("m[0][1]" in index && "[a][b]" in index && "<p>[1]: x</p>" in index, index)
    }

    @Test fun listNumbersAreThoseOfTheSource() {
        fun numbers(text: String, vararg source: String) =
            listNumbers(text).let { h -> source.mapIndexed { i, s -> h.transform(MarkdownTokenTypes.LIST_NUMBER, s, i) } }
        assertEquals(listOf("5. ", "6. "), numbers("5. a\n6. b", "5. ", "6. "))
        assertEquals(listOf("3) "), numbers("3) a", "3) "))
        assertEquals(listOf("1. ", "2. ", "3. "), numbers("1. a\n1. b\n1. c", "1. ", "1. ", "1. "))
        assertEquals(listOf("0. ", "1. ", "2. "), numbers("0. a\n1. b\n2. c", "0. ", "1. ", "2. "))
    }

    @Test fun onlyVeryDeepNestingIsTooCostly() {
        assertTrue(tooCostlyForMarkdown("- ".repeat(60) + "x"))
        assertTrue(tooCostlyForMarkdown("text\n" + "> - ".repeat(300) + "x"))
        assertTrue(tooCostlyForMarkdown((0..60).joinToString("\n") { "  ".repeat(it) + "- W$it" }))
        assertTrue(tooCostlyForMarkdown("1. ".repeat(60) + "x"))
        // A quote is a markdown pass of its own, so it costs more of the stack than a list.
        assertTrue(tooCostlyForMarkdown("> ".repeat(20) + "x"))
        assertFalse(tooCostlyForMarkdown("- ".repeat(20) + "x"))
        assertFalse(tooCostlyForMarkdown("> ".repeat(12) + "x"))
        assertFalse(tooCostlyForMarkdown("- a\n  - b\n    1. c\n> citace\n> - d\n".repeat(1_000)))
        assertFalse(tooCostlyForMarkdown("-".repeat(100) + "\n" + "*".repeat(100)))
    }
}
