package com.clauderemote.session.service

import com.clauderemote.model.ClaudeMode
import com.clauderemote.model.ClaudeModel
import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * F5k: a session that is gone, next to a living one whose name only starts the same, on a real private tmux server.
 * `list-panes -t '=name'` falls back to the longer name there (measured on 3.5a), so a reply or an account switch meant
 * for the dead session reached its neighbour. The neighbour meets every other condition of each command on purpose, and
 * each test ends with the same command addressed to it by its own name, which must work.
 */
class TmuxGoneSessionShellTest {
    // short base: <dir>/tmux-<uid>/default must fit in sun_path
    private val root: File = Files.createTempDirectory(File("/tmp").toPath(), "f5k").toFile()
    private val home = File(root, "h").apply { mkdirs() }
    private val sock = File(root, "s").apply { mkdirs() }
    private val gone = "claude-server-a"
    private val near = "claude-server-a--x"
    private val sid = "aa000001-0000-4000-8000-000000000001"
    private val account = "acc"
    private val reqId = "sw-20261207T071000-3f9a"
    private val typed = File(root, "typed")
    private val claude = File(root, "bin/claude").apply {
        parentFile.mkdirs()
        // records every line typed into its pane
        writeText("#!/bin/bash\nwhile IFS= read -r l; do printf '%s\\n' \"\$l\" >> '${typed.absolutePath}'; done\n")
        setExecutable(true)
    }

    init {
        write(".claude-remote/accounts/$account/.claude.json", """{"oauthAccount":{"emailAddress":"a@x.xx"}}""")
        write(".claude-remote/accounts/$account/projects/p/$sid.jsonl", "{}\n")
        write(".claude-remote/jarvis/accounts", "$account\n")
        write(".cache/claude-remote/events", listOf(gone, near).joinToString("") { "claude-remote-ev stop ${b64(it)} 1796611861223 1 \n" })
        sh("tmux -f /dev/null new-session -d -s $gone -x 80 -y 24 'sleep 60'")
        sh(
            "tmux new-session -d -s $near -x 80 -y 24 'CLAUDE_CONFIG_DIR=\"\$HOME/.claude-remote/accounts/$account\" " +
                "exec ${claude.absolutePath} --dangerously-skip-permissions --resume $sid'",
        )
        sh("tmux kill-session -t '=$gone'")
        val deadline = System.currentTimeMillis() + 10_000
        while (!sh(SessionSwitch.probeCommand(near)).startsWith("__cr_proc__ ")) {
            if (System.currentTimeMillis() > deadline) fail("the neighbour's claude never ran")
            Thread.sleep(50)
        }
        assertEquals(near, sh("tmux list-sessions -F '#S'"), "only the neighbour lives")
    }

    @AfterTest fun tearDown() {
        sh("tmux kill-server 2>/dev/null; true")
        safeDeleteTree(root)
    }

    private fun write(path: String, text: String) = File(home, path).apply { parentFile.mkdirs() }.writeText(text)
    private fun b64(s: String) = java.util.Base64.getEncoder().encodeToString(s.toByteArray())

    private fun sh(cmd: String): String {
        val p = ProcessBuilder("bash", "-c", cmd).directory(home).redirectErrorStream(true).also {
            val env = it.environment()
            env.remove("TMUX"); env.remove("TMUX_PANE"); env.remove("CLAUDE_CONFIG_DIR")
            env["TMUX_TMPDIR"] = sock.absolutePath
            env["HOME"] = home.absolutePath
        }.start()
        p.outputStream.close()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("timeout: $cmd") }
        return out.trim()
    }

    /** What the neighbour's pane runs and shows: any key or respawn changes it. */
    private fun neighbour() = sh("tmux display-message -p -t '=$near:' '#{pane_pid} #{pane_current_command}'; tmux capture-pane -p -t '=$near:'")

    /** [command] for the dead session prints [refusal] and leaves the neighbour as it was. */
    private fun refused(refusal: String, command: String) {
        val before = neighbour()
        assertEquals(refusal, sh(command))
        Thread.sleep(300)
        assertEquals(before, neighbour(), "the neighbour was touched")
        assertTrue(!typed.exists(), "typed into the neighbour: ${typed.takeIf { it.exists() }?.readText()}")
    }

    @Test fun aReplyToADeadSessionNeverReachesItsNeighbour() {
        refused("CR_REPLY NOPANE", ReplyGuard.serverCommand(gone, ServerExpectation.Idle, "ahoj"))
        write("box", "${"─".repeat(40)}\n❯\u00A0") // what the tty echoes lands in the box
        sh("cat box > \"\$(tmux display-message -p -t '=$near:' '#{pane_tty}')\"")
        assertEquals("CR_REPLY SENDING\nCR_REPLY SENT", sh(ReplyGuard.serverCommand(near, ServerExpectation.Idle, "ahoj")))
        val deadline = System.currentTimeMillis() + 5_000
        while (!typed.exists() && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals("ahoj\n", typed.readText())
    }

    @Test fun anAccountSwitchOfADeadSessionNeverRestartsItsNeighbour() {
        fun switch(name: String): String {
            write(".claude-remote/jarvis/session-switch/$reqId.taken", "{}\n")
            return SessionSwitch.switchScript(SessionSwitchTab("t", "s", name, null, sid, "x", ClaudeMode.YOLO, ClaudeModel.DEFAULT), sid, account, reqId)
        }
        box()
        refused("CR_REPLY NOPANE", switch(gone))
        assertEquals("RESPAWNED", sh(switch(near)).substringAfterLast(' '))
    }

    @Test fun aSwitchOfADeadJarvisNeverRestartsItsNeighbour() {
        box()
        refused("CR_REPLY NOPANE", JarvisSwitch.switchScript(gone, "x", sid, account))
        assertEquals("RESPAWNED", sh(JarvisSwitch.switchScript(near, "x", sid, account)).substringAfterLast(' '))
    }

    @Test fun aDeadSessionHasNoAccountAndNoConversation() {
        val pid = sh("tmux display-message -p -t '=$near:' '#{pane_pid}'")
        write(".claude-remote/accounts/$account/sessions/$pid.json", """{"pid":$pid,"sessionId":"$sid"}""")
        refused("__cr_noclaude__", SessionSwitch.probeCommand(gone))
        refused("", ManifestCommands.uuidProbe(gone))
        assertEquals(sid, sh(ManifestCommands.uuidProbe(near)))
        val dir = File(home, ".claude-remote/accounts/$account").absolutePath
        assertEquals(dir, sh(AccountService.sessionAccountCmd(near)))
        assertTrue(dir !in sh(AccountService.sessionAccountCmd(gone)))
    }

    /** An empty input box on the neighbour's screen, as the switch wants it. */
    private fun box() {
        val line = "─".repeat(40)
        write("box", "$line\n❯\u00A0\n$line\n")
        sh("cat box > \"\$(tmux display-message -p -t '=$near:' '#{pane_tty}')\"")
        Thread.sleep(200)
    }
}
