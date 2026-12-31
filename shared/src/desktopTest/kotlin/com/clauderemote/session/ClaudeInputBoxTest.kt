package com.clauderemote.session

import com.clauderemote.session.service.crp.CrpGolden
import com.clauderemote.session.service.crp.codec.CrpSee
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Over every screen recorded from the real Claude Code (`crd/internal/input/testdata/screens`), as the platforms read it: the whole of it. */
class ClaudeInputBoxTest {
    private val dir = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .map { File(it, "crd/internal/input/testdata/screens") }.first { it.isDirectory }

    private fun snap(rows: List<String>, cursor: Int = rows.indexOfLast { it.startsWith("❯\u00a0") }, cols: Int = 120) =
        ScreenStateSnapshot(rows.map { RowSnapshot(it.padEnd(cols), BooleanArray(maxOf(cols, it.length))) }, cols, cursor)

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

    private val noBox = setOf(
        "ask_question", "ask_question_own_answer", "help_panel", "model_dialog", "narrow_ask_question_10x40", "narrow_ask_question_10x5",
        "narrow_edit_file_10x5", "narrow_edit_file_24x10", "narrow_help_panel_24x10", "narrow_model_dialog_10x5", "narrow_permission_10x40",
        "narrow_permission_10x5", "narrow_permission_15x30", "narrow_permission_24x10", "permission", "permission_again", "small_permission",
        "transcript_view", "trust_folder", "v2_1_339_permission",
    )

    /** The daemon's test has the same list (`crd/internal/tmuxgate/box_test.go`). */
    @Test fun theBoxIsShownOnEveryScreenThatHasIt() {
        val names = dir.list()!!.map { it.removeSuffix(".txt") }.sorted()
        assertEquals(noBox.sorted(), names.filterNot { ClaudeInputBox.shown(snap(rows(it), cursor(it))) })
    }

    /** What is said of a dialog: the daemon's test (`dialogs`) looks for the same rows in the same screens. */
    private val dialogs = mapOf(
        "ask_question" to "Ask Colour\nWhich colour\n1 Red\nwarm\n2 Blue\ncold", "ask_question_own_answer" to "Ask Colour\nWhich colour\n1 Red\nwarm\n2 Blue\ncold",
        "model_dialog" to "Select model\nYour pick is the default for new sessions For other models use model",
        "permission" to "Bash command\nmake file\ntouch srv demo APPROVED\nDo you want to proceed",
        "permission_again" to "Bash command\nmake file\ntouch srv demo APPROVED\nDo you want to proceed",
        "small_permission" to "touch srv demo x\nchpad b6 go APPROVED\nDo you want to proceed\n2 Yes and", "v2_1_339_permission" to "Bash command\nmake file\ntouch srv demo APPROVED\nDo you want to proceed",
    )

    @Test fun whatIsSeenOnEveryScreen() {
        val seen = dir.list()!!.map { it.removeSuffix(".txt") }.associateWith { ClaudeInputBox.seen(snap(rows(it), cursor(it))) }
        assertEquals(noBox, seen.filterValues { it != CrpSee.BOX }.keys)
        assertEquals(dialogs.keys, seen.filterValues { it?.saw != null }.keys)
        for ((name, want) in dialogs) assertTrue(seen[name]!!.saw!!.startsWith(want), "$name ${seen[name]}")
        assertTrue(seen["permission"]!!.saw!!.endsWith("\n3 Yes and switch to auto mode auto mode handles these prompts for you"), "${seen["permission"]}")
        assertEquals(setOf("small_permission"), seen.filterValues { it?.partly == true }.keys, "its top edge is out of sight")
        assertTrue(seen.values.none { it?.saw != null && it.sum == null })
        assertEquals(seen["ask_question"], seen["ask_question_own_answer"], "the pointer and an answer of one's own")
        // no dialog that could be told: then the daemon lets nothing into one
        assertEquals(noBox - dialogs.keys, seen.filterValues { it == CrpSee.NONE }.keys)
    }

    /** The screens the client and the daemon must agree on. */
    @Test fun theSumIsTheDaemons() {
        val screens = CrpGolden.expect(CrpGolden.byNumber("70"))["screens"]!!.jsonArray.map { it.jsonObject }
        assertTrue(screens.size > 15)
        for (s in screens) {
            val rows = s["rows"]!!.jsonArray.map { it.jsonPrimitive.content }
            for (cols in listOf(0, 60)) {
                val seen = ClaudeInputBox.seen(snap(rows, 0, cols))
                assertEquals(s["sum"]!!.jsonPrimitive.contentOrNull, seen?.sum, s["note"].toString())
                if (seen?.sum != null) assertEquals(s["see"]!!.jsonPrimitive.content, seen.see, s["note"].toString())
            }
        }
    }

    /** What tmux holds as a letter and a mark an emulator draws as one letter: the same dialog, and no other one. */
    @Test fun aLetterAndItsMarksAreOneSign() {
        fun seen(text: String) = ClaudeInputBox.seen(snap(listOf(rule, " touch '$text' b", " ❯ 1. Yes", "   2. No"), 0))!!
        for ((apart, one) in listOf("e\u0301" to "é", "e\u0302\u0301" to "ế", "r\u030c" to "ř", "\u0438\u0306" to "й", "\u304b\u3099" to "\u304c", "a\u0323\u0301" to "ạ\u0301")) {
            assertEquals(seen(one).sum, seen(apart).sum, one); assertTrue(seen(one).sum != seen(apart.take(1)).sum, "$one without its marks")
            assertEquals("touch b", seen(apart).saw, "$one is no word of ASCII, drawn as one sign or as two")
        }
        val all = listOf("e", "é", "è", "ê", "ế", "ề", "ạ", "ạ\u0301", "a", "á", "r", "ř").map { seen(it).sum }
        assertEquals(all.size, all.toSet().size)
        assertEquals("touch b", seen("é").saw, "the daemon knows how tmux holds that row")
        // only marks are put to their letters, as `composed` of the daemon does it: NFC of the whole row makes a K of the sign of Kelvin
        assertEquals("touch 5 b", seen("5 \u212a").saw); assertEquals("touch a b", seen("a\u0334\u0301").saw)
    }

    @Test fun aDialogIsToldByWhatItAsks() {
        fun seen(vararg rows: String) = ClaudeInputBox.seen(snap(rows.toList(), 0))
        for (none in listOf(arrayOf("$ ls", "a 1. b", "$ "), arrayOf("❯ echo"), arrayOf("  1. a list", "$ "), arrayOf("  Esc to cancel"), arrayOf("text", "❯ 1. a message that was sent")))
            assertEquals(CrpSee.NONE, seen(*none), none.joinToString())
        assertNull(ClaudeInputBox.seen(snap(emptyList(), 0)))
        assertEquals(CrpSee.dialog("1", null), seen(rule, " ❯ 1. Yes"), "nothing to tell it by")
        val a = seen("old", rule, " Příkaz: rm -rf ./x", "╌╌╌", " Really?", " ❯ 1. Yes", "   2. No", " esc to cancel")!!
        assertEquals("P kaz rm rf x\nReally", a.saw)
        val b = seen("new", rule, " Příkaz: rm -rf ./x", "╌╌╌", " Really?", "   1. Yes", " ❯ 2. No", " esc to cancel")!!
        assertEquals(a, b, "another option")
        // the second bar takes what fits, from below; the sum is of all rows
        val many = Array(24) { "row $it" }
        val long = seen(rule, *many, " ❯ 1. Yes", "   2. No")!!
        assertEquals((8..23).map { "row $it" }, long.saw!!.lines())
        many[0] = "row z"; val other = seen(rule, *many, " ❯ 1. Yes", "   2. No")!!
        assertEquals(long.saw, other.saw); assertTrue(long.sum != other.sum && other.sum != null)
        val saw = ClaudeInputBox.seen(snap(listOf(rule) + List(8) { "$it " + "w".repeat(300) } + " ❯ 1. Yes", 0, 400))!!.saw!!
        assertEquals(3, saw.lines().size); assertTrue(saw.startsWith("5 "))
        assertTrue(seen(*many, " ❯ 1. Yes")!!.let { it.partly && it.sum != null }, "its top edge is out of sight")
        // Yes is left out of the bar: Tab makes a text field of it, and the next key may already be in it
        val asked = arrayOf(rule, " Bash command", " Do you want to proceed?")
        val plain = seen(*asked, " ❯ 1. Yes", "   2. Yes, and always", "   3. No")!!
        assertEquals("Bash command\nDo you want to proceed\n2 Yes and always", plain.saw)
        for (own in listOf(arrayOf(" ❯ 1. Yes, and tell Claude what to do next"), arrayOf(" ❯ 1. Yes, 1 2"), arrayOf("   1. Yes, a long", "      one"))) {
            assertEquals(plain, seen(*asked, *own, "   2. Yes, and always", " ❯ 3. No, never"), own.joinToString())
        }
    }

    /** Where a digit is a part of the user's own words; the rest is for the daemon and stays the same. */
    @Test fun thePointerOnTheUsersOwnWords() {
        val words = dir.list()!!.map { it.removeSuffix(".txt") }.filter { ClaudeInputBox.seen(snap(rows(it), cursor(it)))?.words == true }
        assertEquals(listOf("ask_question_own_answer"), words)
        fun words(vararg rows: String) = ClaudeInputBox.seen(snap(listOf(rule, " Do it?") + rows, 0))!!.words
        val two = "   2. Yes, and always allow"
        assertTrue(words("   1. Yes", two, " ❯ 3. No, zmen 2")); assertTrue(words(" ❯ 1. Yes, and then", "      2", two, "   3. No"))
        assertFalse(words("   1. Yes", two, " ❯ 3. No"), "a digit answers here"); assertFalse(words("   1. Yes", " ❯ 2. Yes, and always allow", "   3. No"))
        assertFalse(words("   1. Yes, and then", " ❯ 2. No, but", "   3. No")); assertFalse(words("   1. Yes, and then", " ❯ 2. Yes, always", "   3. No"))
        val plan = arrayOf("     1. Yes, and use auto mode", "     2. Yes, by hand", "   ❯ 3. ano", "", "   ctrl+g to edit in", "   VS Code")
        assertTrue(words(*plan)); assertFalse(words("   ❯ 1. Yes, and use auto mode", "     2. Yes, by hand", "     3. ano", "   ctrl+g to edit in VS Code"))
        assertFalse(words("  ❯ 1. Submit", "    2. Cancel")); assertFalse(words("    1. Submit", "  ❯ 2. Cancel"), "no field of its own")
        assertFalse(words("   1. Yes", " ❯ 2. No", " ctrl+g to edit in VS Code"))
        assertFalse(words("     ctrl+g to edit in VS Code", "     1. Keep", "   ❯ 2. Cancel", "", "   esc to cancel"), "said by the question, not below it")
        // "No, and tell Claude …" of a page is no field: a digit answers there, an Enter says no
        val page = arrayOf("   1. Yes", "   2. Yes, and don't ask again for example.com", " ❯ 3. No, and tell Claude what to do differently")
        assertFalse(words(*page, "", " enter to confirm · esc to cancel")); assertFalse(words(*page, " ↑ 8 more lines", " Enter to confirm · Esc to cancel"))
        assertFalse(words(*page), "the row below out of sight"); assertFalse(words(" ❯ 1. No, and tell Claude what to", "      do differently"), "wrapped")
        for (hint in listOf(" esc to cancel", " Esc to cancel")) assertTrue(words(*page, "", hint), "Tab has made a field of it")
        page[2] = " ❯ 3. No, and tell Claude 2"; assertTrue(words(*page), "his own words, whatever stands below")
    }

    /** The name of the session over the whole upper rule: the screens of `InputBoxAwkTest`, which reads the colours as well. */
    @Test fun theNameInTheUpperRule() {
        val onlyColours = setOf("text that ends like the rule, in the colour of text", "text above in another colour", "text above, no colours at all",
            "name, the closing rule in the default colour after 39", "name, the closing rule in the default colour after 0", "rules in the default colour after 39")
        val json = generateSequence(dir) { it.parentFile }.map { File(it, "tools/jarvis/fixtures/input-box.json") }.first { it.isFile }
        for (v in Json.parseToJsonElement(json.readText()).jsonArray.map { it.jsonObject }) {
            val name = v["name"]!!.jsonPrimitive.content
            val rows = v["screen"]!!.jsonPrimitive.content.replace(Regex("\u001b\\[[0-9;]*m"), "").lines()
            val want = v["box"]!!.jsonPrimitive.boolean || name in onlyColours
            assertEquals(want || name == "plain rule, no lower rule", ClaudeInputBox.shown(snap(rows, cols = 0)), "shown: $name") // its box may be cut off below
            assertEquals(want, ClaudeInputBox.takesText(snap(rows, cols = 0)), "takesText: $name")
        }
    }

    /** From use (27. 12. 2026): a long name and a numbered list in the answer above it were taken for a dialog. */
    @Test fun aListAboveTheBoxOfALongName() {
        val name = " Another Claude session sent a message: <t… ─"
        val list = listOf("● Pick one:", "", "  1. First thing", "  2. Second thing", "")
        val box = listOf(name, "❯\u00a0", rule, "  ⏸ manual mode on")
        val dialog = listOf(rule, " Bash command", " Do you want to proceed?", " ❯ 1. Yes", "   2. No", "", " esc to cancel", name)
        fun takes(rows: List<String>, cursor: Int = rows.indexOfLast { it.startsWith("❯\u00a0") }) = ClaudeInputBox.takesText(snap(rows, cursor))
        assertTrue(takes(list + box)); assertEquals(CrpSee.BOX, ClaudeInputBox.seen(snap(list + box)))
        assertFalse(takes(list + dialog, 8)); assertTrue(ClaudeInputBox.seen(snap(list + dialog, 8))!!.sum != null)
        assertFalse(takes(list + box + dialog, 12), "an answer that looks like the box above a dialog")
        assertTrue(ClaudeInputBox.seen(snap(list + box + dialog, 12))!!.sum != null)
        assertFalse(takes(list + "  You can answer in a moment" + "" + box), "a dialog put aside")
        assertFalse(takes(listOf(rule) + list + box), "a panel above the box: its rule must be a whole one, and it counts")
        assertFalse(takes(list + name + box.drop(1).dropLast(2)), "no lower rule")
    }

    @Test fun theShownBoxMayBeTallClippedOrOfAShell() {
        fun shown(screen: List<String>, cursor: Int) = ClaudeInputBox.shown(snap(screen, cursor))
        val tall = listOf("text", rule, "❯\u00a0a", "  b", "  c", "  d", "  e", rule, "  hint")
        for (row in -1..8) assertEquals(row in 2..6, shown(tall, row), "the cursor in row $row")
        assertTrue(shown(listOf(rule, "!\u00a0ls", rule), 1))
        val clipped = listOf("─── ↑ 14 more ───", "  a", "  b", rule)
        for (row in 0..3) assertEquals(row in 1..2, shown(clipped, row), "clipped, the cursor in row $row")
        assertFalse(shown(listOf(rule, "❯ a", rule), 1), "a plain space")
        assertFalse(shown(listOf(rule, "❯\u00a0", rule, "Delete? [y/N] "), 3), "the cursor below it")
        assertFalse(shown(emptyList(), 0))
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
        assertTrue(ClaudeInputBox.takesText(snap(listOf(rule, "❯\u00a0", rule) + List(30) { "" }, 1)), "high on a tall screen")
    }

    @Test fun aDialogBelowTheBoxOrPutAsideAboveItIsANo() {
        for (row in listOf("  1. Yes", "❯ 1. Yes", "  Enter to confirm · Esc to cancel", "▔▔▔▔▔▔", " ↓ 9 more lines"))
            assertFalse(box("❯\u00a0", below = listOf("", row)), row)
        assertFalse(box("❯\u00a0", below = listOf(" esc to", " cancel")), "wrapped")
        val notices = listOf(" one", " two", " three")
        val plan = "Claude has a question for you. It shows once you send or clear what you're typing."
        for (width in listOf(100, 24, 10)) {
            val wrapped = plan.split(" ").fold(listOf("")) { rows, w -> if (rows.last().length + w.length < width) rows.dropLast(1) + "${rows.last()} $w" else rows + " $w" }
            assertFalse(box("❯\u00a0", above = wrapped + notices), "a plan put aside, $width columns: ${wrapped.size} rows")
        }
        assertTrue(box("❯\u00a0", above = listOf(" Claude has a question for you. It is a hard one.")))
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
