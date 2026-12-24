package com.clauderemote.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [parseMarkdownTable] decides what each cell of a chat table says. It exists
 * because the card used to split rows itself, on every `|` and with its own
 * emphasis stripper — so a cell containing an escaped `\|` shifted the rest of
 * the row one column right, and a link rendered as raw `[text](url)` in the
 * grid. The clipboard path ([MarkdownTables.splitCells]) already got both
 * right; these tests pin the card to that one implementation.
 */
class MarkdownTableCellsTest {

    @Test
    fun headerAndBodyAreTakenFromAroundTheDelimiterRow() {
        val raw = "| name | size |\n|---|---:|\n| a.txt | 12 |\n| b.txt | 7 |"
        val t = parseMarkdownTable(raw)
        assertEquals(listOf("name", "size"), t.header)
        assertEquals(listOf(listOf("a.txt", "12"), listOf("b.txt", "7")), t.body)
    }

    @Test
    fun anEscapedPipeStaysInsideItsCellInsteadOfShiftingTheRow() {
        // `a \| b` is ONE cell holding "a | b" — splitting on it moved every
        // later cell one column to the right.
        val raw = "| cmd | note |\n|---|---|\n| rg a \\| wc | counts |"
        val t = parseMarkdownTable(raw)
        assertEquals(listOf(listOf("rg a | wc", "counts")), t.body)
    }

    @Test
    fun aLinkKeepsItsTextAndDropsItsUrl() {
        // A URL in a narrow phone column is noise; the raw markdown was worse.
        val raw = "| file | where |\n|---|---|\n| [App.kt](https://example.test/App.kt) | shared |"
        val t = parseMarkdownTable(raw)
        assertEquals(listOf(listOf("App.kt", "shared")), t.body)
    }

    @Test
    fun emphasisAndCodeMarkersAreStripped() {
        val raw = "| **what** | `how` |\n|---|---|\n| *fast* | __done__ |"
        val t = parseMarkdownTable(raw)
        assertEquals(listOf("what", "how"), t.header)
        assertEquals(listOf(listOf("fast", "done")), t.body)
    }

    @Test
    fun aTableWithoutADelimiterRowFallsBackToFirstRowAsHeader() {
        val raw = "| a | b |\n| c | d |"
        val t = parseMarkdownTable(raw)
        assertEquals(listOf("a", "b"), t.header)
        assertEquals(listOf(listOf("c", "d")), t.body)
    }

    @Test
    fun blankLinesAreIgnoredAndShortRowsAreKeptAsTheyAre() {
        // Padding short rows is the grid's job (numCols), not the splitter's.
        val raw = "| a | b | c |\n|---|---|---|\n\n| x |\n"
        val t = parseMarkdownTable(raw)
        assertEquals(listOf("a", "b", "c"), t.header)
        assertEquals(listOf(listOf("x")), t.body)
    }

    @Test
    fun emptyInputYieldsAnEmptyTableRatherThanThrowing() {
        val t = parseMarkdownTable("")
        assertEquals(emptyList(), t.header)
        assertEquals(emptyList(), t.body)
    }

    @Test
    fun codeIsLiteralAndStarsWithSpacesAreNotEmphasis() {
        assertEquals(
            listOf("__init__", "2 * 3 * 4", "src/** a test/**", "a_b__c__d", "a `b` c"),
            MarkdownTables.splitCells("| `__init__` | 2 * 3 * 4 | `src/**` a `test/**` | a_b__c__d | ``a `b` c`` |"),
        )
    }

    @Test
    fun emphasisAroundCodeAndLinksStillGoes() {
        assertEquals(listOf("a*b web", "x"), MarkdownTables.splitCells("| **`a*b` [web](https://e.test/_a_)** | [`x`](y) |"))
    }

    @Test
    fun aCellKeepsWhereItsLinksLead() {
        val pieces = MarkdownTables.inlinePieces("viz **[web](https://e.test/a_b_c)** a [f 1](<crfile:///tmp/f (1).pdf>) [t](u \"titul\") [nic]()")
        assertEquals(
            listOf(
                MarkdownTables.CellPiece("viz ", null), MarkdownTables.CellPiece("web", "https://e.test/a_b_c"),
                MarkdownTables.CellPiece(" a ", null), MarkdownTables.CellPiece("f 1", "crfile:///tmp/f (1).pdf"),
                MarkdownTables.CellPiece(" ", null), MarkdownTables.CellPiece("t", "u"),
                MarkdownTables.CellPiece(" ", null), MarkdownTables.CellPiece("nic", null),
            ),
            pieces,
        )
    }

    @Test
    fun codeInALinkTargetDoesNotShiftTheCodeAfterIt() {
        assertEquals(
            listOf(MarkdownTables.CellPiece("a", "`b`"), MarkdownTables.CellPiece(" a c", null)),
            MarkdownTables.inlinePieces("[a](`b`) a `c`"),
        )
    }

    @Test
    fun parenthesesInALinkTargetStay() {
        fun url(cell: String) = MarkdownTables.inlinePieces(cell).single().url
        assertEquals("https://cs.wikipedia.org/wiki/A_(b)", url("[x](https://cs.wikipedia.org/wiki/A_(b))"))
        assertEquals("/a_(b)_(c)/d", url("[x](/a_(b)_(c)/d \"titul\")"))
    }

    @Test
    fun anImageInACellIsItsNameAndPath() {
        assertEquals(listOf("snímek (/tmp/a.png)", "![x](y)"), MarkdownTables.splitCells("| ![snímek](/tmp/a.png) | `![x](y)` |"))
    }

    /** The name of a long target is cut; the cut may fall anywhere in or around the code in it. */
    @Test
    fun codeInALongImageTargetMayBeCutAnywhere() {
        for (before in 70..85) {
            val target = "/" + "a".repeat(before) + "`b`" + "c".repeat(40)
            val shown = target.replace("`", "").take(79) + "…"
            assertEquals("x ($shown) d", MarkdownTables.splitCells("| ![x]($target) `d` |").single(), "$before")
        }
    }

    @Test
    fun anImageTargetIsLiteral() {
        fun text(cell: String) = MarkdownTables.inlinePieces(cell).also { p -> assertTrue(p.all { it.url == null }, "$p") }.joinToString("") { it.text }
        assertEquals("x (/a/__init__.png)", text("![x](/a/`__init__`.png)"))
        assertEquals("x (/a/**b**.png) c", text("![x](/a/`**b**`.png) `c`"))
        assertEquals("x ([a](b))", text("![x](`[a](b)`)"))
        assertEquals("x (/a/__b__/c.png)", text("**![x](/a/__b__/c.png)**"))
    }
}
