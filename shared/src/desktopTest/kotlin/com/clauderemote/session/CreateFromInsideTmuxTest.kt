package com.clauderemote.session

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The create body types the launch command into the NEW session's pane even when it runs inside another tmux pane
 * ($TMUX set): `cr-session open` called from a session (Jarvis, a lead) left the new session at a bare prompt and
 * typed the command into the caller's own pane (2026-12-08). Runs against a private server on a socket inside the
 * test's temp root, reached only through `-S` and $TMUX.
 */
class CreateFromInsideTmuxTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(90)

    private fun sh(env: Map<String, String>, vararg argv: String): Pair<Int, String> {
        val pb = ProcessBuilder(*argv).redirectErrorStream(true)
        pb.environment().putAll(env)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("timeout: ${argv.toList()}") }
        return p.exitValue() to out
    }

    @Test fun theCommandReachesTheNewPaneNotTheCallers() {
        val root = java.nio.file.Files.createTempDirectory("crtm").toFile()
        val sock = File(root, "s").absolutePath
        val home = File(root, "home").apply { mkdirs() }
        val marker = File(root, "ran")
        val base = mapOf("HOME" to home.absolutePath, "TMUX" to "", "TMUX_PANE" to "")
        try {
            val (rc, out) = sh(base, "tmux", "-S", sock, "-f", "/dev/null", "new-session", "-d", "-x", "80", "-y", "20", "-s", "caller")
            assertEquals(0, rc, out)
            val info = sh(base, "tmux", "-S", sock, "display-message", "-p", "-t", "caller", "#{socket_path},#{pid},0 #{pane_id}").second.trim()
            val (tmuxVar, pane) = info.split(" ").let { it[0] to it[1] }
            val inside = base + mapOf("TMUX" to tmuxVar, "TMUX_PANE" to pane, "NAME" to "claude-server-t", "CMD" to "echo ok > '${marker.absolutePath}'")
            val (rc2, out2) = sh(inside, "bash", "-c", ClaudeConfig.detachedCreateBody())
            assertEquals(0, rc2, out2)
            val deadline = System.currentTimeMillis() + 15_000
            while (!marker.isFile && System.currentTimeMillis() < deadline) Thread.sleep(100)
            assertTrue(marker.isFile, "the new session's pane never ran the command")
            val target = sh(base, "tmux", "-S", sock, "capture-pane", "-p", "-t", "=claude-server-t:").second
            assertTrue("echo ok" in target, target)
            val caller = sh(base, "tmux", "-S", sock, "capture-pane", "-p", "-t", "=caller:").second
            assertFalse("echo ok" in caller, "typed into the caller's pane: $caller")
        } finally {
            sh(base, "tmux", "-S", sock, "kill-server")
            safeDeleteTree(root)
        }
    }
}
