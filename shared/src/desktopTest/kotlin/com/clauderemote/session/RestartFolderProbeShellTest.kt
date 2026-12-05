package com.clauderemote.session

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * [ClaudeConfig.paneFolderProbe] run by bash against a private tmux server: after the app's in-place restart the pane
 * leader is `bash` (`bash -lc 'cd …; if …; then claude …; fi'`) and claude its child, so the probe must find claude
 * among the leader's descendants and read ITS cwd. The server lives on a socket of this test's own TMUX_TMPDIR; the
 * pane runs a fake `claude` by absolute path (the shims stay first on PATH).
 */
class RestartFolderProbeShellTest {
    // short base: <dir>/tmux-<uid>/default must fit in sun_path
    private val root: File = Files.createTempDirectory(File("/tmp").toPath(), "rfp").toFile()
    private val home = File(root, "h").apply { mkdirs() }
    private val sock = File(root, "s").apply { mkdirs() }
    private val proj = File(home, "work/proj").apply { mkdirs() }
    private val claude = File(root, "bin/claude").apply {
        parentFile.mkdirs()
        writeText("#!/bin/bash\nsleep 20\n")
        setExecutable(true)
    }

    @AfterTest fun tearDown() {
        sh("tmux kill-server 2>/dev/null; true")
        safeDeleteTree(root)
    }

    private fun sh(cmd: String): String {
        val p = ProcessBuilder("bash", "-c", cmd).directory(home).redirectErrorStream(true).also {
            val env = it.environment()
            env.remove("TMUX"); env.remove("TMUX_PANE")
            env["TMUX_TMPDIR"] = sock.absolutePath
            env["HOME"] = home.absolutePath
        }.start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("timeout: $cmd") }
        return out
    }

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    /** Starts [paneCmd] in session [name] and waits until a process called claude runs under the pane. */
    private fun start(name: String, paneCmd: String) {
        sh("tmux -f /dev/null new-session -d -s ${q(name)} -x 80 -y 24 ${q(paneCmd)}")
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (sh(ClaudeConfig.paneFolderProbe(name, "x")).startsWith("claude|")) return
            Thread.sleep(100)
        }
        fail("claude never showed up in $name")
    }

    @Test fun claudeAsAChildOfTheRestartShellIsFound() {
        val name = "claude-server-lucas"
        start(name, "cd ${q(proj.absolutePath)}; if true; then ${q(claude.absolutePath)}; fi")
        val out = sh(ClaudeConfig.paneFolderProbe(name, "lucas"))
        assertEquals("claude|${proj.canonicalPath}|missing", out.trim())
        assertEquals(proj.canonicalPath, ClaudeConfig.folderFromPane(out, "lucas"))
    }

    @Test fun claudeAsThePaneLeaderIsFound() {
        val name = "claude-server-proj"
        start(name, "cd ${q(proj.absolutePath)} && exec ${q(claude.absolutePath)}")
        assertEquals("claude|${proj.canonicalPath}|ok", sh(ClaudeConfig.paneFolderProbe(name, "work/proj")).trim())
    }

    @Test fun claudeAsAGrandchildIsFound() {
        val name = "claude-server-deep"
        start(name, "bash -c ${q("cd ${q(proj.absolutePath)}; if true; then ${q(claude.absolutePath)}; fi")}; true")
        assertEquals("claude|${proj.canonicalPath}|missing", sh(ClaudeConfig.paneFolderProbe(name, "deep")).trim())
    }

    @Test fun aBareShellOrAnUnknownSessionPrintsNothing() {
        val name = "claude-server-bare"
        sh("tmux -f /dev/null new-session -d -s ${q(name)} -x 80 -y 24 'cd ${proj.absolutePath}; sleep 20'")
        assertEquals("", sh(ClaudeConfig.paneFolderProbe(name, "bare")))
        assertNull(ClaudeConfig.folderFromPane(sh(ClaudeConfig.paneFolderProbe("claude-server-none", "none")), "none"))
    }
}
