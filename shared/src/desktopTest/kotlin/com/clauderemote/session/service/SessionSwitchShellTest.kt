package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.testsupport.safeDeleteTree
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * F5f B4 + B5: [SessionSwitch.switchScript] run by bash exactly as the exec runs it ([StdinScript.EXEC], body on stdin)
 * against a temp HOME, a tmux stub that records (no tmux server, no socket at all) and a REAL fake `claude` process —
 * a script called `claude`, so `/proc/<pid>/comm`, `cmdline` and `cwd` are what the shell reads. The hook events and the
 * transcript are the live ones of crd-b1b on 2026-12-07 (`commonTest/resources/session-switch/`). The typed launch line
 * is then run itself (login shell, HOME of the test, a recording `claude` first on PATH — never the real one).
 */
class SessionSwitchShellTest {
    private val root: File = Files.createTempDirectory("sswitch").toFile()
    private val home = File(root, "home").apply { mkdirs() }
    private val bin = File(root, "bin").apply { mkdirs() }
    private val calls = File(root, "calls")
    private val typed = File(root, "typed")
    private val screen = File(root, "screen")
    private val panePid = File(root, "panepid")
    /** The session's panes as `list-panes -s -F '#{pane_id}'` prints them; absent = the one pane `%7`. */
    private val panes = File(root, "panes")
    /** The current window's panes (`list-panes` without `-s`); absent = the same as [panes]. */
    private val windowPanes = File(root, "windowpanes")
    /** When present, the pane is gone right after the screen was read (`capture-pane` empties [panes]). */
    private val paneGoneOnCapture = File(root, "panegone")
    /** When present, jarvis-d deletes the request's `.taken` when the stub reads the pane pid (between check and respawn). */
    private val revokeOnDisplay = File(root, "revoke")
    private val switchDir = File(home, ".claude-remote/jarvis/session-switch")
    /** A line the stub appends to the hook events when the pane pid is read (the user typing between check and respawn). */
    private val onDisplay = File(root, "ondisplay")
    private val proj = File(root, "work dir/proj").apply { mkdirs() }
    private val procs = mutableListOf<Process>()

    private val tmux = "claude-server-claude-remote-yolo--crd-b1b"
    private val sid = "573641f8-f3de-48dc-9a85-51df9bceeb9f"

    init {
        File(bin, "tmux").apply {
            writeText(
                "#!/bin/bash\n[ \"\$1\" = -u ] && shift\n" +
                    "case \"\$1\" in list-panes) case \"\$*\" in *pane_pid*) cat '${panePid.absolutePath}';; " +
                    "*' -s '*|*' -s') if [ -f '${panes.absolutePath}' ]; then cat '${panes.absolutePath}'; else printf '%%7\\n'; fi;; " +
                    "*) if [ -f '${windowPanes.absolutePath}' ]; then cat '${windowPanes.absolutePath}'; " +
                    "elif [ -f '${panes.absolutePath}' ]; then cat '${panes.absolutePath}'; else printf '%%7\\n'; fi;; esac; exit 0;; " +
                    "capture-pane) [ -f '${paneGoneOnCapture.absolutePath}' ] && : > '${panes.absolutePath}'; cat '${screen.absolutePath}' 2>/dev/null; exit 0;; " +
                    "display-message) [ -f '${onDisplay.absolutePath}' ] && cat '${onDisplay.absolutePath}' >> \"\$HOME/.cache/claude-remote/events\"; " +
                    "[ -f '${revokeOnDisplay.absolutePath}' ] && rm -f '${switchDir.absolutePath}'/*.taken; " +
                    "cat '${panePid.absolutePath}'; exit 0;; esac\n" +
                    "printf '%s\\n' \"\$*\" >> '${calls.absolutePath}'\n" +
                    "if [ \"\$1\" = send-keys ]; then printf '%s' \"\$4\" > '${typed.absolutePath}'; fi\n",
            )
            setExecutable(true)
        }
    }

    @AfterTest fun tearDown() {
        procs.forEach { it.destroyForcibly(); it.waitFor(5, TimeUnit.SECONDS) }
        safeDeleteTree(root)
    }

    private fun fixture(name: String) = File("src/commonTest/resources/session-switch/$name").also { assertTrue(it.isFile, name) }

    /** A process whose comm is `claude` (a script of that name), in [cwd], with [args]; it is the pane's process. */
    private fun liveClaude(vararg args: String, cwd: File = proj, name: String = "claude", configDir: String? = null) {
        val f = File(root, "live/$name").apply { parentFile.mkdirs(); writeText("#!/bin/bash\nwhile :; do sleep 1; done\n"); setExecutable(true) }
        val p = ProcessBuilder(listOf(f.absolutePath) + args).directory(cwd).apply {
            environment().remove("CLAUDE_CONFIG_DIR")
            configDir?.let { environment()["CLAUDE_CONFIG_DIR"] = it }
        }.start()
        procs += p
        val deadline = System.currentTimeMillis() + 5_000
        while (File("/proc/${p.pid()}/comm").readText().trim() != name) {
            if (System.currentTimeMillis() > deadline) fail("fake claude never ran")
            Thread.sleep(20)
        }
        panePid.writeText("${p.pid()}\n")
    }

    private fun events(vararg lines: String) {
        File(home, ".cache/claude-remote").mkdirs()
        File(home, ".cache/claude-remote/events").writeText(lines.joinToString("") { "$it\n" })
    }

    private fun b64(s: String) = java.util.Base64.getEncoder().encodeToString(s.toByteArray())
    private fun ev(name: String, extra: String = "") = "claude-remote-ev $name ${b64(tmux)} 1796611861223 76004 $extra"

    private fun realEvents(n: Int) = fixture("events-crd-b1b.ev").readLines().take(n).toTypedArray()

    private val target = "lukas-kontexta-cz"

    /** Where a config dir keeps its transcripts: `~/.claude` for `default`, else the account's own dir. */
    private fun projectsOf(slot: String) = if (slot == "default") File(home, ".claude/projects") else File(home, ".claude-remote/accounts/$slot/projects")

    /**
     * The live transcript (ending at the limit) plus [extra] records, in the shared `~/.claude/projects` and in the
     * target account's own `projects/` (on the box that one is a symlink to the shared dir; here a copy, no link).
     */
    private fun transcript(vararg extra: String, places: List<String> = listOf("default", target), base: String = fixture("transcript-limit.jsonl").readText()) {
        noTranscript()
        for (slot in places) {
            File(projectsOf(slot), "-home-lucas-claude-remote/$sid.jsonl").apply { parentFile.mkdirs() }
                .writeText(base + extra.joinToString("") { "$it\n" })
        }
    }

    /** A transcript that is no limit: one plain answer. */
    private fun plainTranscript() = transcript(base = PLAIN + "\n")

    private fun noTranscript() {
        for (slot in listOf("default", target, "src-acct")) File(projectsOf(slot), "-home-lucas-claude-remote/$sid.jsonl").delete()
    }

    private val PLAIN = """{"parentUuid":"x","isSidechain":false,"type":"assistant","timestamp":"2026-12-07T02:40:00.000Z","message":{"role":"assistant","content":[{"type":"text","text":"ok"}]},"uuid":"a0","sessionId":"$sid"}"""

    private fun login(slot: String) {
        val f = if (slot == "default") File(home, ".claude.json") else File(home, ".claude-remote/accounts/$slot/.claude.json")
        f.parentFile.mkdirs()
        f.writeText("""{"oauthAccount":{"emailAddress":"$slot@x.cz"}}""")
    }

    private val esc = "\u001b"
    private val rule = "$esc[38;5;244m" + "─".repeat(40) + "$esc[39m"
    private fun box(input: String) = screen.writeText(listOf("● hotovo", rule, "$esc[39m❯ $input", rule).joinToString("\n") + "\n")
    private fun emptyBox() = box("$esc[2mTry \"fix lint\"$esc[0m")

    private fun tab(mode: ClaudeMode = ClaudeMode.YOLO, model: ClaudeModel = ClaudeModel.OPUS, folder: String = "crd-b1b") =
        SessionSwitchTab("tab-1", "srv", tmux, null, sid, folder, mode, model)

    private fun run(body: String): SessionSwitch.SwitchRun = SessionSwitch.parseSwitch(runOut(body))

    /** The script's stdout, run exactly as the exec runs it. */
    private fun runOut(body: String): String {
        val p = ProcessBuilder("bash", "-c", StdinScript.EXEC).apply {
            environment()["HOME"] = home.absolutePath
            environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
            environment().remove("TMUX"); environment().remove("TMUX_PANE")
            redirectErrorStream(true)
        }.start()
        p.outputStream.use { it.write(StdinScript.stdin(body)) }
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        return out
    }

    private fun respawned() = calls.exists() && calls.readText().lines().any { it.startsWith("respawn-pane -k -t %7") }

    /**
     * Runs the typed launch line as the pane's login shell would: a recording `claude` first on PATH (through the
     * test HOME's `.bash_profile`, since a login shell resets PATH) and [env] around it. Returns (cwd, args, config dir).
     */
    private fun launchTyped(env: Map<String, String> = emptyMap()): Triple<String, List<String>, String> {
        val fake = File(root, "fakebin").apply { mkdirs() }
        val rec = File(root, "launched")
        File(fake, "claude").apply {
            writeText("#!/bin/bash\n{ pwd -P; printf '%s\\n' \"cfg=\${CLAUDE_CONFIG_DIR-<unset>}\"; printf '%s\\n' \"\$@\"; } > '${rec.absolutePath}'\n")
            setExecutable(true)
        }
        File(home, ".bash_profile").writeText("PATH='${fake.absolutePath}':\"\$PATH\"\n")
        val p = ProcessBuilder("bash", "-c", typed.readText()).apply {
            environment()["HOME"] = home.absolutePath
            environment().remove("TMUX"); environment().remove("TMUX_PANE")
            environment().putAll(env)
            directory(root)
            redirectErrorStream(true)
        }.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(20, TimeUnit.SECONDS), out)
        assertTrue(rec.isFile, "the launch line never ran claude: $out\n${typed.readText()}")
        val l = rec.readLines()
        return Triple(l[0], l.drop(2), l[1].removePrefix("cfg="))
    }

    private val reqId = "sw-20261207T071000-3f9a"
    private val taken = File(switchDir, "$reqId.taken")
    private val running = File(switchDir, "$reqId.running")

    /** The state the claim leaves: `<id>.taken`, no `.running` yet. */
    private fun claimed() {
        switchDir.mkdirs()
        running.delete()
        taken.writeText("{}\n")
    }

    private fun sw(t: SessionSwitchTab = tab(), to: String = target): SessionSwitch.SwitchRun {
        claimed()
        return run(SessionSwitch.switchScript(t, sid, to, reqId))
    }

    @Test fun aSessionStoppedByTheLimitIsMovedInItsOwnFolderWithItsOwnFlags() {
        // the live crd-b1b: its last hook event is `work` (no Stop on a limit), the transcript ends at rate_limit
        events(*realEvents(3)); transcript(); login(target); emptyBox()
        liveClaude("--model", "opus", "--dangerously-skip-permissions", "--resume", sid)
        // the tab's folder is stale on purpose: the process' own cwd decides (kritika P7)
        assertEquals(SessionSwitch.SwitchRun.Ok, sw(tab(folder = "crd-b1b")))
        assertTrue(respawned())
        assertTrue(calls.readText().lines().any { it.startsWith("respawn-pane -k -t %7 bash -l") })
        val (cwd, args, cfg) = launchTyped()
        assertEquals(proj.canonicalPath, cwd, "cd into the process' cwd, never tab.folder")
        assertEquals(File(home, ".claude-remote/accounts/lukas-kontexta-cz").absolutePath, cfg)
        assertEquals(listOf("--model", "opus", "--dangerously-skip-permissions", "--resume", sid), args, "the tab's mode and model, the same conversation")
    }

    @Test fun workOrStopBgWithoutALimitIsBusyAndNothingIsRespawned() {
        login(target); emptyBox()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        // `work` with no transcript at all
        events(ev("work"))
        assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), sw())
        // `work` after the limit was answered: a user record after the rate_limit one (shape of 2.1.337, no content)
        transcript("""{"parentUuid":"1b898c6f","isSidechain":false,"type":"user","message":{"role":"user","content":"x"},"uuid":"u1","sessionId":"$sid"}""")
        assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), sw())
        // a later assistant answer, no error: working again
        transcript("""{"parentUuid":"1b898c6f","isSidechain":false,"type":"assistant","message":{"role":"assistant","content":[{"type":"text","text":"ok"}]},"uuid":"a1","sessionId":"$sid"}""")
        assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), sw())
        // the live `stop bg` (line 105 of the archive: background tasks still run), no limit in the transcript
        plainTranscript()
        events(*realEvents(2))
        assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), sw())
        assertFalse(respawned())
    }

    @Test fun stopBgWithTheLimitAndAPlainStopOrStartAreMoved() {
        login(target); emptyBox()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        events(*realEvents(2)); transcript()
        assertEquals(SessionSwitch.SwitchRun.Ok, sw(), "stop bg + limit")
        plainTranscript()
        events(ev("stop"))
        assertEquals(SessionSwitch.SwitchRun.Ok, sw(), "plain stop")
        events(ev("start", b64("source=resume exe=2.1.337")))
        assertEquals(SessionSwitch.SwitchRun.Ok, sw(), "start")
    }

    @Test fun aDialogOrAnEndIsNeverMovedEvenOnTheLimit() {
        login(target); emptyBox(); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        for (e in listOf("perm", "ask", "end")) {
            events(ev(e, b64("Bash: ls")))
            assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), sw(), e)
        }
        events()
        assertEquals(SessionSwitch.SwitchRun.Refused("no_hooks"), sw())
        assertFalse(respawned())
    }

    @Test fun aDraftIsBusyTheGreySuggestionIsAnEmptyBox() {
        login(target); events(ev("stop")); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        box("rozepsaný text")
        assertEquals(SessionSwitch.SwitchRun.Busy("DRAFT_IN_INPUT"), sw())
        assertFalse(respawned())
        // the live grey prompt suggestion (`capture-pane -e`, 2026-12-07): a dim run, nothing typed
        box("$esc[2mna kterém účtu teď ty tři běží?$esc[0m")
        assertEquals(SessionSwitch.SwitchRun.Ok, sw())
    }

    @Test fun theProcessFlagsMustBeTheTabsModeNeverAnEscalation() {
        login(target); events(ev("stop")); emptyBox()
        liveClaude("--allow-dangerously-skip-permissions", "--resume", sid)
        // a NORMAL process and a tab that says YOLO: never relaunched as YOLO
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: mode pm:"), sw(tab(ClaudeMode.YOLO)))
        assertFalse(respawned())
        procs.forEach { it.destroyForcibly() }
        liveClaude("--model", "opus", "--dangerously-skip-permissions", "--resume", sid)
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: mode yolo"), sw(tab(ClaudeMode.NORMAL)))
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: model opus"), sw(tab(model = ClaudeModel.SONNET)))
        assertFalse(respawned())
        procs.forEach { it.destroyForcibly() }
        liveClaude("--permission-mode", "acceptEdits", "--allow-dangerously-skip-permissions", "--resume", sid)
        // A5: no transcript where the target loads it — final, nothing respawned, never a new conversation
        assertEquals(SessionSwitch.SwitchRun.Failed("transcript"), sw(tab(ClaudeMode.AUTO_ACCEPT, ClaudeModel.OPUS)))
        assertFalse(respawned())
        transcript()
        assertEquals(SessionSwitch.SwitchRun.Ok, sw(tab(ClaudeMode.AUTO_ACCEPT, ClaudeModel.OPUS)), "no --model on the process: the tab's is taken")
        val (_, args, _) = launchTyped()
        assertEquals(listOf("--model", "opus", "--permission-mode", "acceptEdits", "--allow-dangerously-skip-permissions", "--resume", sid), args)
    }

    /** N13/N14 (review testy-app): the `=` form and the separate value both count, `bypassPermissions` is YOLO. */
    @Test fun aBypassPermissionModeIsYoloInEitherSpelling() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        for (flags in listOf(listOf("--permission-mode=bypassPermissions"), listOf("--permission-mode", "bypassPermissions"))) {
            procs.forEach { it.destroyForcibly() }
            liveClaude(*(flags + listOf("--allow-dangerously-skip-permissions", "--resume", sid)).toTypedArray())
            assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: mode yolo"), sw(tab(ClaudeMode.NORMAL)), "$flags")
        }
        procs.forEach { it.destroyForcibly() }
        liveClaude("--permission-mode=acceptEdits", "--allow-dangerously-skip-permissions", "--resume", sid)
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: mode pm:acceptEdits"), sw(tab(ClaudeMode.NORMAL)))
        assertFalse(respawned())
    }

    /** N15: `--` ends the flags — an argument after it (a prompt) is no flag. */
    @Test fun nothingAfterTheDoubleDashIsAFlag() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        liveClaude("--allow-dangerously-skip-permissions", "--resume", sid, "--", "--dangerously-skip-permissions", "--resume", "x")
        assertEquals(SessionSwitch.SwitchRun.Ok, sw(tab(ClaudeMode.NORMAL)))
    }

    /** A7: `--allow-dangerously-skip-permissions` exactly as the builder gives it for the tab's mode. */
    @Test fun theAllowFlagMustBeWhatTheBuilderGivesForTheMode() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        // a hand-started NORMAL claude (no allow flag): relaunching it would open bypass through mode cycling
        liveClaude("--resume", sid)
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: flags"), sw(tab(ClaudeMode.NORMAL)))
        procs.forEach { it.destroyForcibly() }
        liveClaude("--dangerously-skip-permissions", "--allow-dangerously-skip-permissions", "--resume", sid)
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: flags"), sw(tab(ClaudeMode.YOLO)))
        assertFalse(respawned())
        procs.forEach { it.destroyForcibly() }
        liveClaude("--allow-dangerously-skip-permissions", "--resume", sid)
        assertEquals(SessionSwitch.SwitchRun.Ok, sw(tab(ClaudeMode.PLAN)))
    }

    /** A3 (adv M1, p1): the process' own conversation must be the request's — never another one killed and replaced. */
    @Test fun anotherConversationInThePaneIsAMismatch() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        for (args in listOf(
            listOf("--resume", "11111111-2222-3333-4444-555555555555"),
            listOf("--continue"),
            listOf<String>(),
        )) {
            procs.forEach { it.destroyForcibly() }
            liveClaude(*(listOf("--dangerously-skip-permissions") + args).toTypedArray())
            assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: conversation"), sw(), "$args")
        }
        assertFalse(respawned())
        // the same conversation in the `=` spelling, and one started fresh with this id, are this conversation
        for (args in listOf(listOf("--resume=$sid"), listOf("--session-id", sid), listOf("--session-id=$sid"))) {
            procs.forEach { it.destroyForcibly() }
            liveClaude(*(listOf("--dangerously-skip-permissions") + args).toTypedArray())
            assertEquals(SessionSwitch.SwitchRun.Ok, sw(), "$args")
        }
    }

    /** A3 (adv M1, p2): a `work` newer than the limit record is a session working again, never one on the limit. */
    @Test fun aLimitOlderThanTheLastWorkIsNoLimit() {
        login(target); emptyBox(); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        // the limit record is 02:51:01.827 (ms 1796611861827); a prompt sent a second later
        events(*realEvents(3), "claude-remote-ev work ${b64(tmux)} 1796611862900 76004 ")
        assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), sw())
        // `stop bg`, but the last `work` (02:51:02.9) is after the limit: busy as well
        events(*realEvents(3), "claude-remote-ev work ${b64(tmux)} 1796611862900 76004 ", "claude-remote-ev stop ${b64(tmux)} 1796611863000 76004 Ymc=")
        assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), sw())
        assertFalse(respawned())
        // the live order (work 02:51:01.223, then the limit): moved
        events(*realEvents(3))
        assertEquals(SessionSwitch.SwitchRun.Ok, sw())
        // the yardstick is the newest `work`, not the newest event: a `stop bg` written after the limit (02:51:02.0)
        // leaves a limit that is newer than the last prompt (02:51:01.223) — still on the limit
        events(*realEvents(3), "claude-remote-ev stop ${b64(tmux)} 1796611862000 76004 Ymc=")
        assertEquals(SessionSwitch.SwitchRun.Ok, sw())
    }

    /** N04: another API error (overloaded, authentication) is no usage limit. */
    @Test fun anotherApiErrorIsNoLimit() {
        login(target); emptyBox(); events(*realEvents(3))
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        val live = fixture("transcript-limit.jsonl").readText()
        for (e in listOf("overloaded_error", "authentication_failed")) {
            transcript(base = live.replace("\"error\":\"rate_limit\"", "\"error\":\"$e\""))
            assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), sw(), e)
        }
        assertFalse(respawned())
    }

    /** N36: only the transcript's tail is read — a limit at the end of a big one is found. */
    @Test fun theLimitAtTheEndOfABigTranscriptIsFound() {
        login(target); emptyBox(); events(*realEvents(3))
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        val older = (1..400).joinToString("") { PLAIN.replace("\"a0\"", "\"a$it\"") + "\n" }
        assertTrue(older.length > 70_000)
        transcript(base = older + fixture("transcript-limit.jsonl").readText())
        assertEquals(SessionSwitch.SwitchRun.Ok, sw())
    }

    /** N35 + A5: a transcript only in the target account's own `projects/` is found for the limit and for the resume. */
    @Test fun aTranscriptOnlyInTheAccountsOwnProjectsCounts() {
        login(target); emptyBox(); events(*realEvents(3))
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        transcript(places = listOf(target))
        assertEquals(SessionSwitch.SwitchRun.Ok, sw())
    }

    /** A5 (adv M5, p3): the transcript only in the SOURCE account's dir — the target would start a new conversation. */
    @Test fun aTranscriptTheTargetCannotLoadIsFinalAndNothingStarts() {
        login(target); emptyBox(); events(*realEvents(3))
        liveClaude("--dangerously-skip-permissions", "--resume", sid, configDir = File(home, ".claude-remote/accounts/src-acct").absolutePath)
        transcript(places = listOf("src-acct"))
        assertEquals(SessionSwitch.SwitchRun.Failed("transcript"), sw())
        assertFalse(respawned())
        // an account whose `projects/` is a real dir without it: the shared copy is not where claude looks
        transcript(places = listOf("default"))
        File(projectsOf(target), "-home-lucas-claude-remote").mkdirs()
        assertEquals(SessionSwitch.SwitchRun.Failed("transcript"), sw())
        assertFalse(respawned())
        transcript(places = listOf("src-acct"))
        // to default: the shared ~/.claude/projects is where it loads from
        login("default")
        assertEquals(SessionSwitch.SwitchRun.Failed("transcript"), sw(to = "default"))
        transcript(places = listOf("default"))
        assertEquals(SessionSwitch.SwitchRun.Ok, sw(to = "default"))
        val (_, args, _) = launchTyped()
        assertFalse("--session-id" in args, "a switch never starts a new conversation: $args")
    }

    /** A4 (adv M2, p5): two panes — the first may hold another claude; nothing is respawned. */
    @Test fun aSessionWithMoreThanOnePaneIsAMismatch() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        panes.writeText("%3\n%7\n")
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: panes"), sw())
        assertFalse(respawned())
        panes.writeText("%7\n")
        assertEquals(SessionSwitch.SwitchRun.Ok, sw())
    }

    /** A12 (adv L1, p4): the user typed between the idle check and the respawn — the event changed, nothing respawned. */
    @Test fun anEventBetweenTheCheckAndTheRespawnIsBusy() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        onDisplay.writeText(ev("work").replace("1796611861223", "1796611869999") + "\n")
        assertEquals(SessionSwitch.SwitchRun.Busy("event changed"), sw())
        assertFalse(respawned())
        assertTrue(taken.isFile && !running.exists(), "every check stays before the second claim")
    }

    /**
     * Kontrakt `.running` (ověření adv 1, S8): the claim is taken over by the switch itself right before the respawn
     * (`.taken` → `.running`). When jarvis-d has deleted `.taken` meanwhile (it decided the request and told the user
     * the session stayed), nothing is respawned and no result follows — never a move the user was told did not happen.
     */
    @Test fun aClaimJarvisDDeletedBeforeTheRespawnRunsNothing() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        // deleted between the idle check and the respawn (the stub deletes it when the pane pid is read)
        revokeOnDisplay.writeText("")
        assertEquals(SessionSwitch.SwitchRun.Refused(SessionSwitch.REVOKED), sw())
        assertFalse(respawned())
        assertFalse(running.exists() || taken.exists(), "nothing claimed again")
        // gone before the run even started
        revokeOnDisplay.delete()
        switchDir.mkdirs(); taken.delete(); running.delete()
        assertEquals(SessionSwitch.SwitchRun.Refused(SessionSwitch.REVOKED), run(SessionSwitch.switchScript(tab(), sid, target, reqId)))
        assertFalse(respawned())
        // a `.running` of this request already there (another run started it): `mv -n` moves nothing — not ours, nothing runs
        taken.writeText("{}\n"); running.writeText("{}\n")
        assertEquals(SessionSwitch.SwitchRun.Refused(SessionSwitch.REVOKED), run(SessionSwitch.switchScript(tab(), sid, target, reqId)))
        assertFalse(respawned())
        assertTrue(taken.isFile, "never overwritten")
        // still there: moved to `.running` and only then respawned; `.running` stays for jarvis-d
        assertEquals(SessionSwitch.SwitchRun.Ok, sw())
        assertTrue(respawned())
        assertTrue(running.isFile && !taken.exists(), "`.taken` → `.running`")
    }

    /**
     * Kolo 4 H1 (ověření 2 adv K10): the orchestrator's [com.clauderemote.session.SessionOrchestrator.switchSessionAccountNow]
     * hands the script the REQUEST's own id — the real script, run over a directory with `<id>.taken` (and another
     * request's claim next to it). Another id there and every switch would end REVOKED, the move dead and nobody told.
     */
    @Test fun theOrchestratorRunsTheScriptOnTheRequestsOwnClaim() = runBlocking {
        events(*realEvents(3)); transcript(); login(target); emptyBox()
        liveClaude("--model", "opus", "--dangerously-skip-permissions", "--resume", sid)
        claimed()
        val otherTaken = File(switchDir, "sw-20261207T070900-1b2c.taken").apply { writeText("{}\n") }
        val savedExec = com.clauderemote.connection.SshSessionHelper.execChannelsProvider
        com.clauderemote.connection.SshSessionHelper.execChannelsProvider = { NoExec }
        com.clauderemote.session.service.CommFlags.resetForTest()
        val o = com.clauderemote.session.SessionOrchestrator(
            com.clauderemote.storage.ServerStorage(com.clauderemote.storage.FakeKeyValueStore()),
            com.clauderemote.session.TabManager(),
            com.clauderemote.storage.SessionStorage(com.clauderemote.storage.FakeKeyValueStore()),
        )
        try {
            val bodies = mutableListOf<String>()
            o.sessionSwitchExecOverride = { body -> bodies += body; runOut(body) }
            val req = SessionSwitchRequest(reqId, 1L, 2L, tmux, sid, "default", target, "limit", "x-20261207T070958-7c21")
            assertEquals(SessionSwitch.SwitchRun.Ok, o.switchSessionAccountNow(tab(), req))
            assertEquals(1, bodies.size)
            assertTrue(respawned())
            assertTrue(running.isFile && !taken.exists(), "the request's own `.taken` → `.running`")
            assertTrue(otherTaken.isFile, "another request's claim is never touched")
            assertFalse(File(switchDir, "sw-20261207T070900-1b2c.running").exists())
        } finally {
            o.shutdownForTest()
            com.clauderemote.connection.SshSessionHelper.execChannelsProvider = savedExec
            com.clauderemote.session.service.CommFlags.resetForTest()
        }
    }

    private object NoExec : ExecChannels {
        override suspend fun <T> use(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Channel) -> T): T =
            throw UnsupportedOperationException()
        override suspend fun <T> withPermit(serverId: String, kind: ExecKind, acquireTimeoutMs: Long, block: suspend (com.jcraft.jsch.Session) -> T): T =
            throw UnsupportedOperationException()
    }

    /** W3 (LOW-2): the pane went away between the idle check and the count: refused (given back), never unknown. */
    @Test fun aPaneGoneBeforeTheCountIsRefusedNeverUnknown() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        paneGoneOnCapture.writeText("")
        assertEquals(SessionSwitch.SwitchRun.Refused("nopane"), sw())
        assertFalse(respawned())
        assertTrue(taken.isFile && !running.exists())
    }

    /** W3 (LOW-3): two windows of one pane each — every pane of the session counts (`list-panes -s`), not the window's. */
    @Test fun aSessionWithTwoWindowsIsAMismatch() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        panes.writeText("%3\n%7\n")
        windowPanes.writeText("%7\n")
        assertEquals(SessionSwitch.SwitchRun.Failed("mismatch: panes"), sw())
        assertFalse(respawned())
    }

    /**
     * W3 (LOW-4): the limit is measured against the session's OWN newest `work`; with no `work` in the events at all,
     * against its newest event (`stop bg` before the limit = on the limit, after it = busy).
     */
    @Test fun theLimitYardstickIsThisSessionsOwnWorkOrItsLastEvent() {
        login(target); emptyBox(); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        val other = b64("claude-server-claude-remote-yolo--crd-b2")
        // another session's prompt after the limit (02:51:02.9) says nothing about this one
        events(*realEvents(3), "claude-remote-ev work $other 1796611862900 76005 ")
        assertEquals(SessionSwitch.SwitchRun.Ok, sw())
        // no `work` of this session at all: its `stop bg` before the limit (02:51:01.0) — on the limit
        events("claude-remote-ev stop ${b64(tmux)} 1796611861000 76004 Ymc=")
        assertEquals(SessionSwitch.SwitchRun.Ok, sw())
        // … and one after the limit (02:51:02.0): the newest event is the yardstick — busy
        events("claude-remote-ev stop ${b64(tmux)} 1796611862000 76004 Ymc=")
        assertEquals(SessionSwitch.SwitchRun.Busy("PROMPT_CHANGED"), sw())
    }

    /** A8: a stdin cut short runs nothing — the launcher's own answer is a refusal, given back. */
    @Test fun aStdinCutShortRanNothing() {
        login(target); events(ev("stop")); emptyBox(); transcript()
        liveClaude("--dangerously-skip-permissions", "--resume", sid)
        claimed()
        val body = SessionSwitch.switchScript(tab(), sid, target, reqId)
        val p = ProcessBuilder("bash", "-c", StdinScript.EXEC).apply {
            environment()["HOME"] = home.absolutePath
            environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
            redirectErrorStream(true)
        }.start()
        val whole = StdinScript.stdin(body)
        p.outputStream.use { it.write(whole, 0, whole.size - 10) }
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        assertEquals(SessionSwitch.SwitchRun.Refused("truncated"), SessionSwitch.parseSwitch(out))
        assertFalse(respawned())
    }

    @Test fun toDefaultTheConfigDirIsUnsetAndWithoutALoginNothingMoves() {
        events(ev("stop")); emptyBox(); transcript()
        liveClaude("--allow-dangerously-skip-permissions", "--resume", sid)
        assertEquals(SessionSwitch.SwitchRun.Failed("nologin"), sw(tab(ClaudeMode.NORMAL), "default"))
        assertEquals(SessionSwitch.SwitchRun.Failed("nologin"), sw(tab(ClaudeMode.NORMAL), target))
        assertFalse(respawned())
        assertFalse(File(home, ".claude-remote/accounts/lukas-kontexta-cz/.claude.json").exists(), "no provisioning, ever")
        login("default")
        assertEquals(SessionSwitch.SwitchRun.Ok, sw(tab(ClaudeMode.NORMAL), "default"))
        val (_, _, cfg) = launchTyped(mapOf("CLAUDE_CONFIG_DIR" to "/elsewhere"))
        assertEquals("<unset>", cfg, "default runs with no CLAUDE_CONFIG_DIR, whatever the environment holds")
    }

    @Test fun aPaneWithoutClaudeIsRefusedAndGivenBack() {
        login(target); events(ev("stop")); emptyBox()
        liveClaude(name = "bash-ish")
        assertEquals(SessionSwitch.SwitchRun.Refused("noclaude"), sw())
        assertFalse(respawned())
    }

    /** B7/A9 probe: the claude process' own config dir and conversation, read from /proc. */
    @Test fun theProbeReadsTheProcessAccountAndConversation() {
        fun probe(): ProcessReading? {
            val p = ProcessBuilder("bash", "-c", SessionSwitch.probeCommand(tmux)).apply {
                environment()["HOME"] = home.absolutePath
                environment()["PATH"] = bin.absolutePath + ":" + System.getenv("PATH")
                redirectErrorStream(true)
            }.start()
            val out = p.inputStream.bufferedReader().readText()
            assertTrue(p.waitFor(20, TimeUnit.SECONDS))
            return SessionSwitch.parseProbe(out)
        }
        liveClaude("--dangerously-skip-permissions", "--resume", sid, configDir = File(home, ".claude-remote/accounts/$target").absolutePath)
        assertEquals(ProcessReading.Running(target, sid), probe())
        procs.forEach { it.destroyForcibly() }
        liveClaude("--allow-dangerously-skip-permissions", "--session-id=$sid")
        assertEquals(ProcessReading.Running(null, sid), probe(), "no CLAUDE_CONFIG_DIR = the default login")
        procs.forEach { it.destroyForcibly() }
        liveClaude("--continue")
        assertEquals(ProcessReading.Running(null, null), probe())
        procs.forEach { it.destroyForcibly() }
        liveClaude(name = "bash-ish")
        assertEquals(ProcessReading.NoClaude, probe())
        assertEquals(null, SessionSwitch.parseProbe(""), "no answer is nothing known")
        assertEquals(null, SessionSwitch.parseProbe(null))
    }
}
