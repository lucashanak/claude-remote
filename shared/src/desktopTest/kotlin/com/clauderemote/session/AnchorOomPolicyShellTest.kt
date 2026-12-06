package com.clauderemote.session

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
 * [ClaudeConfig.optionsPreludeBody] run by sh and bash with a fake `tmux` and `systemd-run` first on PATH (they only
 * log; no tmux server and no systemd unit is ever touched): the tmux server gets a scope with OOMPolicy=continue, an
 * old systemd that refuses the property gets the plain scope once, and a server that exists is never created again.
 */
class AnchorOomPolicyShellTest {
    private val root: File = Files.createTempDirectory("anchor-oom").toFile()
    private val bin = File(root, "bin").apply { mkdirs() }
    private val log = File(root, "log")
    private val up = File(root, "up")

    init {
        File(bin, "tmux").apply {
            writeText("#!/bin/sh\necho \"tmux \$1\" >> \"\$LOG\"\ncase \"\$1\" in\n" +
                "  list-sessions) [ -e \"\$UP\" ] ;;\n" +
                "  new-session) [ -e /proc/self/fd/8 ] && echo 'fd 8 inherited' >> \"\$LOG\"\n" +
                "    [ -n \"\$NEWFAILS\" ] && { touch \"\$UP\"; exit 1; }; touch \"\$UP\" ;;\n" +
                "  *) exit 0 ;;\nesac\n")
            setExecutable(true)
        }
        File(bin, "systemd-run").apply {
            writeText("#!/bin/sh\necho \"systemd-run \$*\" | sed 's/ tmux new-session.*//' >> \"\$LOG\"\n" +
                "case \"\$*\" in *OOMPolicy*) [ -n \"\$OLD\" ] && { echo 'Unknown assignment' >&2; exit 1; } ;; esac\n" +
                "while [ \"\$1\" != tmux ]; do shift; done; exec \"\$@\"\n")
            setExecutable(true)
        }
    }

    @AfterTest fun tearDown() = safeDeleteTree(root)

    /** restore.sh's anchor (v21), cut out of the script the installer writes. */
    private val restoreAnchor: String = run {
        val cmd = com.clauderemote.session.service.SessionPersistenceService.INSTALL_RESTORE_COMMAND
        val body = cmd.substring(cmd.indexOf("<<'RESTORE_EOF'"), cmd.indexOf("\nRESTORE_EOF\n")).lines()
        val a = body.indexOf("    cr_anchor() {")
        check(a >= 0) { "no cr_anchor in restore.sh" }
        body.subList(a, (a until body.size).first { body[it] == "    }" } + 1).joinToString("\n") + "\n"
    }

    private fun run(shell: String, old: Boolean = false, serverUp: Boolean = false, newFails: Boolean = false,
                    script: String = ClaudeConfig.optionsPreludeBody() + "true"): List<String> {
        log.writeText("")
        if (serverUp) up.writeText("") else up.delete()
        val p = ProcessBuilder(shell, "-c", script).redirectErrorStream(true).also {
            val env = it.environment()
            env["PATH"] = bin.absolutePath + File.pathSeparator + env["PATH"].orEmpty()
            env["LOG"] = log.absolutePath
            env["UP"] = up.absolutePath
            env.remove("OLD"); env.remove("NEWFAILS")
            if (old) env["OLD"] = "1"
            if (newFails) env["NEWFAILS"] = "1"
        }.start()
        p.inputStream.bufferedReader().readText()
        if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("timeout") }
        return log.readLines().filter { it.startsWith("systemd-run") || it == "tmux new-session" || it == "fd 8 inherited" }
    }

    /**
     * The same three cases for restore.sh's `cr_anchor`, as restore.sh calls it: under the socket guard's lock with
     * `8>&-` (the daemonizing server must not keep the lock fd), and bare (`SG_OFF`).
     */
    @Test fun restoreShAnchorsTheSameWayAndTheServerGetsNoLockFd() {
        val lock = File(root, "lock")
        for (call in listOf("( flock -w 2 8 || exit 9; cr_anchor 8>&- || true ) 8>>'$lock'", "cr_anchor || true")) {
            val script = restoreAnchor + call + "\n"
            assertEquals(listOf("systemd-run --user --scope --quiet -p OOMPolicy=continue", "tmux new-session"), run("bash", script = script), call)
            assertEquals(
                listOf("systemd-run --user --scope --quiet -p OOMPolicy=continue", "systemd-run --user --scope --quiet", "tmux new-session"),
                run("bash", old = true, script = script), call,
            )
            assertEquals(listOf("systemd-run --user --scope --quiet -p OOMPolicy=continue", "tmux new-session"), run("bash", newFails = true, script = script), call)
        }
        // negative control: without `8>&-` the fake does see the lock fd, so the check above can fail
        assertTrue("fd 8 inherited" in run("bash", script = restoreAnchor + "( flock -w 2 8 || exit 9; cr_anchor || true ) 8>>'$lock'\n"))
    }

    @Test fun aNewServerGetsOomPolicyContinue() {
        for (sh in listOf("sh", "bash")) {
            assertEquals(listOf("systemd-run --user --scope --quiet -p OOMPolicy=continue", "tmux new-session"), run(sh), sh)
        }
    }

    @Test fun aSystemdWithoutTheSettingGetsThePlainScopeOnce() {
        for (sh in listOf("sh", "bash")) {
            assertEquals(
                listOf("systemd-run --user --scope --quiet -p OOMPolicy=continue", "systemd-run --user --scope --quiet", "tmux new-session"),
                run(sh, old = true), sh,
            )
        }
    }

    @Test fun aServerThatExistsIsNeverCreatedAgain() {
        for (sh in listOf("sh", "bash")) {
            assertEquals(emptyList(), run(sh, serverUp = true), sh)
            // the anchor's new-session failed (a concurrent creator won the race), but a server is up now: no second one
            assertEquals(listOf("systemd-run --user --scope --quiet -p OOMPolicy=continue", "tmux new-session"), run(sh, newFails = true), sh)
        }
    }
}
