package com.clauderemote.session.service

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [OwnerDialog.confirmScript] against a private tmux server (TMUX_TMPDIR inside the test's temp root) whose pane runs
 * a stand-in for Claude Code: it draws the screen it is given and writes `got` into a marker file when a line (Enter)
 * arrives. Enter must arrive only for the dialog with the focus on "Copy to <the target login's e-mail> and continue".
 */
class OwnerDialogShellTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(120)

    private val em = "lukas@example.cz"

    private fun dialog(focusLine: String, loggedIn: String = em) = """
        |  This session belongs to another account
        |
        |  Started as    another account
        |  Logged in as  $loggedIn (Org)
        |
        |   Exit Claude Code
        |   Change login
        |$focusLine
        |
        |  Enter to confirm · Esc to exit
    """.trimMargin()

    private val box = "────────────────────\n❯ \n────────────────────"

    private class Run(val result: OwnerDialog.Result, val entered: Boolean, val out: String, val keys: List<String>)

    private fun run(screen: String, slug: String? = "acc", email: String? = em, after: String = "", maxSec: Int = 3, width: Int = 100, delaySec: Int = 0, program: String? = null): Run {
        val root = java.nio.file.Files.createTempDirectory("crown").toFile()
        val home = File(root, "home").apply { mkdirs() }
        val tmp = File(root, "t").apply { mkdirs() }
        val env = mapOf("HOME" to home.absolutePath, "TMUX_TMPDIR" to tmp.absolutePath, "TMUX" to "", "TMUX_PANE" to "")
        fun sh(vararg argv: String): Pair<Int, String> {
            val pb = ProcessBuilder(*argv).redirectErrorStream(true)
            pb.environment().putAll(env)
            val p = pb.start()
            val o = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(60, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("timeout: ${argv.toList()}") }
            return p.exitValue() to o
        }
        try {
            val cj = if (slug == null) File(home, ".claude.json") else File(home, ".claude-remote/accounts/$slug/.claude.json")
            cj.parentFile.mkdirs()
            // another emailAddress before the login's own: only the one inside oauthAccount counts
            cj.writeText(if (email == null) "{\"numStartups\": 3}" else "{\n  \"invite\": {\n    \"emailAddress\": \"other@example.cz\"\n  },\n  \"oauthAccount\": {\n    \"accountUuid\": \"u\",\n    \"emailAddress\": \"$email\"\n  }\n}")
            File(root, "screen").writeText(screen)
            File(root, "after").writeText(after)
            val marker = File(root, "got")
            val fake = File(root, "claude").apply {
                writeText("#!/usr/bin/env bash\nclear; sleep $delaySec; cat '${File(root, "screen")}'; IFS= read -r x; echo got > '${marker.absolutePath}'; clear; cat '${File(root, "after")}'; sleep 60\n")
                if (program != null) writeText("#!/usr/bin/env bash\n" + program.replace("KEYS", "'${File(root, "keys")}'").replace("AFTER", "'${File(root, "after")}'") + "\n")
                setExecutable(true)
            }
            assertEquals(0, sh("tmux", "-f", "/dev/null", "new-session", "-d", "-x", "$width", "-y", "30", "-s", "claude-server-t", fake.absolutePath).first)
            Thread.sleep(400)
            val (_, out) = sh("bash", "-c", OwnerDialog.confirmScript("claude-server-t", slug, maxSec = maxSec, boxSec = 1, minSec = 1))
            Thread.sleep(300)
            return Run(OwnerDialog.parse(out), marker.isFile, out, File(root, "keys").takeIf { it.isFile }?.readLines().orEmpty())
        } finally {
            sh("tmux", "kill-server")
            safeDeleteTree(root)
        }
    }

    @Test fun theCopyOptionOfTheTargetLoginIsConfirmed() {
        val r = run(dialog(" ❯ Copy to $em (Org) and continue"), after = box)
        assertTrue(r.entered, r.out)
        assertEquals(OwnerDialog.Result.CONFIRMED, r.result, r.out)
    }

    /** Claude Code 2.1.355: both dialogs, live menus, a conversation with `❯` rows above; prints the keys' outcome. */
    private fun live(second: String = em, stuck: Boolean = false, pause: Int = 0) = """
        opts=("Exit Claude Code" "Change login" "Copy to $em (Org) and continue"); f=0; d=1
        draw() { clear; printf '❯ an earlier prompt\n● ok\n▔▔▔▔\n'
          if [ ${'$'}d = 1 ]; then printf '  This session belongs to another account\n\n  Started as    another account\n  Logged in as  $em (Org)\n\n'
          else printf '  Copy this session to $second (Org)?\n\n  Continuing this conversation in a new account shares its history.\n\n'; fi
          for i in "${'$'}{!opts[@]}"; do [ ${'$'}i = ${'$'}f ] && printf '  ❯ %s\n' "${'$'}{opts[i]}" || printf '    %s\n' "${'$'}{opts[i]}"; done; }
        draw
        while IFS= read -rsn1 k; do
          case "${'$'}k" in
            ${'$'}'\e') read -rsn2 k; ${if (stuck) ":" else "case \"\$k\" in *B) [ \$f -lt \$((\${#opts[@]} - 1)) ] && f=\$((f + 1));; *A) [ \$f -gt 0 ] && f=\$((f - 1));; esac"}; sleep 0.6; draw;;
            '') echo "${'$'}{opts[f]}" >> KEYS
              if [ ${'$'}d = 1 ]; then d=2; opts=("Continue" "Go Back"); f=1; clear; echo Checking; sleep $pause; draw; else clear; cat AFTER; sleep 60; fi;;
          esac
        done
    """.trimIndent()

    @Test fun bothDialogsAreConfirmedFromTheirSafeDefaults() {
        val r = run("", after = box, maxSec = 10, program = live())
        assertEquals(listOf("Copy to $em (Org) and continue", "Continue"), r.keys, r.out)
        assertEquals(OwnerDialog.Result.CONFIRMED, r.result, r.out)
    }

    @Test fun aSlowSecondDialogIsWaitedFor() {
        val r = run("", after = box, maxSec = 10, program = live(pause = 6))
        assertEquals(listOf("Copy to $em (Org) and continue", "Continue"), r.keys, r.out)
        assertEquals(OwnerDialog.Result.CONFIRMED, r.result, r.out)
    }

    @Test fun aCopyToAnotherLoginIsNotConfirmed() {
        val r = run("", after = box, maxSec = 8, program = live(second = "$em.evil"))
        assertEquals(listOf("Copy to $em (Org) and continue"), r.keys, r.out)
        assertEquals(OwnerDialog.Result.SENT, r.result, r.out)
    }

    @Test fun aMenuThatIgnoresTheArrowsGetsNoEnter() {
        val r = run("", after = box, maxSec = 5, program = live(stuck = true))
        assertEquals(emptyList(), r.keys, r.out)
        assertEquals(OwnerDialog.Result.MISMATCH, r.result, r.out)
    }

    @Test fun theDefaultLoginReadsTheHomeConfig() {
        val r = run(dialog(" ❯ Copy to $em (Org) and continue"), slug = null, after = box)
        assertEquals(OwnerDialog.Result.CONFIRMED, r.result, r.out)
        assertTrue(r.entered)
    }

    @Test fun enterThatLeavesTheDialogIsReportedAsSent() {
        val r = run(dialog(" ❯ Copy to $em (Org) and continue"), after = dialog("   Copy to $em (Org) and continue"))
        assertTrue(r.entered)
        assertEquals(OwnerDialog.Result.SENT, r.result, r.out)
    }

    @Test fun aFocusThatDoesNotMoveIsNeverConfirmed() {
        for (focus in listOf(" ❯ Change login", " ❯ Exit Claude Code")) {
            val screen = dialog(focus).replace("   ${focus.substringAfter("❯ ")}\n", "") + "\n   Copy to $em (Org) and continue"
            val r = run(screen)
            assertFalse(r.entered, "Enter on $focus")
            assertEquals(OwnerDialog.Result.MISMATCH, r.result, r.out)
        }
    }

    @Test fun anotherLoginOrALongerAddressSendsNothing() {
        for (shown in listOf("other@example.cz", "$em.evil", "x$em")) {
            val r = run(dialog(" ❯ Copy to $shown (Org) and continue", loggedIn = shown))
            assertFalse(r.entered, "Enter for $shown")
            assertEquals(OwnerDialog.Result.MISMATCH, r.result, r.out)
        }
        // the copy option names the target, but the dialog says another login is signed in
        val r = run(dialog(" ❯ Copy to $em (Org) and continue", loggedIn = "other@example.cz"))
        assertFalse(r.entered)
        assertEquals(OwnerDialog.Result.MISMATCH, r.result, r.out)
    }

    @Test fun noDialogEndsAtTheInputBox() {
        val r = run("Welcome back\n$box")
        assertFalse(r.entered)
        assertEquals(OwnerDialog.Result.NONE, r.result, r.out)
    }

    /** F6a A1: a long name of the session covers the whole upper rule of the box. */
    @Test fun noDialogEndsAtTheInputBoxUnderALongName() {
        val g = "\u001b[38;5;244m"
        val r = run("Welcome back\n$g dlouhý název… ─\n\u001b[39m\u276F\u00a0\n$g${"─".repeat(17)}")
        assertFalse(r.entered)
        assertEquals(OwnerDialog.Result.NONE, r.result, r.out)
    }

    @Test fun withoutTheTargetsEmailNothingIsSent() {
        val r = run(dialog(" ❯ Copy to $em (Org) and continue"), email = null)
        assertFalse(r.entered)
        assertEquals(OwnerDialog.Result.NOEMAIL, r.result, r.out)
    }


    @Test fun aLateDialogIsStillConfirmed() {
        val r = run(dialog(" \u276F Copy to $em (Org) and continue"), after = box, maxSec = 8, delaySec = 3)
        assertTrue(r.entered, r.out)
        assertEquals(OwnerDialog.Result.CONFIRMED, r.result, r.out)
    }

    @Test fun claudesOwnWrappingOnANarrowPaneIsJoined() {
        // Claude wraps its rows itself (capture-pane -J joins only tmux's own wraps)
        val wrapped = """
            |  This session belongs to
            |  another account
            |
            |  Started as    another
            |                account
            |  Logged in as  $em
            |                (Org)
            |
            |   Exit Claude Code
            |   Change login
            | ❯ Copy to $em
            |   (Org) and continue
            |
            |  Enter to confirm ·
            |  Esc to exit
        """.trimMargin()
        val r = run(wrapped, after = box, width = 36)
        assertTrue(r.entered, r.out)
        assertEquals(OwnerDialog.Result.CONFIRMED, r.result, r.out)
    }

    @Test fun anythingUnclearOnTheScreenSendsNothing() {
        val copy = " \u276F Copy to $em (Org) and continue"
        val cases = mapOf(
            "two focus rows" to dialog(copy).replace("   Change login", " \u276F Change login"),
            "the input box under a quoted dialog" to dialog(copy) + "\n" + box,
            "no Logged in as" to dialog(copy).lines().filterNot { "Logged in as" in it }.joinToString("\n"),
            "the copy option above the title" to "$copy\n" + dialog("   Exit").replace(copy, ""),
        )
        for ((what, screen) in cases) {
            val r = run(screen)
            assertFalse(r.entered, "Enter with $what: ${r.out}")
            assertTrue(r.result == OwnerDialog.Result.MISMATCH || r.result == OwnerDialog.Result.NONE, "$what: ${r.out}")
        }
    }

    @Test fun theDefaultsWaitHalfAMinute() {
        val sc = OwnerDialog.confirmScript("claude-server-t", null)
        assertTrue("SECONDS + 30)" in sc && "SECONDS + 10)" in sc, "a deadline, not a count")
        assertTrue("display-message -p -t '=claude-server-t:'" in sc)
        assertTrue(com.clauderemote.session.SessionOrchestrator.OWNER_CHECK_BUDGET_MS > 42_000, "the app waits longer than the script runs")
    }

    @Test fun parse() {
        assertEquals(OwnerDialog.Result.UNKNOWN, OwnerDialog.parse(null))
        assertEquals(OwnerDialog.Result.UNKNOWN, OwnerDialog.parse("CR_OWNER WHAT"))
        assertEquals(OwnerDialog.Result.CONFIRMED, OwnerDialog.parse("noise\nCR_OWNER CONFIRMED\n__CR_END__0"))
    }
}
