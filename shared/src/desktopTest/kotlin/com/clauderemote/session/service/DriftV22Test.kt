package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.session.ClaudeConfig
import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Drift v22 (F5h): when a tick may say "this session runs on the default login" (`acct_known`), which clears the slug
 * in the manifest. A wrong yes puts a session on the wrong account after a reboot, so everything uncertain is a no.
 * drift's loop over the live sessions runs in bash with tmux, the process tree and `/proc` replaced by files of the test;
 * the whole tick over real processes is in `DriftV22IntegrationTest`.
 */
class DriftV22Test {
    private val root = Files.createTempDirectory("drift-v22").toFile()
    private val name = "claude-server-x"

    @AfterTest fun tearDown() = safeDeleteTree(root)

    /**
     * The `account` and `acctKnown` columns of the row drift's loop writes. `@H` in [env] is drift's HOME; null [env] or
     * [stat] = no such file. [argv0] is what stands before [args]; [others] are the environs of claudes in further panes
     * of the session; [listed] = the call that lists every pane answered.
     */
    private fun account(env: List<String>?, args: List<String> = listOf("--dangerously-skip-permissions"),
                        stat: String? = "77 (claude) S 42 77 77 0", pid: String = "77", readable: Boolean = true,
                        argv0: List<String> = listOf("claude"), others: List<List<String>> = emptyList(), listed: Boolean = true): Pair<String, String> {
        val home = File(root, "h${System.nanoTime()}").apply { mkdirs() }
        val proc = File(home, "proc/77").apply { mkdirs() }
        File(proc, "cmdline").writeText((argv0 + args).joinToString("") { "$it\u0000" })
        if (env != null) File(proc, "environ").apply {
            writeText(env.joinToString("") { it.replace("@H", home.absolutePath) + "\u0000" })
            if (!readable) setReadable(false, false)
        }
        if (stat != null) File(proc, "stat").writeText(stat + "\n")
        others.forEachIndexed { i, e ->
            File(home, "proc/${100 + i}").apply { mkdirs() }.let { File(it, "environ") }.writeText(e.joinToString("") { it.replace("@H", home.absolutePath) + "\u0000" })
        }
        // pane 43 has no claude, pane 45 is another session's; the claude of pane 5x is process 10x
        val panes = listOf("42 $name", "43 $name", "45 claude-server-other") + others.indices.map { "${50 + it} $name" }
        val installer = SessionPersistenceService.INSTALL_RESTORE_COMMAND.lines()
        val from = installer.indexOf("while IFS= read -r s; do")
        val to = (from until installer.size).first { installer[it] == "done < <(tmux -u list-sessions -F '#{session_name}' 2>/dev/null)" }
        val fns = installer.subList(installer.indexOf("# ---- the config dir of a claude, and every pane of a session (v22) ----"),
            installer.indexOf("# ---- end of the config dir and the panes ----"))
        val script = """
            set -u
            tmux() { case "${'$'}*" in *list-sessions*) echo $name;; *"list-panes -a"*) ${if (listed) "printf '%s\\n' ${panes.joinToString(" ") { "'$it'" }}" else "return 1"};; *list-panes*) echo 42;; *display-message*) echo /w/x;; esac; }
            find_claude_descendant() { case "${'$'}1" in 42) echo "$pid";; 45) echo 999;; 5?) echo "10${'$'}{1#5}";; esac; }
            is_ours() { return 0; }
            declare -A DRIFT_KIDS=([42]=" 7 77 177")
            LIVE_TBL="${'$'}HOME/live.tbl"; OWN_META=""
        """.trimIndent() + "\n" + (fns + installer.subList(from, to + 1)).joinToString("\n").replace("\"/proc/", "\"\$HOME/proc/") + "\n"
        val pb = ProcessBuilder("bash", "-c", script).directory(home).redirectErrorStream(true)
        pb.environment()["HOME"] = home.absolutePath
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        assertEquals("", out, "a tick must stay silent (drift.log grows otherwise): $env")
        val row = File(home, "live.tbl").readText().removeSuffix("\n").split("\t")
        assertEquals(8, row.size, row.toString())
        return row[6] to row[7]
    }

    private val default = listOf("PATH=/bin", "HOME=@H", "LANG=C")
    private fun cfg(dir: String) = default + "CLAUDE_CONFIG_DIR=$dir"

    @Test fun aClaudeOnTheDefaultLoginOrOnAnAccountIsKnown() {
        assertEquals("" to "1", account(default))
        assertEquals("" to "1", account(default, args = emptyList()), "a claude started by hand is the session's claude too")
        assertEquals("" to "1", account(default, args = listOf("--resume", "x", "say -p or --print", "--", "-p")), "-p in a prompt")
        assertEquals("" to "1", account(cfg("@H/.claude")), "the default dir named")
        assertEquals("" to "1", account(cfg("@H/.claude/")))
        assertEquals("lukas-x" to "1", account(cfg("@H/.claude-remote/accounts/lukas-x")))
        assertEquals("a@b.cz" to "1", account(cfg("@H/.claude-remote/accounts/a@b.cz/")))
    }

    /**
     * Every shape the app, `cr-session`, restore.sh and `session.sh` start claude in is the session's claude: `claude`, model
     * and mode, `--session-id` or `--resume`, a prompt only after them; a claude that is a script has its interpreter first.
     */
    @Test fun everyShapeASessionIsStartedInIsKnown() {
        val id = "aaaaaaaa-1111-2222-3333-444444444444"
        val shapes = ClaudeModel.entries.flatMap { m -> ClaudeMode.entries.map { ClaudeConfig.modelArgs(m) + ClaudeConfig.modeArgs(it) } }.distinct()
        for (s in shapes) assertEquals("" to "1", account(default, args = s + listOf("--resume", id)), s.toString())
        val yolo = listOf("--dangerously-skip-permissions")
        for (tail in listOf(emptyList(), listOf("--session-id", id), listOf("--session-id", id, "update the docs, then -p"), listOf("--session-id", id, "doctor"),
            listOf("--model", "opus", "--session-id", id, "fix it\nclaude --print"), listOf("-c"), listOf("-r", id)))
            assertEquals("" to "1", account(default, args = yolo + tail), tail.toString())
        assertEquals("" to "1", account(default, args = yolo, argv0 = listOf("/home/u/.local/bin/claude")))
        assertEquals("" to "1", account(default, args = yolo, argv0 = listOf("/bin/sh", "/home/u/bin/claude")), "a script")
        assertEquals("" to "1", account(default, args = emptyList(), argv0 = listOf("/bin/sh", "/home/u/bin/claude")), "a script, no arguments")
    }

    /** P1: a command of claude (`claude auth login` waits for minutes) in a pane whose own claude ended is not the session. */
    @Test fun aClaudeThatIsNotTheInteractiveSessionIsNotKnown() {
        for (args in listOf("update", "doctor", "mcp list", "auth login", "plugin", "a-command-of-tomorrow", "update --help", "-v", "--version", "-h", "--help",
            "--dangerously-skip-permissions --version", "-cp x", "-pc x").map { it.split(" ") } + listOf(listOf("a prompt put first"), listOf(""))) {
            assertEquals("" to "0", account(default, args = args), args.toString())
            assertEquals("" to "0", account(default, args = args, argv0 = listOf("/bin/sh", "/home/u/bin/claude")), "a script: $args")
        }
        assertEquals("" to "0", account(default, argv0 = listOf("node", "/x/cli.js")), "claude's own name is not in its arguments")
    }

    /** P4: which claude is read changes with the active window, so one with another config dir makes the account not known. */
    @Test fun anotherClaudeOfTheSessionOnAnotherAccountIsNotKnown() {
        val x = cfg("@H/.claude-remote/accounts/lukas-x")
        assertEquals("" to "1", account(default, others = listOf(default, cfg("@H/.claude/"))), "all on the default login")
        assertEquals("lukas-x" to "1", account(x, others = listOf(cfg("@H/.claude-remote/accounts/lukas-x/"))))
        assertEquals("" to "0", account(default, others = listOf(x)))
        assertEquals("" to "0", account(default, others = listOf(x, default)), "the last one agrees")
        assertEquals("" to "0", account(x, others = listOf(default)), "and the slug of the active window is not written")
        assertEquals("" to "0", account(default, others = listOf(cfg("/home/u/claude-local/cc-config"))))
        assertEquals("" to "0", account(default, others = listOf(emptyList())), "an environ that was not read")
        assertEquals("" to "0", account(default, listed = false), "the panes were not listed")
        assertEquals("lukas-x" to "0", account(x, listed = false), "a slug is still written, as before v22")
    }

    /** D1: no claude, an environ that is empty (a process that ended, or inside execve), missing or unreadable. */
    @Test fun anEnvironThatWasNotReadIsNotTheDefaultLogin() {
        assertEquals("" to "0", account(default, pid = ""), "no claude in the pane")
        assertEquals("" to "0", account(emptyList()), "empty environ")
        assertEquals("" to "0", account(null), "no environ")
        if (System.getProperty("user.name") != "root") assertEquals("" to "0", account(default, readable = false), "unreadable")
    }

    /** D2: a config dir that is neither an account nor the default keeps the slug, as before v22. */
    @Test fun anotherConfigDirIsNeitherAnAccountNorTheDefaultLogin() {
        for (dir in listOf("/home/u/claude-local/cc-config", "", "@H/.claude-remote/accounts/", "@H/.claude/x", "@H/.claude2", "relative/.claude"))
            assertEquals("" to "0", account(cfg(dir)), "CLAUDE_CONFIG_DIR=$dir")
        assertEquals("" to "0", account(listOf("PATH=/bin", "HOME=/somewhere/else")), "another HOME")
        assertEquals("" to "0", account(listOf("PATH=/bin")), "no HOME")
    }

    /** A pid reused since the ps snapshot, a process that ended or left the pane, and a one-shot claude are not the session's claude. */
    @Test fun aProcessThatIsNotTheSessionsClaudeIsNotKnown() {
        assertEquals("" to "0", account(default, stat = "77 (bash) S 42 77 77 0"), "the pid is another program's")
        assertEquals("" to "0", account(default, stat = "77 (claude) S 1 77 77 0"), "another parent than in the snapshot")
        assertEquals("" to "0", account(default, stat = null), "the process ended")
        for (z in "ZXx") assertEquals("" to "0", account(default, stat = "77 (claude) $z 42 77 77 0"), "state $z: ended, not reaped")
        for (r in "RDTt") assertEquals("" to "1", account(default, stat = "77 (claude) $r 42 77 77 0"), "state $r")
        assertEquals("" to "0", account(default, args = listOf("-p", "x")), "claude -p")
        assertEquals("" to "0", account(default, args = listOf("--model", "opus", "--print")), "claude --print")
        // an account read there is still written, as before v22 (acctKnown decides only what a null means)
        assertEquals("lukas-x" to "0", account(cfg("@H/.claude-remote/accounts/lukas-x"), args = listOf("-p", "x")))
    }
}
