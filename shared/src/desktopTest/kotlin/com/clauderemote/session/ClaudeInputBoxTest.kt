package com.clauderemote.session

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Over every screen recorded from the real Claude Code (`crd/internal/input/testdata/screens`), as the platforms read it: 16 rows. */
class ClaudeInputBoxTest {
    private val dir = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .map { File(it, "crd/internal/input/testdata/screens") }.first { it.isDirectory }

    private fun snap(rows: List<String>, cursor: Int = rows.indexOfLast { it.startsWith("❯\u00a0") }, cols: Int = 120) =
        ScreenStateSnapshot(rows.takeLast(16).map { RowSnapshot(it.padEnd(cols), BooleanArray(cols)) }, cols, cursor - maxOf(0, rows.size - 16))

    private fun lines(name: String) = File(dir, "$name.txt").readText().removeSuffix("\n").split("\n")

    /** The first line is of the recording; its last number is the row of the cursor. */
    private fun cursor(name: String) = lines(name).first().trimEnd(':').substringAfterLast(':').toInt()
    private fun rows(name: String) = lines(name).drop(1)
        .map { it.replace(Regex("\u001b\\[[0-?]*[ -/]*[@-~]|\u001b][^\u0007\u001b]*(\u0007|\u001b\\\\)"), "").filterNot { c -> c < ' ' } }

    private val takes = setOf(
        "after_ask", "empty", "idle_after_denied", "idle_answer_with_list", "idle_echo_of_numbered_message", "small_empty", "v2_1_339_empty",
        "working", "working_queued", "idle_answer_you_can_answer_in", "narrow_idle_answer_you_can_answer_in", "idle_answer_send_or_clear_your",
        "draft", "draft_3_rows", "draft_first_row_empty", "draft_marker_one_row", "draft_one_char_cursor_on_it", "draft_paste_marker",
        "draft_rule_text", "draft_slash_help", "draft_slash_menu", "empty_start",
    )

    @Test fun everyRecordedScreen() {
        val names = dir.list()!!.map { it.removeSuffix(".txt") }.sorted()
        assertEquals(emptySet(), takes - names.toSet())
        assertEquals(takes.sorted(), names.filter { ClaudeInputBox.takesText(snap(rows(it), cursor(it))) })
    }

    private val rule = "─".repeat(40)
    private fun box(vararg inside: String, above: List<String> = emptyList(), below: List<String> = listOf("  ⏸ manual mode on")) =
        ClaudeInputBox.takesText(snap(above + rule + inside + rule + below))

    @Test fun theBoxMustBeWholeAndLow() {
        assertTrue(box("❯\u00a0a", "  b", "  c"))
        assertFalse(box("❯\u00a0a", "  b", "  c", "  d"), "taller: the line above it may be out of sight")
        assertFalse(ClaudeInputBox.takesText(snap(listOf(rule, "❯\u00a0a", "  text"))), "no rule below")
        assertFalse(ClaudeInputBox.takesText(snap(listOf("text", "❯\u00a0a", rule))), "no rule above")
        assertFalse(ClaudeInputBox.takesText(snap(listOf("❯\u00a0a", rule))))
        assertFalse(ClaudeInputBox.takesText(snap(listOf("─── ↑ 14 more ───", "❯\u00a0a", rule))), "clipped")
        assertFalse(box("❯ a"), "an echo of a message, or a shell prompt")
        assertFalse(box("!\u00a0ls")); assertFalse(ClaudeInputBox.takesText(snap(emptyList())))
    }

    /** N1: a box printed as text, and what reads the keys stands somewhere else. */
    @Test fun theCursorMustBeInTheBox() {
        val screen = listOf("text", rule, "❯\u00a0a", "  b", rule, "", "Delete all files? [y/N] ")
        for ((row, _) in screen.withIndex()) assertEquals(row in 2..3, ClaudeInputBox.takesText(snap(screen, row)), "the cursor in row $row")
        assertFalse(ClaudeInputBox.takesText(snap(screen, -1)), "not known")
        assertFalse(ClaudeInputBox.takesText(snap(screen + rule + "❯\u00a0" + rule, 2)), "in another box than the lowest one")
        assertFalse(ClaudeInputBox.takesText(snap(List(14) { "" } + screen, 2)), "above the rows that are read")
    }

    @Test fun aDialogBelowTheBoxOrPutAsideAboveItIsANo() {
        for (row in listOf("  1. Yes", "❯ 1. Yes", "  Enter to confirm · Esc to cancel", "▔▔▔▔▔▔", " ↓ 9 more lines"))
            assertFalse(box("❯\u00a0", below = listOf("", row)), row)
        assertFalse(box("❯\u00a0", below = listOf(" esc to", " cancel")), "wrapped")
        val notices = listOf(" one", " two", " three")
        for (line in listOf(listOf(" You can answer in a moment"), listOf(" Send or clear your message to answer · ctrl+s to stash"),
            listOf(" You can", " answer in", " a moment"), listOf(" You can…"), listOf(" Send or clear your message to answer · ctr…"))) {
            assertFalse(box("❯\u00a0", above = line), "$line"); assertFalse(box("❯\u00a0", above = line + notices), "$line")
            if ("·" !in line.last()) assertTrue(box("❯\u00a0", above = line + notices + " four"), "$line: too far above, Claude's own text")
        }
        assertTrue(box("❯\u00a0", above = listOf(" You can answer in Czech")))
        val list = listOf("  1. Yes", " a new kind of line")
        assertFalse(box("❯\u00a0", above = listOf(rule) + list), "a panel above the box")
        assertTrue(box("❯\u00a0", above = list), "without its rule it is a list in Claude's answer")
    }
}
