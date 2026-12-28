package com.clauderemote.session.service

import com.clauderemote.session.DialogFixtures
import com.clauderemote.session.DialogView
import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The server's script of the dialog card in a real shell, sent as the app sends it, over a private tmux server whose pane shows the
 * recorded dialogs and reacts to keys as Claude Code 2.1.358 was measured to (`dialogs/tui.py`). It proves the script against that
 * stand-in only: the check against Claude itself is `tools/dialog-rig`.
 */
class DialogScriptShellTest {
    // short base: <dir>/tmux-<uid>/default must fit in sun_path
    private val root: File = Files.createTempDirectory(File("/tmp").toPath(), "dlg").toFile()
    private val home = File(root, "h").apply { mkdirs() }
    private val sock = File(root, "s").apply { mkdirs() }
    private val bin = File(root, "bin").apply { mkdirs() }
    private val log = File(root, "keys")
    init { File(DialogFixtures.dir, "box.ansi").copyTo(File(root, "box.ansi")) }
    private val events = File(home, ".cache/claude-remote/events").apply { parentFile.mkdirs() }
    private val answered = File(home, ".cache/claude-remote/answered")
    private val name = "claude-server-My Project"
    private val shims = System.getProperty("clauderemote.test.shimDir")
    private val b64 = java.util.Base64.getEncoder()

    @AfterTest fun tearDown() {
        sh("tmux kill-server 2>/dev/null; true")
        safeDeleteTree(root)
    }

    private fun sh(cmd: String, stdin: String = ""): String {
        val p = ProcessBuilder("bash", "-c", cmd).directory(home).redirectError(ProcessBuilder.Redirect.DISCARD).also {
            val env = it.environment()
            env.remove("TMUX"); env.remove("TMUX_PANE")
            env["TMUX_TMPDIR"] = sock.absolutePath
            env["HOME"] = home.absolutePath
            env["LANG"] = "C.UTF-8"
            // the shim that keeps the live server out of reach, then `bin/tmux` of a test, then the real one
            env["PATH"] = "$shims:${bin.absolutePath}:${env["PATH"]}"
        }.start()
        p.outputStream.use { it.write(stdin.toByteArray()) }
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(60, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("timeout: $cmd") }
        return out
    }

    private fun event(ev: String, atMs: Long, of: String = name) = "claude-remote-ev $ev ${b64.encodeToString(of.toByteArray())} $atMs 4242 "

    /** [screens]: fixtures, each drawn after the deciding key of the one before; `name=perm 5` also writes that hook event. */
    private fun pane(vararg screens: String, deaf: Boolean = false, width: Int = 100, first: String? = "perm 1") {
        events.writeText(if (first == null) "" else event(first.substringBefore(' '), first.substringAfter(' ').toLong()) + "\n")
        val shown = screens.joinToString(" ") { s ->
            val file = s.substringBefore('=').let { if (it.startsWith("/")) it else File(DialogFixtures.dir, "$it.ansi").absolutePath }
            val ev = s.substringAfter('=', "")
            "'" + file + (if (ev.isEmpty()) "" else "=" + event(ev.substringBefore(' '), ev.substringAfter(' ').toLong())) + "'"
        }
        val tui = File(DialogFixtures.dir, "tui.py").absolutePath
        sh("tmux -f /dev/null new-session -d -s '$name' -x $width -y 60 \"exec python3 -I '$tui' '$log' '$events' ${if (deaf) "deaf" else "-"} $shown\"")
        eventually("the pane draws") { sh("tmux capture-pane -p -t '=$name:'").let { "to cancel" in it || "esc …" in it || "esc to …" in it || "places not …" in it || "to answer" in it || "for shortcuts" in it } }
    }

    private fun eventually(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(50) }
        fail(what)
    }

    private fun send(script: String) = DialogScript.parse(sh(StdinScript.EXEC, String(StdinScript.stdin(script))))
    /** A busy machine may not answer within the script's 2 s for one call of tmux; a reading sends nothing, so it is asked again. */
    private fun read(): DialogScript.State = (1..5).firstNotNullOfOrNull { send(DialogScript.read(name)).state } ?: fail("not read")
    private fun DialogScript.State.does(act: DialogAct) = send(DialogScript.step(name, token, act))
    private fun keys(): List<String> = if (log.exists()) log.readLines() else emptyList()
    private fun marks() = answered.list().orEmpty().filter { !it.startsWith("lock-") }

    /**
     * Runs [then] (bash, `$T` = the real tmux) once, right before the first tmux call of the script that matches [glob] while [only] holds:
     * its arguments, and for `source-file` what it reads (`$in`).
     */
    private fun before(glob: String, then: String, only: String = "true") {
        File(bin, "tmux").delete() // the one of an earlier call
        val real = sh("type -ap tmux").lines().first { it.isNotEmpty() && !it.startsWith(shims) }
        File(bin, "tmux").apply {
            writeText(
                "#!/bin/bash\nT='$real'\nin=; case \"\$*\" in *source-file*) IFS= read -rd '' in;; esac\n" +
                    "case \"\$* \$in\" in $glob) if $only && mkdir '${root}/once' 2>/dev/null; then $then; fi;; esac\n" +
                    "case \"\$*\" in *source-file*) printf '%s' \"\$in\" | \"\$T\" \"\$@\"; exit \$?;; esac\nexec \"\$T\" \"\$@\"\n",
            )
            setExecutable(true)
        }
    }

    @Test fun everyRecordedDialogIsReadAsItWasOnTheRealClaude() {
        val names = DialogFixtures.names.filter { it != "trust" && it != "box" }
        for (n in names) {
            pane(n, width = if (n.endsWith("-45")) 45 else 100)
            val s = read()
            assertEquals(DialogFixtures.kind(n), s.kind, n)
            assertEquals(DialogFixtures.view(n), s.view, n)
            assertEquals("perm 1" to false, s.token.event to s.scrolled)
            assertEquals(s.token.print, read().token.print, "$n: the moving screen above it is no part of it")
            sh("tmux kill-session -t '=$name'")
        }
        assertTrue(keys().isEmpty(), "reading sends nothing")
    }

    @Test fun yesApprovesOnceAndTheSameAnswerNeverGoesAgain() {
        pane("bash")
        val card = read()
        val done = card.does(DialogAct.Yes)
        assertEquals(DialogOutcome.SENT, done.outcome)
        assertEquals(DialogView.Gone, done.state?.view)
        assertEquals(listOf("Enter 1"), keys())
        assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.Yes).outcome)
        assertEquals(listOf("Enter 1"), keys())
    }

    @Test fun yesGoesOnlyToADialogShownWholeWithItsOneTimeYesInFocus() {
        for (n in listOf("bash-cut", "bash-withheld", "write-withheld", "bash-draft", "bash-pointer-in-description", "question", "question-like-a-permission", "plan", "three-review", "many")) {
            pane(n)
            assertEquals(DialogOutcome.STALE, read().does(DialogAct.Yes).outcome, n)
            sh("tmux kill-session -t '=$name'")
        }
        pane("bash")
        val card = read()
        sh("tmux send-keys -t '=$name:' Down")
        eventually("moved") { keys() == listOf("Down") }
        assertEquals(DialogOutcome.FOCUS, card.does(DialogAct.Yes).outcome, "the pointer stands on the permanent one")
        assertEquals(listOf("Down"), keys())
        assertTrue(marks().isEmpty(), "an answer that did not go is not taken for given")
    }

    /** A Claude to come may offer something else in the first place. */
    @Test fun aPermissionWhoseFirstOptionIsNotAPlainYesIsLeftAlone() {
        val whole = File(DialogFixtures.dir, "bash.ansi").readText()
        val yes = "Yes\u001B[39m"; val no = "\u001B[39mNo\n"
        for ((i, changed) in listOf(whole.replaceFirst(yes, "Yes, always\u001B[39m"), whole.replace(no, "\u001B[39mLater\n")).withIndex()) {
            assertTrue(changed != whole)
            pane(File(root, "changed$i.ansi").apply { writeText(changed) }.absolutePath)
            val card = read()
            // an unknown one with a `No` can be refused
            assertEquals(listOf("no" to "shape", "none" to null)[i], card.kind.name to card.kind.noYes)
            assertEquals(DialogOutcome.STALE, card.does(DialogAct.Yes).outcome)
            assertTrue(keys().isEmpty())
            sh("tmux kill-session -t '=$name'")
        }
    }

    /**
     * Cut off so little that both its frames are still there. Made up: 2.1.358 draws the counter instead of the empty row above the
     * footer, where the options are not found anyway. The counter alone has to be enough.
     */
    @Test fun aPermissionThatLostOnlyItsTitleIsNotApproved() {
        fun rows(name: String) = File(DialogFixtures.dir, "$name.ansi").readText().trimEnd('\n').split('\n')
        val more = rows("bash-cut").single { "more lines" in it }
        val whole = rows("bash")
        pane(File(root, "cut.ansi").apply { writeText((whole.take(1) + whole.drop(3).dropLast(1) + more + whole.last()).joinToString("\n")) }.absolutePath)
        val card = read()
        assertEquals(DialogView.Why.CUT, assertIs<DialogView.Unknown>(card.view).why)
        assertEquals(DialogOutcome.STALE, card.does(DialogAct.Yes).outcome)
        assertTrue(keys().isEmpty())
    }

    /** `2` on a permission allows for good: no step of a question may touch one, and a plan is not approved from here. */
    @Test fun aStepOfAQuestionNeverTouchesAPermissionOrAPlan() {
        for (n in listOf("bash", "plan")) {
            pane(n)
            val card = read()
            for (act in listOf(DialogAct.Pick(1), DialogAct.Pick(2), DialogAct.Toggle(2), DialogAct.Say(4, "x"), DialogAct.Say(3, "x"), DialogAct.Done, DialogAct.Submit))
                assertEquals(DialogOutcome.STALE, card.does(act).outcome, "$n $act")
            assertTrue(keys().isEmpty(), "$n: ${keys()}")
            sh("tmux kill-session -t '=$name'")
        }
    }

    @Test fun anotherDialogOrANewerEventGetsNoKey() {
        pane("bash", "edit")
        val card = read()
        events.appendText(event("perm", 2) + "\n")
        val stale = card.does(DialogAct.Yes)
        assertEquals(DialogOutcome.STALE, stale.outcome, "the same screen, a newer event")
        assertEquals("perm 2", stale.state?.token?.event)
        assertEquals(DialogOutcome.STALE, card.does(DialogAct.No).outcome)
        events.writeText(event("perm", 1) + "\n")
        sh("tmux send-keys -t '=$name:' Enter")
        eventually("the next one") { "a.txt" in sh("tmux capture-pane -p -t '=$name:'") }
        val next = card.does(DialogAct.Yes)
        assertEquals(DialogOutcome.STALE, next.outcome, "the same event, another dialog")
        assertEquals("Edit file", assertIs<DialogView.Permission>(next.state?.view).title, "the reply holds the new one")
        assertEquals(listOf("Enter 1"), keys())
    }

    /** Somebody answers in the terminal between the last check and the key. */
    @Test fun aDialogThatTakesItsPlaceRightBeforeTheKeyGetsNone() {
        pane("bash", "bash-script")
        val card = read()
        before("*if-shell*Enter*", "\"\$T\" send-keys -t '=$name:' Enter; sleep 1")
        assertEquals(DialogOutcome.STALE, card.does(DialogAct.Yes).outcome)
        assertEquals(listOf("Enter 1"), keys(), "only the one from the terminal")
        assertTrue(marks().isEmpty())
    }

    @Test fun aScrolledPaneIsLeftAloneAndCanBeAnsweredAfterwards() {
        pane("bash")
        val card = read()
        sh("tmux copy-mode -t '=$name:'")
        assertTrue(read().scrolled)
        assertEquals(DialogOutcome.MODE, card.does(DialogAct.Yes).outcome)
        sh("tmux send-keys -t '=$name:' -X cancel")
        before("*if-shell*Enter*", "\"\$T\" copy-mode -t '=$name:'")
        assertTrue(card.does(DialogAct.Yes).outcome != DialogOutcome.SENT, "scrolled right before the key")
        assertTrue(marks().isEmpty())
        sh("tmux send-keys -t '=$name:' -X cancel")
        assertEquals(DialogOutcome.SENT, card.does(DialogAct.Yes).outcome)
        assertEquals(listOf("Enter 1"), keys())
    }

    @Test fun whileAnotherDeviceAnswersNothingGoes() {
        pane("question", "many")
        val card = read()
        val pid = card.token.pane.substringAfter(':')
        answered.mkdirs()
        val lock = File(answered, "lock-$pid")
        val holder = ProcessBuilder("flock", lock.absolutePath, "sleep", "60").start()
        try {
            eventually("held") { ProcessBuilder("flock", "-n", lock.absolutePath, "true").start().waitFor() != 0 }
            assertEquals(DialogOutcome.BUSY, card.does(DialogAct.Pick(1)).outcome)
            assertTrue(keys().isEmpty())
        } finally {
            holder.descendants().forEach { it.destroyForcibly() }
            holder.destroyForcibly().waitFor()
        }
        assertEquals(DialogOutcome.SENT, card.does(DialogAct.Pick(1)).outcome)
    }

    /** Claude does not react: a second Yes could go to whatever it shows once it does. */
    @Test fun aKeyThatChangedNothingIsNotRepeatedButNoStillGoes() {
        pane("bash", deaf = true)
        val card = read()
        assertEquals(DialogOutcome.UNMOVED, card.does(DialogAct.Yes).outcome)
        assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.Yes).outcome)
        assertEquals(listOf("Enter 1"), keys())
        assertEquals(DialogOutcome.UNMOVED, card.does(DialogAct.No).outcome)
        assertEquals(listOf("Enter 1", "Escape"), keys())
    }

    @Test fun aChoiceIsMadeByMovingToItNeverByItsNumber() {
        pane("question")
        assertEquals(DialogOutcome.SENT, read().does(DialogAct.Pick(3)).outcome)
        assertEquals(listOf("Down", "Down", "Enter 3"), keys())
    }

    @Test fun severalQuestionsGoStepByStepOnTheStateEachStepReturned() {
        pane("three-1", "three-2", "three-3", "three-review", first = "ask 1")
        val second = read().does(DialogAct.Pick(2)).state!!
        val ticked = second.does(DialogAct.Toggle(3)).state!!
        assertEquals(listOf(false, false, true), assertIs<DialogView.Question>(ticked.view).options.map { it.checked })
        assertEquals(DialogOutcome.STALE, second.does(DialogAct.Toggle(1)).outcome, "the state before the tick")
        val third = ticked.does(DialogAct.Done).state!!
        val review = third.does(DialogAct.Pick(1)).state!!
        assertIs<DialogView.Review>(review.view)
        assertTrue(marks().isEmpty(), "nothing was sent to Claude yet")
        assertEquals(DialogOutcome.SENT, review.does(DialogAct.Submit).outcome)
        assertEquals(listOf("Down", "Enter 2", "Down", "Down", "Space 3", "Down", "Down", "Enter Next", "Enter 1", "Enter 1"), keys())
        assertEquals(1, marks().size)
    }

    @Test fun anOwnAnswerIsPastedWholeAndNotTyped() {
        pane("question")
        val text = "2 vlastni; \"text\" \$(id) `x`\ndruhy radek"
        assertEquals(DialogOutcome.SENT, read().does(DialogAct.Say(4, text)).outcome)
        assertEquals(listOf("Down", "Down", "Down", "Paste 4 " + text.replace("\n", "\\n"), "Enter 4"), keys())
    }

    @Test fun anOwnAnswerWithControlCharactersIsRefusedOnTheServer() {
        pane("question")
        val card = read()
        for (t in listOf("abc\u001B[201~\rjeste", "a\rb", "a\u007F", "a\u009B201~b", " \n "))
            assertEquals(DialogOutcome.BADTEXT, card.does(DialogAct.Say(4, t)).outcome, t)
        // a backslash makes the Enter a new line
        for (t in listOf("konec\\", "C:\\tmp\\ ", "a\nb\\"))
            assertEquals(DialogOutcome.BADTEXT, card.does(DialogAct.Say(4, t)).outcome, t)
        assertTrue(keys().isEmpty()); assertTrue(marks().isEmpty())
        assertEquals(DialogOutcome.SENT, card.does(DialogAct.Say(4, "C:\\tmp a dal")).outcome)
    }

    /** Claude's dialog grows with the text: what no longer fits the pane is not seen, and so not sent. */
    @Test fun anOwnAnswerTheDialogHasNoRoomForIsNotEvenTyped() {
        pane("question")
        val card = read()
        for (t in listOf("x".repeat(9_000), "slovo ".repeat(800), "a\n".repeat(50) + "b"))
            assertEquals(DialogOutcome.TOOLONG, card.does(DialogAct.Say(4, t)).outcome, t.take(9))
        assertTrue(keys().isEmpty()); assertTrue(marks().isEmpty())
        assertEquals(DialogOutcome.SENT, card.does(DialogAct.Say(4, "slovo ".repeat(12))).outcome)
    }

    @Test fun aPlanAndAQuestionCanBeRefused() {
        for (n in listOf("plan", "question", "many-checked", "three-review")) {
            pane(n)
            assertEquals(DialogOutcome.SENT, read().does(DialogAct.No).outcome, n)
            sh("tmux kill-session -t '=$name'")
        }
        assertEquals(List(4) { "Escape" }, keys())
    }

    @Test fun withoutHooksNothingIsSentAndTheCardSaysSo() {
        pane("bash", first = null)
        val card = read()
        assertEquals("none", card.token.event)
        assertEquals(DialogView.Why.NO_HOOKS, assertIs<DialogView.Unknown>(card.view).why)
        assertEquals(DialogOutcome.NOHOOKS, card.does(DialogAct.Yes).outcome)
        events.writeText(event("perm", 1) + "\n")
        val hooked = read()
        File(home, ".claude-remote").mkdirs()
        File(home, ".claude-remote/hookev.off").writeText("")
        assertEquals(DialogOutcome.NOHOOKS, hooked.does(DialogAct.Yes).outcome, "switched off")
        assertTrue(keys().isEmpty())
    }

    @Test fun aSessionThatIsGoneOrAPaneOfAnotherClaudeGetsNothing() {
        pane("bash")
        val card = read()
        val elsewhere = DialogScript.State(card.token.copy(pane = card.token.pane.substringBefore(':') + ":1"), false, card.kind, card.ansi)
        assertEquals(DialogOutcome.STALE, elsewhere.does(DialogAct.Yes).outcome)
        assertTrue(keys().isEmpty())
        val gone = send(DialogScript.read("claude-server-My"))
        assertEquals(DialogOutcome.NOPANE, gone.outcome, "a name that only starts the same")
        assertNull(gone.state)
    }

    // ---- the last look and the key are one call

    /** Two dialogs of one event that differ only in what a regular expression or a plain substring would let pass. */
    @Test fun aTwinThatTakesItsPlaceRightBeforeTheKeyGetsNone() {
        fun with(command: String, file: String) = File(root, "$file.ansi").apply {
            writeText(File(DialogFixtures.dir, "bash.ansi").readText().replace("touch hotovo.txt && ls -la src", command))
        }.absolutePath
        for ((i, twins) in listOf("touch 日本" to "touch 中国", "touch a" to "touch a b", "touch p{1,2} #x" to "touch p[1,2] #x", "touch \"š\"" to "touch \"ž\"").withIndex()) {
            log.delete(); File(root, "once").delete()
            pane(with(twins.first, "a$i"), with(twins.second, "b$i"))
            val card = read()
            assertTrue(twins.first in assertIs<DialogView.Permission>(card.view).rows.joinToString("\n"))
            before("*if-shell*Enter*", "\"\$T\" send-keys -t '=$name:' Enter; sleep .6")
            assertEquals(DialogOutcome.STALE, card.does(DialogAct.Yes).outcome, "$twins")
            assertEquals(listOf("Enter 1"), keys(), "only the one from the terminal")
            assertTrue(marks().isEmpty())
            File(bin, "tmux").delete()
            sh("tmux kill-session -t '=$name'")
        }
    }

    /** The Enter would take `2. Yes, and always allow…`. */
    @Test fun anArrowRightBeforeTheKeyStopsIt() {
        pane("bash")
        val card = read()
        before("*if-shell*Enter*", "\"\$T\" send-keys -t '=$name:' Down; sleep .5")
        assertEquals(DialogOutcome.FOCUS, card.does(DialogAct.Yes).outcome)
        assertEquals(listOf("Down"), keys())
        assertTrue(marks().isEmpty())
    }

    @Test fun whatIsNotShownWholeCanStillBeRefused() {
        val all = listOf("bash-withheld", "write-withheld", "bash-twice", "bash-cut", "bash-pointer-in-description", "question-like-a-permission")
        for (n in all) {
            pane(n)
            assertEquals(DialogOutcome.SENT, read().does(DialogAct.No).outcome, n)
            sh("tmux kill-session -t '=$name'")
        }
        assertEquals(List(all.size) { "Escape" }, keys())
    }

    /** Escape there ends Claude, or closes a menu: only a dialog a hook announced is refused blindly. */
    @Test fun aDialogNoHookAnnouncedIsNotRefused() {
        for ((n, first) in listOf("trust" to "perm 1", "bash-cut" to "stop 1")) {
            pane(n, first = first)
            val card = read()
            assertEquals(false, assertIs<DialogView.Unknown>(card.view).refusable, n)
            assertEquals(DialogOutcome.STALE, card.does(DialogAct.No).outcome, n)
            sh("tmux kill-session -t '=$name'")
        }
        assertTrue(keys().isEmpty())
    }

    private fun ansi(name: String, change: (MutableList<String>) -> Unit): String {
        val rows = File(DialogFixtures.dir, "bash.ansi").readText().split('\n').toMutableList().also(change)
        return File(root, "$name.ansi").apply { writeText(rows.joinToString("\n")) }.absolutePath
    }

    /** K-1: a condition over what tmux takes in its arguments goes on its stdin, in one call with the key all the same. */
    @Test fun aBigDialogIsApprovedAndOneOverTheLimitOnlyRefused() {
        fun big(name: String, row: String) = ansi(name) { w -> w.addAll(w.indexOfFirst { "touch hotovo" in it } + 1, (1..38).map { " │ $it $row" }) }
        val odd = "š{}#,'\\''\"\\".repeat(20)
        pane(big("b", odd), big("c", odd.replaceFirst("š", "č")), width = 260)
        settled()
        val card = read()
        assertEquals("perm" to null, card.kind.name to card.kind.noYes)
        before("*source-file*", "\"\$T\" send-keys -t '=$name:' Enter; sleep .6")
        assertEquals(DialogOutcome.STALE, card.does(DialogAct.Yes).outcome, "a twin that took its place right before the key")
        assertEquals(listOf("Enter 1"), keys())
        settled()
        assertEquals(DialogOutcome.SENT, read().does(DialogAct.Yes).outcome)
        assertEquals(listOf("Enter 1", "Enter 1"), keys())
        sh("tmux kill-session -t '=$name'"); log.delete(); File(bin, "tmux").delete()
        pane(big("d", "š{}#,".repeat(200)), width = 1100)
        settled()
        // the stand-in draws this much for so long that a busy machine catches it half drawn: that is another dialog, and it is asked again
        val huge = (1..10).firstNotNullOf { read().takeIf { it.view is DialogView.Permission } }
        assertEquals(DialogView.Why.BIG, assertIs<DialogView.Permission>(huge.view).noYes)
        assertEquals(DialogOutcome.STALE, huge.does(DialogAct.Yes).outcome); assertTrue(keys().isEmpty())
        assertTrue((1..10).any { huge.does(DialogAct.No).outcome.let { o -> assertTrue(o == DialogOutcome.SENT || o == DialogOutcome.STALE && keys().isEmpty(), "$o ${keys()}"); o == DialogOutcome.SENT } })
        assertEquals(listOf("Escape"), keys())
    }

    private fun settled() = eventually("drawn") { val print = read().token.print; Thread.sleep(200); print == read().token.print }

    /** tmux refused the long call: nothing ran, so nothing is held. */
    @Test fun aRefusedLongCallSentNothing() {
        pane(ansi("b") { w -> w.addAll(w.indexOfFirst { "touch hotovo" in it } + 1, (1..38).map { " │ $it " + "š{}#,".repeat(48) }) }, width = 260)
        settled()
        val card = read()
        before("*source-file*", "exit 1")
        assertEquals(DialogOutcome.FAILED, card.does(DialogAct.Yes).outcome)
        assertTrue(keys().isEmpty()); assertTrue(marks().isEmpty())
        assertEquals(DialogOutcome.SENT, card.does(DialogAct.Yes).outcome)
    }

    /** V3: rows that repeat, and an empty one in the content. */
    @Test fun aRepeatedRowIsApprovedAndATwinIsStillTold() {
        val loops = File(DialogFixtures.dir, "bash-twice.ansi").readText()
        val twin = File(root, "t.ansi").apply { writeText(loops.replace("touch y", "touch z")) }.also { assertTrue(it.readText() != loops) }.absolutePath
        pane("bash-twice", twin)
        val card = read()
        assertEquals(null to true, assertIs<DialogView.Permission>(card.view).let { it.noYes to it.repeats })
        before("*if-shell*Enter*", "\"\$T\" send-keys -t '=$name:' Enter; sleep .6")
        assertEquals(DialogOutcome.STALE, card.does(DialogAct.Yes).outcome, "a row that does not repeat is another one")
        assertEquals(listOf("Enter 1"), keys())
        assertEquals(DialogOutcome.SENT, read().does(DialogAct.Yes).outcome)
        File(bin, "tmux").delete(); sh("tmux kill-session -t '=$name'"); log.delete()
        pane(File(root, "e.ansi").apply { writeText(File(DialogFixtures.dir, "write.ansi").readText().split('\n').toMutableList().also { w -> w.add(w.indexOfFirst { "╌╌╌╌" in it } + 2, "") }.joinToString("\n")) }.absolutePath)
        val blank = read()
        assertEquals("twice", blank.kind.noYes)
        assertEquals(DialogOutcome.SENT, blank.does(DialogAct.Yes).outcome)
    }

    /** The No needs neither the focus nor the content: an arrow in the terminal right before it changes nothing. */
    @Test fun aNoGoesAlsoWhenThePointerMoves() {
        pane("bash")
        val card = read()
        before("*if-shell*Escape*", "\"\$T\" send-keys -t '=$name:' Down; sleep .5")
        assertEquals(DialogOutcome.SENT, card.does(DialogAct.No).outcome)
        assertEquals(listOf("Down", "Escape"), keys())
        File(bin, "tmux").delete(); File(root, "once").delete(); sh("tmux kill-session -t '=$name'"); log.delete()
        // but not when the dialog is gone by then: Escape would stop Claude
        pane("bash")
        val next = read()
        before("*if-shell*Escape*", "\"\$T\" send-keys -t '=$name:' Enter; sleep .5")
        assertEquals(DialogOutcome.STALE, next.does(DialogAct.No).outcome)
        assertEquals(listOf("Enter 1"), keys())
    }

    // ---- probes of the last review (FT-4b)

    @Test fun aYesGoesWhateverSignsAreInTheCommand() {
        val signs = listOf(
            "touch p{1,2} #x", "echo #{pane_id} ##", "awk '{print 1,2}' a", "echo \"a,b\" [z] (q) *.?+ ^a | c", "echo C:\\tmp \\n \\\\", "echo %1 ~ @ 日本 ž 🙂",
            "echo }}} ,,, #,", "echo \$HOME \$(id) `x` ; y", "echo -- - '' \"\"", "echo 1. Yes",
        )
        for ((i, c) in signs.withIndex()) {
            log.delete()
            pane(ansi("p$i") { w -> w.replaceAll { it.replace("touch hotovo.txt && ls -la src", c) } })
            assertEquals(DialogOutcome.SENT to listOf("Enter 1"), read().does(DialogAct.Yes).outcome to keys(), c)
            sh("tmux kill-session -t '=$name'")
        }
    }

    @Test fun theAnswersAreSentOnlyWithTheFocusOnTheirButton() {
        pane("three-review", first = "ask 1")
        val card = read()
        sh("tmux send-keys -t '=$name:' Down"); eventually("moved") { keys() == listOf("Down") }
        assertTrue(card.does(DialogAct.Submit).outcome != DialogOutcome.SENT)
        assertEquals(listOf("Down"), keys())
    }

    @Test fun theOwnAnswerAmongCheckBoxesTakesNoTick() {
        pane("many", first = "ask 1")
        val card = read()
        assertTrue(card.kind.ownAnswer, "${card.kind}")
        assertEquals(DialogOutcome.STALE, card.does(DialogAct.Toggle(card.kind.count)).outcome); assertTrue(keys().isEmpty())
    }

    @Test fun afterTheSessionEndedNothingGoes() {
        pane("bash", first = "end 1")
        val card = read()
        for (a in listOf(DialogAct.Yes, DialogAct.No)) assertTrue(card.does(a).outcome != DialogOutcome.SENT)
        assertTrue(keys().isEmpty())
    }

    @Test fun aPartThatCannotBeShownTakesNoYes() {
        pane(ansi("c") { w -> w.replaceAll { it.replace("touch hotovo.txt && ls -la src", "This part cannot be shown here") } })
        val card = read()
        assertEquals("withheld", card.kind.noYes); assertTrue(card.does(DialogAct.Yes).outcome != DialogOutcome.SENT)
    }

    @Test fun aQueueThatLostItsCountIsNoProof() {
        val lines = File(DialogFixtures.dir, "read-1-of-2.ansi").readText().lines()
        val file = File(root, "q.ansi").apply { writeText(lines.joinToString("\n")) }.absolutePath
        File(root, "q-45.ansi").writeText((lines.take(1) + lines.drop(1).map { it.replace(Regex("\u001B\\[[0-9;]*m"), "").take(45) }).joinToString("\n"))
        pane(file, deaf = true)
        val card = read()
        val real = sh("type -ap tmux").lines().first { it.isNotEmpty() && !it.startsWith(shims) }
        before("*if-shell*Enter*", "( sleep .6; '$real' resize-window -t '=$name:' -x 45 -y 50 ) >/dev/null 2>&1 & :")
        assertEquals(DialogOutcome.MAYBE, card.does(DialogAct.Yes).outcome)
    }

    /** Claude says it in the content and in the footer; a narrow or a scrolled pane may show only one of them. */
    @Test fun eitherSignOfAHiddenPartIsEnough() {
        val all = File(DialogFixtures.dir, "write-withheld.ansi").readText()
        val content = all.replace("[+711 chars]", "")
        val footer = all.replace("One-time Yes only: not all shown", "")
        for ((what, text) in listOf("the footer alone" to content, "the content alone" to footer)) {
            assertTrue(text != all, what)
            pane(File(root, "q.ansi").apply { writeText(text) }.absolutePath)
            val card = read()
            assertEquals("perm" to "withheld", card.kind.name to card.kind.noYes, what)
            assertTrue(card.does(DialogAct.Yes).outcome != DialogOutcome.SENT, what)
            sh("tmux kill-session -t '=$name'")
        }
        assertTrue(keys().isEmpty())
    }

    /** What a narrow pane leaves of the footer (measured at 30 to 45 columns). */
    @Test fun aFooterCutOffByTheWidthIsStillAFooter() {
        val plain = File(DialogFixtures.dir, "bash.ansi").readText()
        val withheld = File(DialogFixtures.dir, "write-withheld.ansi").readText()
        val cut = listOf(
            plain.replace("esc to cancel", "esc to …") to null, plain.replace("esc to cancel", "esc …") to null,
            withheld.replace(Regex("One-time Yes only: not all shown.*"), "One-time Yes only: places not …") to "withheld",
        )
        for ((text, noYes) in cut) {
            assertTrue(text != plain && text != withheld)
            pane(File(root, "q.ansi").apply { writeText(text) }.absolutePath)
            assertEquals("perm" to noYes, read().kind.let { it.name to it.noYes })
            sh("tmux kill-session -t '=$name'")
        }
    }

    /** Claude takes no key for the dialog before the message is sent or cleared; the dialog still waits. */
    @Test fun aHalfWrittenMessageIsNoSignOfAnAnswer() {
        pane("bash-draft")
        val card = read()
        assertEquals("draft", card.kind.name)
        assertEquals(DialogView.Why.DRAFT, assertIs<DialogView.Unknown>(card.view).why)
        for (act in listOf(DialogAct.Yes, DialogAct.No)) assertEquals(DialogOutcome.STALE, card.does(act).outcome)
        assertTrue(keys().isEmpty())
    }

    /** Claude writes the session's name into the upper rule of its input box; a long one, or a narrow pane, leaves nothing or a sign or two of it. */
    private val named = listOf(
        " [wake w-20261201T101500-ab12] 1 událost · příliš žluťoučký kůň úpěl ďábelské ódy a pak se vyd… ─",
        "─ oprava dialogů v chatu, historie, koncepty, seznam úkolů, obrázky a fotka z telefonu, kolo 03 ─",
        "── " + "x".repeat(94) + " ─",
        " " + "会".repeat(48) + "… ─",
    )

    private fun named(fixture: String, rule: String, lower: String = "─".repeat(100)): String = File(root, "named").apply { mkdirs() }.let { dir ->
        val rows = File(DialogFixtures.dir, "$fixture.ansi").readText().split('\n').toMutableList()
        val at = rows.indexOfLast { "❯\u00A0" in it }
        rows[at - 1] = "\u001B[38;5;244m$rule"
        rows[at + 1] = "\u001B[38;5;244m$lower"
        if (fixture == "bash-draft") rows.addAll(1, listOf("● hotovo", "❯\u00A0starsi zprava v konverzaci", ""))
        File(dir, "$fixture.ansi").apply { writeText(rows.joinToString("\n")) }.absolutePath
    }

    @Test fun theInputBoxUnderALongNameSaysTheDialogIsGone() {
        for (rule in named) {
            named("box", rule)
            pane(File(DialogFixtures.dir, "bash.ansi").copyTo(File(root, "named/bash.ansi"), overwrite = true).absolutePath)
            val done = read().does(DialogAct.Yes)
            assertEquals(DialogOutcome.SENT to DialogView.Gone, done.outcome to done.state?.view, rule)
            assertEquals(DialogView.Gone, read().view, rule)
            sh("tmux kill-session -t '=$name'")
            safeDeleteTree(answered)
        }
    }

    @Test fun aTextAboveThePromptSignIsNoRuleOfTheBox() {
        val whole = named[0]
        for ((rule, lower) in listOf(whole.dropLast(1) + "x" to "─".repeat(100), " konec ─" to "─".repeat(100), whole to "─".repeat(50) + " x " + "─".repeat(47), whole.trimStart() to "─".repeat(100))) {
            pane(named("box", rule, lower))
            assertEquals("none", read().kind.name, "$rule / $lower")
            sh("tmux kill-session -t '=$name'")
        }
    }

    @Test fun aHalfWrittenMessageUnderALongNameLeavesTheDialogToTheTerminal() {
        for (rule in named) {
            pane(named("bash-draft", rule))
            val card = read()
            assertEquals("draft", card.kind.name, rule)
            val v = assertIs<DialogView.Unknown>(card.view)
            assertEquals(DialogView.Why.DRAFT, v.why)
            assertTrue("touch hotovo.txt" in v.text && "pak jeste" !in v.text && "starsi zprava" !in v.text && rule.trim() !in v.text, v.text)
            assertEquals(DialogOutcome.STALE, card.does(DialogAct.Yes).outcome)
            sh("tmux kill-session -t '=$name'")
        }
        assertTrue(keys().isEmpty())
    }

    /** In a session with a name the last row of the screen is a rule with it, under the dialog too. */
    @Test fun aNamedRuleUnderTheDialogHidesNothing() {
        for (n in listOf("bash", "write", "edit", "question", "three-1", "many", "three-review", "plan", "bash-cut")) for (rule in listOf("${"─".repeat(83)} oprava chatu ─", "─ ${"jméno ".repeat(16)}─", " ${"jméno ".repeat(16)}… ─")) {
            val shown = File(DialogFixtures.dir, "$n.ansi").readText().trimEnd('\n') + "\n\n\u001B[38;5;244m$rule\u001B[39m"
            pane(File(root, "$n.ansi").apply { writeText(shown) }.absolutePath)
            val s = read()
            assertEquals(DialogFixtures.kind(n), s.kind, "$n / $rule")
            assertEquals(DialogFixtures.view(n), s.view, "$n / $rule")
            if (n == "bash") assertEquals(DialogOutcome.SENT to DialogView.Gone, s.does(DialogAct.Yes).let { it.outcome to it.state?.view })
            sh("tmux kill-session -t '=$name'")
            safeDeleteTree(answered)
        }
    }

    /** Claude may draw a hint of its own under the sentence that says the dialog waits. */
    @Test fun aHintUnderTheSentenceOfAWaitingDialogChangesNothing() {
        val rows = File(DialogFixtures.dir, "bash-draft.ansi").readText().split('\n').toMutableList()
        rows.add(rows.indexOfFirst { "Send or clear your message" in it } + 1, "  ctrl+y to paste deleted text")
        pane(File(root, "hint.ansi").apply { writeText(rows.joinToString("\n")) }.absolutePath)
        assertEquals("draft", read().kind.name)
    }

    /** X3: right after the message is sent or cleared the dialog still stands above an empty input box, for about half a second. */
    @Test fun aDialogThatSaysYouCanAnswerInAMomentIsNotGone() {
        val rows = File(DialogFixtures.dir, "bash-draft.ansi").readText().replace("Send or clear your message to answer · ctrl+s to stash", "You can answer in a moment").replace("pak jeste oprav testy", "")
        assertTrue("You can answer" in rows)
        pane("bash"); sh("tmux kill-session -t '=$name'")
        events.writeText(event("perm", 1) + "\n")
        val shown = File(root, "moment.ansi").apply { writeText(rows.substringAfter('\n')) }
        sh("tmux -f /dev/null new-session -d -s '$name' -x 100 -y 60 \"cat '$shown'; exec sleep 60\"")
        eventually("drawn") { "You can answer" in sh("tmux capture-pane -p -t '=$name:'") }
        assertEquals("draft", read().kind.name)
    }

    /** Y4: the same words in a message, over an empty input box, wait for nothing. */
    @Test fun aMessageWithClaudesWordsIsNoWaitingDialog() {
        val line = "─".repeat(100)
        for (rule in listOf(line, " " + "jmeno ".repeat(16) + " ─")) {
            pane("bash"); sh("tmux kill-session -t '=$name'")
            val shown = File(root, "said.ansi").apply { writeText("$line\n❯ Napis:\n\n  You can answer in a moment\n\n● Hotovo\n\n$rule\n❯\u00A0\n$line\n") }
            sh("tmux -f /dev/null new-session -d -s '$name' -x 100 -y 60 \"cat '$shown'; exec sleep 60\"")
            eventually("drawn") { "Hotovo" in sh("tmux capture-pane -p -t '=$name:'") }
            assertEquals("box", read().kind.name, rule)
            sh("tmux kill-session -t '=$name'")
        }
    }

    // ---- SENT only with a proof

    /** Made narrower, tmux cuts the rows off before Claude draws them again: that is no reaction to the key. */
    @Test fun aPaneThatChangedItsSizeIsNoProof() {
        pane("bash", deaf = true)
        val card = read()
        val real = sh("type -ap tmux").lines().first { it.isNotEmpty() && !it.startsWith(shims) }
        val resize = "( sleep .6; '$real' resize-window -t '=$name:' -x 45 -y 50 ) >/dev/null 2>&1 & :"
        before("*if-shell*Enter*", resize)
        assertEquals(DialogOutcome.MAYBE, card.does(DialogAct.Yes).outcome)
        assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.Yes).outcome, "the mark holds")
        val now = read()
        assertTrue(now.token.sameDialog(card.token))
        assertTrue(DialogScript.State(now.token, false, card.kind, card.ansi).does(DialogAct.Yes).outcome != DialogOutcome.SENT)
        assertEquals(listOf("Enter 1"), keys())
    }

    /** Rows cut off by a narrow pane read otherwise and have no room for the `1 of 2`: the answer still counts. */
    @Test fun theMarkHoldsAlsoWhereTheDialogReadsOtherwise() {
        val lines = File(DialogFixtures.dir, "read-1-of-2.ansi").readText().lines()
        val file = File(root, "q.ansi").apply { writeText(lines.joinToString("\n")) }.absolutePath
        File(root, "q-45.ansi").writeText((lines.take(1) + lines.drop(1).map { it.replace(Regex("\u001B\\[[0-9;]*m"), "").take(45) }).joinToString("\n"))
        pane(file, deaf = true)
        assertEquals(DialogOutcome.UNMOVED, read().does(DialogAct.Yes).outcome)
        sh("tmux resize-window -t '=$name:' -x 45 -y 50"); Thread.sleep(500)
        val narrow = read()
        assertEquals("perm" to "0", narrow.kind.name to narrow.token.print.split('-')[2])
        assertEquals(DialogOutcome.ALREADY, narrow.does(DialogAct.Yes).outcome)
        assertEquals(listOf("Enter 1"), keys())
    }

    /** The next dialog looks the same: its own event tells, once the dialog stays. */
    @Test fun theSameDialogAgainWithItsOwnEventIsAnotherOne() {
        // a busy machine may look too seldom to tell the two apart, but not every time
        for (last in listOf(false, false, true)) {
            pane("bash", "bash=perm 2")
            val first = read()
            val done = first.does(DialogAct.Yes)
            if (done.outcome != DialogOutcome.UNMOVED || last) assertEquals(DialogOutcome.SENT, done.outcome)
            assertEquals("perm 2", (done.state ?: read()).token.event)
            assertEquals(DialogOutcome.ALREADY, first.does(DialogAct.Yes).outcome)
            assertEquals(DialogOutcome.STALE, first.does(DialogAct.No).outcome, "the old card is not for it")
            assertEquals(listOf("Enter 1"), keys())
            assertEquals(DialogOutcome.SENT, read().does(DialogAct.Yes).outcome, "answered once does not mean answered twice")
            assertEquals(listOf("Enter 1", "Enter 1"), keys())
            if (done.outcome == DialogOutcome.SENT) return
            again()
        }
    }

    private fun age(seconds: Int) = marks().forEach { sh("touch -d '$seconds seconds ago' '$answered/$it'") }

    /** Its key may never have left: the dialog must not end up with no answer at all from the card. */
    @Test fun aNoGoesAgainAfterAWhile() {
        for ((what, then) in listOf("the server is silent" to "exit 124", "the step is killed" to "kill -KILL \$(cat '$root/step'); exit 1")) {
            pane("bash", "box")
            val card = read()
            before("*if-shell*Escape*", then)
            sh(StdinScript.EXEC, String(StdinScript.stdin("echo \$BASHPID > '$root/step'\n" + DialogScript.step(name, card.token, DialogAct.No))))
            assertTrue(File(root, "once").exists(), what); assertTrue(keys().isEmpty(), what)
            assertEquals(1, marks().size, what)
            assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.Yes).outcome, what)
            assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.No).outcome, what)
            age(20)
            assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.No).outcome, what)
            age(40)
            assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.Yes).outcome, "$what: no Yes however old it is")
            // refused without a key: the mark stays, and as old as it was
            sh("tmux copy-mode -t '=$name:'")
            assertEquals(DialogOutcome.MODE, card.does(DialogAct.No).outcome, what)
            sh("tmux send-keys -t '=$name:' -X cancel")
            assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.Yes).outcome, what)
            assertEquals(DialogOutcome.SENT, card.does(DialogAct.No).outcome, what)
            assertEquals(listOf("Escape"), keys(), what)
            again()
        }
    }

    @Test fun ofTwoLateNosOnlyOneGoes() {
        pane("bash", deaf = true)
        val card = read()
        assertEquals(DialogOutcome.UNMOVED, card.does(DialogAct.No).outcome)
        age(40)
        val both = java.util.Collections.synchronizedList(mutableListOf<DialogOutcome?>())
        List(2) { kotlin.concurrent.thread { both += card.does(DialogAct.No).outcome } }.forEach { it.join() }
        assertEquals(1, both.count { it == DialogOutcome.UNMOVED }, "$both")
        assertTrue(both.all { it == DialogOutcome.UNMOVED || it == DialogOutcome.BUSY || it == DialogOutcome.ALREADY }, "$both")
        assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.No).outcome, "the mark is as new again")
        assertEquals(listOf("Escape", "Escape"), keys())
        assertEquals(1, marks().size)
    }

    /** The same event and the same text under another title: it is not the dialog of the card. */
    @Test fun aDialogWithAnotherTitleIsAnotherOne() {
        pane("bash", ansi("title") { w -> w.indexOfFirst { "Bash command" in it }.let { w[it] = w[it].replace("Bash command", "Other command") } })
        val card = read()
        sh("tmux send-keys -t '=$name:' Enter")
        eventually("the other one") { "Other command" in sh("tmux capture-pane -p -t '=$name:'") }
        settled()
        for (act in listOf(DialogAct.Yes, DialogAct.No)) assertEquals(DialogOutcome.STALE, card.does(act).outcome, "$act")
        assertEquals(listOf("Enter 1"), keys())
    }

    /** A race that shows once in fifty: a second signal must not cut off the tidying up. */
    @Test fun theFirstSignalSilencesTheOthers() =
        assertTrue("EXIT; trap 'trap \"\" HUP INT PIPE TERM; exit 1' HUP INT PIPE TERM\n" in DialogScript.read(name))

    /** Claude does not react: after a No neither a Yes nor a choice may follow, after a Yes a No may. */
    @Test fun aNoStopsWhatWouldApprove() {
        class Case(val fixture: String, val first: DialogAct, val then: DialogAct, val want: DialogOutcome, vararg val keys: String)
        for (c in listOf(
            Case("bash", DialogAct.No, DialogAct.Yes, DialogOutcome.ALREADY, "Escape"),
            Case("question", DialogAct.No, DialogAct.Pick(1), DialogOutcome.ALREADY, "Escape"),
            Case("question", DialogAct.No, DialogAct.Say(4, "abc"), DialogOutcome.ALREADY, "Escape"),
            Case("many", DialogAct.No, DialogAct.Toggle(2), DialogOutcome.ALREADY, "Escape"),
            Case("bash", DialogAct.No, DialogAct.No, DialogOutcome.ALREADY, "Escape"),
            Case("bash", DialogAct.Yes, DialogAct.No, DialogOutcome.UNMOVED, "Enter 1", "Escape"),
        )) {
            val what = "${c.first}, then ${c.then}"
            pane(c.fixture, deaf = true)
            val card = read()
            assertEquals(DialogOutcome.UNMOVED, card.does(c.first).outcome, what)
            assertEquals(c.want, card.does(c.then).outcome, what)
            assertEquals(c.keys.toList(), keys(), what)
            again()
        }
    }

    /** With a queue behind it, the event of the next one comes whether the key did anything or not. */
    @Test fun anEventOfADialogThatWaitsBehindIsNoProof() {
        pane("read-1-of-2", deaf = true)
        before("*if-shell*Enter*", "echo '${event("perm", 2)}' >> '$events'")
        assertEquals(DialogOutcome.UNMOVED, read().does(DialogAct.Yes).outcome)
    }

    @Test fun anotherSessionsEventIsNotOurs() {
        pane("bash")
        val card = read()
        events.appendText(event("perm", 9, of = "claude-server-other") + "\n" + event("stop", 10, of = "claude-server-My") + "\n")
        assertEquals("perm 1", read().token.event)
        assertEquals(DialogOutcome.SENT, card.does(DialogAct.Yes).outcome)
    }

    /** tmux did not say whether the key went. */
    @Test fun aSilentTmuxMeansMaybeAndNoSecondYes() {
        pane("bash")
        val card = read()
        before("*if-shell*Enter*", "exit 124")
        assertEquals(DialogOutcome.MAYBE, card.does(DialogAct.Yes).outcome)
        assertEquals(1, marks().size)
        assertEquals(DialogOutcome.ALREADY, card.does(DialogAct.Yes).outcome)
        assertTrue(keys().isEmpty())
    }

    /** The channel closed or the shell was killed: before the key the answer is not taken for given, after it it is. */
    @Test fun aStepCutOffBeforeItsKeyLeavesNoMark() {
        pane("bash", deaf = true)
        val card = read()
        val pid = File(root, "step")
        val exec = File(root, "exec").apply { writeText(StdinScript.EXEC) }
        fun cut(glob: String, sig: String) {
            File(root, "once").delete()
            before(glob, "kill -$sig \$(cat '$pid')", only = "ls -d '$answered'/*-*/ >/dev/null 2>&1")
            // a test started under nohup hands down ignored signals, and bash cannot take them back
            sh("env --default-signal=TERM,HUP,INT,PIPE bash '$exec'", String(StdinScript.stdin("echo \$BASHPID > '$pid'\n" + DialogScript.step(name, card.token, DialogAct.Yes))))
            assertTrue(File(root, "once").exists(), "it was cut off")
        }
        for (sig in listOf("TERM", "HUP", "INT", "PIPE")) {
            cut("*capture-pane*", sig)
            assertTrue(marks().isEmpty(), sig); assertTrue(keys().isEmpty(), sig)
        }
        cut("*if-shell*Enter*", "TERM")
        eventually("the key went") { keys() == listOf("Enter 1") }
        assertEquals(1, marks().size)
    }

    // ---- a key that went is no refusal, and a call that did not end says nothing

    private fun again() { File(bin, "tmux").delete(); File(root, "once").delete(); sh("tmux kill-server 2>/dev/null; true"); log.delete(); safeDeleteTree(answered) }

    private val redrawn = "for i in {1..100}; do \"\$T\" capture-pane -p -t '=$name:' | grep -q 'to cancel' && break; sleep .05; done; sleep .3"

    /** The key went and tmux ended with an error after it: only a server that still has the very pane can have refused. */
    @Test fun aKeyThatWentBeforeTmuxFellKeepsItsMark() {
        val big = ansi("b") { w -> w.addAll(w.indexOfFirst { "touch hotovo" in it } + 1, (1..38).map { " │ $it " + "š{}#,".repeat(48) }) }
        for ((what, then) in listOf("the server fell" to "\"\$T\" kill-server", "another process in the pane" to "\"\$T\" respawn-pane -k -t '=$name:' 'exec sleep 60'")) {
            pane(big, width = 260)
            settled()
            val card = read()
            before("*source-file*Enter*", "printf '%s' \"\$in\" | \"\$T\" \"\$@\" >/dev/null; sleep .5; $then; exit 1")
            assertEquals(DialogOutcome.MAYBE, card.does(DialogAct.Yes).outcome, what)
            assertEquals(listOf("Enter 1"), keys(), what)
            assertEquals(1, marks().size, "$what: the same answer must not go again")
            again()
        }
    }

    @Test fun afterAnArrowNothingIsARefusal() {
        pane("question")
        val card = read()
        before("*if-shell*Enter*", "\"\$T\" send-keys -t '=$name:' Escape; sleep .5")
        assertEquals(DialogOutcome.MAYBE, card.does(DialogAct.Pick(3)).outcome)
        assertEquals(listOf("Down", "Down", "Escape"), keys())
        assertTrue(marks().isEmpty(), "the deciding key did not go")
        again()
        pane("question")
        val other = read()
        before("*if-shell*Down*", "echo '${event("perm", 2)}' >> '$events'")
        assertEquals(DialogOutcome.MAYBE, other.does(DialogAct.Pick(2)).outcome, "a newer event after the arrow")
        assertEquals(listOf("Down"), keys())
    }

    private val one = "    1. Cervena\n    2. Modra\n    3. Zelena\n    4. Type something else"
    private val many = "    1. [ ] Android\n    2. [ ] Desktop\n    3. [ ] Wear\n    4. [ ] Type something else\n       Submit"
    private val review = "    1. Submit answers\n    2. Cancel"

    /** The options stand above the dialog too, once with the pointer: tmux would not notice an arrow right before the key. */
    @Test fun aChoiceWhosePointerCannotBeCheckedTakesNoKey() {
        class Case(val fixture: String, val rows: String, val pointed: String?, val act: DialogAct, val move: String?, val want: DialogOutcome)
        val cases = listOf(
            Case("question", one, "1. Cervena", DialogAct.Pick(1), "Down", DialogOutcome.STALE),
            Case("question", one, "2. Modra", DialogAct.Pick(2), "Down", DialogOutcome.MAYBE),
            Case("question", one, "4. Type", DialogAct.Say(4, "abc"), "Up", DialogOutcome.MAYBE),
            Case("many", many, "1. [ ] Android", DialogAct.Toggle(1), "Down", DialogOutcome.STALE),
            Case("many", many, "   Submit", DialogAct.Done, "Up", DialogOutcome.MAYBE),
            Case("three-review", review, "1. Submit answers", DialogAct.Submit, "Down", DialogOutcome.STALE),
            // a description that reads like the question of a permission
            Case("question green", one, "1. Cervena", DialogAct.Pick(1), "Down", DialogOutcome.STALE),
            Case("question green", one, "2. Modra", DialogAct.Pick(2), "Down", DialogOutcome.MAYBE),
            // past the row that repeats, or without a second pointer, everything can be checked
            Case("question", one, "2. Modra", DialogAct.Pick(3), null, DialogOutcome.SENT),
            Case("question", one, null, DialogAct.Pick(2), null, DialogOutcome.SENT),
            Case("many", many, null, DialogAct.Done, null, DialogOutcome.SENT),
        )
        for (c in cases) {
            val what = "${c.fixture} ${c.act} ${c.pointed}"
            val above = if (c.pointed == null) c.rows else c.rows + "\n" + c.rows.replaceFirst("    " + c.pointed, "  ❯ " + c.pointed)
            val (head, plain) = File(DialogFixtures.dir, "${c.fixture.removeSuffix(" green")}.ansi").readText().split("\n", limit = 2)
            val rest = if (c.fixture.endsWith(" green")) plain.replace("Svezi", "Do you want to go green?").also { assertTrue(it != plain) } else plain
            pane(File(root, "q.ansi").apply { writeText("$head\n$above\n$rest") }.absolutePath, first = "ask 1")
            val card = read()
            if (c.want == DialogOutcome.STALE) {
                val v = assertIs<DialogView.Unknown>(card.view, what)
                assertEquals(DialogView.Why.POINTER to true, v.why to v.refusable, what)
            }
            if (c.move != null) before("*if-shell*Enter*|*if-shell*Space*|*if-shell*paste-buffer*", "\"\$T\" send-keys -t '=$name:' ${c.move}; sleep .5")
            assertEquals(c.want, card.does(c.act).outcome, what)
            if (c.want != DialogOutcome.SENT) {
                assertTrue(keys().all { it == "Down" || it == "Up" }, "$what: ${keys()}")
                assertEquals(DialogOutcome.SENT, read().does(DialogAct.No).outcome, "$what: it can be refused")
            }
            again()
        }
    }

    /** The same pane, the same screen, another Claude. */
    @Test fun anotherProcessInThePaneRightBeforeTheKeyGetsNone() {
        pane("bash")
        val card = read()
        before("*if-shell*Enter*", "\"\$T\" respawn-pane -k -t '=$name:'; $redrawn")
        assertEquals(DialogOutcome.STALE, card.does(DialogAct.Yes).outcome)
        assertTrue(keys().isEmpty()); assertTrue(marks().isEmpty())
    }

    /** The keys of a window with synchronize-panes go to all of its panes. */
    @Test fun synchronizedPanesGetNoKey() {
        val other = File(root, "other")
        val sync = "set-window-option -t '=$name:' synchronize-panes"
        for (late in listOf(false, true)) {
            pane("bash")
            sh("tmux split-window -d -t '=$name:' \"exec cat > '$other'\"")
            settled()
            val card = read()
            if (late) before("*if-shell*Enter*", "\"\$T\" $sync on") else sh("tmux $sync on")
            for (act in listOf(DialogAct.Yes, DialogAct.No)) assertEquals(DialogOutcome.FAILED, card.does(act).outcome, "late $late")
            assertTrue(keys().isEmpty()); assertEquals("", other.readText()); assertTrue(marks().isEmpty())
            sh("tmux $sync off")
            assertEquals(DialogOutcome.SENT, card.does(DialogAct.Yes).outcome)
            again()
        }
    }

    /** The call ran out of time in the middle of the screen: what came is not taken for the screen. */
    @Test fun halfOfACaptureIsNoReading() {
        pane("bash")
        val card = read()
        val half = "\"\$T\" \"\$@\" | head -n 90; sleep 4; exit 0"
        before("*capture-pane*", half)
        val read = send(DialogScript.read(name))
        assertEquals(DialogOutcome.FAILED to null, read.outcome to read.state)
        File(root, "once").delete()
        before("*capture-pane*", half, only = "ls -d '$answered'/*-*/ >/dev/null 2>&1")
        assertEquals(DialogOutcome.FAILED, card.does(DialogAct.Yes).outcome)
        assertTrue(keys().isEmpty()); assertTrue(marks().isEmpty())
        assertEquals(DialogOutcome.SENT, card.does(DialogAct.Yes).outcome)
    }

    @Test fun aPaneThatVanishedIsNotAScrolledOne() {
        val kill = "\"\$T\" kill-session -t '=$name'"
        for (glob in listOf("*capture-pane*", "*if-shell*Enter*")) {
            pane("bash")
            sh("tmux new-session -d -s other 'exec sleep 60'") // the server stays
            val card = read()
            before(glob, kill)
            assertEquals(DialogOutcome.NOPANE, card.does(DialogAct.Yes).outcome, glob)
            assertTrue(keys().isEmpty()); assertTrue(marks().isEmpty())
            again()
        }
        pane("bash")
        sh("tmux new-session -d -s other 'exec sleep 60'")
        before("*capture-pane*", kill)
        val read = send(DialogScript.read(name))
        assertEquals(DialogOutcome.NOPANE to null, read.outcome to read.state)
    }

    /** The server of tmux stands still: the script ends all the same, and what was handed over may still happen. */
    @Test fun aStoppedServerHoldsNothingUp() {
        class Case(val glob: String, val act: DialogAct?, val want: DialogOutcome, val screen: String = "bash")
        for (c in listOf(
            Case("*list-panes*", null, DialogOutcome.FAILED), Case("*capture-pane*", null, DialogOutcome.FAILED),
            Case("*list-panes*", DialogAct.Yes, DialogOutcome.FAILED), Case("*capture-pane*", DialogAct.Yes, DialogOutcome.FAILED),
            Case("*if-shell*Enter*", DialogAct.Yes, DialogOutcome.MAYBE), Case("*if-shell*Down*", DialogAct.Pick(2), DialogOutcome.MAYBE, "question"),
            Case("*if-shell*paste-buffer*", DialogAct.Say(4, "abc"), DialogOutcome.MAYBE, "question"),
        )) {
            val what = "${c.glob} ${c.act}"
            pane(c.screen)
            val card = read()
            val server = sh("tmux display-message -p '#{pid}'").trim()
            assertTrue(server.toLong() > 1)
            before(c.glob, "kill -STOP $server")
            // it goes on by itself, so that a script it holds up ends too
            val on = ProcessBuilder("bash", "-c", "sleep 20; kill -CONT $server").start()
            val reply: DialogScript.Reply
            val took = kotlin.system.measureTimeMillis { reply = if (c.act == null) send(DialogScript.read(name)) else card.does(c.act) }
            sh("kill -CONT $server")
            on.descendants().forEach { it.destroyForcibly() }; on.destroyForcibly().waitFor()
            assertEquals(c.want, reply.outcome, what)
            assertTrue(took < 19_000, "$what: $took ms")
            Thread.sleep(500)
            if (c.want == DialogOutcome.MAYBE) card.does(c.act!!)
            assertTrue(keys().count { it.startsWith("Enter") } <= 1, "$what: ${keys()}")
            again()
        }
    }

    /** The app gives a step 20 s; a key that comes later answers nobody. */
    @Test fun aStepThatTakesTooLongSendsNoKeyAnyMore() {
        pane("question")
        val card = read()
        val real = sh("type -ap tmux").lines().first { it.isNotEmpty() && !it.startsWith(shims) }
        File(bin, "tmux").apply { writeText("#!/bin/bash\nsleep 1.2\nexec '$real' \"\$@\"\n"); setExecutable(true) }
        val done = card.does(DialogAct.Say(4, "abc"))
        assertTrue(done.outcome == null || done.outcome == DialogOutcome.MAYBE, "${done.outcome}")
        assertTrue(keys().none { it.startsWith("Enter") }, "${keys()}")
        assertTrue(marks().isEmpty())
    }

    /** Whoever lists the processes would read the command, and what stands in it. */
    @Test fun whatTheDialogSaysIsOnNoCommandLine() {
        pane("bash")
        val card = read()
        before("*if-shell*Enter*", "printf '%s\\n' \"\$*\" > '$root/args'")
        assertEquals(DialogOutcome.SENT, card.does(DialogAct.Yes).outcome)
        assertTrue("hotovo" !in File(root, "args").readText(), File(root, "args").readText())
    }

    /** The text of an own answer stays in no buffer of tmux, however the step ends; the buffers of others are left alone. */
    @Test fun anOwnAnswerStaysInNoBuffer() {
        val pid = File(root, "step")
        val live = "cr${ProcessHandle.current().pid()}"
        fun buffers() = sh("tmux list-buffers -F '#{buffer_name} #{buffer_sample}'").lines().filter { it.isNotEmpty() }
        for ((what, then) in listOf(
            "refused" to "\"\$T\" send-keys -t '=$name:' Up; sleep .5", "ended" to "kill -TERM \$(cat '$pid'); exit 1", "killed" to "kill -KILL \$(cat '$pid'); exit 1",
        )) {
            pane("question")
            for (b in listOf(live, "crx1", "muj")) sh("tmux set-buffer -b $b x")
            val card = read()
            before("*if-shell*paste-buffer*", then)
            val out = sh(StdinScript.EXEC, String(StdinScript.stdin("echo \$BASHPID > '$pid'\n" + DialogScript.step(name, card.token, DialogAct.Say(4, "tajna")))))
            assertTrue(File(root, "once").exists(), "$what: it came to the paste")
            if (what == "refused") assertEquals(DialogOutcome.MAYBE, DialogScript.parse(out).outcome)
            assertEquals(what == "killed", buffers().any { "tajna" in it }, "$what: ${buffers()}")
            // what nobody could remove any more goes with the next step
            read().does(DialogAct.No)
            assertEquals(listOf("crx1 x", "$live x", "muj x").sorted(), buffers().sorted(), what)
            again()
        }
    }

    // ---- a text that is in and not sent

    @Test fun aTextIsNotSentToADialogThatChangedUnderIt() {
        val typed = File(root, "other.ansi").apply { writeText(File(DialogFixtures.dir, "question-own-answer-typed.ansi").readText().replace("Jakou barvu", "Jinou barvu")) }
        for ((what, then) in listOf(
            "a new event" to "echo '${event("perm", 2)}' >> '$events'",
            "another question" to "printf '%s' \"\$in\" | \"\$T\" \"\$@\"; sleep .2; \"\$T\" send-keys -t '=$name:' Enter; exit 0",
        )) {
            log.delete(); File(root, "once").delete()
            pane("question", typed.absolutePath, first = "ask 1")
            val card = read()
            before("*if-shell*paste-buffer*", then)
            val reply = card.does(DialogAct.Say(4, "vlastni"))
            assertEquals(DialogOutcome.TYPED, reply.outcome, what)
            assertEquals(listOf("Down", "Down", "Down", "Paste 4 vlastni") + if (what == "a new event") emptyList() else listOf("Enter 4"), keys(), what)
            File(bin, "tmux").delete()
            sh("tmux kill-session -t '=$name'")
        }
    }

    /** The own answer is an option in the terminal, but an empty one is no choice. */
    @Test fun onlyAnOptionOfTheQuestionCanBePicked() {
        pane("question")
        val card = read()
        for (n in listOf(0, 4, 5)) assertEquals(DialogOutcome.STALE, card.does(DialogAct.Pick(n)).outcome, "$n")
        assertTrue(keys().isEmpty())
    }
}
