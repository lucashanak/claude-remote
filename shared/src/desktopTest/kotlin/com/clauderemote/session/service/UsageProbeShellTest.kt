package com.clauderemote.session.service

import com.clauderemote.testsupport.safeDeleteTree
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.fail

/**
 * The usage probe as the server runs it, with a stand-in `curl` that records the config it gets on stdin. The limit
 * resets come only to Claude Code's own surface (with curl's User-Agent: `ineligible_reason: "surface"`, no grants —
 * 2026-12-09), so the probe must name itself as the CLI, with the newest Claude Code version installed on the box.
 */
class UsageProbeShellTest {
    @get:org.junit.Rule val timeout: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(60)

    private fun runProbe(versions: List<String>?): String {
        val home = java.nio.file.Files.createTempDirectory("crprobe").toFile()
        try {
            File(home, ".claude").mkdirs()
            File(home, ".claude/.credentials.json").writeText(
                """{"mcpOAuth":{"x":{"accessToken":"vca_plugin"}},"claudeAiOauth":{"accessToken":"sk-ant-test-token","refreshToken":"r"}}""",
            )
            if (versions != null) versions.forEach { File(home, ".local/share/claude/versions/$it").apply { parentFile.mkdirs(); writeText("") } }
            val bin = File(home, "bin").apply { mkdirs() }
            File(bin, "curl").apply {
                writeText("#!/usr/bin/env bash\ncat > \"\$HOME/curl-config.txt\"\nprintf '%s' '{\"five_hour\":{\"utilization\":1.0}}'\nprintf '\\nHTTP:200'\n")
                setExecutable(true)
            }
            val pb = ProcessBuilder("bash", "-c", rateLimitCmd("\$HOME/.claude")).directory(home).redirectErrorStream(true)
            pb.environment()["HOME"] = home.absolutePath
            pb.environment()["PATH"] = bin.absolutePath + ":" + pb.environment()["PATH"]
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("timeout") }
            assertContains(out, "\"five_hour\"")
            return File(home, "curl-config.txt").readText()
        } finally {
            safeDeleteTree(home)
        }
    }

    @Test fun theProbeNamesItselfAsTheNewestInstalledClaudeCode() {
        val cfg = runProbe(listOf("2.1.9", "2.1.340", "2.1.10", "junk", "2.1.340.tmp"))
        val lines = cfg.lines().filter { it.isNotBlank() }
        assertEquals(
            listOf(
                "header = \"Authorization: Bearer sk-ant-test-token\"",
                "header = \"anthropic-beta: oauth-2025-04-20\"",
                "header = \"User-Agent: claude-cli/2.1.340 (external, cli)\"",
                "url = \"https://api.anthropic.com/api/oauth/usage?cedar_ember=1\"",
            ),
            lines,
        )
        assertFalse("vca_plugin" in cfg, "never a plugin's token")
    }

    @Test fun withoutAnInstalledVersionItStillSendsTheCliName() {
        assertContains(runProbe(null), "header = \"User-Agent: claude-cli/2.1.340 (external, cli)\"")
        assertContains(runProbe(listOf("2.2.0")), "header = \"User-Agent: claude-cli/2.2.0 (external, cli)\"")
    }
}
