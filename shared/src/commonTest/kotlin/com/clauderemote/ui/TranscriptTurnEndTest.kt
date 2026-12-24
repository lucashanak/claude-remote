package com.clauderemote.ui

import com.clauderemote.session.transcript.TranscriptEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Where a turn ends, what stays visible of it, and the strings read off a transcript. */
class TranscriptTurnEndTest {
    private fun prompt(id: String) = TranscriptEntry.UserPrompt(id, null, "prompt $id")
    private fun slash(id: String) = TranscriptEntry.SlashCommand(id, null, "model", "")
    private fun atext(id: String, isError: Boolean = false) =
        TranscriptEntry.AssistantText(id, null, "text $id", model = null, isError = isError)
    private fun tool(id: String, name: String = "Bash") =
        TranscriptEntry.ToolCall(id, null, toolUseId = id, name = name, inputSummary = "sum", fullInput = "{}")
    private fun result(id: String) = TranscriptEntry.ToolResult(id, null, id, "ok", false)
    private fun stop(id: String) = TranscriptEntry.SystemNote(id, null, "stop_hook_summary", "")
    private fun interrupted(id: String) = TranscriptEntry.SystemNote(id, null, "interrupted", "[Request interrupted by user]")
    private fun took(id: String, ms: Long) = TranscriptEntry.SystemNote(id, null, "turn_duration", "", ms)

    private fun render(entries: List<TranscriptEntry>, done: Boolean = true, expanded: (String) -> Boolean = { false }): List<RenderItem> {
        val answers = stopAnswerIds(entries)
        val shown = entries.filter { shouldShowEntry(it, showSystem = false, showThinking = false, pairedResultIds = emptySet()) }
        return buildRenderList(shown, computeTurnMeta(entries, answers), done, answerIds = answers, isExpanded = expanded)
    }

    // --- is Claude working ------------------------------------------------

    @Test
    fun whetherClaudeWorksIsReadOffTheEndOfTheTranscript() {
        val quiet = listOf(prompt("p"), atext("a"), stop("s"))
        val cases = listOf(
            "stop is last" to (quiet to false),
            "duration after the stop" to (quiet + took("d", 5) to false),
            "a new prompt" to (quiet + prompt("p2") to true),
            "a tool runs" to (quiet + prompt("p2") + tool("t") to true),
            "an API error ended the turn" to (quiet + prompt("p2") + atext("e", isError = true) + took("d", 5) to false),
            "Claude went on after an API error" to (quiet + prompt("p2") + atext("e", isError = true) + tool("t") to true),
            "the user interrupted a text" to (quiet + prompt("p2") + atext("b") + interrupted("i") to false),
            "the user interrupted a tool" to (quiet + prompt("p2") + tool("t") + result("t") + interrupted("i") to false),
            "a prompt after an interruption" to (quiet + prompt("p2") + interrupted("i") + prompt("p3") to true),
            "/model" to (quiet + slash("c") to false),
            "a skill: Claude's first record after the command" to (quiet + slash("c") + tool("t") to true),
            "no marker at all" to (listOf(prompt("p"), atext("a")) to null),
            "a command in a fresh session" to (listOf(slash("c")) to null),
            "no Stop hook, the turn ended in an error" to (listOf(prompt("p"), atext("e", isError = true)) to false),
            // Without a Stop hook nothing would ever turn a "true" off again.
            "no Stop hook, the turn after an interruption" to (listOf(prompt("p"), interrupted("i"), prompt("p2"), atext("a")) to null),
            "empty" to (emptyList<TranscriptEntry>() to null),
        )
        for ((name, case) in cases) assertEquals(case.second, transcriptWorking(case.first), name)
    }

    // --- several answers in one turn --------------------------------------

    @Test
    fun everyAnswerThatEndedAStopStaysVisible() {
        val entries = listOf(
            prompt("p"), tool("t1"), tool("t2"), atext("big"), stop("s1"), took("d1", 1000),
            tool("t3"), atext("note"), stop("s2"), took("d2", 2000),
            prompt("p2"), atext("z"), stop("s3"),
        )
        assertEquals(
            listOf(
                RenderItem.Single(prompt("p")),
                RenderItem.TurnSteps("p", steps = 2, durationMs = 1000, expanded = false),
                RenderItem.Single(atext("big"), isFinalAnswer = true),
                RenderItem.TurnSteps("big", steps = 1, durationMs = 2000, expanded = false),
                RenderItem.Single(atext("note"), isFinalAnswer = true),
                RenderItem.Single(prompt("p2")),
                RenderItem.Single(atext("z"), isFinalAnswer = true),
            ),
            render(entries),
        )
    }

    @Test
    fun aTextBeforeATurnGoesOnIsStillAStep() {
        // No stop marker right after it: an intermediate text, collapsed as before.
        val entries = listOf(prompt("p"), atext("mid"), tool("t"), atext("fin"), stop("s"), prompt("p2"))
        assertEquals(setOf("fin"), stopAnswerIds(entries))
        assertFalse(render(entries).any { it is RenderItem.Single && it.entry.id == "mid" })
    }

    @Test
    fun anErrorOrAToolBeforeAStopIsNoAnswer() {
        assertEquals(emptySet(), stopAnswerIds(listOf(prompt("p"), atext("e", isError = true), stop("s"))))
        assertEquals(emptySet(), stopAnswerIds(listOf(prompt("p"), atext("a"), tool("t"), stop("s"))))
        assertEquals(emptySet(), stopAnswerIds(listOf(prompt("p"), atext("half"), interrupted("i"), stop("s"))))
    }

    @Test
    fun anAnswerKeepsItsFrameWhileTheLiveTurnGoesOn() {
        val entries = listOf(prompt("p"), atext("big"), stop("s1"), tool("t1"), tool("t2"))
        assertEquals(
            listOf(
                RenderItem.Single(prompt("p")),
                RenderItem.Single(atext("big"), isFinalAnswer = true),
                RenderItem.ToolGroup(listOf(tool("t1"), tool("t2"))),
            ),
            render(entries, done = false),
        )
    }

    @Test
    fun aPieceOfStepsExpandsAloneAndASearchHitFindsIt() {
        val entries = listOf(
            prompt("p"), tool("t1"), atext("a1"), stop("s1"), tool("t2"), atext("a2"), stop("s2"),
            tool("t3"), interrupted("i"), tool("t4"), prompt("p2"),
        )
        val answers = stopAnswerIds(entries)
        val shown = entries.filter { shouldShowEntry(it, false, false, emptySet()) }
        val hiddenBy = mapEntryToTurn(shown, answers)
        for (id in listOf("t1", "t2", "t3", "t4")) {
            val items = render(entries) { it == hiddenBy[id] }
            val seen = items.filterIsInstance<RenderItem.Single>().map { it.entry.id }.filter { it.startsWith("t") }
            assertEquals(listOf(id), seen, "expanding the row that hides $id")
        }
        // A duplicate LazyColumn key is a hard crash.
        for (open in listOf(true, false)) {
            val keys = render(entries) { open }.map { itemKey(it) }
            assertEquals(keys.distinct(), keys)
        }
    }

    // --- an interruption --------------------------------------------------

    @Test
    fun anInterruptionIsShownWithoutTheSystemToggle() {
        assertTrue(shouldShowEntry(interrupted("i"), showSystem = false, showThinking = false, pairedResultIds = emptySet()))
    }

    @Test
    fun anInterruptedTurnKeepsItsLastTextAndSaysWhy() {
        // The text the user cut off is worth reading but is not the answer.
        val entries = listOf(prompt("p"), tool("t"), atext("half"), interrupted("i"), prompt("p2"))
        assertEquals(
            listOf(
                RenderItem.Single(prompt("p")),
                RenderItem.TurnSteps("p", steps = 1, durationMs = null, expanded = false),
                RenderItem.Single(atext("half")),
                RenderItem.Single(interrupted("i")),
                RenderItem.Single(prompt("p2")),
            ),
            render(entries),
        )
        // Interrupted in a tool: the line must not vanish among the steps.
        val inTool = render(listOf(prompt("p"), tool("t"), interrupted("i"), prompt("p2")))
        assertTrue(inTool.any { it is RenderItem.Single && it.entry.id == "i" }, "$inTool")
        // Live: no frame either.
        assertTrue(render(listOf(prompt("p"), atext("half"), interrupted("i"))).filterIsInstance<RenderItem.Single>().none { it.isFinalAnswer })
    }

    @Test
    fun aPlanIsNeverFoldedIntoAToolGroup() {
        val items = render(listOf(prompt("p"), tool("t1"), tool("plan", "ExitPlanMode"), tool("t2")), done = false)
        assertTrue(items.any { it is RenderItem.Single && it.entry.id == "plan" }, "$items")
    }

    // --- strings ----------------------------------------------------------

    @Test
    fun anAnswerWithQuotesInItIsReadWhole() {
        fun ask(s: String) = extractAskAnswers(s)
        val end = ". You can now continue with these answers in mind."
        assertEquals("a", ask("Your questions have been answered: \"Q1\"=\"a\"$end"))
        assertEquals("rekni \"ahoj\" hned, b", ask("Your questions have been answered: \"Q1\"=\"rekni \"ahoj\" hned\", \"Q2\"=\"b\"$end"))
        assertEquals("b, rekni \"ahoj\"", ask("Your questions have been answered: \"Q1\"=\"b\", \"Q2\"=\"rekni \"ahoj\"\"$end"))
        // No closing sentence, and the notes Claude Code adds after a value.
        assertEquals("a \"b\"", ask("The user answered: \"Q\"=\"a \"b\"\""))
        assertEquals("A, B", ask("answered: \"Q1\"=\"A\" selected preview:\n<b x=\"1\">, \"Q2\"=\"B\" user notes: \"n\"$end"))
        assertEquals("", ask("The user doesn't want to proceed"))
    }

    @Test
    fun theSearchIgnoresCaseAndAccents() {
        fun hit(text: String, q: String) = entryMatchesQuery(TranscriptEntry.UserPrompt("p", null, text), q)
        assertTrue(hit("Kam mám regál", "Kam mam"))
        assertTrue(hit("kam mam", "MÁM"))
        assertTrue(hit("PŘÍLIŠ žluťoučký kůň úpěl ďábelské ódy", "prilis zlutoucky kun upel dabelske ody"))
        assertTrue(hit("Zu\u030Clutou\u010D", "zulutouc"), "an accent as its own character")
        assertTrue(hit("aaab", "aab"))
        assertFalse(hit("Kam mám", "mim"))
        assertFalse(hit("konec ma", "mam"))
        val call = TranscriptEntry.ToolCall("t", null, "t", "Bash", "ls", "{\"command\": \"ls dům\"}")
        assertTrue(entryMatchesQuery(call, "dum"))
    }

    @Test
    fun aHitInAPairedResultBelongsToItsCall() {
        val r = TranscriptEntry.ToolResult("r", null, "t2", "radek\nhledané slovo", false)
        val shown = listOf(prompt("p"), tool("t1"), tool("t2").copy(id = "call"), atext("a"))
        assertEquals(listOf("call"), searchHits(shown, mapOf("t2" to r), "hledane"))
        assertEquals(emptyList(), searchHits(shown, emptyMap(), "hledane"))
        // A result without its call is shown, and found, by itself.
        assertEquals(listOf("r"), searchHits(listOf(prompt("p"), r), mapOf("t2" to r), "hledane"))
    }

    @Test
    fun anImageBecomesItsDescriptionAndPath() {
        val text = imagesAsText("Navrh\n![obrazovka](/tmp/a.png)\n![](/tmp/b.png)\nkonec ![x](/tmp/c.png)")
        assertEquals(listOf("Navrh", "obrazovka (/tmp/a.png)", "/tmp/b.png", "konec x (/tmp/c.png)"), text.lines().filter { it.isNotBlank() })
        assertEquals("bez obrazku", imagesAsText("bez obrazku"))
    }

    @Test
    fun aCommandIsFoundTheWayItIsShown() {
        fun hit(name: String, q: String) = entryMatchesQuery(TranscriptEntry.SlashCommand("c", null, name, "now"), q)
        assertTrue(hit("model", "/model now"))
        assertTrue(hit("!git status", "!git status now"))
        assertFalse(hit("!git status", "/!git"))
    }

    @Test
    fun aTimeGapAcrossMidnightNamesTheDay() {
        fun gap(from: String, to: String) = insertTimeGaps(
            listOf(from, to).mapIndexed { i, ts -> RenderItem.Single(TranscriptEntry.UserPrompt("p$i", ts, "x")) },
        ).filterIsInstance<RenderItem.TimeGap>().single().label
        // 48 h apart is another day in every zone; the date itself is the local one.
        val to = "2024-03-01T12:00:00.000Z"
        assertEquals("2024-03-01 " + formatTimestamp(to).take(5), gap("2024-02-28T12:00:00.000Z", to))
        assertEquals(5, gap("2024-02-29T12:00:00.000Z", "2024-02-29T12:40:00.000Z").length)
    }

    @Test
    fun aPlanIsReadFromItsInput() {
        assertEquals("# Plan\nstep", parsePlanInput("""{"plan": "# Plan\nstep", "x": 1}"""))
        for (bad in listOf("", "{}", """{"plan": ""}""", """{"plan": {}}""", "[1]", "{")) assertEquals(null, parsePlanInput(bad), bad)
    }
}
