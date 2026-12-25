package com.clauderemote.session

import com.clauderemote.model.SshServer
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
 * [ClaudeHistoryScanner.buildCommand] run by real shells over a private HOME, its output read by
 * [ClaudeHistoryScanner.parse]. sshd runs the command in the user's login shell, so bash and dash both have to list
 * every transcript. `set -f` + an empty IFS stands in for zsh, which does not split an unquoted variable.
 */
class ClaudeHistoryScannerShellTest {
    private val home: File = Files.createTempDirectory("hist").toFile()
    private val server = SshServer(id = "s1", name = "box", host = "h", username = "u")
    private val shells = listOf("bash" to "", "dash" to "", "bash" to "set -f; IFS=; ")

    /** find and stat as on macOS: no `-printf`, no `-c`. */
    private val noGnuFind = listOf("bash", "dash").map {
        it to "find() { case \"\$*\" in *-printf*) return 1;; esac; command find \"\$@\"; }; " +
            "stat() { [ \"\$1\" = -f ] || return 1; command stat -c %Y \"\$3\"; }; "
    }

    @AfterTest fun tearDown() = safeDeleteTree(home)

    private fun uuid(n: Int) = "%08d-1111-4111-8111-111111111111".format(n)

    private fun transcript(dir: String, name: String, mtime: Long, vararg lines: String) {
        val f = File(home, ".claude/projects/$dir/$name.jsonl")
        f.parentFile.mkdirs()
        f.writeText(lines.joinToString("\n", postfix = "\n"))
        assertTrue(f.setLastModified(mtime * 1000))
    }

    private fun entry(cwd: String, text: String) = """{"type":"user","cwd":"$cwd","message":{"content":"$text"}}"""

    private fun scan(shell: String, prelude: String): ClaudeHistoryScanner.ScanResult {
        val err = File(home, "stderr")
        val p = ProcessBuilder(shell, "-c", prelude + ClaudeHistoryScanner.buildCommand()).redirectError(err)
            .also { it.environment()["HOME"] = home.absolutePath }.start()
        p.outputStream.close()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroyForcibly(); fail("timeout in $shell") }
        assertEquals("", err.readText(), "stderr of $shell")
        return ClaudeHistoryScanner.parse(server, out)
    }

    @Test fun everyTranscriptIsListedNewestFirst() {
        transcript("-w-a", uuid(1), 1_700_000_001, entry("/w/a", "one"))
        transcript("-w-b", uuid(2), 1_700_000_003, entry("/w/b", "two"))
        transcript("-w-my dir", uuid(3), 1_700_000_002, entry("/w/my dir", "three"))
        transcript("-w-b", "agent-x", 1_700_000_004, entry("/w/b", "sub"))
        for ((shell, prelude) in shells) {
            assertEquals(
                listOf(
                    listOf(uuid(2), "/w/b", 1_700_000_003L, "two"),
                    listOf(uuid(3), "/w/my dir", 1_700_000_002L, "three"),
                    listOf(uuid(1), "/w/a", 1_700_000_001L, "one"),
                ),
                scan(shell, prelude).sessions.map { listOf(it.uuid, it.cwd, it.lastModifiedEpoch, it.preview) },
                "$prelude$shell",
            )
        }
    }

    @Test fun theCwdIsFoundBehindEntriesThatCarryNone() {
        transcript(
            "-w-a", uuid(1), 1_700_000_001,
            """{"type":"mode","mode":"normal"}""", """{"type":"file-history-snapshot","snapshot":{}}""",
            entry("/w/a", "one"), entry("/w/a/later", "two"),
        )
        for ((shell, prelude) in shells) {
            assertEquals(
                listOf("/w/a" to "two"), scan(shell, prelude).sessions.map { it.cwd to it.preview }, "$prelude$shell",
            )
        }
    }

    @Test fun subagentsTakeNoPlaceUnderTheCapNorInTheTotal() {
        transcript("-w-a", uuid(1), 1_700_000_001, entry("/w/a", "one"))
        for (n in 100..150) transcript("-w-a", "agent-$n", 1_700_000_000L + n, entry("/w/a", "sub"))
        for (n in 200..250) transcript("-w-a/${uuid(1)}/subagents", uuid(n), 1_700_000_000L + n, entry("/w/a", "sub"))
        for ((shell, prelude) in shells + noGnuFind) {
            val r = scan(shell, prelude)
            assertEquals(listOf(uuid(1)) to 1, r.sessions.map { it.uuid } to r.totalCount, "$prelude$shell")
        }
    }

    @Test fun theCwdIsTheOneTheProjectDirectoryIsNamedAfter() {
        transcript("-w-my-dir-x", uuid(1), 1_700_000_002, entry("/w", "a"), entry("/w/my dir.x", "b"), entry("/z", "c"))
        transcript("-other", uuid(2), 1_700_000_001, entry("", "a"), entry("/w/first\\nx", "b"), entry("/w/next", "c"))
        for ((shell, prelude) in shells) {
            assertEquals(
                listOf("/w/my dir.x" to "c", "/w/first" to "c"),
                scan(shell, prelude).sessions.map { it.cwd to it.preview }, "$prelude$shell",
            )
        }
    }

    @Test fun theCwdIsSearchedInTheFirstFortyLines() {
        val none = """{"type":"mode","mode":"normal"}"""
        transcript("-w-a", uuid(1), 1_700_000_002, *Array(39) { none }, entry("/w/a", "one"))
        transcript("-w-b", uuid(2), 1_700_000_001, *Array(40) { none }, entry("/w/b", "two"))
        for ((shell, prelude) in shells) {
            assertEquals(listOf("/w/a"), scan(shell, prelude).sessions.map { it.cwd }, "$prelude$shell")
        }
    }

    @Test fun withoutGnuFindAndStatTheListIsTheSame() {
        for (n in 1..51) transcript("-w-my dir", uuid(n), 1_700_000_000L + n, entry("/w/my dir", "t$n"))
        val expected = (51 downTo 2).map { uuid(it) to 1_700_000_000L + it }
        for ((shell, prelude) in shells + noGnuFind) {
            val r = scan(shell, prelude)
            assertEquals(expected to 51, r.sessions.map { it.uuid to it.lastModifiedEpoch } to r.totalCount, "$prelude$shell")
        }
    }

    @Test fun theCommandStaysUnderFourKilobytes() =
        assertTrue(ClaudeHistoryScanner.buildCommand().toByteArray().size < 4096)

    /** [how] = what becomes of the jq that reads the cwd (`-nrR`) or the preview (`-rs`) of transcript 2. */
    private fun jqDies(flag: String, how: String) =
        "jq() { case \"\$1\" in $flag) if grep -q dies >/dev/null 2>&1; then $how; return \$?; fi; return 5;; esac; command jq \"\$@\"; }; "

    @Test fun aListWithoutAJqThatWasKilledOrDidNotRunHasNoEndLine() {
        transcript("-w-a", uuid(1), 1_700_000_001, entry("/w/a", "one"))
        transcript("-w-b", uuid(2), 1_700_000_002, entry("/w/b", "dies"))
        val ends = mapOf("sh -c 'kill -9 \$\$'" to false, "sh -c 'kill -6 \$\$'" to false, "return 127" to false, "return 5" to true, "return 2" to true)
        for ((shell, prelude) in shells) for (flag in listOf("-nrR", "-rs")) for ((how, whole) in ends) {
            val r = scan(shell, prelude + jqDies(flag, how))
            val at = "$prelude$shell $flag $how"
            assertEquals(whole, r.complete, at)
            assertEquals(2, r.totalCount, at)
        }
        for ((shell, prelude) in shells) assertTrue(scan(shell, prelude).complete, "$prelude$shell")
    }

    @Test fun aBrokenTranscriptCostsNeitherTheOthersNorTheEndLine() {
        transcript("-w-a", uuid(1), 1_700_000_001, entry("/w/a", "one"))
        transcript("-w-b", uuid(2), 1_700_000_003, "{\"cwd\":\"/w/b\"}", "{\"type\":\"us")
        transcript("-w-c", uuid(3), 1_700_000_002, "\u0000garbage")
        for ((shell, prelude) in shells) {
            val r = scan(shell, prelude)
            assertEquals(listOf("/w/b" to "", "/w/a" to "one"), r.sessions.map { it.cwd to it.preview }, "$prelude$shell")
            assertTrue(r.complete, "$prelude$shell")
        }
    }

    @Test fun aPreviewIsOneShortLine() {
        transcript("-w-a", uuid(1), 1_700_000_001, entry("/w/a", "a\\nb\\tc\\r" + "ž".repeat(100)))
        for ((shell, prelude) in shells) assertEquals("a b c " + "ž".repeat(74), scan(shell, prelude).sessions.single().preview, "$prelude$shell")
    }

    @Test fun noTranscriptIsAnEmptyList() {
        for ((shell, prelude) in shells) {
            assertEquals(ClaudeHistoryScanner.ScanResult(emptyList(), 0, complete = true), scan(shell, prelude), "no projects dir: $prelude$shell")
        }
        File(home, ".claude/projects").mkdirs()
        for ((shell, prelude) in shells) {
            assertEquals(ClaudeHistoryScanner.ScanResult(emptyList(), 0, complete = true), scan(shell, prelude), "$prelude$shell")
        }
    }
}
