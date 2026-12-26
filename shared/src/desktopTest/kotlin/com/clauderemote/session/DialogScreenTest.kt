package com.clauderemote.session

import com.clauderemote.session.DialogFixtures.ansi
import com.clauderemote.session.DialogFixtures.kind
import com.clauderemote.session.DialogFixtures.view
import com.clauderemote.session.DialogView.Option
import com.clauderemote.session.DialogView.Permission
import com.clauderemote.session.DialogView.Question
import com.clauderemote.session.DialogView.Tab
import com.clauderemote.session.DialogView.Unknown
import com.clauderemote.session.DialogView.Why
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the card reads off the recorded dialogs of a real Claude Code. */
class DialogScreenTest {
    private val colours = listOf(Option(1, "Cervena", "Tepla", null), Option(2, "Modra", "Klidna", null), Option(3, "Zelena", "Svezi", null))

    @Test fun aPermissionShowsWhatIsToBeApproved() {
        assertEquals(
            Permission("Bash command", null, "Vytvor soubor", listOf("touch hotovo.txt && ls -la src"), "", "Do you want to proceed?"),
            view("bash"),
        )
        assertEquals(
            Permission("Edit file", null, "a.txt", listOf("1  jedna", "2 -dva", "2 +DVA", "3  tri"), "", "Do you want to make this edit to a.txt?"),
            view("edit"),
        )
        assertEquals(listOf(" 1 ahoj", " 2 svete"), assertIs<Permission>(view("write")).rows)
        assertEquals(listOf("url: https://example.com/x", "prompt: co tam je"), assertIs<Permission>(view("fetch")).rows)
    }

    @Test fun aLongerCommandComesWithoutItsBarAndWithWhatClaudeWarnsAbout() {
        val p = assertIs<Permission>(view("bash-script"))
        assertEquals(listOf("for f in a b c; do", "  echo \"\$f\"", "  touch \"\$f.txt\"", "done", "echo 1"), p.rows.take(5))
        assertEquals(14, p.rows.size)
        assertEquals("A variable in this command can't be checked before it runs", p.warning)
        assertEquals("Claude wants to search the web for: neco", assertIs<Permission>(view("search")).note, "a bar in front of a description")
    }

    @Test fun waitingPermissionsSayWhichOneThisIs() {
        val p = assertIs<Permission>(view("read-1-of-2"))
        assertEquals("Read file" to "1 of 2", p.title to p.queue)
        assertEquals(null, assertIs<Permission>(view("read")).queue)
    }

    @Test fun aQuestionShowsItsOptionsAndTheOwnAnswer() {
        assertEquals(Question("Barva", emptyList(), "Jakou barvu ma mit tlacitko?", colours, multi = false, ownAnswer = 4), view("question"))
        assertEquals(view("question"), view("question-in-plan-mode"), "the plan's path is no part of it")
        val typed = assertIs<Question>(view("question-own-answer-typed"))
        assertEquals(4 to null, typed.options.size to typed.ownAnswer, "what was typed in the terminal is an option like the others")
    }

    @Test fun wrappedRowsOfAQuestionAreJoinedAndTheDescriptionStaysApart() {
        val wide = assertIs<Question>(view("question-long"))
        assertEquals("Kterou variantu nasazeni chces pouzit, kdyz ma stara verze bezet dal vedle nove aspon tyden?", wide.question)
        assertEquals(wide, view("question-long-45"), "the same on a narrow terminal")
        assertEquals("Obe verze vedle sebe s postupnym prepinanim provozu mezi nimi", wide.options[0].label)
        assertEquals("Pomalejsi, ale da se kdykoli vratit zpatky bez ztraty dat a bez vypadku", wide.options[0].note)
    }

    @Test fun checkBoxesAndTheirState() {
        fun boxes(name: String) = assertIs<Question>(view(name)).let { q -> q.options.map { it.label to it.checked } }
        assertEquals(listOf("Android" to false, "Desktop" to false, "Wear" to false), boxes("many"))
        assertEquals(listOf("Android" to true, "Desktop" to false, "Wear" to true), boxes("many-checked"))
        val q = assertIs<Question>(view("many"))
        assertTrue(q.multi)
        assertEquals(null, q.ownAnswer, "an own answer among check boxes is left to the terminal")
    }

    @Test fun severalQuestionsShowTheirPlaceAndEndInAReview() {
        val names = listOf("Barva", "Platformy", "Termin")
        for ((i, name) in listOf("three-1", "three-2", "three-3").withIndex())
            assertEquals(names.mapIndexed { k, n -> Tab(n, answered = k < i, current = k == i) }, assertIs<Question>(view(name)).tabs, name)
        assertEquals(DialogView.Review(listOf("Barva" to "Modra", "Platformy" to "Android", "Termin" to "Not answered")), view("three-review"))
    }

    /** Y1: with ordinary names the tabs take two rows on a phone. */
    @Test fun tabsThatWrapBelongToTheHeader() {
        val names = listOf("Prihlaseni", "Databaze", "Nasazeni", "Testy")
        val q = assertIs<Question>(view("four-3-45"))
        assertEquals(names.mapIndexed { k, n -> Tab(n, answered = k < 2, current = k == 2) }, q.tabs)
        assertEquals("Jak nasadit?" to listOf("Rucne", "Samo"), q.question to q.options.map { it.label })
        assertEquals(DialogView.Review(names.zip(listOf("Heslem", "SQLite", "Rucne", "Ano"))), view("four-review-45"))
    }

    /** With no blank row under it the header is one row. */
    @Test fun aHeaderRightAboveTheQuestionIsOneRow() =
        assertEquals(view("question"), DialogScreen.parse(ansi("question").replaceFirst("\n\n", "\n"), kind("question")))

    /** Its text is the dialog's, not nothing below the rule with the session's name. */
    @Test fun anUnknownDialogAboveANamedRuleKeepsItsText() {
        for (rule in listOf("──── oprava chatu ─", " dlouhe jmeno pres celou lin… ─"))
            assertEquals(DialogScreen.unknown(ansi("bash"), Why.SHAPE), DialogScreen.unknown(ansi("bash").trimEnd('\n') + "\n" + rule, Why.SHAPE), rule)
    }

    @Test fun aPlanIsShownWhole() {
        assertEquals(DialogView.Plan("Plan tlacitka\n\n1. Zmenit barvu.\n2. Spustit testy."), view("plan"))
    }

    /** V8: its header says what it is, not its words. */
    @Test fun aQuestionThatReadsLikeAPermissionIsAQuestion() {
        val q = assertIs<Question>(view("question-like-a-permission"))
        assertEquals("Do you want to proceed?" to listOf("Yes", "No"), q.question to q.options.map { it.label })
    }

    @Test fun theInputBoxMeansNothingWaits() = assertEquals<DialogView>(DialogView.Gone, view("box"))

    @Test fun whatIsNotShownWholeOrNotKnownIsUnknown() {
        assertEquals(Why.CUT to true, assertIs<Unknown>(view("bash-cut")).let { it.why to it.refusable })
        assertEquals(Why.POINTER to true, assertIs<Unknown>(view("bash-pointer-in-description")).let { it.why to it.refusable })
        assertEquals(Why.SHAPE to false, assertIs<Unknown>(view("trust")).let { it.why to it.refusable }, "Escape there ends Claude")
        // the server read a permission and the screen that came with it says otherwise
        assertEquals(Why.SHAPE to true, assertIs<Unknown>(DialogScreen.parse(DialogFixtures.ansi("bash"), DialogFixtures.kind("bash").copy(count = 9))).let { it.why to it.refusable })
        assertTrue("touch x.txt" in assertIs<Unknown>(view("bash-pointer-in-description")).text, "its text is there to read")
    }

    /** Claude draws the dialog but not all of what it would do: refusing it is safe, approving it is not. */
    @Test fun aPermissionThatIsNotShownWholeCanOnlyBeRefused() {
        val written = assertIs<Permission>(view("write-withheld"))
        assertEquals("Create file" to Why.WITHHELD, written.title to written.noYes)
        assertTrue(written.rows.last().endsWith("… [+711 chars]"), written.rows.last())
        assertEquals(Why.WITHHELD, assertIs<Permission>(view("bash-withheld")).noYes)
        assertEquals(null to true, assertIs<Permission>(view("bash-twice")).let { it.noYes to it.repeats }, "two rows `done`")
        for ((said, why) in listOf("big" to Why.BIG, "pointer" to Why.POINTER, "something new" to Why.WITHHELD))
            assertEquals(why, assertIs<Permission>(DialogScreen.parse(DialogFixtures.ansi("bash"), DialogFixtures.kind("bash").copy(noYes = said))).noYes)
        for (n in listOf("bash", "bash-script", "write", "edit", "fetch", "read")) assertEquals(null, assertIs<Permission>(view(n)).noYes, n)
    }

    /** The dialog stands above the input box and Claude takes no answer: it is not gone. */
    @Test fun aHalfWrittenMessageLeavesTheDialogToTheTerminal() {
        val v = assertIs<Unknown>(view("bash-draft"))
        assertEquals(Why.DRAFT, v.why)
        assertTrue("touch hotovo.txt" in v.text && "pak jeste" !in v.text, v.text)
    }

    @Test fun aWrappedAnswerOfTheReviewIsWhole() = assertEquals<DialogView>(
        DialogView.Review(listOf("Vetev" to "Novy chat s kartami dialogu a historii ukolu", "Casti" to "Karty dialogu, Historie a seznam ukolu")), view("review-45"),
    )

    /** The server and the app read the same screen; where they differ in anything, no button is drawn. */
    @Test fun aReadingThatDiffersFromTheServersIsUnknown() {
        for (name in listOf("bash", "question", "many", "three-1", "three-review", "plan")) {
            val k = kind(name)
            for (other in listOf(k.copy(count = k.count + 1), k.copy(count = k.count - 1), k.copy(focus = k.focus + 1), k.copy(finish = if (k.finish == null) "Next" else null)))
                assertIs<Unknown>(DialogScreen.parse(ansi(name), other), "$name as $other")
        }
        assertIs<Unknown>(DialogScreen.parse(ansi("bash"), kind("question")))
        assertIs<Unknown>(DialogScreen.parse(ansi("question"), kind("bash")))
        assertIs<Unknown>(DialogScreen.parse(ansi("question"), kind("question").copy(name = "many")))
        assertIs<Unknown>(DialogScreen.parse(ansi("question"), kind("question").copy(tabs = true)))
    }

    @Test fun aQuestionIsOnlyWhatHasTheHeaderOfOne() {
        for (name in listOf("question", "three-1", "three-review")) {
            val other = ansi(name).replaceFirst("Ask", "Abc")
            assertTrue(other != ansi(name))
            assertIs<Unknown>(DialogScreen.parse(other, kind(name)), name)
        }
    }

    @Test fun coloursOfAnyThemeAreRead() {
        val light = ansi("question").replace("38;5;248", "38;2;102;102;102").replace("38;5;153", "34")
        assertEquals(view("question"), DialogScreen.parse(light, kind("question")))
    }
}
