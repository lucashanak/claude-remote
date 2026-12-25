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
        val ends = mapOf("sh -c 'kill -9 \$\$'" to false, "sh -c 'ulimit -c 0; kill -6 \$\$'" to false, "return 127" to false, "return 5" to true, "return 2" to true)
        for ((shell, prelude) in shells) for (flag in listOf("-nrR", "-rs")) for ((how, whole) in ends) {
            val r = scan(shell, prelude + jqDies(flag, how))
            val at = "$prelude$shell $flag $how"
            assertEquals(whole, r.complete, at)
            assertEquals(2, r.totalCount, at)
        }
        for ((shell, prelude) in shells) assertTrue(scan(shell, prelude).complete, "$prelude$shell")
    }

    /** The shell function [name] in place of the program: when its arguments match [args], it does its work and ends by [signal]. */
    private fun dies(name: String, args: String = "*", signal: Int = 9, work: String = "command $name \"\$@\"") =
        "$name() { case \"\$*\" in $args) $work; { sh -c 'kill -$signal \$\$'; } 2>/dev/null;; *) command $name \"\$@\";; esac; }; "

    /** The list of files is filtered twice by the same words: one of the two ends without a line. */
    private fun aGrepDies(first: Boolean): String {
        val kill = "{ sh -c 'kill -9 \$\$'; } 2>/dev/null"; val work = "command grep \"\$@\""
        return "rmdir \"\$HOME/once\" 2>/dev/null; grep() { if [ \"\$1\" != -E ]; then $work; " +
            "elif mkdir \"\$HOME/once\" 2>/dev/null; then ${if (first) kill else work}; else ${if (first) work else kill}; fi; }; "
    }

    @Test fun aListThatLostAnyProgramOfAPipeHasNoEndLine() {
        transcript("-w-a", uuid(1), 1_700_000_001, entry("/w/a", "one"))
        transcript("-w-b", uuid(2), 1_700_000_002, entry("/w/b", "two"))
        val lost = listOf(
            dies("find"), dies("find", work = ":"), dies("find", "*jsonl"), dies("find", "*jsonl", work = ":"),
            dies("find", "*-printf*"), dies("find", "*-printf*", work = ":"),
            dies("grep", "-E*"), dies("grep", "-E*", work = ":"), dies("grep", "-c*"),
            aGrepDies(first = true), aGrepDies(first = false),
            dies("sort"), dies("sort", work = ":"), dies("head", "*50"), dies("head", "*50", work = ":"), dies("cut"), dies("cut", work = ":"),
            dies("head", "-n*40*/*"), dies("head", "-n*40*/*", work = ":"), dies("tail"), dies("tail", work = ":"),
        )
        for ((shell, prelude) in shells) for (l in lost) assertEquals(false, scan(shell, prelude + l).complete, "$prelude$shell $l")
        for ((shell, prelude) in noGnuFind) for (l in listOf("sort", "head", "cut")) {
            assertEquals(false, scan(shell, prelude + dies(l, if (l == "head") "*50" else "*")).complete, "$shell without GNU find: $l")
        }
    }

    /** `head` closes the pipe once it has its lines, and so does a `jq` that gave up on a broken transcript. */
    @Test fun aWriterWhoseReaderHadEnoughIsNotLost() {
        transcript("-w-a", uuid(1), 1_700_000_001, entry("/w/a", "one"))
        for ((shell, prelude) in shells) for (l in listOf("sort", "head", "tail")) {
            val r = scan(shell, prelude + dies(l, signal = 13))
            assertEquals(listOf("one") to true, r.sessions.map { it.preview } to r.complete, "$prelude$shell $l")
        }
    }

    @Test fun anEmptyListIsWholeOnlyWhenEveryDirectoryWasRead() {
        val shut = File(home, ".claude/projects/-w-a").also { it.mkdirs() }
        assertTrue(shut.setReadable(false))
        try {
            if (shut.list() != null) return // root reads everything
            for ((shell, prelude) in shells) assertEquals(false, scan(shell, prelude).complete, "$prelude$shell")
            transcript("-w-b", uuid(1), 1_700_000_001, entry("/w/b", "one"))
            for ((shell, prelude) in shells) {
                val r = scan(shell, prelude)
                assertEquals(1 to true, r.sessions.size to r.complete, "one foreign directory does not spoil every list: $prelude$shell")
            }
        } finally { shut.setReadable(true) }
        File(home, ".claude/projects/-w-b/${uuid(1)}.jsonl").delete()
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
