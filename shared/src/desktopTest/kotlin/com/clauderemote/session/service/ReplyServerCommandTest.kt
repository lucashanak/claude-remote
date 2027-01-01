package com.clauderemote.session.service

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [ReplyGuard.serverCommand] run by a real bash against a fake HOME: the pane's newest
 * `claude-remote-ev` line decides, and the keys go out only when it matches. `tmux` is a stub
 * on PATH that only records its arguments — no tmux server is ever touched.
 */
class ReplyServerCommandTest {
    private val root = Files.createTempDirectory("reply-cmd").toFile()
    private val home = File(root, "home").apply { mkdirs() }
    private val bin = File(root, "bin").apply { mkdirs() }
    private val sent = File(root, "sent")
    private val tmux = "claude-server-x"

    // What capture-pane prints (missing = nothing on the screen).
    private val screen = File(root, "screen")

    // Runs once right behind the paste of a text when present: a dialog opening meanwhile.
    private val onType = File(root, "on-type")

    private val rule20 = "─".repeat(20)

    /** Claude's screen with [typed] in its input box. */
    private fun box(typed: String = "", above: String = "● Hotovo.") = "$above\n$rule20\n❯\u00a0$typed\n$rule20\n  ? for shortcuts\n"

    init {
        // list-panes answers the main pane first and a split second; everything else is recorded.
        File(bin, "tmux").apply {
            writeText(
                "#!/bin/bash\n" +
                    "[ \"\$1\" = -u ] && shift\n" +
                    // a server that does not answer this kind of call
                    "[ \"\$1\" = \"\$(cat '$root/hang' 2>/dev/null)\" ] && exec sleep 20\n" +
                    "if [ \"\$1\" = list-panes ]; then printf '%%3\\n%%5\\n'; exit 0; fi\n" +
                    // the screen of the pane (Jarvis' conversation mode reads his input box); not recorded as a key
                    "if [ \"\$1\" = capture-pane ]; then case \" \$* \" in *' -e '*) cat '${screen.absolutePath}';; *) sed 's/\\x1b\\[[0-9;]*m//g' '${screen.absolutePath}';; esac 2>/dev/null; exit 0; fi\n" +
                    // "yes" looks twice: `<in a mode> <width>` and the screen in one call
                    "if [ \"\$1\" = display-message ]; then echo >> '$root/looks'; n=\$(wc -l < '$root/looks'); [ -f '$root/at-look-'\$n ] && bash '$root/at-look-'\$n\n" +
                    "  cat '$root/pane' 2>/dev/null || echo '0 100'; cat '${screen.absolutePath}' 2>/dev/null; exit 0; fi\n" +
                    "if [ \"\$1\" = if-shell ]; then [ -f '$root/at-key' ] && bash '$root/at-key'; python3 -I '$root/if-shell.py' \"\$@\"; exit 0; fi\n" +
                    "if [ \"\$1\" = load-buffer ]; then python3 -I '$root/paste.py' \"\$@\"; exit \$?; fi\n" +
                    "printf '%s\\n' \"\$*\" >> '${sent.absolutePath}'\n",
            )
            setExecutable(true)
        }
        // `if-shell -F -t <pane> <condition> <send-keys ; display-message -p 1> <display-message -p 0>`: tmux's own `C/r` gives the first line that matches
        File(root, "if-shell.py").writeText(
            """
            import re, sys
            sys.path.insert(0, '$root'); import cond as c
            _, f, _, pane, cond, yes, no = sys.argv[1:]
            if 'Ask(' in cond or '\u00a0' in cond: # the Enter behind a text
                assert f == '-F' and yes == f'send-keys -t {pane} Enter ; display-message -p 1' and no == 'display-message -p 0', sys.argv
                ok = c.holds(cond)
                if ok: open('$sent', 'a').write(f'send-keys -t {pane} Enter\n')
                print(int(ok)); sys.exit()
            assert f == '-F' and yes == f'send-keys -t {pane} Enter ; display-message -p 1' and no == 'display-message -p 0', sys.argv
            rows = open('$screen', encoding='utf8').read().split('\n')
            tests = re.findall(r'#\{==:#\{C/r:\^((?:##|#,|#\}|[^#])*?)\$\},(\d+)\}', cond)
            assert len(tests) == cond.count('#{C/r:') and cond.startswith('#{&&:#{==:#{pane_in_mode},0},'), cond
            first = lambda p: next((i + 1 for i, r in enumerate(rows) if re.fullmatch(p, r.rstrip())), 0)
            ok = all(first(re.sub(r'#([#,}])', r'\1', p)) == int(n) for p, n in tests)
            if ok: open('$sent', 'a').write(f'send-keys -t {pane} Enter\n')
            print(int(ok))
            """.trimIndent() + "\n",
        )
    }

    init {
        // tmux's formats as the guard of a text uses them; `C/r` = the first line that matches
        File(root, "cond.py").writeText(
            """
            import re
            def split(s):
                out, d, i = [''], 0, 0
                while i < len(s):
                    if s[i:i+2] == '#{': d += 1
                    if s[i] == '}': d -= 1
                    if s[i] == ',' and d == 0: out.append('')
                    else: out[-1] += s[i]
                    i += 1
                return out
            def value(f):
                if not f.startswith('#{'): return f
                f = f[2:-1]
                if f == 'pane_in_mode': return (open('$root/pane').read().split()[0] if __import__('os').path.exists('$root/pane') else '0')
                op, rest = f.split(':', 1)
                if op == 'C/r':
                    rows = open('$screen', encoding='utf8').read().split('\n') if __import__('os').path.exists('$screen') else []
                    return str(next((i + 1 for i, r in enumerate(rows) if re.search(rest, re.sub('\x1b\\[[0-9;]*m', '', r))), 0))
                a, b = map(value, split(rest))
                t = lambda x: x not in ('', '0')
                return str(int({'&&': lambda: t(a) and t(b), '||': lambda: t(a) or t(b), '==': lambda: a == b, 'e|<': lambda: int(a) < int(b)}[op]()))
            def holds(cond): return value(cond) == '1'
            """.trimIndent() + "\n",
        )
        // `load-buffer -b <b> - ; if-shell …`: the pasted text shows up in the input box, or as the own answer of the question
        File(root, "paste.py").writeText(
            """
            import os, re, subprocess, sys
            sys.path.insert(0, '$root'); import cond as c
            a = sys.argv[1:]; b = a[2]; text = sys.stdin.read()
            assert a[:2] + a[3:8] == ['load-buffer', '-b', '-', ';', 'if-shell', '-F', '-t'] and re.fullmatch('crr[0-9]+', b), a
            pane, cond, yes, no = a[8:]
            assert yes == f'paste-buffer -p -r -d -b {b} -t {pane} ; display-message -p 1' and no == f'delete-buffer -b {b} ; display-message -p 0', a
            buffer = '$root/buffer-' + b
            open(buffer, 'w').write(text)
            if os.path.exists('$root/at-paste'): subprocess.run(['bash', '$root/at-paste'])
            if not c.holds(cond): os.remove(buffer); print(0); sys.exit()
            if not os.path.exists(buffer): sys.exit(1)
            text = open(buffer).read(); os.remove(buffer)
            open('$sent', 'a').write(f'paste {pane} {text}\n')
            s = open('$screen', encoding='utf8').read(); i = s.rfind('❯\u00a0'); one = text.split('\n')[0]
            if os.path.exists('$root/deaf'): pass
            elif i >= 0: s = s[:i + 2] + one + s[i + 2:]
            else: s = s.replace('  ❯ 1.', '    1.').replace('    3. Type something else', '  ❯ 3. ' + one)
            open('$screen', 'w', encoding='utf8').write(s)
            if os.path.exists('$onType'): subprocess.run(['bash', '$onType']); os.remove('$onType')
            print(1)
            """.trimIndent() + "\n",
        )
        screen.writeText(box())
    }

    /** Runs [script] when the "yes" reads the screen for the [n]th time, or right before its last call, the one with the Enter ([n] null). */
    private fun meanwhile(n: Int?, script: String) = File(root, if (n == null) "at-key" else "at-look-$n").writeText(script + "\n")

    private fun screenBecomes(text: String) = File(root, "next").apply { writeText(text) }.let { "cp '$it' '$screen'" }

    @AfterTest fun cleanup() = safeDeleteTree(root)

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())

    private fun events(vararg lines: String) {
        val f = File(home, ".cache/claude-remote/events")
        f.parentFile.mkdirs()
        f.writeText(lines.joinToString("") { "$it\n" })
    }

    // the text of an event is what its notification shows
    private fun ev(ev: String, at: Long, name: String = tmux, says: String = when (ev) { "perm" -> "Bash: Vytvor soubor"; "ask" -> "Jakou barvu? [Červená, Modrá]"; else -> "x" }) =
        "claude-remote-ev $ev ${b64(name)} $at 4242 ${b64(says)}"

    private fun legacy(vararg lines: String) {
        val f = File(home, ".cache/claude-remote/notify")
        f.parentFile.mkdirs()
        f.writeText(lines.joinToString("") { "$it\n" })
    }

    private fun run(expect: ServerExpectation, text: String = "ahoj", approve: Boolean = false, emptyInput: Boolean = false, once: ReplyGuard.Once? = null): String {
        val pb = ProcessBuilder("bash", "-c", ReplyGuard.serverCommand(tmux, expect, text, approve, emptyInput, once))
        pb.environment()["HOME"] = home.absolutePath
        pb.environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
        pb.redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        // SENDING precedes the outcome whenever keys go out; the outcome is what the tests name.
        return out.lines().map { it.trim() }.filter { it.isNotEmpty() && it != "CR_REPLY SENDING" }.joinToString("\n")
    }

    private fun keys() = if (sent.exists()) sent.readText() else ""

    @Test fun aDialogAnswerGoesOutOnlyWhileThatPermIsThePanesNewestEvent() {
        events(ev("work", 1_000), ev("perm", 2_000), ev("work", 2_500, name = "claude-server-other"))
        screen.writeText(PERM_SCREEN)
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Dialog("perm", 2_000), "y", approve = true))
        // Enter only, with the focus on "1. Yes"; to the main pane, not `=name:`
        assertEquals("send-keys -t %3 Enter\n", keys(), "another pane's newer line does not count")
    }

    // Claude's permission dialog as captured live (2026-11-11), with the header and frames of 2.1.358
    private val PERM_SCREEN = """
        ────────────────────────────────────────
         Bash command
         Vytvor soubor
        ╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
         │ touch /tmp/x
        ╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
         Do you want to proceed?
         ❯ 1. Yes
           2. Yes, and always allow access to /tmp/x from this project
           3. Yes, and switch to auto mode · auto mode handles these prompts for you
           4. No
         Esc to cancel · Tab to amend
    """.trimIndent() + "\n"

    @Test fun neDeniesWithEscapeNeverWithAnEnterThatWouldPickTheFocusedYes() {
        // live 2026-11-11: `n` + Enter ran the command — Claude has no `n` binding, the Enter picked "1. Yes"
        events(ev("perm", 2_000))
        screen.writeText(PERM_SCREEN)
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Dialog("perm", 2_000), "n", approve = true))
        assertEquals("send-keys -t %3 Escape\n", keys())
        assertTrue("Enter" !in keys() && "-l" !in keys(), "no Enter, no typed letter")
    }

    @Test fun neDoesNotEscapeARunningTurnWhenTheDialogIsGoneFromTheScreen() {
        // answered on a terminal: no event, the newest line is still that perm, but Escape would interrupt the turn
        events(ev("perm", 2_000))
        screen.writeText("● Running the tests…\n")
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Dialog("perm", 2_000), "n", approve = true))
        assertEquals("", keys())
    }

    @Test fun anoOnAQuestionGoesOutOnlyWithTheFocusOnItsFirstOption() {
        events(ev("ask", 2_000, says = "Jak dál? [Commitnout lokálně (Recommended), Jeden commit]"))
        screen.writeText("  Ask · Dál\n\n  Jak dál?\n  ❯ 1. Commitnout lokálně (Recommended)\n    2. Jeden commit\n")
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Dialog("ask", 2_000), "y", approve = true))
        assertEquals("send-keys -t %3 Enter\n", keys())
        sent.delete()
        screen.writeText(" Jak dál?\n   1. Commitnout lokálně (Recommended)\n ❯ 2. Jeden commit\n")
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Dialog("ask", 2_000), "y", approve = true))
        assertEquals("", keys())
    }

    /** The focus is on the first option, but of a dialog whose first option is not the one-time yes. */
    @Test fun anoGoesOutOnlyOnTheExactOneTimeYes() {
        events(ev("perm", 2_000))
        for (first in listOf("1. Yes, and always allow access to /tmp/x from this project", "1. Yes, and switch to auto mode", "1. No", "1. Yes 2")) {
            screen.writeText(PERM_SCREEN.replace("❯ 1. Yes", "❯ $first"))
            assertEquals("CR_REPLY STALE", run(ServerExpectation.Dialog("perm", 2_000), "y", approve = true), first)
            assertEquals("", keys(), "'$first' is not the one-time yes")
        }
    }

    /** The user's older message `1. …` stands above as `❯ 1. …`; only the last `❯` is the focus. */
    @Test fun anOlderMessageThatLooksLikeAnOptionIsNoDialog() {
        val old = "❯ 1. oprav prvni vec\n● Hotovo.\n"
        fun answer(ev: String, text: String, body: String): String {
            sent.delete(); events(if (ev == "ask") ev(ev, 2_000, says = "Jak dál? [Commitnout, Smazat vetev]") else ev(ev, 2_000)); screen.writeText(old + body)
            return run(ServerExpectation.Dialog(ev, 2_000), text, approve = true).removePrefix("CR_REPLY ") + " " + keys().trim()
        }
        assertEquals("STALE ", answer("ask", "y", " Jak dál?\n   1. Commitnout\n ❯ 2. Smazat vetev\n"), "the focus is on the second option")
        assertEquals("STALE ", answer("perm", "n", "● Running the tests…\n────\n❯\u00a0\n────\n"), "answered on a terminal: Escape would interrupt the turn")
        assertEquals("STALE ", answer("ask", "y", "────\n❯\u00a01. rozepsany text\n────\n"), "a draft in the input box")
        assertEquals("SENT send-keys -t %3 Enter", answer("ask", "y", "${"─".repeat(20)}\n  Ask · Dál\n\n  Jak dál?\n  ❯ 1. Commitnout\n    2. Smazat vetev\n"))
        assertEquals("SENT send-keys -t %3 Enter", answer("perm", "y", PERM_SCREEN))
        assertEquals("SENT send-keys -t %3 Escape", answer("perm", "n", PERM_SCREEN))
    }

    @Test fun anoGoesOutOnlyWhileTheFocusIsOnTheOneTimeYes() {
        events(ev("perm", 2_000))
        screen.writeText(PERM_SCREEN.replace("❯ 1. Yes", "  1. Yes").replace("  2. Yes, and always", "❯ 2. Yes, and always"))
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Dialog("perm", 2_000), "y", approve = true))
        assertEquals("", keys(), "focus on 'always allow': nothing pressed")
        screen.delete()
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Dialog("perm", 2_000), "y", approve = true))
        assertEquals("", keys(), "no dialog on the screen: nothing pressed")
    }

    // ---- several dialogs at once (Claude 2.1.358, screens and events as measured by tools/dialog-rig)

    private val RULE = "─".repeat(60)
    private val DASH = "╌".repeat(60)

    private fun permScreen(tool: String, shown: String, count: String = "") = "● Read 1 file\n$RULE\n $tool" +
        (if (count.isEmpty()) "" else count.padStart(58 - tool.length)) +
        "${if (tool.startsWith("Bash")) "\n Vytvor soubor" else ""}\n\n$DASH\n $shown\n$DASH\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. Yes, allow reading from /etc during this session\n   3. No\n\n tab to amend · esc to cancel\n"

    private val ASK_SCREEN = "$RULE\n  Ask · Barva\n\n  Jakou barvu?\n  ❯ 1. Červená\n       Teplá\n    2. Modrá\n       Klidná\n    3. Type something else\n\n  enter to select · esc to cancel\n"

    private fun yes(ev: String, at: Long): String {
        sent.delete(); File(root, "looks").delete()
        return run(ServerExpectation.Dialog(ev, at), "y", approve = true).removePrefix("CR_REPLY ") + " " + keys().trim()
    }

    /** Two reads of one turn: both hooks fire before the first is answered, in any order; the notification names the newest. */
    @Test fun anoNeverApprovesAnotherDialogThatWaitsInFrontOfTheNewestOne() {
        events(ev("work", 1_000), ev("perm", 2_000), ev("perm", 2_011))
        for (count in listOf("1 of 2", "2 of 2", "3 of 12")) {
            screen.writeText(permScreen("Read file", "Read(/etc/os-release)", count))
            assertEquals("QUEUED ", yes("perm", 2_011), count)
        }
        screen.writeText(permScreen("Fetch · from the general-purpose agent", "url: https://example.com/x", "1 of 2"))
        events(ev("perm", 2_000), "claude-remote-ev stop ${b64(tmux)} 2005 4242 ${b64("bg")}", ev("perm", 2_011))
        assertEquals("QUEUED ", yes("perm", 2_011), "two background agents")
        assertEquals(RefuseReason.SEVERAL_DIALOGS, ReplyGuard.serverResult("CR_REPLY SENDING\nCR_REPLY QUEUED"))
    }

    /** A permission and a question of one turn: only one of them is on the screen, and it need not be the newest. */
    @Test fun anoGoesOnlyToTheKindOfDialogItWasGivenFor() {
        events(ev("perm", 2_000), ev("ask", 2_200))
        screen.writeText(permScreen("Fetch", "url: https://example.com/x"))
        assertEquals("QUEUED ", yes("ask", 2_200), "the permission stands in front of the question")
        screen.writeText(ASK_SCREEN)
        assertEquals("SENT send-keys -t %3 Enter", yes("ask", 2_200), "the permission is answered, the question is on the screen")
        events(ev("ask", 2_000), ev("perm", 2_200))
        screen.writeText(ASK_SCREEN.replace("1. Červená", "1. Yes"))
        assertEquals("QUEUED ", yes("perm", 2_200), "the question stands in front of the permission")
    }

    /** Questions carry no count, but an answered one writes `askdone`. */
    @Test fun anoRefusesAQuestionWhileAnEarlierOneIsOpen() {
        screen.writeText(ASK_SCREEN)
        events(ev("ask", 2_000), ev("ask", 2_100))
        assertEquals("QUEUED ", yes("ask", 2_100))
        events(ev("ask", 2_000), ev("perm", 2_050), ev("ask", 2_100))
        assertEquals("QUEUED ", yes("ask", 2_100))
        events(ev("ask", 2_000), ev("askdone", 2_050), ev("ask", 9_000))
        assertEquals("SENT send-keys -t %3 Enter", yes("ask", 9_000))
        events(ev("ask", 2_000), ev("work", 5_000), ev("ask", 9_000))
        assertEquals("SENT send-keys -t %3 Enter", yes("ask", 9_000), "the first one was refused, the user wrote on")
        screen.writeText(ASK_SCREEN.replace("  Ask · Barva\n", "  Planning: /home/u/.claude/plans/scen-\n  ap-serene.md\n\n  Ask · Barva\n"))
        assertEquals("SENT send-keys -t %3 Enter", yes("ask", 9_000), "plan mode puts the plan's path above it")
    }

    /** An approved permission writes no event: dialogs one after another look like open ones in the log and must still be answered. */
    @Test fun dialogsOneAfterAnotherAreStillAnswered() {
        events(ev("work", 1_000), ev("perm", 2_000), ev("perm", 30_000), ev("perm", 60_000))
        screen.writeText(permScreen("Bash command", "│ touch x"))
        assertEquals("SENT send-keys -t %3 Enter", yes("perm", 60_000))
        events(ev("work", 1_000), ev("ask", 1_500), ev("askdone", 1_900), ev("perm", 2_000))
        assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000), "a permission after an answered question")
        events(ev("perm", 2_000), ev("ask", 30_000))
        screen.writeText(ASK_SCREEN)
        assertEquals("SENT send-keys -t %3 Enter", yes("ask", 30_000), "a question after an approved permission")
    }

    /** A dialog taller than the pane loses its header: nothing on the screen says whose it is. */
    @Test fun aDialogWithoutItsHeaderIsNeverApproved() {
        screen.writeText(" │ radek 41\n$DASH\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n ↑ 34 more lines\n tab to amend · esc to cancel\n")
        events(ev("perm", 1_000), ev("stop", 1_500), ev("work", 1_900), ev("perm", 2_000))
        assertEquals("UNPROVEN ", yes("perm", 2_000), "the only one of its turn")
        screen.writeText(PERM_SCREEN + "\n ↑ 34 more lines\n")
        assertEquals("UNPROVEN ", yes("perm", 2_000), "a header, but not all of the rest")
        assertEquals(RefuseReason.NOT_VERIFIABLE, ReplyGuard.serverResult("CR_REPLY SENDING\nCR_REPLY UNPROVEN"))
        screen.writeText(ASK_SCREEN + "\n ↑ 34 more lines\n")
        events(ev("ask", 2_000))
        assertEquals("UNPROVEN ", yes("ask", 2_000))
    }

    /**
     * An answer in the terminal writes no event and Claude draws the next dialog before its hook has run: the newest event still names
     * the first one. Only the text on the screen tells.
     */
    @Test fun anoNeverApprovesTheNextDialogBeforeItsHookHasWritten() {
        events(ev("work", 1_000), ev("perm", 2_000, says = "Bash: Prvni"))
        fun shown(t: String) = screen.writeText(PERM_SCREEN.replace("Vytvor soubor", t))
        shown("Prvni"); assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000))
        for (other in listOf("Druhy", "Prvni krok", "Prvn", "prvni")) { shown(other); assertEquals("STALE ", yes("perm", 2_000), other) }
        events(ev("work", 1_000), ev("perm", 2_000, says = "Bash: touch a"))
        screen.writeText(permScreen("Bash command", "│ touch b").replace("Vytvor soubor", "Run shell command"))
        assertEquals("STALE ", yes("perm", 2_000), "no description: the command decides")
        events(ev("work", 1_000), ev("perm", 2_000, says = "Bash: touch a"))
        screen.writeText(PERM_SCREEN.replace("touch /tmp/x", "touch a"))
        assertEquals("STALE ", yes("perm", 2_000), "the command of the event under another description")
        screen.writeText(PERM_SCREEN.replace("Bash command", "Edit file"))
        events(ev("perm", 2_000)); assertEquals("STALE ", yes("perm", 2_000), "another tool")
        screen.writeText(ASK_SCREEN)
        for (q in listOf("Kdy to vydat? [Červená, Modrá]", "Jakou barvu? [Modrá, Červená]", "Jakou barvu? [Červená tmavá, Modrá]", "Jakou [Červená, Modrá]")) {
            events(ev("ask", 2_000, says = q)); assertEquals("STALE ", yes("ask", 2_000), q)
        }
        events(ev("ask", 2_000, says = "Kdy? [Dnes] | Jakou barvu? [Červená, Modrá]"))
        assertEquals("SENT send-keys -t %3 Enter", yes("ask", 2_000), "the second of several questions of one event")
    }

    /** The screen changes while the script compares it. */
    @Test fun anoIsHeldBackWhenTheScreenMovedDuringTheCheck() {
        events(ev("perm", 2_000))
        screen.writeText(PERM_SCREEN)
        meanwhile(2, screenBecomes(PERM_SCREEN.replace("/tmp/x", "/tmp/y")))
        assertEquals("STALE ", yes("perm", 2_000))
    }

    /** V4: the next dialog says the same in its event (one description for two commands). Its hook may write only while the script runs. */
    @Test fun aTwinThatComesDuringTheCheckGetsNoEnter() {
        val twin = PERM_SCREEN.replace("/tmp/x", "/tmp/y")
        fun fresh() { events(ev("work", 1_000), ev("perm", 2_000)); screen.writeText(PERM_SCREEN); listOf("at-key", "at-look-1", "at-look-2").forEach { File(root, it).delete() } }
        fresh(); assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000))
        meanwhile(null, screenBecomes(twin))
        assertEquals("STALE ", yes("perm", 2_000), "it stands there at the key")
        fresh(); meanwhile(null, screenBecomes(PERM_SCREEN.replace("│ touch /tmp/x", "│ touch /tmp/y")))
        assertEquals("STALE ", yes("perm", 2_000), "its options are the same, only the command is another one")
        fresh(); meanwhile(null, screenBecomes(PERM_SCREEN.replace("❯ 1. Yes", "  1. Yes").replace("  2. Yes, and always", "❯ 2. Yes, and always")))
        assertEquals("STALE ", yes("perm", 2_000), "an arrow in the terminal: the permanent permission is focused at the key")
        // the twin stands there from the start and its hook writes 30 ms later
        fresh(); screen.writeText(twin)
        meanwhile(2, "printf '%s\\n' '${ev("perm", 2_030)}' >> '$home/.cache/claude-remote/events'")
        assertEquals("STALE ", yes("perm", 2_000), "the newest event is another one by the time of the key")
    }

    /** FT-4a: more on the screen than the event says, or something else, is another dialog. */
    @Test fun anoNeedsNothingButTheEventOnTheScreen() {
        val r = "\u2500".repeat(60); val d = "\u254c".repeat(60)
        fun perm(head: String, note: String, vararg rows: String) =
            "$r\n $head\n $note\n$d\n" + rows.joinToString("") { " $it\n" } + "$d\n Do you want to proceed?\n \u276f 1. Yes\n   2. No\n tab to amend \u00b7 esc to cancel\n"
        fun shown(says: String, text: String, vararg more: String): String {
            events(ev("perm", 2_000, says = says), *more); screen.writeText(text)
            return yes("perm", 2_000).substringBefore(' ')
        }
        assertEquals("SENT", shown("Bash: touch a", perm("Bash command", "Run shell command", "\u2502 touch a")))
        assertEquals("STALE", shown("Bash: touch a", perm("Bash command", "Run shell command", "\u2502 touch a", "\u2502 rm -rf b")))
        assertEquals("STALE", shown("Bash: touch a", perm("Bash command", "Run shell command", "\u2502 rm -rf b", "\u2502 touch a")))
        assertEquals("STALE", shown("Write: /home/u/proj/a.txt", perm("Edit file", "a.txt", " 1 -x")))
        assertEquals("SENT", shown("Bash: Popis", perm("Bash command", "Popis", "\u2502 ls"), ev("perm", 2_000, name = "claude-server-y", says = "Bash: Jiny")), "the same ms in another session")
    }

    /** FT-4a, FT-3: a question is known by its text and its first option, the one the Enter takes. */
    @Test fun anoToAQuestionNeedsItsTextAndItsFirstOption() {
        fun ask(says: String, vararg o: String): String {
            events(ev("ask", 2_000, says = says))
            screen.writeText("\u2500".repeat(60) + "\n  Ask \u00b7 Barva\n  Jakou barvu?\n" + o.withIndex().joinToString("") { (i, t) -> "  ${if (i == 0) "\u276f" else " "} ${i + 1}. $t\n" } + "  enter to select \u00b7 esc to cancel\n")
            return yes("ask", 2_000).substringBefore(' ')
        }
        assertEquals("SENT", ask("Jakou barvu? [Cervena, Modra]", "Cervena", "Modra", "Type something else"))
        assertEquals("STALE", ask("Jakou barvu? [Cervena tmava, Modra]", "Cervena", "Modra", "Type something else"))
        assertEquals("SENT", ask("Jakou barvu? [Cervena, tmava, Modra]", "Cervena, tmava", "Modra", "Type something else"))
        assertEquals("SENT", ask("Jakou barvu? [Cervena, Zelena]", "Cervena", "Modra", "Type something else"), "the others are not compared")
    }

    /** V4: in copy mode the Enter would go to tmux. */
    @Test fun aPaneInCopyModeGetsNoEnter() {
        events(ev("perm", 2_000)); screen.writeText(PERM_SCREEN)
        File(root, "pane").writeText("1 100\n")
        assertEquals("UNPROVEN ", yes("perm", 2_000))
    }

    /** tmux tells only the first line a text stands in: a row that stands higher up too is not checked with the key. */
    @Test fun aRowThatStandsHigherUpTooIsNotCheckedWithTheKey() {
        events(ev("perm", 2_000))
        screen.writeText("❯ 1. Yes\n● Hotovo.\n" + PERM_SCREEN.trimIndent().replace("\n ❯ 1. Yes", "\n❯ 1. Yes"))
        assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000), "the pointer's row does; a pointer that moves changes another option's row too")
        screen.writeText("❯ 1. Yes\n   4. No\n" + PERM_SCREEN.replace("\n ❯ 1. Yes", "\n❯ 1. Yes"))
        assertEquals("UNPROVEN ", yes("perm", 2_000), "nor is every other option: an arrow could go unnoticed")
        screen.writeText("Vytvor soubor\n" + PERM_SCREEN.replace("\n Vytvor", "\nVytvor"))
        assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000), "any other row was compared by the look before")
    }

    /** The header of an agent in a pane of 45 and 54 columns (2.1.358): in two columns, without a count. */
    private fun agentScreen(says: String, command: String, wide: Boolean = false) = "$RULE\n".also { File(root, "pane").writeText(if (wide) "0 54\n" else "0 45\n") } +
        (if (wide) " Bash command · from the general-purpose agent\n" else " Bash        · from the general-purpose\n command     agent\n") +
        " $says\n\n$DASH\n │ $command\n$DASH\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n tab to amend · ctrl+x ctrl… · esc to cancel\n"

    @Test fun anoIsForTheAgentWhoseDialogIsOnTheScreen() {
        val bg = "claude-remote-ev stop ${b64(tmux)} 1500 4242 ${b64("bg")}"
        for (wide in listOf(false, true)) {
            events(ev("work", 1_000), bg, ev("perm", 2_000, says = "Bash: Prvni prikaz"), ev("perm", 2_001, says = "Bash: Druhy prikaz"))
            screen.writeText(agentScreen("Prvni prikaz", "touch prvni", wide))
            assertEquals("STALE ", yes("perm", 2_001), "the other agent's dialog, wide=$wide")
            screen.writeText(agentScreen("Druhy prikaz", "touch druhy", wide))
            assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_001), "wide=$wide")
            // both say the same: nothing tells them apart
            events(ev("work", 1_000), bg, ev("perm", 2_000), ev("perm", 2_001))
            screen.writeText(agentScreen("Vytvor soubor", "touch x", wide))
            assertEquals("QUEUED ", yes("perm", 2_001), "wide=$wide")
        }
        events(ev("perm", 1_000), ev("stop", 1_500), ev("work", 1_900), ev("perm", 2_000))
        assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000), "the other one belongs to a finished turn")
        // V2: one agent edits one file twice; where `1 of 2` has room (measured: header + 8 columns) and is missing, no other dialog waits
        events(ev("work", 1_000), bg, ev("perm", 2_000), ev("perm", 9_000))
        for ((width, want) in listOf(56 to "QUEUED ", 57 to "SENT send-keys -t %3 Enter", 200 to "SENT send-keys -t %3 Enter")) {
            screen.writeText(agentScreen("Vytvor soubor", "touch x", wide = true)); File(root, "pane").writeText("0 $width\n")
            assertEquals(want, yes("perm", 9_000), "$width columns")
        }
        // a name so long that the header wraps far before the edge: the count, if any, is not in this row
        screen.writeText(agentScreen("Vytvor soubor", "touch x", wide = true).replace("general-purpose agent", "\n velmi-dlouhe-jmeno-ktere-se-nevejde agent")); File(root, "pane").writeText("0 45\n")
        assertEquals("QUEUED ", yes("perm", 9_000), "a wrapped header")
        screen.writeText(agentScreen("Vytvor soubor", "touch x", wide = true).replace("general-purpose agent", "general-purpose agent  2 of 2")); File(root, "pane").writeText("0 200\n")
        assertEquals("QUEUED ", yes("perm", 9_000), "the count decides")
    }

    /** Every tool as 2.1.358 draws it in 45 columns; [says] = its event. */
    @Test fun aWrappedDialogIsStillRecognized() {
        fun tool(says: String, header: String, note: List<String>, body: List<String>): String {
            events(ev("perm", 2_000, says = says))
            screen.writeText(
                "$RULE\n $header\n" + note.joinToString("") { " $it\n" } + "\n$DASH\n" + body.joinToString("") { " $it\n" } +
                    "$DASH\n\n Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n tab to amend · esc to cancel\n",
            )
            return yes("perm", 2_000).substringBefore(' ')
        }
        val cmd = "touch /tmp/a && echo slovo slovo konec"
        assertEquals("SENT", tool("Bash: Popis dlouhy, \"uvozovky\", \$HOME, `x` [z] | 日本 žluťoučký kůň", "Bash command", listOf("Popis dlouhy, \"uvozovky\", \$HOME,", "`x` [z] | 日本 žluťoučký kůň"), listOf("│ ls")))
        assertEquals("SENT", tool("Bash: $cmd", "Bash command", listOf("Run shell command"), listOf("│ touch /tmp/a && echo slo", "│ vo slovo konec")))
        assertEquals("SENT", tool("Bash: for i in 1 2; do\n  touch M\ndone\n\necho k", "Bash command", listOf("Run shell command"), listOf("│ for i in 1 2; do", "│   touch M", "│ done", "│", "│ echo k")))
        assertEquals("SENT", tool("Write: /home/u/proj/novy.py", "Create file", listOf("novy.py"), listOf(" 1 x = 1")))
        assertEquals("SENT", tool("Write: /home/u/proj/novy.py", "Overwrite file", listOf("novy.py"), listOf(" 1 x = 1")))
        assertEquals("SENT", tool("Write: /home/u/proj/dlouhy-nazev/soubor s mezerou.txt", "Create file", listOf("dlouhy-nazev/soubor s", "mezerou.txt"), listOf(" 1 x")))
        assertEquals("SENT", tool("Edit: /home/u/jinde/a.txt", "Edit file", listOf("../jinde/a.txt"), listOf(" 1 -dva")))
        assertEquals("SENT", tool("Read: /etc/hostname", "Read file", emptyList(), listOf("Read(/etc/hostname)")))
        assertEquals("SENT", tool("Read: /etc/hostname", "Read file", emptyList(), listOf("Read(/etc/hostname · lines 1-1)")))
        // two blanks are not one: only a tab in the text makes them so
        assertEquals("STALE", tool("Bash: echo 'a b'", "Bash command", listOf("Run shell command"), listOf("\u2502 echo 'a  b'")))
        // the same tool, another file
        assertEquals("STALE", tool("Write: /home/u/proj/novy.py", "Create file", listOf("novy.pyc"), listOf(" 1 x = 1")))
        // V1: Claude shows the path from where `cd` took it, and nobody else knows where that is: past `../` it has to be the end of the event's path
        for ((path, shown) in listOf(
            "/home/u/proj/novy.py" to "../novy.py", "/home/u/proj/novy.py" to "../../proj/novy.py", "/home/u/proj/novy.py" to "/home/u/proj/novy.py",
            "/home/u/proj/sub/n.py" to "n.py", "/home/u/proj/sub/n.py" to "sub/n.py", "/etc/x" to "../../../etc/x", "/x" to "/x",
        )) assertEquals("SENT", tool("Edit: $path", "Edit file", listOf(shown), listOf(" 1 -dva")), "$path as $shown")
        assertEquals("SENT", tool("Write: /home/u/dlouhy-nazev/soubor s mezerou.txt", "Create file", listOf("../dlouhy-nazev/soubor s", "mezerou.txt"), listOf(" 1 x")))
        for (shown in listOf("ovy.py", "../ovy.py", "roj/novy.py", "../jiny/novy.py", "novy.py/", "../", "jiny/novy.py")) {
            assertEquals("STALE", tool("Write: /home/u/proj/novy.py", "Create file", listOf(shown), listOf(" 1 x = 1")), shown)
        }
        // V6: Claude draws a tab as blanks
        assertEquals("SENT", tool("Bash: printf 'a\tb'\t\t> x", "Bash command", listOf("Run shell command"), listOf("│ printf 'a       b'         >", "│ x")))
        assertEquals("STALE", tool("Bash: printf 'a\tb' > x", "Bash command", listOf("Run shell command"), listOf("│ printf 'a       c' > x")))
        assertEquals("STALE", tool("Bash: a  b", "Bash command", listOf("Run shell command"), listOf("│ a b")), "blanks count where the text has no tab")
        assertEquals("STALE", tool("Edit: /home/u/proj/novy.py", "Create file", listOf("novy.py"), listOf(" 1 x = 1")))
        assertEquals("STALE", tool("Read: /etc/hostname", "Read file", emptyList(), listOf("Read(/etc/passwd)")))
        // the event holds only the tool's name
        for (t in listOf("WebFetch", "WebSearch", "Skill", "mcp__x__y", "WebFetch: https://a.b/c")) assertEquals("UNPROVEN", tool(t, "Fetch", emptyList(), listOf("url: https://a.b/c")), t)
    }

    /** V6: the hook cuts a text after 600 bytes; what follows nobody knows, so it is neither the same nor another one. */
    @Test fun aTextTheHookCutProvesNothing() {
        fun shown(cmd: String) = screen.writeText(PERM_SCREEN.replace("Vytvor soubor", "Run shell command").replace("touch /tmp/x", cmd))
        val long = "touch " + "a".repeat(700)
        for (n in listOf(600, 599, 598, 597)) { // a cut in the middle of a letter leaves up to three bytes less
            events(ev("perm", 2_000, says = "Bash: $long".take(n))); shown(long)
            assertEquals("UNPROVEN ", yes("perm", 2_000), "$n B")
        }
        val whole = long.take(596 - "Bash: ".length)
        events(ev("perm", 2_000, says = "Bash: $whole")); shown(whole)
        assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000), "596 B are whole")
        screen.writeText(ASK_SCREEN)
        events(ev("ask", 2_000, says = "Jakou barvu? [Červená, " + "x".repeat(600)))
        assertEquals("SENT send-keys -t %3 Enter", yes("ask", 2_000), "the question and its first option are whole")
        events(ev("ask", 2_000, says = ("Uplne jina otazka " + "x".repeat(600)).take(600)))
        assertEquals("UNPROVEN ", yes("ask", 2_000))
    }

    /** V7: what [ReplyGuard.offersYes] hides is what the server never proves. */
    @Test fun anoIsOfferedOnlyWhereTheServerCanCheckIt() {
        val perm = PromptFingerprint("hook:perm@2000", PromptKind.PERMISSION)
        for (t in listOf("WebFetch", "WebSearch", "Skill", "Monitor", "mcp__x__y", "WebFetch: https://a.b/c", "Write", "Bash: ", "Bash: " + "a".repeat(600), "")) {
            assertEquals(false, ReplyGuard.offersYes(perm, t), t)
            events(ev("perm", 2_000, says = t)); screen.writeText(PERM_SCREEN)
            assertTrue("SENT" !in yes("perm", 2_000) && keys().isEmpty(), t)
        }
        for (t in listOf("Bash: ls", "Read: /etc/hosts", "Edit: /a", "Write: /a b/c")) assertEquals(true, ReplyGuard.offersYes(perm, t), t)
        assertEquals(true, ReplyGuard.offersYes(perm, null), "no hook text: as before")
        assertEquals(true, ReplyGuard.offersYes(PromptFingerprint("hook:ask@1", PromptKind.QUESTION), "x".repeat(600)))
    }

    /** An open question of another session holds nothing back. */
    @Test fun anotherSessionsQuestionDoesNotBlockTheAnswer() {
        val other = "claude-server-other"
        events(ev("ask", 1_000, name = other), ev("perm", 1_100, name = other), ev("ask", 2_000), ev("ask", 2_100, name = other))
        screen.writeText(ASK_SCREEN)
        assertEquals("SENT send-keys -t %3 Enter", yes("ask", 2_000))
        events(ev("perm", 1_000, name = other), ev("perm", 2_000))
        screen.writeText(agentScreen("Vytvor soubor", "touch x"))
        assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000))
    }

    /** Several questions in one dialog: their names stand in the header without the dot. */
    @Test fun aQuestionWithSeveralTabsIsAnswered() {
        events(ev("ask", 2_000, says = "Jakou barvu? [Červená, Modrá] | Kdy? [Dnes, Zítra]"))
        screen.writeText(ASK_SCREEN.replace("  Ask · Barva\n", "  Ask  Barva  Termín  Submit\n"))
        assertEquals("SENT send-keys -t %3 Enter", yes("ask", 2_000))
    }

    /** `tools/dialog-rig` runs these commands against a real Claude: they are the ones the app sends. */
    @Test fun theCommandsOfTheRigAreTheAppsOwn() {
        val dir = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "tools/dialog-rig") }.first { it.isDirectory }
        for (e in listOf("perm", "ask")) {
            val want = ReplyGuard.serverCommand("claude-server-rig", ServerExpectation.Dialog(e, 1_234_567_890_123), "y", approve = true) + "\n"
            golden(File(dir, "reply-$e.sh"), want)
        }
        // a free text: for a session that works, and as the typed answer to a question
        for ((f, expect) in listOf("text" to ServerExpectation.Working, "answer" to ServerExpectation.Dialog("ask", 1_234_567_890_123))) {
            golden(File(dir, "reply-$f.sh"), ReplyGuard.serverCommand("claude-server-rig", expect, "TEXT OF THE USER") + "\n")
        }
        val voice = ReplyGuard.serverCommand("claude-server-rig", ServerExpectation.Idle, "TEXT OF THE USER", emptyInput = true, once = ReplyGuard.Once("rig-1"))
        golden(File(dir, "reply-voice.sh"), voice + "\n")
    }

    private fun golden(f: File, want: String) {
        if (System.getenv("UPDATE_GOLDEN") == "1") f.writeText(want)
        assertEquals(want, f.takeIf { it.exists() }?.readText(), "regenerate with UPDATE_GOLDEN=1 and run the rig again")
    }

    @Test fun neIsNotHeldBackByOtherDialogs() {
        events(ev("perm", 2_000), ev("perm", 2_011))
        screen.writeText(permScreen("Read file", "Read(/etc/os-release)", "1 of 2"))
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Dialog("perm", 2_011), "n", approve = true))
        assertEquals("send-keys -t %3 Escape\n", keys())
    }

    /** K-2: the check of a "yes" is longer than an exec request may be, so it goes on stdin, whatever the name. */
    @Test fun aYesGoesOnStdinWhateverTheNameOfTheSession() {
        val name = com.clauderemote.model.TmuxNameParser.build("ž".repeat(200), "/home/u/" + "ů".repeat(200), isYolo = true, alias = "ž".repeat(200))
        events(ev("perm", 2_000, name = name)); screen.writeText(PERM_SCREEN)
        fun stdin(bytes: ByteArray): String {
            val pb = ProcessBuilder("bash", "-c", StdinScript.EXEC)
            pb.environment()["HOME"] = home.absolutePath; pb.environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
            val p = pb.start(); p.outputStream.use { it.write(bytes) }
            return p.inputStream.bufferedReader().readText().also { p.waitFor() }
        }
        val script = StdinScript.stdin(ReplyGuard.serverCommand(name, ServerExpectation.Dialog("perm", 2_000), "y", approve = true))
        val cut = stdin(script.copyOf(script.size - 30))
        assertEquals("" to RefuseReason.NOT_VERIFIABLE, keys() to ReplyGuard.stdinResult(cut), "cut short: nothing ran")
        val whole = stdin(script)
        assertEquals("send-keys -t %3 Enter\n" to null, keys() to ReplyGuard.stdinResult(whole))
    }

    /** Without the end marker it is never a success, and not tried again when the key may have gone. */
    @Test fun aYesWithoutTheEndMarkerIsNoSuccess() {
        val end = "\n${StdinScript.MARK}0\n"
        for ((said, want) in listOf(
            "CR_REPLY SENDING\nCR_REPLY SENT\n$end" to null, "CR_REPLY SENDING\nCR_REPLY SENT\n" to RefuseReason.MAYBE_SENT,
            "CR_REPLY SENDING\n" to RefuseReason.MAYBE_SENT, "CR_REPLY SENDING\n$end" to RefuseReason.MAYBE_SENT, "" to RefuseReason.MAYBE_SENT,
            "CR_REPLY SENDING\nCR_REPLY STALE\n" to RefuseReason.PROMPT_CHANGED, "CR_REPLY SENDING\nCR_REPLY STALE\n$end" to RefuseReason.PROMPT_CHANGED,
            StdinScript.TRUNCATED + "\n" to RefuseReason.NOT_VERIFIABLE,
        )) assertEquals(want, ReplyGuard.stdinResult(said), said)
    }

    private fun boxShown(): Boolean {
        val pb = ProcessBuilder("bash", "-c", ReplyGuard.inputBoxCommand(tmux))
        pb.environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
        return ReplyGuard.inputBoxShown(pb.start().inputStream.bufferedReader().readText())
    }

    @Test fun theInputBoxOnTheScreenMeansNoDialogWaits() {
        val rule = "─".repeat(20)
        screen.writeText("● Hotovo.\n$rule\n❯\u00a0\n$rule\n  ? for shortcuts\n"); assertTrue(boxShown())
        screen.writeText("$rule\n❯\u00a0rozepsany text\n$rule\n"); assertTrue(boxShown())
        screen.writeText("❯ starsi zprava\n$rule\n$PERM_SCREEN"); assertTrue(!boxShown(), "a dialog")
        screen.delete(); assertTrue(!boxShown(), "nothing readable")
        File(bin, "tmux").writeText("#!/bin/bash\nexit 1\n"); assertTrue(!boxShown(), "no pane")
        assertEquals("", keys())
        assertTrue(!ReplyGuard.inputBoxShown(null) && !ReplyGuard.inputBoxShown("CR_REPLY NOBOX"))
    }

    /** F5k: with the session gone, a window target without the colon lists the panes of `claude-server-x--y`. */
    @Test fun theInputBoxOfASessionWithALongerNameIsNotRead() {
        screen.writeText("${"─".repeat(20)}\n❯\u00a0\n")
        val fake = File(bin, "tmux").readText()
        File(bin, "tmux").writeText(fake.replace("if [ \"\$1\" = list-panes ]; then ", "if [ \"\$1\" = list-panes ]; then case \"\$*\" in *'=$tmux: '*) exit 1;; esac; "))
        assertTrue(!boxShown())
    }

    @Test fun anyOtherDialogAnswerTextIsRefused() {
        events(ev("perm", 2_000))
        screen.writeText(PERM_SCREEN)
        assertEquals("CR_REPLY FAILED", run(ServerExpectation.Dialog("perm", 2_000), "2", approve = true))
        assertEquals("", keys())
    }

    @Test fun aNewerDialogOrAnyLaterEventMakesItStale() {
        events(ev("perm", 2_000), ev("perm", 3_000))
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Dialog("perm", 2_000), "y"))
        events(ev("perm", 2_000), ev("work", 3_000))
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Dialog("perm", 2_000), "y"))
        assertEquals("", keys(), "nothing typed")
    }

    @Test fun withoutHooksADialogAnswerFailsClosed() {
        assertEquals("CR_REPLY NOHOOKS", run(ServerExpectation.Dialog("perm", 2_000), "y"), "no events file")
        events(ev("perm", 2_000))
        File(home, ".claude-remote").mkdirs()
        File(home, ".claude-remote/hookev.off").writeText("")
        assertEquals("CR_REPLY NOHOOKS", run(ServerExpectation.Dialog("perm", 2_000), "y"), "hooks switched off")
        assertEquals("", keys())
    }

    @Test fun aFullEventsFileIsFrozenAndCountsAsNoHooks() {
        events(ev("perm", 2_000))
        val f = File(home, ".cache/claude-remote/events")
        java.io.RandomAccessFile(f, "rw").use { it.setLength(HookCommands.EVENTS_MAX_BYTES.toLong()) }
        assertEquals("CR_REPLY NOHOOKS", run(ServerExpectation.Dialog("perm", 2_000), "y"))
    }

    @Test fun readyTextNeedsAStopAsTheNewestEventOrALegacyMarker() {
        events(ev("perm", 1_000), ev("stop", 2_000))
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Ready(1)))
        events(ev("stop", 2_000), ev("ask", 3_000))
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Ready(1)), "a question opened after the turn ended")
        // hookless server: the newest legacy marker of the pane must be at least the notified one
        safeDeleteTree(File(home, ".cache"))
        legacy("claude-remote-notify $tmux 100", "claude-remote-notify claude-server-other 300")
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Ready(100)))
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Ready(200)), "no marker that recent for this pane")
    }

    @Test fun anInstructionToAWorkingSessionIsRefusedWhileADialogIsTheNewestEvent() {
        events(ev("work", 1_000))
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Working))
        events(ev("work", 1_000), ev("ask", 2_000))
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Working))
        safeDeleteTree(File(home, ".cache"))
        assertEquals("CR_REPLY NOHOOKS", run(ServerExpectation.Working), "without hooks a working session cannot be vouched for")
    }

    @Test fun anIdleInstructionNeedsAStopAndNoHooksFailsClosed() {
        events(ev("stop", 1_000))
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Idle))
        events(ev("stop", 1_000), ev("work", 2_000))
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Idle))
        safeDeleteTree(File(home, ".cache"))
        legacy("claude-remote-notify $tmux 100")
        assertEquals("CR_REPLY NOHOOKS", run(ServerExpectation.Idle), "a legacy marker does not vouch for an instruction")
    }

    @Test fun theTextIsTypedLiterallyWhateverItContains() {
        events(ev("stop", 1_000))
        val nasty = "it's \$(rm -rf ~) `x` \"q\" ; Enter"
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Ready(0), nasty))
        assertEquals("paste %3 $nasty\nsend-keys -t %3 Enter\n", keys())
    }

    // ---- a free text never answers a dialog: Claude draws one before its hook has written

    private fun text(expect: ServerExpectation, text: String = "1"): String {
        sent.delete()
        return run(expect, text).removePrefix("CR_REPLY ") + " " + keys().trim().replace("\n", " + ")
    }

    @Test fun aTextNeverGoesIntoADialogTheLogDoesNotKnowOf() {
        for (last in listOf(ev("work", 1_000) to ServerExpectation.Working, ev("stop", 1_000) to ServerExpectation.Idle, ev("stop", 1_000) to ServerExpectation.Ready(0))) {
            events(last.first)
            // the second one: an input box quoted in the conversation above the dialog
            for (dialog in listOf(PERM_SCREEN, box(above = "● Takhle:") + PERM_SCREEN, ASK_SCREEN)) for (t in listOf("1", "2", "pokračuj")) {
                screen.writeText(dialog)
                assertEquals("NOBOX ", text(last.second, t), "$t for ${last.second} on\n$dialog")
            }
        }
        assertEquals(RefuseReason.NO_INPUT_BOX, ReplyGuard.serverResult("CR_REPLY SENDING\nCR_REPLY NOBOX"))
    }

    @Test fun aDialogDrawnRightBeforeThePasteGetsNothing() {
        events(ev("work", 1_000))
        File(root, "at-paste").writeText(screenBecomes(PERM_SCREEN) + "\n")
        assertEquals("NOBOX ", text(ServerExpectation.Working))
    }

    @Test fun aDialogDrawnBetweenTheTextAndItsEnterGetsNoEnter() {
        events(ev("work", 1_000))
        onType.writeText(screenBecomes(PERM_SCREEN) + "\n")
        assertEquals(" paste %3 1", text(ServerExpectation.Working), "seen while it waits for the text")
        screen.writeText(box())
        File(root, "at-key").writeText(screenBecomes(PERM_SCREEN) + "\n")
        assertEquals(" paste %3 1", text(ServerExpectation.Working), "seen by the call with the Enter")
    }

    /** Claude took the keys away and has not drawn yet: the text does not show up in the box, so Enter would go to nobody knows what. */
    @Test fun aTextThatIsNotSeenInTheBoxGetsNoEnter() {
        events(ev("work", 1_000))
        File(root, "deaf").writeText("")
        assertEquals(" paste %3 1", text(ServerExpectation.Working), "and nobody says that it stands there")
    }

    private fun newEvent(ev: String = "work") = "printf '%s\\n' '${ev(ev, 3_000)}' >> '$home/.cache/claude-remote/events'"

    /** What Claude 2.1.358 shows of a text in its box: the whole, the last rows of a long one, a mark for a very long one. */
    @Test fun aTextThatStandsInTheBoxWithoutItsEnterIsSaidToBeTyped() {
        for ((what, shown) in listOf(
            "short" to box("1"), "taller than its box" to "❯ ahoj\n─── ↑ 10 more $rule20\n  slovo\n  1\n$rule20\n", "a mark" to box("[Pasted text #1 +8 lines]"),
        )) {
            events(ev("work", 1_000)); screen.writeText(box())
            onType.writeText(screenBecomes(shown) + "\n" + newEvent() + "\n")
            assertEquals("STALE_TYPED paste %3 1", text(ServerExpectation.Working), what)
        }
    }

    /** A Claude held up around the paste draws a question first, which swallows the text: it stands nowhere. `SENDING` stays the last word. */
    @Test fun aTextThatStandsNowhereIsNotSaidToBeTyped() {
        for ((what, shown) in listOf(
            "a question" to "❯ 1\n\n$ASK_SCREEN", "a permission" to PERM_SCREEN, "an empty box" to box(), "nothing" to "",
        )) for (event in listOf(newEvent("ask"), "")) {
            events(ev("work", 1_000)); screen.writeText(box())
            onType.writeText(screenBecomes(shown) + "\n" + event + "\n")
            assertEquals(" paste %3 1", text(ServerExpectation.Working), "$what, $event")
        }
        assertEquals(RefuseReason.MAYBE_SENT, ReplyGuard.serverResult("CR_REPLY SENDING"))
        events(ev("stop", 1_000)); drawScreen(null); sent.delete()
        onType.writeText(screenBecomes(ASK_SCREEN) + "\n")
        assertEquals("" to true, voice() to claimed(), "of a spoken text too, and its claim stays")
    }

    /** The same for a typed answer: it stands in the question's own answer, whose footer says so. Screens of 2.1.358. */
    @Test fun aTypedAnswerIsSaidToBeTypedOnlyWhileItStandsThere() {
        val ask = ServerExpectation.Dialog("ask", 2_000)
        val own = "  ↑/↓ to navigate · enter to submit · ctrl+g to edit in VS Code · esc to cancel\n"
        fun q(rows: String, foot: String) = "$RULE\n  Ask · Barva\n\n  Jakou barvu?\n$rows\n$foot"
        val select = "  ↑/↓ to navigate · enter to select · esc to cancel\n"
        val opened = q("  ❯ 1. Červená\n    2. Modrá\n    3. Type something else\n", select)
        val ownEmpty = q("    1. Červená\n    2. Modrá\n  ❯ 3. Type something else\n", own)
        fun got(before: String, after: String, event: String = newEvent("askdone")): String {
            events(ev("work", 1_000), ev("ask", 2_000)); screen.writeText(before); File(root, "deaf").writeText("")
            onType.writeText(screenBecomes(after) + "\n" + event + "\n")
            return text(ask, "zelená").also { File(root, "deaf").delete() }
        }
        val typed = "STALE_TYPED paste %3 zelená"; val nobodyKnows = " paste %3 zelená"
        assertEquals(typed, got(opened, q("    1. Červená\n    2. Modrá\n  ❯ 3. zelená\n", own)))
        assertEquals(typed, got(ownEmpty, q("    1. Červená\n    2. Modrá\n  ❯ 3. zelená\n", own)), "its own answer had the focus before")
        assertEquals(typed, got(opened, q("    1. [ ] Červená\n  ❯ 2. [✔] zelená\n", own.replace("submit", "confirm"))), "with check boxes")
        // its end in a low pane: the pointer is out. No new event is needed, without the pointer no Enter goes
        val low = "       zelená\n ↑ 9 more lines · +3 more options\n  enter to submit · ctrl+g to edit in VS\n  Code · esc to cancel\n"
        assertEquals(typed, got(opened, low, event = ""), "a long answer")
        assertEquals(nobodyKnows, got(opened, opened), "swallowed")
        assertEquals(nobodyKnows, got(ownEmpty, ownEmpty), "swallowed, its own answer had the focus and is empty")
        assertEquals(nobodyKnows, got(opened, opened.replace("Jakou barvu", "Kdy").replace("Červená", "Dnes")), "the next question")
        assertEquals(nobodyKnows, got(opened, q("    1. Dnes\n  ❯ 2. Zítra\n    3. Type something else\n", select)), "the next question, an arrow in the terminal")
        assertEquals(nobodyKnows, got(opened, PERM_SCREEN.replace(" Esc to", " ↑ 3 more lines\n Esc to")), "a permission")
        assertEquals(nobodyKnows, got(opened, "● Napiš\n  enter to submit\n" + box()), "the conversation")
        assertEquals(nobodyKnows, got(opened, ""), "tmux gave no screen")
    }

    /** Tmux would refuse too: the look of the script is the first of two, and nothing is put into a buffer for it. */
    @Test fun aLookThatSeesNoBoxPutsNothingIntoTmux() {
        events(ev("work", 1_000)); screen.writeText(PERM_SCREEN)
        File(root, "at-paste").writeText("echo >> '$root/loads'\n")
        assertEquals("NOBOX ", text(ServerExpectation.Working))
        assertTrue(!File(root, "loads").exists())
        screen.writeText(box())
        assertEquals("SENT paste %3 1 + send-keys -t %3 Enter", text(ServerExpectation.Working))
        assertTrue(File(root, "loads").exists())
    }

    @Test fun aTextGoesIntoEveryShapeOfTheBox() {
        events(ev("work", 1_000))
        val ok = "SENT paste %3 1 + send-keys -t %3 Enter"
        for ((what, shown) in listOf(
            "a draft" to box("rozepsano"), "shell mode" to box().replace("❯", "!"), "its name in the rule" to "──── oprava chatu ─\n❯\u00a0\n$rule20\n",
            "a long name" to " dlouhe jmeno… ─\n❯\u00a0\n$rule20\n", "the lower rule cut off" to "$rule20\n❯\u00a0\n",
            "the command menu above" to box("/", above = "  ❯ /add-dir   Add a directory"),
            "a dialog quoted in the conversation" to box(above = "● Takhle:\n    ❯ 1. Yes\n      2. No"),
            "a numbered message" to box(above = "❯ 1. first point"),
        )) {
            screen.writeText(shown.replace("❯\u00a0", "❯\u00a0"))
            if (what == "shell mode") onType.writeText("sed -i 's/^!\u00a0/!\u00a01/' '$screen'\n")
            assertEquals(ok, text(ServerExpectation.Working), what)
        }
        // taller than the pane lets it be: only its last rows show
        screen.writeText("── ↑ 14 more ${rule20}\n  slovo\n  slovo\n$rule20\n")
        onType.writeText("sed -i '3s/\$/ 1/' '$screen'\n")
        assertEquals(ok, text(ServerExpectation.Working), "a long draft")
        // the same in a narrow pane of a session with a name: it stands where the rule would go on
        screen.writeText("─── ↑ 23 more  Projekt s hodne dlouhym naz… ─\n  slovo\n  slovo\n$rule20\n")
        onType.writeText("sed -i '3s/\$/ 1/' '$screen'\n")
        assertEquals(ok, text(ServerExpectation.Working), "a long draft under a name")
    }

    /** A loaded server draws the text later than usual: Enter waits for it, and only for it. */
    @Test fun enterWaitsForATextThatIsDrawnLate() {
        events(ev("work", 1_000))
        val drawn = File(root, "drawn").apply { writeText(box("1")) }
        File(root, "deaf").writeText("")
        onType.writeText("( sleep 1; cp '$drawn' '$screen' ) >/dev/null 2>&1 &\n")
        File(root, "at-key").writeText("cp '$screen' '$root/at-enter'\n")
        assertEquals("SENT paste %3 1 + send-keys -t %3 Enter", text(ServerExpectation.Working))
        assertEquals(drawn.readText(), File(root, "at-enter").readText(), "what stood on the screen when Enter went")
    }

    /** A tmux server that hangs in the middle: every call of a text ends by itself, long before the exec's 8 s. */
    @Test fun aTmuxThatHangsAroundATextIsCutOff() {
        events(ev("work", 1_000))
        for ((call, want) in listOf("load-buffer" to "FAILED delete-buffer -b", "if-shell" to " paste %3 1")) {
            screen.writeText(box()); File(root, "hang").writeText(call)
            val t0 = System.currentTimeMillis()
            val got = text(ServerExpectation.Working)
            val ms = System.currentTimeMillis() - t0
            assertTrue(got.startsWith(want), "$call: $got")
            assertTrue(ms < 8_000, "$call: $ms ms")
        }
    }

    /** Two replies at once (a watch and a phone): each pastes its own text. */
    @Test fun aReplyInTheMiddleOfAnotherOneDoesNotTakeItsText() {
        events(ev("work", 1_000))
        val other = File(root, "other.sh").apply { writeText(ReplyGuard.serverCommand(tmux, ServerExpectation.Working, "druha")) }
        // the first text is in its buffer and not pasted yet
        File(root, "at-paste").writeText("rm -f '$root/at-paste'\nbash '$other' > '$root/other.out'\n")
        assertEquals("SENT paste %3 druha + send-keys -t %3 Enter + paste %3 prvni + send-keys -t %3 Enter", text(ServerExpectation.Working, "prvni"))
        assertEquals("CR_REPLY SENDING\nCR_REPLY SENT\n", File(root, "other.out").readText())
    }

    @Test fun aPaneScrolledBackTakesNoText() {
        events(ev("work", 1_000))
        File(root, "pane").writeText("1 100\n")
        assertEquals("NOBOX ", text(ServerExpectation.Working))
    }

    @Test fun oneLookThatFellIntoARedrawIsNoRefusal() {
        events(ev("work", 1_000))
        val whole = File(root, "whole").apply { writeText(box()) }
        screen.writeText("● Hotovo.\n")
        File(root, "at-list").writeText("( sleep .15; cp '$whole' '$screen' ) >/dev/null 2>&1 &\n")
        File(bin, "tmux").writeText(File(bin, "tmux").readText().replace("if [ \"\$1\" = list-panes ]; then ", "if [ \"\$1\" = list-panes ]; then bash '$root/at-list'; "))
        assertEquals("SENT paste %3 1 + send-keys -t %3 Enter", text(ServerExpectation.Working))
    }

    @Test fun aTypedAnswerGoesOnlyToTheQuestionItIsFor() {
        val ask = ServerExpectation.Dialog("ask", 2_000)
        events(ev("work", 1_000), ev("ask", 2_000))
        screen.writeText(ASK_SCREEN)
        assertEquals("SENT paste %3 2 + send-keys -t %3 Enter", text(ask, "2"), "as an own answer, not as the second option")
        screen.writeText(ASK_SCREEN.replace("  Ask · Barva\n", "  Ask  Barva  Termín  Submit\n"))
        assertEquals("SENT paste %3 fialová + send-keys -t %3 Enter", text(ask, "fialová"))
        for (other in listOf(PERM_SCREEN, box(), "  Ask · Barva\n$PERM_SCREEN", "  Select model\n\n  ❯ 1. Default\n    2. Haiku\n")) {
            screen.writeText(other)
            assertEquals("NOBOX ", text(ask, "1"), other)
        }
        // a pane too low for the question: Claude cuts its top off, the header too, at once or when the answer takes more rows
        val low = ASK_SCREEN.substringAfter("  Jakou barvu?\n").replace("\n  enter to", " ↑ 5 more lines\n  enter to")
        screen.writeText(low)
        assertEquals("SENT paste %3 fialová + send-keys -t %3 Enter", text(ask, "fialová"), low)
        screen.writeText(ASK_SCREEN)
        onType.writeText("sed -i '1,4d; s/^  enter to/ ↑ 1 more line\\n&/' '$screen'\n")
        assertEquals("SENT paste %3 fialová + send-keys -t %3 Enter", text(ask, "fialová"), screen.readText())
        // a permission in its place is cut off the same way, its pointer stands in the second column
        val lowPerm = PERM_SCREEN.substringAfter("Vytvor soubor\n").replace(" Esc to", " ↑ 3 more lines\n Esc to")
        screen.writeText(lowPerm)
        assertEquals("NOBOX ", text(ask, "1"), lowPerm)
        screen.writeText(low)
        onType.writeText(screenBecomes(lowPerm) + "\n")
        assertEquals(" paste %3 1", text(ask, "1"), lowPerm)
        // it comes between the script's last look and the call with the paste, or the one with the Enter
        for ((call, want) in listOf("at-paste" to "NOBOX ", "at-key" to " paste %3 1")) {
            screen.writeText(low)
            File(root, call).writeText(screenBecomes(lowPerm) + "\n")
            assertEquals(want, text(ask, "1"), call)
            File(root, call).delete()
        }
        // the next question opened meanwhile: its first option has the focus
        screen.writeText(ASK_SCREEN)
        onType.writeText(screenBecomes(ASK_SCREEN.replace("    2. ", "    2. Ne ")) + "\n")
        assertEquals(" paste %3 fialová", text(ask, "fialová"))
        events(ev("ask", 1_990), ev("ask", 2_000))
        screen.writeText(ASK_SCREEN)
        assertEquals("QUEUED ", text(ask, "fialová"), "two questions wait: nobody knows which one is shown")
    }

    @Test fun whatIsTypedIsTheTextAndNothingOfTheScript() {
        events(ev("stop", 1_000))
        for (t in listOf("--help", "-n", "a\nb\n  c", "/compact neco", "!ls", "@SAY@ §1 @TURN@ %s \\n", "příliš 🙂 „kůň“", "x".repeat(20_000))) {
            sent.delete(); screen.writeText(box())
            assertEquals("CR_REPLY SENT", run(ServerExpectation.Ready(0), t))
            assertEquals("paste %3 $t\nsend-keys -t %3 Enter\n", keys())
        }
        sent.delete(); screen.writeText(box())
        run(ServerExpectation.Ready(0), "konec\u001b[201~1\r\n\\")
        assertEquals("paste %3 konec1\n\\ \nsend-keys -t %3 Enter\n", keys(), "nothing that ends the paste, and a closing backslash makes no new line of the Enter")
        sent.delete()
        assertEquals("CR_REPLY FAILED", run(ServerExpectation.Ready(0), " \n"))
        assertEquals("", keys())
    }

    /** tmux failed: what is said depends on whether the buffer is still there, and it never stays. */
    @Test fun aPasteTmuxRefusedIsNotSentAndLeavesNoBuffer() {
        events(ev("stop", 1_000))
        File(root, "paste.py").writeText("")
        assertEquals("CR_REPLY FAILED", run(ServerExpectation.Ready(0)), "deleted: it was not pasted")
        assertTrue(Regex("delete-buffer -b crr\\d+\n").matches(keys()), keys())
        File(bin, "tmux").writeText(File(bin, "tmux").readText().replace("if [ \"\$1\" = load-buffer ]", "[ \"\$1\" = delete-buffer ] && exit 1\nif [ \"\$1\" = load-buffer ]"))
        assertEquals("", run(ServerExpectation.Ready(0)), "SENDING stays the last word")
    }

    // ------------------------------------------------------------ verification review (fix2)

    @Test fun theKeysGoToTheMainPaneNeverToTheActivePaneOfTheWindow() {
        events(ev("stop", 1_000))
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Ready(0)))
        assertEquals("paste %3 ahoj\nsend-keys -t %3 Enter\n", keys())
    }

    @Test fun noMainPaneMeansNothingIsSent() {
        File(bin, "tmux").writeText("#!/bin/bash\nexit 1\n")
        events(ev("stop", 1_000))
        assertEquals("CR_REPLY NOPANE", run(ServerExpectation.Ready(0)))
    }

    @Test fun aHungTmuxIsCutOffBeforeAnyKeyAndCountsAsNotSent() {
        File(bin, "tmux").writeText("#!/bin/bash\nexec sleep 30\n")
        events(ev("stop", 1_000))
        val t0 = System.currentTimeMillis()
        val out = run(ServerExpectation.Ready(0))
        assertEquals("CR_REPLY NOPANE", out, "list-panes timed out (124): no pane, nothing sent")
        assertTrue(System.currentTimeMillis() - t0 < 6_000, "capped at 2 s (+1 s kill), not the exec's 8 s")
        assertEquals(RefuseReason.NOT_VERIFIABLE, ReplyGuard.serverResult(out))
    }

    @Test fun aDialogThatOpensWhileTheTextIsTypedGetsNoEnter() {
        events(ev("work", 1_000))
        onType.writeText("printf '%s\\n' '${ev("perm", 2_000)}' >> '${File(home, ".cache/claude-remote/events").absolutePath}'\n")
        assertEquals("CR_REPLY STALE_TYPED", run(ServerExpectation.Working, "a pak tohle"))
        assertEquals("paste %3 a pak tohle\n", keys(), "typed, but Enter would have picked the dialog's default")
        assertEquals(RefuseReason.TYPED_NOT_SENT, ReplyGuard.serverResult("CR_REPLY SENDING\nCR_REPLY STALE_TYPED"))
    }

    @Test fun anEndedSessionHoldsAShellAndTakesNoInstruction() {
        events(ev("work", 1_000), ev("end", 2_000))
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Working))
        assertEquals("", keys())
    }

    @Test fun aFreshlyStartedSessionIsIdle() {
        events(ev("end", 1_000), ev("start", 2_000))
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Idle))
    }

    @Test fun aTrailingSemicolonStaysLiteral() {
        events(ev("stop", 1_000))
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Ready(0), "přidej test; pak commitni;"))
        assertTrue(keys().startsWith("paste %3 přidej test; pak commitni;\n"), keys())
    }

    /** A message of the voice assistant: of all who send it, whatever device, one types it. */
    @Test fun aClaimedMessageIsTypedOnceAndAgainOnlyOnTheUsersWord() {
        events(ev("stop", 1_000))
        fun send(again: Boolean = false) = run(ServerExpectation.Idle, "ahoj", emptyInput = true, once = ReplyGuard.Once("d1-1", again)).replace(Regex(" \\d+$"), "")
        val typed = "paste %3 ahoj\nsend-keys -t %3 Enter\n"
        // refused before any key: no claim, the next tap may send
        drawScreen("rozepsané")
        assertEquals("CR_REPLY DRAFT", send())
        assertTrue(!File(home, ReplyGuard.CLAIMS_PATH).exists())
        drawScreen(null)
        assertEquals("CR_REPLY SENT", send())
        assertEquals(typed, keys())
        assertEquals("CR_REPLY CLAIMED", send())
        assertEquals(typed, keys())
        assertEquals(RefuseReason.ALREADY_ANSWERED, ReplyGuard.serverResult("CR_REPLY CLAIMED"))
        // the first one's text stands in the input, or Claude works on it: that is no plain refusal
        drawScreen("ahoj")
        assertEquals("CR_REPLY CLAIMED", send())
        assertEquals("CR_REPLY DRAFT", send(again = true))
        drawScreen(null)
        events(ev("stop", 1_000), ev("work", 2_000))
        assertEquals("CR_REPLY CLAIMED", send())
        assertEquals("CR_REPLY STALE", send(again = true))
        events(ev("stop", 1_000))
        assertEquals(typed, keys())
        assertEquals("CR_REPLY SENT", send(again = true))
        assertEquals(typed + typed, keys())
        assertTrue(runCatching { ReplyGuard.Once("../x") }.isFailure)
    }

    @Test fun aClaimThatCannotBeWrittenTypesNothing() {
        events(ev("stop", 1_000))
        drawScreen(null)
        File(home, ".claude-remote").writeText("a file where the directory should be")
        assertEquals("CR_REPLY NOCLAIM", run(ServerExpectation.Idle, "ahoj", emptyInput = true, once = ReplyGuard.Once("d1-1")))
        assertEquals("", keys())
        assertEquals(RefuseReason.NOT_VERIFIABLE, ReplyGuard.serverResult("CR_REPLY NOCLAIM"))
    }

    /** `timeout` kills only the client: the tmux server carries out the queued key once it wakes up. */
    @Test fun aKeyTmuxDidNotAnswerForMayHaveGone() {
        events(ev("stop", 1_000))
        drawScreen(null)
        File(bin, "tmux").apply { writeText(readText().replace("if [ \"\$1\" = if-shell ]; then ", "if [ \"\$1\" = if-shell ]; then exit 124; ")) }
        assertEquals("", run(ServerExpectation.Idle, "ahoj", emptyInput = true, once = ReplyGuard.Once("d1-1")), "SENDING stays the last word")
        assertEquals("paste %3 ahoj\n", keys())
        assertTrue(claimed(), "it may have gone")
        drawScreen(null); sent.delete()
        assertEquals("", run(ServerExpectation.Idle, "ahoj", emptyInput = true), "for every other text too")
        assertEquals("paste %3 ahoj\n", keys(), "and it is not pressed again")
    }

    private fun claimed(id: String = "d1-1") = File(home, ReplyGuard.CLAIMS_PATH + "/" + id).isDirectory

    private fun voice(again: Boolean = false, id: String = "d1-1") =
        run(ServerExpectation.Idle, "ahoj", emptyInput = true, once = ReplyGuard.Once(id, again)).replace(Regex(" \\d+$"), "")

    /** Else the dictation could never be sent: every later tap would hear that somebody has typed it. */
    @Test fun aRefusalBeforeThePasteLeavesTheClaimFree() {
        fun refused(want: String, what: String) {
            assertEquals(want, voice(), what)
            assertEquals("" to false, keys() to claimed(), what)
        }
        events(ev("stop", 1_000))
        screen.writeText(PERM_SCREEN); refused("CR_REPLY NOBOX", "a dialog the log does not know of")
        drawScreen("rozepsané"); refused("CR_REPLY DRAFT", "a draft")
        drawScreen(null)
        File(root, "pane").writeText("1 100\n"); refused("CR_REPLY NOBOX", "a pane scrolled back"); File(root, "pane").delete()
        // the look of the script still saw the box, tmux itself does not
        File(root, "at-paste").writeText(screenBecomes(PERM_SCREEN) + "\n"); refused("CR_REPLY NOBOX", "a dialog right before the paste"); File(root, "at-paste").delete()
        drawScreen(null)
        File(root, "hang").writeText("list-panes"); refused("CR_REPLY NOPANE", "no pane"); File(root, "hang").delete()
        events(ev("work", 1_000)); refused("CR_REPLY STALE", "a session at work")
        events(ev("stop", 1_000))
        assertEquals("CR_REPLY SENT", voice())
        assertEquals("paste %3 ahoj\nsend-keys -t %3 Enter\n" to true, keys() to claimed(), "and now it goes, once")
    }

    @Test fun aTextThatStaysInTheBoxKeepsItsClaim() {
        events(ev("stop", 1_000)); drawScreen(null)
        onType.writeText("printf '%s\\n' '${ev("perm", 2_000)}' >> '${File(home, ".cache/claude-remote/events").absolutePath}'\n")
        assertEquals("CR_REPLY STALE_TYPED", voice())
        assertEquals("CR_REPLY CLAIMED", voice())
        assertEquals("paste %3 ahoj\n", keys())
    }

    /** The paste got no answer: a buffer that could be deleted was never pasted, one that is gone may have been. */
    @Test fun anUncertainPasteKeepsTheClaimUnlessItsBufferIsStillThere() {
        events(ev("stop", 1_000)); drawScreen(null)
        File(root, "paste.py").writeText("import sys; sys.exit(124)\n")
        assertEquals("CR_REPLY FAILED", voice())
        assertTrue(!claimed() && Regex("delete-buffer -b crr\\d+\n").matches(keys()), keys())
        File(bin, "tmux").apply { writeText(readText().replace("if [ \"\$1\" = load-buffer ]", "[ \"\$1\" = delete-buffer ] && exit 1\nif [ \"\$1\" = load-buffer ]; then echo >> '$root/pastes'; fi\nif [ \"\$1\" = load-buffer ]")) }
        assertEquals("", voice(), "SENDING stays the last word")
        assertTrue(claimed())
        assertEquals("CR_REPLY CLAIMED", voice())
        assertEquals("\n", File(root, "pastes").readText(), "one paste, never tried again")
    }

    /** The connection broke while the text went in: nobody took the claim back, so nobody types it a second time. */
    @Test fun aScriptThatIsCutOffKeepsTheClaim() {
        events(ev("stop", 1_000)); drawScreen(null)
        val pid = File(root, "pid")
        File(root, "at-paste").writeText("until [ -s '$pid' ]; do sleep .02; done; kill -9 \$(cat '$pid')\n")
        val pb = ProcessBuilder("bash", "-c", ReplyGuard.serverCommand(tmux, ServerExpectation.Idle, "ahoj", emptyInput = true, once = ReplyGuard.Once("d1-1")))
        pb.environment()["HOME"] = home.absolutePath; pb.environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
        val p = pb.start(); File(root, "pid.new").writeText("${p.pid()}"); File(root, "pid.new").renameTo(pid)
        assertEquals("CR_REPLY SENDING\n", p.inputStream.bufferedReader().readText())
        assertTrue(p.waitFor() != 0)
        File(root, "at-paste").delete()
        assertTrue(claimed())
        assertEquals("CR_REPLY CLAIMED", voice())
    }

    /** A second device sends the same message at the worst moment: the text of the first one is about to go in. */
    @Test fun ofTwoDevicesInTheMiddleOfEachOtherOneTypes() {
        events(ev("stop", 1_000)); drawScreen(null)
        fun second(again: Boolean) = File(root, "second.sh").apply {
            writeText(ReplyGuard.serverCommand(tmux, ServerExpectation.Idle, "ahoj", emptyInput = true, once = ReplyGuard.Once("d1-1", again)))
        }
        val out = File(root, "second.out")
        File(root, "at-paste").writeText("rm -f '$root/at-paste'\nbash '${second(false)}' > '$out'\n")
        assertEquals("CR_REPLY SENT", voice())
        assertEquals("CR_REPLY CLAIMED\n", out.readText())
        assertEquals("paste %3 ahoj\nsend-keys -t %3 Enter\n", keys())
        // the first one is refused after all: the claim is free again, whatever the second one was told
        safeDeleteTree(File(home, ReplyGuard.CLAIMS_PATH)); sent.delete(); drawScreen(null)
        File(root, "at-paste").writeText("rm -f '$root/at-paste'\nbash '$root/second.sh' > '$out'\n${screenBecomes(PERM_SCREEN)}\n")
        assertEquals("CR_REPLY NOBOX", voice())
        assertEquals("CR_REPLY CLAIMED\n" to "", out.readText() to keys())
        assertTrue(!claimed())
        // the second one had the user's word to send it again and typed it: the first one must not take the claim from under it
        drawScreen(null); second(true)
        File(root, "at-paste").writeText("rm -f '$root/at-paste'\nbash '$root/second.sh' > '$out'\n${screenBecomes(PERM_SCREEN)}\n")
        assertEquals("CR_REPLY CLAIMED", voice(), "not sent by this one, but typed by the other")
        assertTrue("CR_REPLY SENT" in out.readText(), out.readText())
        assertEquals("paste %3 ahoj\nsend-keys -t %3 Enter\n", keys())
        drawScreen(null)
        assertEquals("CR_REPLY CLAIMED", voice())
    }

    /**
     * The first question found the claim free, then the other device typed the text: it is what this one refuses for. "Not sent" with an
     * offer to put it into the draft would send it a second time.
     */
    @Test fun aRefusalAsksOnceMoreWhetherAnotherDeviceHasTypedIt() {
        val out = File(root, "second.out"); val now = File(root, "after-the-question")
        // the first command behind the question about the claim
        File(bin, "base64").apply {
            writeText("#!/bin/bash\nif [ -f '$now' ]; then mv '$now' '$now.sh'; bash '$now.sh'; fi\nPATH=\${PATH#*:}; exec base64 \"\$@\"\n"); setExecutable(true)
        }
        val second = File(root, "second.sh").apply {
            writeText(ReplyGuard.serverCommand(tmux, ServerExpectation.Idle, "ahoj", emptyInput = true, once = ReplyGuard.Once("d1-1")))
        }
        for ((token, then) in listOf(
            "DRAFT" to "", "STALE" to newEvent(), "NOHOOKS" to "mv '$home/.cache/claude-remote/events' '$root/old-events'", "NOPANE" to "echo list-panes > '$root/hang'", "NOBOX" to screenBecomes(PERM_SCREEN),
        )) for (again in listOf(false, true)) {
            events(ev("stop", 1_000)); drawScreen(null); sent.delete(); File(root, "hang").delete(); safeDeleteTree(File(home, ReplyGuard.CLAIMS_PATH))
            now.writeText("bash '$second' > '$out'\n$then\n")
            assertEquals(if (again) "CR_REPLY $token" else "CR_REPLY CLAIMED", voice(again), "$token, again=$again")
            assertTrue("CR_REPLY SENT" in out.readText(), out.readText())
            assertEquals("paste %3 ahoj\nsend-keys -t %3 Enter\n", keys(), "$token: typed once")
        }
    }

    /** The own claim is given back before the question, so it is never taken for another device's. */
    @Test fun aPasteThatFailedIsClaimedOnlyByAnother() {
        events(ev("stop", 1_000)); drawScreen(null)
        File(root, "paste.py").writeText("import sys; sys.exit(124)\n")
        assertEquals("CR_REPLY FAILED" to false, voice() to claimed())
        // the other one, on the user's word, is at it as well: its directory inside keeps the claim
        val inside = File(home, ReplyGuard.CLAIMS_PATH + "/d1-1/77")
        File(bin, "tmux").apply { writeText(readText().replace("if [ \"\$1\" = load-buffer ]", "[ \"\$1\" = delete-buffer ] && mkdir -p '$inside'\nif [ \"\$1\" = load-buffer ]")) }
        assertEquals("CR_REPLY CLAIMED" to true, voice() to claimed())
    }

    /** What was dictated and when is nobody else's business. */
    @Test fun theDirectoriesOfTheClaimsAreTheUsersOwn() {
        events(ev("stop", 1_000)); drawScreen(null)
        File(root, "voice.sh").writeText("umask 022\n" + ReplyGuard.serverCommand(tmux, ServerExpectation.Idle, "ahoj", emptyInput = true, once = ReplyGuard.Once("d1-1")))
        val pb = ProcessBuilder("bash", "$root/voice.sh")
        pb.environment()["HOME"] = home.absolutePath; pb.environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
        val p = pb.start(); val out = p.inputStream.bufferedReader().readText(); p.waitFor()
        assertTrue("CR_REPLY SENT" in out && claimed(), out)
        for (dir in listOf(ReplyGuard.CLAIMS_PATH, ReplyGuard.CLAIMS_PATH.substringBeforeLast('/'))) {
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(File(home, dir).toPath())), dir)
        }
    }

    @Test fun anotherTryOnTheUsersWordLeavesTheClaimItFound() {
        events(ev("stop", 1_000)); drawScreen(null)
        assertEquals("CR_REPLY SENT", voice())
        drawScreen(null)
        File(root, "at-paste").writeText(screenBecomes(PERM_SCREEN) + "\n")
        assertEquals("CR_REPLY NOBOX", voice(again = true))
        assertTrue(claimed(), "the first text did go in")
        // without a claim (the server lost it) it takes one of its own, and gives that back
        drawScreen(null)
        assertEquals("CR_REPLY NOBOX", voice(again = true, id = "d2-1"))
        assertTrue(!claimed("d2-1"))
    }

    /** Really at once, not one inside the other. */
    @Test fun manyDevicesAtOnceTypeOneText() {
        events(ev("stop", 1_000)); drawScreen(null)
        val all = (1..6).map { java.util.concurrent.CompletableFuture.supplyAsync { voice() } }.map { it.get() }
        assertEquals(1, all.count { it == "CR_REPLY SENT" }, "$all")
        assertEquals(1, Regex("paste %3 ahoj\n").findAll(keys()).count(), keys())
    }

    @Test fun anExecThatStopsAfterSendingMaySentTheKeys() {
        assertEquals(RefuseReason.MAYBE_SENT, ReplyGuard.serverResult("CR_REPLY SENDING\n"))
        assertEquals(RefuseReason.NO_HOOKS, ReplyGuard.serverResult("CR_REPLY NOHOOKS"))
        assertEquals(RefuseReason.NOT_VERIFIABLE, ReplyGuard.serverResult("CR_REPLY NOPANE"))
    }

    /**
     * The real tmux, on a PRIVATE socket: its own TMUX_TMPDIR inside this test's temp root AND
     * `-L cr-reply-test` on every call, the ones [ReplyGuard.serverCommand] makes included — a
     * `tmux` wrapper first on PATH adds it and execs the Gradle test shim, which refuses the live
     * socket anyway. Czech text ending in `;` arrives literally in the main pane, Enter included.
     */
    @Test fun realTmuxReceivesCzechTextWithATrailingSemicolonLiterally() {
        // Reported as skipped, never a silent pass.
        org.junit.Assume.assumeTrue(
            "SKIPPED: no tmux in /usr/bin or /usr/local/bin",
            listOf("/usr/bin/tmux", "/usr/local/bin/tmux").any { File(it).canExecute() },
        )
        val tmuxDir = File(root, "t").apply { mkdirs() }
        org.junit.Assume.assumeTrue(
            "SKIPPED: socket directory ${tmuxDir.absolutePath} is over 70 characters (socket path limit 108 bytes)",
            tmuxDir.absolutePath.length <= 70,
        )
        val shim = System.getProperty("clauderemote.test.shimDir")?.let { File(it, "tmux") }?.takeIf { it.canExecute() }
        org.junit.Assume.assumeTrue("SKIPPED: the Gradle test tmux shim is not available", shim != null)
        shim!!
        // Replaces the recording stub: every tmux call of this test goes to the private named socket.
        // The shim runs with the PATH Gradle gave it (without this wrapper's directory), or its
        // "next tmux on PATH" would be this wrapper again — an endless exec loop.
        val gradlePath = System.getenv("PATH") ?: "/usr/bin:/bin"
        File(bin, "tmux").writeText(
            "#!/bin/bash\nPATH='$gradlePath' exec '${shim.absolutePath}' -L cr-reply-test \"\$@\"\n",
        )
        val out = File(root, "pane-out")
        fun tmuxEnv(pb: ProcessBuilder) = pb.apply {
            environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
            environment()["HOME"] = home.absolutePath
            environment()["TMUX_TMPDIR"] = tmuxDir.absolutePath
            environment().remove("TMUX")
            environment().remove("TMUX_PANE")
            redirectErrorStream(true)
        }
        // The wrapper by its path: ProcessBuilder looks a bare name up in the JVM's own PATH and would start the shim first,
        // which hands the wrapper a finished -S, and that wins over the wrapper's -L.
        val wrapper = File(bin, "tmux").absolutePath
        val start = tmuxEnv(ProcessBuilder(wrapper, "-u", "new-session", "-d", "-s", tmux, "-x", "80", "-y", "10", "printf '%s\\n❯\u00a0' $rule20; cat > '${out.absolutePath}'"))
            .start()
        val started = start.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
        if (!started) start.destroyForcibly()
        assertTrue(started && start.exitValue() == 0, "tmux new-session on the private socket failed")
        try {
            events(ev("stop", 1_000))
            val pb = tmuxEnv(ProcessBuilder("bash", "-c", ReplyGuard.serverCommand(tmux, ServerExpectation.Ready(0), "přidej test; pak commitni;")))
            val p = pb.start()
            val res = p.inputStream.bufferedReader().readText()
            assertTrue(p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS), "the reply command hung")
            assertTrue("CR_REPLY SENT" in res, res)
            val end = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < end && !(out.exists() && out.readText().endsWith("\n"))) Thread.sleep(50)
            assertEquals("přidej test; pak commitni;\n", out.readText(Charsets.UTF_8))
            fun tmux(vararg a: String) = tmuxEnv(ProcessBuilder(wrapper, "-u", *a)).start().let { r -> r.inputStream.bufferedReader().readText().also { r.waitFor() } }
            assertEquals("", tmux("list-buffers"))
            // the same pane shows a permission now
            File(root, "dialog").writeText(PERM_SCREEN)
            tmux("respawn-pane", "-k", "-t", "=$tmux:", "cat '$root/dialog'; cat > '${out.absolutePath}'")
            while (System.currentTimeMillis() < end + 5_000 && "4. No" !in tmux("capture-pane", "-p", "-t", "=$tmux:")) Thread.sleep(50)
            val q = tmuxEnv(ProcessBuilder("bash", "-c", ReplyGuard.serverCommand(tmux, ServerExpectation.Ready(0), "1"))).start()
            assertEquals("CR_REPLY SENDING\nCR_REPLY NOBOX\n", q.inputStream.bufferedReader().readText())
            assertEquals("" to "", out.readText() to tmux("list-buffers"))
        } finally {
            // the private named socket only (wrapper adds -L cr-reply-test, TMUX_TMPDIR is ours)
            tmuxEnv(ProcessBuilder(wrapper, "kill-server")).start().waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    // ---- Jarvis' conversation mode (F5a): the input box must be empty right before the keys ----

    private val esc = "\u001b"
    private val rule = "$esc[38;5;244m" + "─".repeat(40) + "$esc[39m"

    /** A Claude Code 2.1 screen: the box row is `❯`+NBSP right below a rule ([box] typed, else the dim placeholder). */
    private fun drawScreen(box: String?, cursor: Boolean = true) {
        val row = when {
            box != null -> "$esc[39m❯\u00a0$box"
            cursor -> "$esc[39m❯\u00a0$esc[7mT$esc[0m$esc[2mry \"write a test for <filepath>\"$esc[0m"
            else -> "$esc[39m❯\u00a0$esc[2mTry \"fix lint errors\"$esc[0m"
        }
        screen.writeText(listOf("● PONG", "$esc[38;5;246m✻$esc[39m Baked for 2s", rule, row, rule, "  ⏵⏵ bypass permissions on").joinToString("\n") + "\n")
    }

    @Test fun aSpokenPromptGoesInOnlyOverAnEmptyInputBox() {
        events(ev("stop", 1_000))
        drawScreen(box = null)
        val before = System.currentTimeMillis()
        val out = run(ServerExpectation.Idle, "[hlas] co je nového", emptyInput = true)
        // SENT carries the server's ms right before Enter: the app reads only a later Stop as the answer
        assertTrue(Regex("CR_REPLY SENT \\d{13}").matches(out), out)
        assertEquals(null, ReplyGuard.serverResult(out))
        val at = ReplyGuard.sentAtServerMs(out)!!
        assertTrue(at in (before - 1_000)..(System.currentTimeMillis() + 1_000), "$at")
        assertTrue(keys().contains("paste %3 [hlas] co je nového"), keys())
        // a quick answer may end while tmux is still at the Enter
        sent.delete(); drawScreen(box = null)
        File(root, "at-key").writeText("date +%s%3N > '$root/enter-ms'; sleep .3\n")
        val sentAt = ReplyGuard.sentAtServerMs(run(ServerExpectation.Idle, emptyInput = true))!!
        val enterAt = File(root, "enter-ms").readText().trim().toLong()
        assertTrue(sentAt <= enterAt, "$sentAt is behind the Enter at $enterAt")
        sent.delete()
        drawScreen(box = null, cursor = false)
        assertTrue(run(ServerExpectation.Idle, emptyInput = true).startsWith("CR_REPLY SENT "), "the placeholder without the cursor is empty too")
    }

    /** F6a A1: Claude 2.1.357 writes the session's name over the whole upper rule. */
    @Test fun aLongNameOfTheSessionIsStillTheRuleOfTheBox() {
        val name = "$esc[38;5;114m $esc[38;5;244m[jarvis wake w-20261201T101500-ab12]… ─"
        events(ev("stop", 1_000))
        drawScreen(box = null)
        screen.writeText(screen.readText().replaceFirst(rule, name))
        assertEquals("CR_REPLY IDLE", runIdleCheck())
        assertTrue(run(ServerExpectation.Idle, emptyInput = true).startsWith("CR_REPLY SENT "))
        sent.delete()
        drawScreen(box = "rozepsan")
        screen.writeText(screen.readText().replaceFirst(rule, name))
        assertEquals("CR_REPLY DRAFT", run(ServerExpectation.Idle, emptyInput = true))
        assertEquals("", keys())
    }

    @Test fun aDraftInTheBoxStopsASpokenPrompt() {
        events(ev("stop", 1_000))
        drawScreen(box = "rozepsan")
        assertEquals("CR_REPLY DRAFT", run(ServerExpectation.Idle, "[hlas] ano", emptyInput = true))
        assertEquals("", keys(), "nothing typed after the draft")
    }

    @Test fun noBoxOnTheScreenStopsASpokenPrompt() {
        events(ev("stop", 1_000))
        screen.delete()
        assertEquals("CR_REPLY NOBOX", run(ServerExpectation.Idle, emptyInput = true), "no capture at all")
        screen.writeText("Resume a conversation\n❯ 1. yesterday\n")
        assertEquals("CR_REPLY NOBOX", run(ServerExpectation.Idle, emptyInput = true), "another screen holds no draft, and nobody is told so")
        assertEquals("CR_REPLY DRAFT", runIdleCheck(), "a switch of the account waits as before")
        assertEquals("", keys())
    }

    @Test fun theDraftCheckRunsOnlyAfterTheEventCheck() {
        events(ev("work", 1_000))
        drawScreen(box = null)
        assertEquals("CR_REPLY STALE", run(ServerExpectation.Idle, emptyInput = true))
    }

    @Test fun withoutTheFlagTheBoxIsNotRead() {
        events(ev("stop", 1_000))
        drawScreen(box = "rozepsan")
        assertEquals("CR_REPLY SENT", run(ServerExpectation.Idle), "the watch's reply path is unchanged (no time either)")
    }

    // ---- F5d: the idle check before Jarvis' account switch types nothing ----

    private fun runIdleCheck(): String {
        val pb = ProcessBuilder("bash", "-c", ReplyGuard.idleCheckCommand(tmux))
        pb.environment()["HOME"] = home.absolutePath
        pb.environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
        pb.redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out.trim()
    }

    @Test fun theIdleCheckSaysIdleOnlyForAnIdleEmptyPaneAndNeverTypes() {
        events(ev("stop", 1_000))
        drawScreen(box = null)
        assertEquals("CR_REPLY IDLE", runIdleCheck())
        assertEquals(null, ReplyGuard.idleCheckResult(runIdleCheck()))
        drawScreen(box = "rozepsan")
        assertEquals(RefuseReason.DRAFT_IN_INPUT, ReplyGuard.idleCheckResult(runIdleCheck()))
        events(ev("work", 1_000))
        drawScreen(box = null)
        assertEquals(RefuseReason.PROMPT_CHANGED, ReplyGuard.idleCheckResult(runIdleCheck()))
        events(ev("perm", 1_000))
        assertEquals(RefuseReason.PROMPT_CHANGED, ReplyGuard.idleCheckResult(runIdleCheck()))
        assertEquals("", keys(), "no key, no Enter, ever")
        assertEquals(RefuseReason.NOT_VERIFIABLE, ReplyGuard.idleCheckResult(""))
        assertEquals(RefuseReason.NOT_VERIFIABLE, ReplyGuard.idleCheckResult("CR_REPLY SENT"), "a send is no idle answer")
    }

    @Test fun tmuxThatSaysNothingIsNoSuccess() {
        events(ev("work", 1_000), ev("perm", 2_000)); screen.writeText(PERM_SCREEN)
        File(root, "if-shell.py").writeText("")
        assertEquals(" ", yes("perm", 2_000)) // SENDING stays the last word
    }

    @Test fun aHookThatWritesALittleLaterIsSeen() {
        events(ev("work", 1_000), ev("perm", 2_000)); screen.writeText(PERM_SCREEN)
        meanwhile(1, "( sleep .15; printf '%s\\n' '${ev("perm", 2_030)}' >> '$home/.cache/claude-remote/events' ) >/dev/null 2>&1 &")
        assertEquals("STALE ", yes("perm", 2_000))
    }

    @Test fun aLongDialogStillChecksItsPointer() {
        val long = PERM_SCREEN.trimEnd().lines().toMutableList()
        val at = long.indexOfFirst { "touch /tmp/x" in it }
        val row = long[at]
        // the event holds the description, so the command may be of any length
        for (i in 1..150) long.add(at + i, row.replace("touch /tmp/x", "echo $i " + "a".repeat(110)))
        val text = long.joinToString("\n")
        events(ev("work", 1_000), ev("perm", 2_000)); screen.writeText(text)
        assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000))
        meanwhile(null, screenBecomes(text.replace("❯ 1. Yes", "  1. Yes").replace("  2. Yes, and always", "❯ 2. Yes, and always")))
        assertEquals("STALE ", yes("perm", 2_000))
    }

    /** W1: two agents edit files of one name; the pane has no room for `1 of 2` and the shown path is the end of both. */
    @Test fun anoToAnAgentsEditNeedsAFileNameNobodyElseHasInTheTurn() {
        val bg = "claude-remote-ev stop ${b64(tmux)} 1500 4242 ${b64("bg")}"
        fun shown(path: String, width: Int = 45, tool: String = "Create file") {
            File(root, "pane").writeText("0 $width\n")
            val header = if (width < 60) " Create file  · from the general-purpose\n              agent\n" else " $tool · from the general-purpose agent\n"
            screen.writeText("$RULE\n$header $path\n\n$DASH\n 1 x\n$DASH\n\n Do you want to create it?\n ❯ 1. Yes\n   2. No\n\n tab to amend · esc to cancel\n")
        }
        fun after(vararg said: String, newest: String = "Write: /h/proj/sub/package.json"): String {
            events(ev("stop", 500), ev("work", 1_000), bg, *said.mapIndexed { i, s -> ev("perm", 2_000L + i, says = s) }.toTypedArray(), ev("perm", 9_000, says = newest))
            return yes("perm", 9_000).trim().substringBefore(' ')
        }
        shown("package.json")
        assertEquals("QUEUED", after("Write: /h/proj/package.json"))
        assertEquals("QUEUED", after("Write: /h/proj/package.json", "Bash: neco", "Write: /h/proj/a.txt"))
        assertEquals("QUEUED", after("Write: /" + "x".repeat(590)), "a text the hook cut may end with any name")
        assertEquals("SENT", after("Write: /h/proj/package.json.bak", "Edit: /h/proj/package.json", "Bash: cat package.json", "Write: /h/package.json/x"))
        assertEquals("SENT", after())
        shown("s mezerou.txt")
        assertEquals("QUEUED", after("Write: /h/a/s mezerou.txt", newest = "Write: /h/b/s mezerou.txt"))
        shown("package.json", width = 200)
        assertEquals("SENT", after("Write: /h/proj/package.json"), "with room for the count its absence says that no other waits")
        // the other one belongs to a finished turn
        shown("package.json")
        events(ev("perm", 1_000, says = "Write: /h/proj/package.json"), ev("stop", 1_500), ev("perm", 9_000, says = "Write: /h/proj/sub/package.json"))
        assertEquals("SENT", yes("perm", 9_000).substringBefore(' '))
    }

    private fun edited(newest: String, vararg before: String, path: String = "a.txt", tool: String = "Create file", began: String = ev("stop", 500)): String {
        File(root, "pane").writeText("0 45\n")
        screen.writeText("$RULE\n $tool  · from the general-purpose\n              agent\n $path\n\n$DASH\n 1 x\n$DASH\n\n Do you want to create it?\n ❯ 1. Yes\n   2. No\n\n tab to amend · esc to cancel\n")
        events(*listOf(began).filter { it.isNotEmpty() }.toTypedArray(), ev("work", 1_000), *before, ev("perm", 9_000, says = newest))
        return yes("perm", 9_000).trim().substringBefore(' ')
    }

    @Test fun whatElseWasAskedInTheTurnIsReadWhole() {
        fun other(says: String) = ev("perm", 2_000, says = says)
        fun many(n: Int) = (1..n).map { ev("perm", 2_000L + it, says = "Bash: c$it") }.toTypedArray()
        assertEquals("QUEUED", edited("Edit: /h/b/a.txt", other("Edit: /h/a.txt"), tool = "Edit file"))
        assertEquals("QUEUED", edited("Write: /h/b/x: a.txt", other("Write: /h/x: a.txt"), path = "x: a.txt"))
        assertEquals("QUEUED", edited("Write: /h/b: c/a.txt", other("Write: /h/a.txt")))
        assertEquals("QUEUED", edited("Write: /h/b/a.txt", ev("perm", 1_500, says = "Write: /h/a.txt"), *many(45)))
        assertEquals("SENT", edited("Write: /h/b/a.txt", *many(38)))
        assertEquals("QUEUED", edited("Write: /h/b/a.txt", "claude-remote-ev perm ${b64(tmux)} 2000 4242"), "an event without its text")
        assertEquals("QUEUED", edited("Write: /h/b/a.txt", other("Write: /h/a.txt"), "claude-remote-ev stop ${b64(tmux)} 3000 4242 ${b64("bg")}"))
    }

    /** X1: an agent that compacts its context writes a `start` of its own while the other one waits. X4: the log is cut to its last rows. */
    @Test fun onlyANewProcessOrAFinishedTurnEndsTheSearch() {
        val other = ev("perm", 2_000, says = "Write: /h/a.txt")
        fun start(source: String) = "claude-remote-ev start ${b64(tmux)} 3000 4242 ${b64("source=$source exe=2.1.358")}"
        for (source in listOf("compact", "clear", "resume")) assertEquals("QUEUED", edited("Write: /h/b/a.txt", other, start(source)), source)
        assertEquals("SENT", edited("Write: /h/b/a.txt", other, start("startup")))
        assertEquals("SENT", edited("Write: /h/b/a.txt", other, ev("stop", 3_000)))
        assertEquals("QUEUED", edited("Write: /h/b/a.txt", began = ""), "nobody knows what was cut off")
    }

    /** X5: signs that take two columns leave less room for the count. */
    @Test fun aWideNameOfAnAgentTakesItsColumns() {
        fun at(width: Int): String {
            File(root, "pane").writeText("0 $width\n")
            screen.writeText("$RULE\n Create file · from the 审查代码员 agent\n a.txt\n\n$DASH\n 1 x\n$DASH\n\n Do you want to create it?\n ❯ 1. Yes\n   2. No\n\n esc to cancel\n")
            events(ev("stop", 500), ev("perm", 2_000, says = "Write: /h/a.txt"), ev("perm", 9_000, says = "Write: /h/b/a.txt"))
            return yes("perm", 9_000).trim().substringBefore(' ')
        }
        // the header takes 40 columns
        assertEquals(listOf("QUEUED", "SENT"), listOf(at(50), at(51)))
    }

    /** Y3: a name with the prompt sign in it is not the focus; a message being written that ends like such a rule still is the last one. */
    @Test fun noReadsTheFocusAndNotTheName() {
        fun no(shown: String): String {
            sent.delete()
            screen.writeText(shown)
            events(ev("work", 1_000), ev("perm", 2_000))
            return run(ServerExpectation.Dialog("perm", 2_000), "n", approve = true) + " " + keys().trim()
        }
        for (rule in listOf("──── ❯ ahoj ─", " ❯ dlouhe jmeno… ─")) {
            assertEquals("CR_REPLY SENT send-keys -t %3 Escape", no(PERM_SCREEN.trimEnd() + "\n$rule\n"), rule)
        }
        // only the last row of the screen can be that rule: an option that ends like one keeps the focus
        assertEquals("CR_REPLY SENT send-keys -t %3 Escape", no("────\n  Ask · Znak\n\n  Ktery?\n  ❯ 1. neco ─\n    2. jine\n\n  esc to cancel\n"))
        assertEquals("CR_REPLY STALE ", no("❯ 1. starsi zprava\n────\n❯\u00a0text ─\n────\n"))
    }

    /** X2: in a session with a name the last row of the screen is a rule with it, under the dialog too. */
    @Test fun aNamedRuleUnderTheDialogHidesNothing() {
        for (rule in listOf("─".repeat(30) + " oprava chatu ─", "─ dlouhe jmeno pres celou sirku ─")) {
            sent.delete()
            events(ev("work", 1_000), ev("perm", 2_000))
            screen.writeText(PERM_SCREEN.trimEnd() + "\n$rule\n")
            assertEquals("SENT send-keys -t %3 Enter", yes("perm", 2_000), rule)
            screen.writeText(PERM_SCREEN.replace("Vytvor soubor", "Jiny prikaz").trimEnd() + "\n$rule\n")
            assertEquals("STALE ", yes("perm", 2_000), rule)
        }
    }
}
